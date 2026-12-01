import { ledgerSnapshots } from './ledger-snapshot.mjs';
import { isUtf8 } from 'node:buffer';
import { createCipheriv, createDecipheriv, createHash, createHmac, randomBytes } from 'node:crypto';
import { appendFileSync, mkdirSync, mkdtempSync, lstatSync, fstatSync, closeSync, openSync, readSync, readFileSync, writeSync, fsyncSync, readdirSync, rmSync, constants } from 'node:fs';
import { homedir } from 'node:os';
import { basename, join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';
import { DatabaseSync } from 'node:sqlite';
import { setTimeout as delay } from 'node:timers/promises';
import { writeHeapSnapshot } from 'node:v8';

export function serverOrigin(value) {
    try {
        const url = new URL(value);
        if (url.username || url.password || url.pathname !== '/' || url.search || url.hash) return null;
        if (url.protocol === 'https:' ||
            (url.protocol === 'http:' && ['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname))) {
            return url.origin;
        }
    } catch (error) {
        if (!(error instanceof TypeError)) throw error;
    }
    return null;
}

const networkCodes = new Set([
    'ENETDOWN', 'ENETUNREACH', 'EHOSTDOWN', 'EHOSTUNREACH', 'ECONNREFUSED', 'ECONNRESET',
    'ETIMEDOUT', 'ENOTFOUND', 'EAI_AGAIN', 'UND_ERR_CONNECT_TIMEOUT', 'UND_ERR_SOCKET',
]);

function networkFailure(error, signal) {
    return signal.aborted || networkCodes.has(error.cause?.code);
}

function parseImportEnvelope(text) {
    return JSON.parse(text, (_, value, context) =>
        typeof value === 'number' ? JSON.rawJSON(context.source) : value);
}

function afterJsonString(text, start) {
    let index = start + 1;
    while (index < text.length) {
        const quote = text.indexOf('"', index);
        if (quote < 0) break;
        let backslashes = 0;
        while (text[quote - 1 - backslashes] === '\\') backslashes++;
        if (backslashes % 2 === 0) return quote + 1;
        index = quote + 1;
    }
    return -1;
}

export function splitLargeImportRequest(text, field, threshold) {
    if (text.length < threshold) return null;
    const owner = text.indexOf(`"${field}":{`);
    const requestKey = '"request":';
    const property = owner < 0 ? -1 : text.indexOf(requestKey, owner);
    if (property < 0) return null;
    const start = property + requestKey.length;
    if (text[start] !== '"') return null;
    const end = afterJsonString(text, start);
    if (end - start < threshold) return null;

    const placeholder = 'ft-embedded-import-request';
    const placeholderToken = JSON.stringify(placeholder);
    if (text.includes(placeholderToken)) return null;
    const head = text.slice(0, start);
    const tail = text.slice(end);
    const envelopeText = head + placeholderToken + tail;
    try {
        const envelope = parseImportEnvelope(envelopeText);
        // Only lift the exact field from a canonical envelope. Keep unusual inputs with the original typed decoder.
        if (envelope?.[field]?.request !== placeholder || JSON.stringify(envelope) !== envelopeText) return null;
        const request = JSON.parse(text.slice(start, end));
        return request.length < threshold ? null : { metadata: head + '""' + tail, request };
    } catch (error) {
        if (error instanceof SyntaxError) return null;
        throw error;
    }
}

class InvalidReadPage extends Error {}

async function readPageBody(response, limit) {
    const reader = response.body?.getReader();
    if (!reader) throw new InvalidReadPage();
    const encoding = response.headers.get('Content-Encoding')?.toLowerCase();
    const length = response.headers.get('Content-Length');
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let body = '';
    let bytes = 0;
    try {
        if (encoding && encoding !== 'gzip' && encoding !== 'identity') throw new InvalidReadPage();
        if ((encoding === 'gzip' && length === null) ||
            (length !== null && (!/^\d+$/.test(length) || !Number.isSafeInteger(Number(length)) || Number(length) > limit))) {
            throw new InvalidReadPage();
        }
        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            bytes += value.byteLength;
            if (bytes > limit) throw new InvalidReadPage();
            try { body += decoder.decode(value, { stream: true }); }
            catch (error) { throw new InvalidReadPage('Invalid UTF-8 in read page', { cause: error }); }
        }
        try { return body + decoder.decode(); }
        catch (error) { throw new InvalidReadPage('Invalid UTF-8 in read page', { cause: error }); }
    } catch (error) {
        await reader.cancel().catch(() => {});
        throw error;
    } finally {
        reader.releaseLock();
    }
}

const reviewedWireBytes = new WeakMap();
const reviewedWireOwner = Buffer.from('"command":{');
const reviewedWireProperty = Buffer.from('"request":"');
const reviewedWirePlaceholder = 'ft-embedded-import-request';

export function bindReviewedWire(source, token, workspace, operationKey) {
    const wire = reviewedWireBytes.get(source);
    if (!wire || wire.scope !== undefined || !token || !workspace || !operationKey) {
        throw new Error('Invalid reviewed import binding');
    }
    wire.scope = { token, workspace, operationKey };
}

export async function request(origin, method, path, token, body, suppliedHeaders, maxResponseBytes = 0) {
    const url = new URL(path, origin);
    if (url.origin !== origin) throw new Error('Invalid request origin');
    const headers = { Accept: 'application/json', ...suppliedHeaders };
    if (token !== null) headers.Authorization = `Bearer ${token}`;
    const bulk = url.pathname === '/api/v1/ledger/snapshot' || body instanceof FormData;
    const signal = AbortSignal.timeout(bulk ? 90000 : 8000);
    let response;
    try {
        const options = { method, headers, body, redirect: 'manual', signal };
        const reviewed = reviewedWireBytes.get(body);
        if (reviewed) {
            const scope = reviewed.scope;
            if (reviewed.origin !== origin || method !== 'POST' || url.pathname !== '/api/v1/cash-import/write-set' ||
                !scope || scope.token !== token || scope.workspace !== url.searchParams.get('workspace_id') ||
                scope.operationKey !== headers['Idempotency-Key'] || headers['Content-Encoding'] !== undefined) {
                throw new Error('Invalid reviewed import request');
            }
            const wire = reviewed.bytes;
            headers['Content-Length'] = String(wire.length);
            let offset = 0;
            options.body = new ReadableStream({
                pull(controller) {
                    if (offset === wire.length) {
                        controller.close();
                        return;
                    }
                    const end = Math.min(wire.length, offset + storageTextBlockUnits);
                    controller.enqueue(wire.subarray(offset, end));
                    offset = end;
                },
            });
            options.duplex = 'half';
        } else if (method === 'POST' && url.pathname === '/api/v1/cash-import/write-set' &&
            typeof body === 'string' && body.length > storageTextBlockUnits) {
            headers['Content-Length'] = String(Buffer.byteLength(body, 'utf8'));
            options.body = streamUtf8(body);
            options.duplex = 'half';
        }
        response = await fetch(url, options);
        const readPages = response.headers.get('X-FT-Read-Pages');
        const text = maxResponseBytes > 0 ? await readPageBody(response, maxResponseBytes) : await response.text();
        return { status: response.status, body: text, readPages };
    } catch (error) {
        if (response && !response.ok) return { status: response.status, body: '' };
        if (error instanceof InvalidReadPage) return { status: -2, body: '' };
        const diagnostic = error.cause?.code || error.name;
        if (networkFailure(error, signal)) return { status: 0, body: '', diagnostic };
        if (error instanceof TypeError && error.cause) return { status: -1, body: '', diagnostic };
        throw error;
    }
}

export function statementBody(metadata, ref, name, mediaType, bytes) {
    const body = new FormData();
    body.append('metadata', metadata);
    body.append(`file:${ref}`, new Blob([bytes], { type: mediaType }), name);
    return body;
}

export function timeZoneExists(zone) {
    try {
        new Intl.DateTimeFormat('en', { timeZone: zone });
        return true;
    } catch (error) {
        if (error instanceof RangeError) return false;
        throw error;
    }
}

export function timeZoneOffset(epochSeconds, zone) {
    return Temporal.Instant.fromEpochNanoseconds(BigInt(epochSeconds) * 1000000000n)
        .toZonedDateTimeISO(zone).offsetNanoseconds / 1000000000;
}

export function startOfDay(date, zone) {
    return Temporal.PlainDate.from(date).toZonedDateTime(zone).toInstant().toString();
}

function readKeychain(account, create) {
    const service = 'finance-tracker.cli';
    const keychain = '/usr/bin/security';
    const read = () => spawnSync(keychain, ['find-generic-password', '-s', service, '-a', account, '-w'], {
        encoding: 'utf8', timeout: 5000,
    });
    let result = read();
    if (result.status === 44 && create) {
        const secret = randomBytes(32).toString('base64');
        // Pass the secret through stdin instead of the process argument list.
        spawnSync(keychain, ['-i'], {
            input: `add-generic-password -s ${service} -a ${account} -w "${secret}"\n`,
            encoding: 'utf8',
            timeout: 5000,
        });
        result = read();
    }
    return result.status === 0 ? result.stdout.trim() : null;
}

function masterKey(origin, root, create) {
    const explicit = process.env.FT_CLI_STORAGE_KEY;
    delete process.env.FT_CLI_STORAGE_KEY;
    const value = explicit ?? (process.platform === 'darwin'
        ? readKeychain(createHash('sha256').update(root).update('\0').update(origin).digest('hex'), create)
        : null);
    if (!value || !/^[A-Za-z0-9+/]{43}=$/.test(value)) return null;
    const key = Buffer.from(value, 'base64');
    return key.length === 32 && key.toString('base64') === value ? key : null;
}

function privateFile(root) {
    mkdirSync(root, { mode: 0o700, recursive: true });
    const directory = lstatSync(root);
    if (!directory.isDirectory() || (process.getuid &&
        (directory.uid !== process.getuid() || (directory.mode & 0o077) !== 0))) {
        throw new Error('Unsafe state directory');
    }
    const filename = join(root, 'client.sqlite');
    const descriptor = openSync(filename, constants.O_CREAT | constants.O_RDWR | (constants.O_NOFOLLOW || 0), 0o600);
    closeSync(descriptor);
    const file = lstatSync(filename);
    if (!file.isFile() || (process.getuid && (file.uid !== process.getuid() || (file.mode & 0o077) !== 0))) {
        throw new Error('Unsafe state file');
    }
    return filename;
}

function seal(key, aad, payload, releaseCiphertext = null) {
    const nonce = randomBytes(12);
    const cipher = createCipheriv('aes-256-gcm', key, nonce);
    cipher.setAAD(aad);
    const value = cipher.update(payload);
    try {
        const tail = cipher.final();
        return Buffer.concat([nonce, cipher.getAuthTag(), value, tail]);
    } finally {
        releaseCiphertext?.(value);
    }
}

const storageTextBlockUnits = 64 * 1024;

export function traceCashColumn(phase, ms, count) {
    const destination = process.env.FT_DIAGNOSTIC_COLUMN_EVIDENCE;
    if (destination) appendFileSync(destination, JSON.stringify({ phase, ms, count }) + '\n');
}

export function traceCashPhase(phase, count = null) {
    const destination = process.env.FT_DIAGNOSTIC_CASH_PHASES;
    if (!destination) return;
    const timeMs = performance.now();
    const { rss, heapUsed, external, arrayBuffers } = process.memoryUsage();
    const io = process.platform === 'linux' ? readFileSync('/proc/self/io', 'utf8') : '';
    const physicalReadBytes = Number(/^read_bytes: ([0-9]+)$/m.exec(io)?.[1] ?? NaN);
    appendFileSync(destination, JSON.stringify({ phase, timeMs, rss, heapUsed, external, arrayBuffers, count, physicalReadBytes }) + '\n');
    const snapshot = process.env.FT_DIAGNOSTIC_COLUMN_HEAP_DIR;
    if (snapshot && process.env.GITHUB_ACTIONS === 'true' && process.availableMemory() >= 2 * 1024 ** 3 &&
        (phase === 'diagnostic_column_block_before' || phase === 'diagnostic_column_block_loaded')) {
        writeHeapSnapshot(join(snapshot, phase + '.heapsnapshot'));
    }
}

function* stateTextChunks(payload) {
    let start = 0;
    while (start < payload.length) {
        let end = Math.min(start + storageTextBlockUnits, payload.length);
        const last = payload.charCodeAt(end - 1);
        if (end < payload.length && last >= 0xd800 && last <= 0xdbff) end--;
        yield payload.slice(start, end);
        start = end;
    }
}

function streamUtf8(text) {
    const chunks = stateTextChunks(text);
    return new ReadableStream({
        pull(controller) {
            const next = chunks.next();
            if (next.done) controller.close();
            else controller.enqueue(Buffer.from(next.value, 'utf8'));
        },
        cancel() { chunks.return(); },
    });
}

function sealStateChunks(key, aad, bytes, chunks, releaseChunks = false) {
    const nonce = randomBytes(12);
    const cipher = createCipheriv('aes-256-gcm', key, nonce);
    cipher.setAAD(aad);
    const encrypted = Buffer.allocUnsafe(28 + bytes);
    nonce.copy(encrypted);
    let written = 28;
    for (const text of chunks) {
        const ciphertext = cipher.update(text, 'utf8');
        ciphertext.copy(encrypted, written);
        written += ciphertext.length;
        if (releaseChunks && ciphertext.length > 0 && ciphertext.byteOffset === 0 &&
            ciphertext.buffer instanceof ArrayBuffer && ciphertext.byteLength === ciphertext.buffer.byteLength &&
            typeof ciphertext.buffer.transfer === 'function') {
            // The cipher output has been copied into the only buffer that will be bound to SQLite.
            try { ciphertext.buffer.transfer(0); } catch { /* Keep normal garbage collection for this block. */ }
        }
    }
    const tail = cipher.final();
    tail.copy(encrypted, written);
    written += tail.length;
    if (written !== encrypted.length) throw new Error('Invalid encrypted state length');
    cipher.getAuthTag().copy(encrypted, nonce.length);
    return encrypted;
}

function openReviewedWire(plaintext, origin, maxRequestBytes) {
    const owner = plaintext.indexOf(reviewedWireOwner);
    const field = owner < 0 ? -1 : plaintext.indexOf(reviewedWireProperty, owner + reviewedWireOwner.length);
    if (field < 0) return null;
    const start = field + reviewedWireProperty.length;
    let end = start;
    let escapes = 0;
    for (; end < plaintext.length; end++) {
        const byte = plaintext[end];
        if (byte === 0x22) break;
        if (byte < 32) return null;
        if (byte === 0x5c) {
            if (++end === plaintext.length) return null;
            const escaped = plaintext[end];
            if (escaped !== 0x22 && escaped !== 0x5c) return null;
            escapes++;
        }
    }
    const bytes = end - start - escapes;
    if (end === plaintext.length || bytes < 1024 * 1024 || bytes > maxRequestBytes || !isUtf8(plaintext)) return null;
    const head = plaintext.toString('utf8', 0, start);
    const tail = plaintext.toString('utf8', end);
    const token = JSON.stringify(reviewedWirePlaceholder);
    const check = head + reviewedWirePlaceholder + tail;
    try {
        const envelope = parseImportEnvelope(check);
        if (envelope?.command?.request !== reviewedWirePlaceholder ||
            check.indexOf(token) !== check.lastIndexOf(token) || JSON.stringify(envelope) !== check) return null;
    } catch (error) {
        if (error instanceof SyntaxError) return null;
        throw error;
    }
    let offset = start;
    for (let input = start; input < end; input++) {
        if (plaintext[input] === 0x5c) input++;
        plaintext[offset++] = plaintext[input];
    }
    const source = Object.freeze({});
    reviewedWireBytes.set(source, { bytes: plaintext.subarray(start, offset), origin });
    return { metadata: head + tail, source };
}

function sealStateText(key, aad, payload) {
    if (payload.length <= storageTextBlockUnits) return seal(key, aad, Buffer.from(payload));
    return sealStateChunks(key, aad, Buffer.byteLength(payload, 'utf8'), stateTextChunks(payload));
}

function* generatedStateText(createCursor) {
    const next = createCursor();
    for (let part = next(); part !== null; part = next()) {
        if (typeof part !== 'string') throw new Error('Invalid encrypted state text');
        yield* stateTextChunks(part);
    }
}

function sealGeneratedState(key, aad, createCursor) {
    let bytes = 0;
    for (const part of generatedStateText(createCursor)) bytes += Buffer.byteLength(part, 'utf8');
    return sealStateChunks(key, aad, bytes, generatedStateText(createCursor));
}

function escapedJsonStringBytes(text) {
    let bytes = Buffer.byteLength(text, 'utf8');
    for (let index = 0; index < text.length; index++) {
        const code = text.charCodeAt(index);
        if (code === 34 || code === 92 || code === 8 || code === 9 || code === 10 || code === 12 || code === 13) {
            bytes++;
        } else if (code < 32) {
            bytes += 5;
        } else if (code >= 0xd800 && code <= 0xdfff) {
            const next = text.charCodeAt(index + 1);
            if (code < 0xdc00 && next >= 0xdc00 && next <= 0xdfff) index++;
            else bytes += 3;
        }
    }
    return bytes;
}

function sealImportArchive(key, aad, metadata, result) {
    const token = '"result":""';
    const position = metadata.indexOf(token);
    if (position < 0 || position !== metadata.lastIndexOf(token)) throw new Error('Invalid import archive metadata');
    const boundary = position + token.length - 1;
    // Match the UTF-8 replacement of isolated surrogates in the original state writer.
    const text = result.toWellFormed();
    function* chunks() {
        yield metadata.slice(0, boundary);
        for (const chunk of stateTextChunks(text)) yield JSON.stringify(chunk).slice(1, -1);
        yield metadata.slice(boundary);
    }
    const bytes = Buffer.byteLength(metadata, 'utf8') + escapedJsonStringBytes(text);
    return sealStateChunks(key, aad, bytes, chunks());
}

function sealFrozenImportBatch(key, aad, metadata, request, field) {
    const reviewed = field === 'command';
    const envelope = parseImportEnvelope(reviewed ? metadata.toWellFormed() : metadata);
    const record = envelope?.[field];
    if ((!reviewed && field !== 'submission') || record?.request !== '') throw new Error('Invalid frozen import metadata');
    // The original Kotlin encoder passed isolated surrogates directly to the UTF-8 encoder for reviewed commands.
    if (reviewed) request = request.toWellFormed();
    const placeholder = '\u0000ft.import.request';
    const token = JSON.stringify(placeholder);
    record.request = placeholder;
    const canonical = JSON.stringify(envelope);
    const position = canonical.indexOf(token);
    if (position < 0 || position !== canonical.lastIndexOf(token)) {
        record.request = request;
        return sealStateText(key, aad, JSON.stringify(envelope));
    }
    function* chunks() {
        yield canonical.slice(0, position + 1);
        for (const text of stateTextChunks(request)) yield JSON.stringify(text).slice(1, -1);
        yield canonical.slice(position + token.length - 1);
    }
    const bytes = Buffer.byteLength(canonical, 'utf8') - token.length + 2 + escapedJsonStringBytes(request);
    return sealStateChunks(key, aad, bytes, chunks(), !reviewed);
}

function open(key, aad, encrypted) {
    const value = Buffer.from(encrypted.buffer, encrypted.byteOffset, encrypted.byteLength);
    if (value.length < 28) throw new Error('Unrecognized ciphertext');
    const decipher = createDecipheriv('aes-256-gcm', key, value.subarray(0, 12));
    decipher.setAAD(aad);
    decipher.setAuthTag(value.subarray(12, 28));
    const plaintext = decipher.update(value.subarray(28));
    const tail = decipher.final();
    return tail.length === 0 ? plaintext : Buffer.concat([plaintext, tail]);
}

function fileReviewBlocks(filename, syncEachBlock) {
    const descriptor = openSync(filename, 'wx+', 0o600);
    const index = new Map();
    let offset = 0;
    let needsSync = false;
    return {
        write(block, parts, encode) {
            if (index.has(block)) throw new Error('Cash review block must be UNIQUE');
            if (!syncEachBlock) needsSync = true;
            const positions = [];
            for (const [part, piece] of parts.entries()) {
                const bytes = encode(piece, part, parts.length);
                positions.push([offset, bytes.length]);
                let written = 0;
                while (written < bytes.length) {
                    const count = writeSync(descriptor, bytes, written, bytes.length - written, offset + written);
                    if (count === 0) throw new Error('Cash review block write did not progress');
                    written += count;
                }
                offset += bytes.length;
            }
            if (syncEachBlock) fsyncSync(descriptor);
            index.set(block, positions);
        },
        sync() {
            if (!needsSync) return;
            fsyncSync(descriptor);
            needsSync = false;
        },
        read(block) {
            if (needsSync) throw new Error('Cash review display is not synchronized');
            const positions = index.get(block) ?? [];
            return positions.map(([offset, size], part) => {
                const payload = Buffer.alloc(size);
                let read = 0;
                while (read < size) {
                    const count = readSync(descriptor, payload, read, size - read, offset + read);
                    if (count === 0) throw new Error('Cash review block is incomplete');
                    read += count;
                }
                return { part, total: positions.length, payload };
            });
        },
        close() { closeSync(descriptor); },
    };
}

function processAlive(pid) {
    if (!Number.isSafeInteger(pid) || pid < 1 || pid > 2147483647) return true;
    try { process.kill(pid, 0); return true; }
    catch (error) {
        if (error.code === 'ESRCH') return false;
        if (error.code === 'EPERM') return true;
        throw error;
    }
}

function importWorksets(server, root) {
    const active = new Set();
    let checkedOrphans = false;
    return {
        open(batch, syncEachBlock = true) {
            if (!checkedOrphans) {
                for (const entry of readdirSync(root, { withFileTypes: true })) {
                    const owner = /^\.cash-review-(\d+)-[a-zA-Z0-9]{6}$/.exec(entry.name);
                    if (entry.isDirectory() && owner && !processAlive(Number(owner[1])))
                        rmSync(join(root, entry.name), { recursive: true, force: true });
                }
                checkedOrphans = true;
            }
            const generation = process.pid + '-' + randomBytes(16).toString('hex');
            const directory = mkdtempSync(join(root, '.cash-review-' + process.pid + '-'));
            let blocks;
            try {
                blocks = fileReviewBlocks(join(directory, 'blocks'), syncEachBlock);
            } catch (error) {
                rmSync(directory, { recursive: true, force: true });
                throw error;
            }
            const key = randomBytes(32);
            const associated = (block, part, total) =>
                Buffer.from(JSON.stringify(['ft-cash-review-v1', server, batch, generation, block, part, total]));
            function requireBlock(block) {
                if (!active.has(workset)) throw new Error('Cash review workspace is closed');
                if (!Number.isSafeInteger(block) || block < 0) throw new Error('Invalid cash review block');
            }
            const workset = {
                write(block, text) {
                    requireBlock(block);
                    if (typeof text !== 'string') throw new Error('Invalid cash review block text');
                    const parts = [...stateTextChunks(text)];
                    if (parts.length === 0) parts.push('');
                    blocks.write(block, parts, (piece, part, total) => {
                        const bytes = Buffer.from(piece);
                        try { return seal(key, associated(block, part, total), bytes); }
                        finally { bytes.fill(0); }
                    });
                },
                read(block) {
                    requireBlock(block);
                    const parts = blocks.read(block);
                    if (parts.length === 0 || parts.some((row, part) => row.part !== part || row.total !== parts.length))
                        throw new Error('Cash review block is missing or incomplete');
                    return parts.map(({ part, payload }) => {
                        const bytes = open(key, associated(block, part, parts.length), payload);
                        try { return bytes.toString('utf8'); }
                        finally { bytes.fill(0); }
                    }).join('');
                },
                sync() {
                    if (!active.has(workset)) throw new Error('Cash review workspace is closed');
                    blocks.sync();
                },
                close() {
                    if (!active.delete(workset)) return;
                    key.fill(0);
                    try { blocks.close(); }
                    finally { rmSync(directory, { recursive: true, force: true }); }
                },
            };
            active.add(workset);
            return workset;
        },
        requireClosed() {
            if (active.size !== 0) throw new Error('Open cash review workspace at checkpoint');
        },
        close() {
            for (const workset of active) workset.close();
        },
    };
}

const diagnosticBlockMax = 1024 * 1024 + 28;

function updateStateCiphertextDigest(digest, wrapped, payload) {
    const count = Buffer.allocUnsafe(4);
    count.writeUInt32BE(payload.byteLength);
    digest.update(count).update(wrapped).update(payload);
}

export function openStore(origin, createKey) {
    const root = resolve(process.env.FT_CLI_STATE_DIR || join(homedir(), '.finance-tracker-cli'));
    const extension = process.env.FT_DIAGNOSTIC_CASH_LIST === 'strict' && new URL(origin).hostname === '127.0.0.1'
        ? process.env.FT_DIAGNOSTIC_SQLITE_EXTENSION : undefined;
    const database = new DatabaseSync(privateFile(root), { allowExtension: extension !== undefined });
    let key;
    try {
        if (extension !== undefined) {
            database.loadExtension(extension);
            database.enableLoadExtension(false);
        }
        database.exec('PRAGMA busy_timeout = 10000; PRAGMA secure_delete = ON; BEGIN IMMEDIATE');
        const worksets = importWorksets(origin, root);
        const version = database.prepare('PRAGMA user_version').get().user_version;
        if (version > 1) {
            database.close();
            return { error: 'local_state_version_unsupported' };
        }
        database.exec(`
            CREATE TABLE IF NOT EXISTS client_state (
                server TEXT NOT NULL,
                slot TEXT NOT NULL,
                wrapped_key BLOB NOT NULL,
                payload BLOB NOT NULL,
                PRIMARY KEY (server, slot)
            ) STRICT;
            PRAGMA user_version = 1;
        `);
        const server = createHash('sha256').update(origin).digest('hex');
        const existing = database.prepare('SELECT 1 FROM client_state WHERE server = ? LIMIT 1').get(server);
        key = masterKey(origin, root, createKey && !existing);
        if (!key) {
            database.close();
            return { error: existing || createKey ? 'storage_key_unavailable' : 'authentication_required' };
        }
        const aad = (slot) => Buffer.from(`ft-client-v1\0${server}\0${slot}`);
        const writeState = (slot, encode, fingerprint = false, columnDigest = null) => {
            const dataKey = randomBytes(32);
            const associated = aad(slot);
            try {
                const payload = encode(dataKey, associated);
                const wrapped = seal(key, associated, dataKey);
                const statement = database.prepare('INSERT OR REPLACE INTO client_state VALUES (?, ?, ?, ?)');
                try {
                    statement.run(server, slot, wrapped, payload);
                } finally {
                    // Finalization releases SQLite's private copy of the bound ciphertext.
                    try { statement.close?.(); } catch { /* Preserve the write outcome and let the connection reclaim the statement. */ }
                }
                if (columnDigest) updateStateCiphertextDigest(columnDigest, wrapped, payload);
                if (fingerprint) return createHash('sha256').update(payload).digest('hex');
            } finally {
                dataKey.fill(0);
            }
        };
        function stateStamp(slot, diagnosticBound = false) {
            if (diagnosticBound) {
                const size = database.prepare(
                    'SELECT length(wrapped_key) AS size FROM client_state WHERE server = ? AND slot = ?',
                ).get(server, slot)?.size;
                if (size === undefined) return null;
                if (size !== 60) throw new Error('Invalid diagnostic ledger key size');
            }
            const item = database.prepare('SELECT wrapped_key FROM client_state WHERE server = ? AND slot = ?').get(server, slot);
            return item ? Buffer.from(item.wrapped_key).toString('base64') : null;
        }
        const capturePreparationProof = (slot) => createHash('sha256')
            .update('ft.capture-preparation-v1\0').update(aad(slot));
        let snapshots;
        const snapshotStore = () => snapshots ??= ledgerSnapshots({
            database, server, key, aad, seal, open, generatedStateText, stateStamp, trace: traceCashPhase,
        });
        return {
            publishLedgerSections(slot, expected, meta, sections, expectedLegacyStamp) {
                return snapshotStore().publishLedgerSections(slot, expected, meta, sections, expectedLegacyStamp);
            },
            readLedgerSection(slot, manifest, name) { return snapshotStore().readLedgerSection(slot, manifest, name); },
            readLedgerManifest(slot) { return snapshotStore().readLedgerManifest(slot); },
            writeLedgerSnapshot(slot, meta, cursor, proof) { snapshotStore().writeLedgerSnapshot(slot, meta, cursor, proof); },
            readAccountDirectorySidecar(slot, manifest) { return snapshotStore().readAccountDirectorySidecar(slot, manifest); },
            verifyLedgerSnapshot(slot, manifest) { snapshotStore().verifyLedgerSnapshot(slot, manifest); },
            readLedgerSnapshot(slot, manifest) { return snapshotStore().readLedgerSnapshot(slot, manifest); },
            openImportWorkset(batch) {
                return worksets.open(batch);
            },
            openImportDisplayWorkset(batch) {
                return worksets.open(batch, false);
            },
            releaseImportRead() { database.exec('COMMIT'); },
            resumeImportWrite() { database.exec('BEGIN IMMEDIATE'); },
            async resumeLedgerReadWaitingForLock() {
                for (;;) {
                    try {
                        database.exec('BEGIN IMMEDIATE');
                        return;
                    } catch (error) {
                        const code = error.errcode & 0xff;
                        if (error.code !== 'ERR_SQLITE_ERROR' || (code !== 5 && code !== 6)) throw error;
                        traceCashPhase('ledger_denial_lock_busy', code);
                    }
                    await delay(25);
                }
            },
            workspaceSlot(token, email, workspace) {
                return createHmac('sha256', key).update(JSON.stringify([server, token, email, workspace])).digest('hex');
            },
            stateStamp,
            stateFingerprint(slot) {
                const item = database.prepare('SELECT payload FROM client_state WHERE server = ? AND slot = ?').get(server, slot);
                return item ? createHash('sha256').update(item.payload).digest('hex') : null;
            },
            reviewCiphertextDigest(slots, label) {
                const read = database.prepare('SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ?');
                const digest = createHash('sha256').update('ft.review-display.v1\0');
                let bytes = 0;
                for (const slot of slots) {
                    const row = read.get(server, slot);
                    if (!row || row.wrapped_key.byteLength !== 60 || row.payload.byteLength < 28) {
                        throw new Error('Invalid cash import review ciphertext');
                    }
                    digest.update(aad(slot));
                    updateStateCiphertextDigest(digest, row.wrapped_key, row.payload);
                    bytes += row.wrapped_key.byteLength + row.payload.byteLength;
                }
                traceCashPhase(label, bytes);
                return digest.digest('hex');
            },
            beginReviewPublication() { database.exec('SAVEPOINT review_display_publication'); },
            finishReviewPublication() { database.exec('RELEASE review_display_publication'); },
            rollbackReviewPublication() {
                database.exec('ROLLBACK TO review_display_publication; RELEASE review_display_publication');
            },
            authenticateDiagnosticLedger(slot) {
                traceCashPhase('diagnostic_source_auth_start');
                const associated = aad(slot);
                const row = database.prepare(
                    'SELECT rowid, length(wrapped_key) AS key, length(payload) AS size FROM client_state WHERE server = ? AND slot = ?',
                ).get(server, slot);
                if (!row || row.key !== 60 || row.size < 28 || row.size > 0x7fffffff) throw new Error('Unrecognized ciphertext');
                const chunk = database.prepare('SELECT ft_ciphertext_chunk(?, ?, ?) AS payload');
                const wrapped = database.prepare('SELECT wrapped_key FROM client_state WHERE rowid = ?').get(row.rowid).wrapped_key;
                const dataKey = open(key, associated, wrapped);
                try {
                    const prefix = Buffer.from(chunk.get(row.rowid, 0, 28).payload);
                    const decipher = createDecipheriv('aes-256-gcm', dataKey, prefix.subarray(0, 12));
                    decipher.setAAD(associated);
                    decipher.setAuthTag(prefix.subarray(12, 28));
                    for (let offset = 28; offset < row.size; offset += 256 * 1024) {
                        const size = Math.min(256 * 1024, row.size - offset);
                        const { payload } = chunk.get(row.rowid, offset, size);
                        decipher.update(payload).fill(0);
                    }
                    traceCashPhase('diagnostic_source_ciphertext_read', row.size);
                    decipher.final().fill(0);
                    traceCashPhase('diagnostic_source_authenticated');
                } finally {
                    dataKey.fill(0);
                    chunk.get(row.rowid, 0, 0);
                }
            },
            diagnosticColumnDigest() {
                return createHash('sha256');
            },
            verifyDiagnosticColumnDigest(prefix, blocks, expected) {
                traceCashPhase('diagnostic_column_verify_start');
                const digest = createHash('sha256');
                const sizes = database.prepare('SELECT length(payload) AS size, length(wrapped_key) AS key FROM client_state WHERE server = ? AND slot = ?');
                const read = database.prepare('SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ?');
                let payloadBytes = 0;
                let wrappedBytes = 0;
                for (let block = 0; block < blocks; block++) {
                    const slot = prefix + 'columns.' + block;
                    const size = sizes.get(server, slot);
                    if (!size || size.size < 28 || size.size > diagnosticBlockMax || size.key !== 60) return false;
                    const item = read.get(server, slot);
                    updateStateCiphertextDigest(digest, item.wrapped_key, item.payload);
                    payloadBytes += item.payload.byteLength;
                    wrappedBytes += item.wrapped_key.byteLength;
                }
                traceCashPhase('diagnostic_verified_column_payload', payloadBytes);
                traceCashPhase('diagnostic_verified_column_wrapped', wrappedBytes);
                traceCashPhase('diagnostic_column_verify_ready');
                return digest.digest('hex') === expected;
            },
            readReviewedWire(slot, maxRequestBytes) {
                return this.read(slot, null, true, maxRequestBytes);
            },
            read(slot, diagnosticLabel = null, identifyImportEnvelope = false, maxRequestBytes = 0) {
                const columns = diagnosticLabel === 'diagnostic_read_columns' && process.env.FT_DIAGNOSTIC_COLUMN_EVIDENCE;
                const started = columns ? performance.now() : 0;
                if (diagnosticLabel !== null) {
                    const sizes = database.prepare(
                        'SELECT length(payload) AS payload, length(wrapped_key) AS key FROM client_state WHERE server = ? AND slot = ?',
                    ).get(server, slot);
                    if (!sizes) return null;
                    if (sizes.payload > diagnosticBlockMax || sizes.key !== 60) throw new Error('Invalid cash diagnostic block size');
                }
                const ledger = process.env.FT_DIAGNOSTIC_CASH_PHASES && /^[0-9a-f]{64}$/.test(slot);
                if (ledger) traceCashPhase('cache_blob_start');
                const item = database.prepare('SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ?').get(server, slot);
                if (!item) return null;
                const loaded = columns ? performance.now() : 0;
                if (ledger) traceCashPhase('cache_blob_loaded', item.payload.length);
                if (diagnosticLabel !== null) traceCashPhase(diagnosticLabel, item.payload.length);
                const authStarted = columns ? performance.now() : 0;
                const dataKey = open(key, aad(slot), item.wrapped_key);
                try {
                    const plaintext = open(dataKey, aad(slot), item.payload);
                    if (ledger) traceCashPhase('cache_authenticated', item.payload.length);
                    const authenticated = columns ? performance.now() : 0;
                    const content = (maxRequestBytes > 0 ? openReviewedWire(plaintext, origin, maxRequestBytes) : null)
                        ?? { text: plaintext.toString('utf8') };
                    if (columns) {
                        const decoded = performance.now();
                        traceCashColumn('sqlite_columns', loaded - started, 1);
                        traceCashColumn('authenticate_columns', authenticated - authStarted, 1);
                        traceCashColumn('utf8_columns', decoded - authenticated, 1);
                    }
                    if (ledger) traceCashPhase('cache_utf8');
                    if (!identifyImportEnvelope) return content.text;
                    traceCashPhase('reviewed_envelope_digest_start');
                    const digest = createHash('sha256').update('ft.reviewed-import-envelope.v1\0').update(aad(slot));
                    updateStateCiphertextDigest(digest, item.wrapped_key, item.payload);
                    const identity = { ...content, stamp: Buffer.from(item.wrapped_key).toString('base64'), digest: digest.digest('hex') };
                    traceCashPhase('reviewed_envelope_digest_end', item.payload.length);
                    return identity;
                } finally {
                    dataKey.fill(0);
                }
            },
            writeDiagnosticCashBlock(slot, payload, columnDigest = null, optional = false) {
                const bytes = Buffer.byteLength(payload);
                if (bytes > diagnosticBlockMax - 28) {
                    if (optional) return;
                    throw new Error('Cash diagnostic block exceeds one MiB');
                }
                writeState(slot, (key, aad) => sealStateText(key, aad, payload), false, columnDigest);
                traceCashPhase('diagnostic_block_written', bytes + 28);
            },
            writeCashPositionPage(slot, payload) {
                if (Buffer.byteLength(payload) > diagnosticBlockMax - 28) return;
                try {
                    writeState(slot, (key, aad) => sealStateText(key, aad, payload));
                } catch (error) {
                    if ((error.errcode & 255) !== 13 || !database.isTransaction) throw error;
                }
            },
            write(slot, payload, fingerprint = false) {
                return writeState(slot, (key, aad) => sealStateText(key, aad, payload), fingerprint);
            },
            writeFusedCapture(slot, createCursor, ordinal, rules, summary) {
                const prepare = typeof summary === 'string' && Buffer.byteLength(summary) <= 64 * 1024;
                const proof = prepare ? capturePreparationProof(slot) : null;
                writeState(slot, (dataKey, associated) => sealGeneratedState(dataKey, associated, createCursor), false, proof);
                if (!proof) return;
                const derived = JSON.stringify({ proof: proof.digest('hex'), summary, ordinal, rules });
                if (Buffer.byteLength(derived) > 64 * 1024) return;
                database.exec('SAVEPOINT cash_capture_preparation');
                try {
                    const side = slot + '.preparation';
                    writeState(side, (dataKey, associated) => sealStateText(dataKey, associated, derived));
                    database.exec('RELEASE cash_capture_preparation');
                } catch (error) {
                    if (!database.isTransaction) throw error;
                    database.exec('ROLLBACK TO cash_capture_preparation; RELEASE cash_capture_preparation');
                    if ((error.errcode & 255) !== 13) throw error;
                }
            },
            readFusedPreparation(slot, ordinal, rules) {
                const side = slot + '.preparation';
                const derived = database.prepare(
                    'SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ? ' +
                    'AND length(wrapped_key) = 60 AND length(payload) BETWEEN 28 AND ?'
                ).get(server, side, 64 * 1024 + 28);
                if (!derived) return null;
                let expected;
                try {
                    const associated = aad(side);
                    const dataKey = open(key, associated, derived.wrapped_key);
                    try {
                        const text = open(dataKey, associated, derived.payload);
                        try { expected = JSON.parse(text.toString('utf8')); }
                        finally { text.fill(0); }
                    } finally { dataKey.fill(0); }
                } catch {
                    return null;
                }
                if (expected?.ordinal !== ordinal || expected.rules !== rules ||
                    typeof expected.summary !== 'string' || typeof expected.proof !== 'string') return null;
                const row = database.prepare(
                    'SELECT wrapped_key, payload FROM client_state WHERE server = ? AND slot = ? ' +
                    'AND length(wrapped_key) = 60 AND length(payload) >= 28'
                ).get(server, slot);
                if (!row) return null;
                const digest = capturePreparationProof(slot);
                updateStateCiphertextDigest(digest, row.wrapped_key, row.payload);
                if (row.payload.byteOffset === 0 && row.payload.byteLength === row.payload.buffer.byteLength)
                    row.payload.buffer.transfer(0);
                return digest.digest('hex') === expected.proof ? expected.summary : null;
            },
            writeGeneratedState(slot, createCursor) {
                writeState(slot, (key, aad) => sealGeneratedState(key, aad, createCursor));
            },
            writeImportArchive(slot, metadata, result) {
                return writeState(slot, (key, aad) => sealImportArchive(key, aad, metadata, result), true);
            },
            writeFrozenImportBatch(slot, metadata, request, field = 'submission') {
                writeState(slot, (key, aad) => sealFrozenImportBatch(key, aad, metadata, request, field));
            },
            remove(slot) {
                database.prepare('DELETE FROM client_state WHERE server = ? AND slot = ?').run(server, slot);
            },
            slots(prefix) {
                return database.prepare('SELECT slot FROM client_state WHERE server = ? AND substr(slot, 1, length(?)) = ? ORDER BY slot')
                    .all(server, prefix, prefix).map((row) => row.slot);
            },
            removeByPrefix(prefix) {
                database.prepare('DELETE FROM client_state WHERE server = ? AND substr(slot, 1, length(?)) = ?').run(server, prefix, prefix);
            },
            clear() {
                database.prepare('DELETE FROM client_state WHERE server = ?').run(server);
            },
            dataVersion() {
                return database.prepare('PRAGMA data_version').get().data_version;
            },
            checkpoint() {
                worksets.requireClosed();
                database.exec('COMMIT; BEGIN IMMEDIATE');
            },
            close(commit) {
                try {
                    if (!commit && database.isTransaction) database.exec('ROLLBACK');
                    worksets.close();
                    if (database.isTransaction) database.exec('COMMIT');
                } finally {
                    key.fill(0);
                    database.close();
                }
            },
        };
    } catch (error) {
        key?.fill(0);
        database.close();
        if (error.errcode === 5 || error.errcode === 6) return { error: 'local_state_busy' };
        throw error;
    }
}

export function readStatement(path, limit) {
    let descriptor;
    try {
        descriptor = openSync(path, constants.O_RDONLY | constants.O_NONBLOCK);
        const stat = fstatSync(descriptor);
        if (!stat.isFile()) return { code: 'import_file_read_failed' };
        if (stat.size > limit) return { code: 'import_file_too_large' };
        const bytes = Buffer.alloc(stat.size + 1);
        let size = 0;
        while (size < bytes.length) {
            const read = readSync(descriptor, bytes, size, bytes.length - size, null);
            if (!read) break;
            size += read;
        }
        if (size > limit) return { code: 'import_file_too_large' };
        if (size !== stat.size) return { code: 'import_file_read_failed' };
        return {
            modifiedAt: Math.trunc(stat.mtimeMs).toString(),
            name: basename(path),
            bytes: new Int8Array(bytes.buffer, bytes.byteOffset, size),
        };
    } catch (error) {
        if (['ENOENT', 'ENOTDIR', 'EACCES', 'EPERM', 'EIO', 'EISDIR'].includes(error.code)) {
            return { code: 'import_file_read_failed' };
        }
        throw error;
    } finally {
        if (descriptor !== undefined) closeSync(descriptor);
    }
}
