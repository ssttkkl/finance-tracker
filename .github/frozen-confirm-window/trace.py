import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def add(anchor, replacement):
    global source
    if source.count(anchor) != 1:
        raise ValueError(anchor)
    source = source.replace(anchor, replacement)


add("export function serverOrigin(value) {", """const frozenTracePath = process.env.FT_FROZEN_WINDOW_TRACE;
function frozenTrace(phase, bytes = null) {
    if (!frozenTracePath) return;
    const timeMs = performance.now();
    const peakBytes = process.resourceUsage().maxRSS * 1024;
    const { rss, heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
    appendFileSync(frozenTracePath, JSON.stringify({
        phase, timeMs, peakBytes, rss, heapUsed, heapTotal, external, arrayBuffers, bytes,
    }) + '\\n');
}
if (frozenTracePath) {
    frozenTrace('host_module_entry');
    process.once('beforeExit', () => frozenTrace('output_complete'));
}

export function serverOrigin(value) {""")
add("    const owner = text.indexOf", "    frozenTrace('split_start', text.length);\n    const owner = text.indexOf")
add("        const request = JSON.parse(text.slice(start, end));", """        frozenTrace('split_before_request_decode', end - start);
        const request = JSON.parse(text.slice(start, end));
        frozenTrace('split_request_decoded', request.length);""")
add("        response = await fetch(url, options);", """        const traceWrite = method === 'POST' && url.pathname === '/api/v1/cash-import/write-set';
        if (traceWrite) frozenTrace('http_send');
        response = await fetch(url, options);
        if (traceWrite) frozenTrace('http_status', response.status);""")
add("                const payload = encode(dataKey, associated);", """                const traceWrite = frozenTracePath && /\\.import\\.[^.]+$/.test(slot);
                if (traceWrite) frozenTrace('submission_seal_start');
                const payload = encode(dataKey, associated);
                if (traceWrite) frozenTrace('submission_seal_complete', payload.length);""")
add("                if (columnDigest) updateStateCiphertextDigest(columnDigest, wrapped, payload);",
    """                if (traceWrite) frozenTrace('submission_sqlite_bound', payload.length);
                if (columnDigest) updateStateCiphertextDigest(columnDigest, wrapped, payload);""")
add("                const loaded = columns ? performance.now() : 0;", """                const traceReviewed = frozenTracePath && slot.endsWith('.file.reviewed');
                if (traceReviewed) frozenTrace('reviewed_sqlite_read', item.payload.length);
                const loaded = columns ? performance.now() : 0;""")
add("                    const text = plaintext.toString('utf8');", """                    if (traceReviewed) frozenTrace('reviewed_authenticated', plaintext.length);
                    const text = plaintext.toString('utf8');
                    if (traceReviewed) frozenTrace('reviewed_utf8_ready', text.length);""")
add("                database.exec('COMMIT; BEGIN IMMEDIATE');", """                frozenTrace('checkpoint_start');
                database.exec('COMMIT; BEGIN IMMEDIATE');
                frozenTrace('checkpoint_complete');""")
add("    let written = 28;\n    for (const text of chunks)", "    let frozenReleased = 0;\n    let written = 28;\n    for (const text of chunks)")
add("            try { ciphertext.buffer.transfer(0); }", """            const transferBytes = ciphertext.length;
            try {
                ciphertext.buffer.transfer(0);
                if (ciphertext.buffer.detached) frozenReleased += transferBytes;
            }""")
add("    const tail = cipher.final();\n    tail.copy(encrypted, written);",
    """    if (releaseChunks) frozenTrace('frozen_chunk_released_bytes', frozenReleased);
    const tail = cipher.final();
    tail.copy(encrypted, written);""")
path.write_text(source)
