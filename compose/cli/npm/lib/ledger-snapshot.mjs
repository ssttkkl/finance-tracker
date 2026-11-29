import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { canonicalBindingRanges } from './canonical-binding-ranges.mjs';

const blockBytes = 128 * 1024;
const envelopeBytes = 28;
const wrappedBytes = 60;
const manifestSlot = slot => slot + '.snapshot.manifest';
const blocksPrefix = slot => slot + '.snapshot.blocks.';
const blockSlot = (slot, generation, index) => blocksPrefix(slot) + generation + '.' + index;

function integrity(cause) {
    return new Error('Ledger snapshot integrity check failed', { cause });
}

function snapshotHash(slot, meta) {
    return createHash('sha256').update(JSON.stringify([
        'ft-ledger-snapshot-v1', slot, meta.generation, meta.workspace, meta.ledgerSeq, meta.rules,
    ]));
}

function releaseSqliteBlob(bytes) {
    // Each BLOB returned by node:sqlite owns its ArrayBuffer.
    if (bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength) bytes.buffer.transfer(0);
}

function validateIdentity(meta) {
    if (typeof meta?.generation !== 'string' || !/^[a-zA-Z0-9-]{1,64}$/.test(meta.generation) ||
        typeof meta.workspace !== 'string' || !meta.workspace ||
        typeof meta.ledgerSeq !== 'string' || !/^(?:0|[1-9][0-9]*)$/.test(meta.ledgerSeq) ||
        typeof meta.rules !== 'string' || !meta.rules ||
        typeof meta.syncedAt !== 'string' || !meta.syncedAt) throw integrity();
}

