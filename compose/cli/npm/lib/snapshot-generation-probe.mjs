import { createHash } from 'node:crypto';
import { gunzipSync } from 'node:zlib';

export const probeBlockBytes = 128 * 1024;
const sha256 = /^[0-9a-f]{64}$/;
const unsignedDecimal = /^(?:0|[1-9][0-9]*)$/;
const generationId = /^[a-f0-9-]{36}$/;

function protocol() {
    return Object.assign(new Error('Invalid snapshot generation response'), {code: 'snapshot_probe_protocol'});
}

async function next(reader) {
    try {
        return await reader.read();
    } catch {
        throw Object.assign(new Error('Snapshot generation stream interrupted'), {code: 'snapshot_probe_transport'});
    }
}

async function readResponse(response, action) {
    if (!response.body) throw protocol();
    const reader = response.body.getReader();
    try {
        return await action(reader);
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}

function validateManifest(manifest, expected, names) {
    if (!manifest || manifest.workspace !== expected.workspace || manifest.ledgerSeq !== expected.seq ||
        manifest.epoch !== expected.epoch || manifest.rules !== expected.rules ||
        typeof manifest.generation !== 'string' || !generationId.test(manifest.generation) ||
        typeof manifest.categoryDirectoryRevision !== 'string' || !unsignedDecimal.test(manifest.categoryDirectoryRevision) ||
        !Array.isArray(manifest.sections) || manifest.sections.length !== names.length) throw protocol();
    for (let index = 0; index < names.length; index++) {
        const section = manifest.sections[index];
        if (section?.name !== names[index] || !Number.isSafeInteger(section.rows) || section.rows < 0 ||
            !Number.isSafeInteger(section.bytes) || section.bytes < 2 || section.bytes > 0x7fffffff ||
            !Number.isSafeInteger(section.blocks) || section.blocks < Math.ceil(section.bytes / probeBlockBytes) ||
            section.blocks > section.bytes ||
            typeof section.sha256 !== 'string' || !sha256.test(section.sha256) ||
            (section.rows === 0 && section.bytes !== 2) || section.rows > section.bytes - 1) throw protocol();
    }
}

async function manifestBody(reader) {
    const buffer = Buffer.alloc(16384);
    let used = 0;
    for (;;) {
        const {done, value} = await next(reader);
        if (done) break;
        if (value.length + used > buffer.length) throw protocol();
        buffer.set(value, used);
        used += value.length;
    }
    try {
        return JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(buffer.subarray(0, used)));
    } catch {
        throw protocol();
    }
}

// Canonical section payloads are compact arrays of JSON objects. Count complete
// outer rows without retaining the row, and carry UTF-8 and quote state across frames.
function sectionRows(validateRow) {
    const decoder = new TextDecoder('utf-8', {fatal: true});
    let phase = 'open';
    let depth = 0;
    let quoted = false;
    let escaped = false;
    let rows = 0;
    const rowParts = [];
    return {
        push(raw) {
            let text;
            try { text = decoder.decode(raw, {stream: true}); }
            catch { throw protocol(); }
            let rowStart = depth > 0 ? 0 : -1;
            for (let i = 0; i < text.length; i++) {
                const code = text.charCodeAt(i);
                if (depth > 0) {
                    if (escaped) escaped = false;
                    else if (quoted && code === 0x5c) escaped = true;
                    else if (code === 0x22) quoted = !quoted;
                    else if (!quoted) {
                        if (code === 0x7b || code === 0x5b) depth++;
                        else if (code === 0x7d || code === 0x5d) {
                            if (--depth === 0) {
                                if (code !== 0x7d) throw protocol();
                                if (validateRow) {
                                    const tail = text.slice(rowStart, i + 1);
                                    if (rowParts.length) rowParts.push(tail);
                                    validateRow(rowParts.length ? rowParts.join('') : tail);
                                    rowParts.length = 0;
                                }
                                rowStart = -1;
                                rows++;
                                phase = 'separator';
                            }
                        }
                    }
                } else if (phase === 'open' && code === 0x5b) {
                    phase = 'first';
                } else if ((phase === 'first' || phase === 'row') && code === 0x7b) {
                    depth = 1;
                    rowStart = i;
                } else if (phase === 'separator' && code === 0x2c) {
                    phase = 'row';
                } else if ((phase === 'first' || phase === 'separator') && code === 0x5d) {
                    phase = 'end';
                } else throw protocol();
            }
            if (validateRow && rowStart >= 0 && text.length > rowStart) rowParts.push(text.slice(rowStart));
        },
        finish(expectedRows) {
            try {
                if (decoder.decode() || phase !== 'end' || rows !== expectedRows) throw protocol();
            } catch { throw protocol(); }
        },
    };
}