export function ledgerSnapshots({ database, server, key, aad, seal, open, generatedStateText, trace }) {
    const put = database.prepare('INSERT OR REPLACE INTO client_state VALUES (?, ?, ?, ?)');
    const remove = database.prepare('DELETE FROM client_state WHERE server = ? AND slot = ?');
    const removeRange = database.prepare('DELETE FROM client_state WHERE server = ? AND slot >= ? AND slot < ?');
    const countRange = database.prepare('SELECT count(*) AS count FROM client_state WHERE server = ? AND slot >= ? AND slot < ?');
    const read = database.prepare(`SELECT wrapped_key, payload FROM client_state
        WHERE server = ? AND slot = ? AND length(wrapped_key) = ? AND length(payload) BETWEEN ? AND ?`);
    const exists = database.prepare('SELECT 1 FROM client_state WHERE server = ? AND slot = ?');
    const upper = prefix => prefix.slice(0, -1) + '/';

    function write(slot, bytes, digest, insert = put) {
        const associated = aad(slot);
        // Each block and the manifest have independent keys and associated data.
        const dataKey = randomBytes(32);
        try {
            const wrapped = seal(key, associated, dataKey);
            const payload = seal(dataKey, associated, bytes);
            insert.run(server, slot, wrapped, payload);
            if (digest) digest.update(wrapped).update(payload);
        } finally {
            dataKey.fill(0);
        }
    }

    function decrypt(slot, row) {
        const associated = aad(slot);
        const dataKey = open(key, associated, row.wrapped_key);
        try {
            return open(dataKey, associated, row.payload);
        } finally {
            dataKey.fill(0);
        }
    }

    function readLedgerManifest(slot) {
        const name = manifestSlot(slot);
        const row = read.get(server, name, wrappedBytes, envelopeBytes, 8192 + envelopeBytes);
        if (!row) {
            const prefix = blocksPrefix(slot);
            if (exists.get(server, name) || countRange.get(server, prefix, upper(prefix)).count !== 0) throw integrity();
            return null;
        }
        try {
            const text = decrypt(name, row);
            try {
                const manifest = JSON.parse(text.toString('utf8'));
                validateIdentity(manifest);
                if (manifest.format !== 1 || !Number.isSafeInteger(manifest.bytes) ||
                    manifest.bytes <= 0 || manifest.bytes > 0x7fffffff ||
                    manifest.blocks !== Math.ceil(manifest.bytes / blockBytes) ||
                    typeof manifest.digest !== 'string' || !/^[a-f0-9]{64}$/.test(manifest.digest)) throw integrity();
                return manifest;
            } finally {
                text.fill(0);
            }
        } catch (error) {
            throw integrity(error);
        } finally {
            releaseSqliteBlob(row.payload);
            releaseSqliteBlob(row.wrapped_key);
        }
    }

    function walk(slot, manifest, consume) {
        const prefix = blocksPrefix(slot);
        if (countRange.get(server, prefix, upper(prefix)).count !== manifest.blocks) throw integrity();
        const digest = snapshotHash(slot, manifest);
        const observed = process.env.FT_DIAGNOSTIC_CASH_PHASES;
        for (let index = 0; index < manifest.blocks; index++) {
            const name = blockSlot(slot, manifest.generation, index);
            const size = Math.min(blockBytes, manifest.bytes - index * blockBytes) + envelopeBytes;
            const row = read.get(server, name, wrappedBytes, size, size);
            if (!row) throw integrity();
            try {
                digest.update(row.wrapped_key).update(row.payload);
                if (observed && index % 32 === 0) trace('ledger_snapshot_block_loaded', size + wrappedBytes);
                if (consume) {
                    const plaintext = decrypt(name, row);
                    try { consume(plaintext); }
                    finally { plaintext.fill(0); }
                }
            } catch (error) {
                throw integrity(error);
            } finally {
                releaseSqliteBlob(row.payload);
                releaseSqliteBlob(row.wrapped_key);
            }
        }
        if (digest.digest('hex') !== manifest.digest) throw integrity();
        trace('ledger_snapshot_verified', manifest.bytes + manifest.blocks * (wrappedBytes + envelopeBytes));
    }

    function stageLedgerSnapshot(slot, meta) {
        validateIdentity(meta);
        database.exec(`CREATE TEMP TABLE IF NOT EXISTS ledger_snapshot_stage (
            server TEXT NOT NULL, slot TEXT PRIMARY KEY, wrapped_key BLOB NOT NULL, payload BLOB NOT NULL
        ) STRICT`);
        const insert = database.prepare('INSERT INTO temp.ledger_snapshot_stage VALUES (?, ?, ?, ?)');
        const clear = database.prepare('DELETE FROM temp.ledger_snapshot_stage');
        if (database.prepare('SELECT 1 FROM temp.ledger_snapshot_stage LIMIT 1').get()) throw integrity();
        const buffer = Buffer.allocUnsafe(blockBytes);
        const digest = snapshotHash(slot, meta);
        let count = 0;
        let bytes = 0;
        let used = 0;
        let active = true;
        function requireActive() {
            if (!active || !database.isTransaction) throw integrity();
        }
        function discard() {
            if (!active) return;
            active = false;
            buffer.fill(0);
        }
        function clearStage() {
            discard();
            clear.run();
        }
        function push(text, locate) {
            requireActive();
            for (const part of generatedStateText(() => {
                let next = text;
                return () => { const value = next; next = null; return value; };
            })) {
                const encoded = Buffer.from(part, 'utf8');
                try {
                    if (encoded.length > 0x7fffffff - bytes) throw integrity();
                    locate?.accept(encoded, bytes);
                    for (let offset = 0; offset < encoded.length;) {
                        const length = Math.min(blockBytes - used, encoded.length - offset);
                        encoded.copy(buffer, used, offset, offset + length);
                        offset += length;
                        used += length;
                        bytes += length;
                        if (used === blockBytes) {
                            write(blockSlot(slot, meta.generation, count++), buffer, digest, insert);
                            used = 0;
                        }
                    }
                } finally {
                    encoded.fill(0);
                }
            }
        }
        return {
            position() { return bytes; },
            push(text) { push(text); },
            pushBindingGroup(text, count) {
                const locate = canonicalBindingRanges();
                try {
                    push(text, locate);
                    return locate.complete(count);
                } catch (error) {
                    locate.discard();
                    discard();
                    throw error;
                }
            },
            publish(syncedAt, validate = () => {}) {
                requireActive();
                const identity = { ...meta, syncedAt };
                validateIdentity(identity);
                if (bytes <= 0) throw integrity();
                if (used > 0) write(blockSlot(slot, meta.generation, count++), buffer.subarray(0, used), digest, insert);
                const manifest = { ...identity, format: 1, blocks: count, bytes, digest: digest.digest('hex') };
                database.exec('SAVEPOINT publish_ledger_stage');
                try {
                    const prefix = blocksPrefix(slot);
                    removeRange.run(server, prefix, upper(prefix));
                    const copied = database.prepare('INSERT INTO client_state SELECT server, slot, wrapped_key, payload FROM temp.ledger_snapshot_stage').run();
                    if (copied.changes !== count) throw integrity();
                    const value = Buffer.from(JSON.stringify(manifest));
                    try {
                        if (value.length > 8192) throw integrity();
                        write(manifestSlot(slot), value);
                    } finally {
                        value.fill(0);
                    }
                    remove.run(server, slot);
                    remove.run(server, slot + '.snapshot.first');
                    validate(manifest);
                    clearStage();
                    database.exec('RELEASE publish_ledger_stage');
                    trace('ledger_snapshot_written', bytes + count * (wrappedBytes + envelopeBytes));
                    return manifest;
                } catch (error) {
                    if (database.isTransaction) {
                        try { database.exec('ROLLBACK TO publish_ledger_stage; RELEASE publish_ledger_stage'); }
                        catch (rollback) {
                            if (database.isTransaction) database.exec('ROLLBACK');
                            throw new AggregateError([error, rollback], 'Ledger stage rollback failed');
                        }
                    }
                    // The rollback can restore temporary rows deleted before RELEASE.
                    active = true;
                    try { clearStage(); }
                    catch (cleanup) { throw new AggregateError([error, cleanup], 'Ledger stage cleanup failed'); }
                    throw error;
                }
            },
            // The unpublished rows are private to this connection. A failure must not run SQL
            // that could roll back a separately verified loss of access before close.
            discard,
        };
    }

    function openLedgerSnapshotRanges(slot, manifest, diagnostic = null) {
        if (!database.isTransaction) throw integrity();
        walk(slot, manifest, null);
        const observed = process.env.FT_DIAGNOSTIC_CASH_PHASES;
        let cached = null;
        let active = true;
        let checks = 0;
        let checkedBytes = 0;
        let decrypted = 0;
        let decryptedBytes = 0;
        function evict() {
            if (cached === null) return;
            cached.plaintext.fill(0);
            releaseSqliteBlob(cached.row.payload);
            releaseSqliteBlob(cached.row.wrapped_key);
            cached = null;
        }
        function close() {
            evict();
            active = false;
        }

        function readRange(start, end) {
            if (!active || !database.isTransaction || !Number.isSafeInteger(start) || !Number.isSafeInteger(end) ||
                start < 0 || start >= end || end > manifest.bytes) throw integrity();
            const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
            let text = '';
            let blocks = 0;
            let plaintextBytes = 0;
            for (let pos = start; pos < end;) {
                const index = Math.floor(pos / blockBytes);
                const blockStart = index * blockBytes;
                const length = Math.min(blockBytes, manifest.bytes - blockStart);
                const name = blockSlot(slot, manifest.generation, index);
                const row = read.get(server, name, wrappedBytes, length + envelopeBytes, length + envelopeBytes);
                if (!row) throw integrity();
                try {
                    if (diagnostic !== null) {
                        checks++;
                        checkedBytes += row.payload.byteLength + row.wrapped_key.byteLength;
                    }
                    let bytes;
                    if (cached?.index === index) {
                        if (!timingSafeEqual(row.payload, cached.row.payload) ||
                            !timingSafeEqual(row.wrapped_key, cached.row.wrapped_key)) throw integrity();
                        bytes = cached.plaintext;
                    } else {
                        evict();
                        bytes = decrypt(name, row);
                        if (diagnostic?.reuseBlock) cached = { index, row, plaintext: bytes };
                        if (diagnostic !== null) {
                            decrypted++;
                            decryptedBytes += bytes.byteLength;
                        }
                        if (observed) {
                            blocks++;
                            plaintextBytes += bytes.length;
                        }
                    }
                    const next = Math.min(end, blockStart + length);
                    try { text += decoder.decode(bytes.subarray(pos - blockStart, next - blockStart), { stream: true }); }
                    finally { if (cached === null) bytes.fill(0); }
                    pos = next;
                } catch (error) {
                    throw integrity(error);
                } finally {
                    if (cached?.row !== row) {
                        releaseSqliteBlob(row.payload);
                        releaseSqliteBlob(row.wrapped_key);
                    }
                }
            }
            let decoded;
            try { decoded = text + decoder.decode(); }
            catch (error) { throw integrity(error); }
            if (observed) {
                trace('ledger_snapshot_range_decrypted', end - start);
                trace('ledger_snapshot_range_first_block', Math.floor(start / blockBytes));
                trace('ledger_snapshot_range_blocks', blocks);
                trace('ledger_snapshot_range_plaintext', plaintextBytes);
                trace('ledger_snapshot_range_ciphertext', plaintextBytes + blocks * (wrappedBytes + envelopeBytes));
            }
            return decoded;
        }
        const readWithLease = (start, end) => {
            try { return readRange(start, end); }
            catch (error) {
                if (diagnostic !== null) close();
                throw error;
            }
        };
        return Object.assign(readWithLease, {
            close,
            stats: () => ({ checks, checkedBytes, decrypted, decryptedBytes, retained: cached?.plaintext.byteLength ?? 0 }),
        });
    }

    return {
        readLedgerManifest,
        stageLedgerSnapshot,
        openLedgerSnapshotRanges,
        writeLedgerSnapshot(slot, meta, createCursor) {
            validateIdentity(meta);
            database.exec('SAVEPOINT write_ledger_snapshot');
            const buffer = Buffer.allocUnsafe(blockBytes);
            try {
                const prefix = blocksPrefix(slot);
                removeRange.run(server, prefix, upper(prefix));
                const digest = snapshotHash(slot, meta);
                let count = 0;
                let bytes = 0;
                let used = 0;
                for (const part of generatedStateText(createCursor)) {
                    const encoded = Buffer.from(part, 'utf8');
                    try {
                        for (let offset = 0; offset < encoded.length;) {
                            const length = Math.min(buffer.length - used, encoded.length - offset);
                            encoded.copy(buffer, used, offset, offset + length);
                            offset += length;
                            used += length;
                            bytes += length;
                            if (used === blockBytes) {
                                write(blockSlot(slot, meta.generation, count++), buffer, digest);
                                used = 0;
                            }
                        }
                    } finally {
                        encoded.fill(0);
                    }
                }
                if (bytes <= 0 || bytes > 0x7fffffff) throw integrity();
                if (used > 0) write(blockSlot(slot, meta.generation, count++), buffer.subarray(0, used), digest);
                const manifest = Buffer.from(JSON.stringify({ ...meta, format: 1, blocks: count, bytes, digest: digest.digest('hex') }));
                try {
                    if (manifest.length > 8192) throw integrity();
                    write(manifestSlot(slot), manifest);
                } finally {
                    manifest.fill(0);
                }
                remove.run(server, slot);
                remove.run(server, slot + '.snapshot.first');
                database.exec('RELEASE write_ledger_snapshot');
                trace('ledger_snapshot_written', bytes + count * (wrappedBytes + envelopeBytes));
            } catch (error) {
                if (database.isTransaction) {
                    try { database.exec('ROLLBACK TO write_ledger_snapshot; RELEASE write_ledger_snapshot'); }
                    catch (rollback) {
                        database.exec('ROLLBACK');
                        throw new AggregateError([error, rollback], 'Ledger snapshot rollback failed');
                    }
                }
                throw error;
            } finally {
                buffer.fill(0);
            }
        },
        verifyLedgerSnapshot(slot, manifest) {
            trace('ledger_snapshot_verify_start');
            walk(slot, manifest, null);
        },
        readLedgerSnapshot(slot, manifest) {
            const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
            let text = '';
            walk(slot, manifest, chunk => { text += decoder.decode(chunk, { stream: true }); });
            trace('ledger_snapshot_decrypted', manifest.bytes);
            return text + decoder.decode();
        },
    };
}