async function transferBlocks(reader, manifest, stage, reused, validateRow) {
    let remainder = new Uint8Array();
    async function take(length) {
        const bytes = Buffer.allocUnsafe(length);
        let offset = 0;
        while (offset < length) {
            if (!remainder.length) {
                const read = await next(reader);
                if (read.done) throw protocol();
                remainder = read.value;
            }
            const count = Math.min(length - offset, remainder.length);
            bytes.set(remainder.subarray(0, count), offset);
            remainder = remainder.subarray(count);
            offset += count;
        }
        return bytes;
    }

    for (let i = 0; i < manifest.sections.length; i++) {
        if (reused.has(i)) continue;
        const section = manifest.sections[i];
        const digest = createHash('sha256');
        const rows = sectionRows(validateRow ? text => validateRow(i, text) : null);
        let observedBytes = 0;
        for (let j = 0; j < section.blocks; j++) {
            const head = await take(16);
            const rawBytes = head.readInt32BE(8);
            const gzipBytes = head.readInt32BE(12);
            if (head.readInt32BE(0) !== i || head.readInt32BE(4) !== j || rawBytes <= 0 || rawBytes > probeBlockBytes || rawBytes > section.bytes - observedBytes ||
                gzipBytes <= 0 || gzipBytes > probeBlockBytes + 256) throw protocol();
            const blockDigest = (await take(32)).toString('hex');
            const gzip = await take(gzipBytes);
            let raw;
            try {
                raw = gunzipSync(gzip, {maxOutputLength: rawBytes});
            } catch {
                throw protocol();
            }
            try {
                if (raw.length !== rawBytes || createHash('sha256').update(raw).digest('hex') !== blockDigest) throw protocol();
                rows.push(raw);
                digest.update(raw);
                stage.push(i, raw);
                observedBytes += rawBytes;
            } finally { raw.fill(0); }
        }
        rows.finish(section.rows);
        if (observedBytes !== section.bytes || digest.digest('hex') !== section.sha256) throw protocol();
    }
    if ((await take(4)).readInt32BE() !== -1 || remainder.length || !(await next(reader)).done) throw protocol();
}

export async function downloadSnapshotProbe(origin, token, expected, names, createStage, selectReuse, trace, validateRow) {
    const url = new URL('/api/v1/ledger/snapshot/generation-probe', origin);
    if (url.hostname !== '127.0.0.1' || !['https:', 'http:'].includes(url.protocol)) throw protocol();
    for (const key of ['workspace', 'seq', 'epoch']) url.searchParams.set(key, expected[key]);
    async function get() {
        let response;
        try {
            response = await fetch(url, {
                headers: {Authorization: 'Bearer ' + token, 'X-FT-Workspace-ID': expected.workspace},
                redirect: 'error', signal: AbortSignal.timeout(45_000),
            });
        } catch {
            throw Object.assign(new Error('Snapshot generation unavailable'), {code: 'snapshot_probe_transport'});
        }
        if (!response.ok) {
            await response.body?.cancel().catch(() => {});
            throw Object.assign(new Error('Snapshot generation request failed'), {status: response.status});
        }
        return response;
    }

    const response = await get();
    const ready = response.headers.get('X-FT-Probe-Ready');
    const manifest = await readResponse(response, manifestBody);
    if (ready !== 'true' && ready !== 'false') throw protocol();
    validateManifest(manifest, expected, names);
    trace('ledger_probe_manifest');
    const reused = selectReuse(manifest);
    const stage = createStage(manifest, ready === 'true', reused);
    try {
        url.searchParams.set('generation', manifest.generation);
        if (reused.size) url.searchParams.set('reuse', [...reused.keys()].join(','));
        const body = await get();
        await readResponse(body, reader => transferBlocks(reader, manifest, stage, reused, validateRow));
        const result = stage.finish();
        trace('ledger_probe_downloaded');
        return result;
    } catch (failure) {
        stage.abandon();
        if (failure.status === 404) throw protocol();
        throw failure;
    }
}
