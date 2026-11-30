import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def add(anchor, replacement):
    global source
    if source.count(anchor) != 1:
        raise ValueError(anchor)
    source = source.replace(anchor, replacement)


add("appendFileSync, mkdirSync", "appendFileSync, writeFileSync, mkdirSync")
add("export function serverOrigin(value) {", """const frozenTracePath = process.env.FT_CONFIRM_CLIENT_TRACE;
function frozenTrace(phase, bytes = null) {
    if (!frozenTracePath) return;
    const timeMs = performance.now();
    const status = readFileSync('/proc/self/status', 'utf8');
    const peakBytes = Number(/^VmHWM:[ \\t]+(\\d+) kB$/m.exec(status)[1]) * 1024;
    writeFileSync('/proc/self/clear_refs', '5');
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
        const traceReceipt = method === 'GET' && url.pathname.startsWith('/api/v1/cash-import/write-set/receipt');
        const traceDetails = traceReceipt && /\\/(rows|relations)$/.test(url.pathname);
        if (traceWrite) frozenTrace('submit_start');
        if (traceReceipt) frozenTrace(traceDetails ? 'details_get' : 'receipt_get');
        response = await fetch(url, options);
        if (traceWrite) frozenTrace('submit_headers', response.status);""")
add("        return { status: response.status, body: text, readPages };", """        if (traceWrite) frozenTrace('submit_complete', response.status);
        if (traceReceipt) frozenTrace(traceDetails ? 'details_received' : 'receipt_received', text.length);
        if (url.pathname === '/api/v1/cash-import/write-set/status' && text.includes('"status":"committed"'))
            frozenTrace('status_committed', response.status);
        return { status: response.status, body: text, readPages };""")
add("                const payload = encode(dataKey, associated);", """                const traceWrite = frozenTracePath && (/\\.import\\.[^.]+$/.test(slot)
                    || /\\.file\\.(committed-receipt|archive-output-v1)$/.test(slot));
                const phase = !traceWrite ? '' : slot.endsWith('.committed-receipt') ? 'receipt_journal'
                    : slot.endsWith('.archive-output-v1') ? 'archive_index' : fingerprint ? 'archive_parent' : 'parent';
                if (traceWrite) frozenTrace(phase + '_seal_start');
                const payload = encode(dataKey, associated);
                if (traceWrite) frozenTrace(phase + '_seal_complete', payload.length);""")
add("                if (columnDigest) updateStateCiphertextDigest(columnDigest, wrapped, payload);",
    """                if (traceWrite) frozenTrace(phase + '_sqlite_bound', payload.length);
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
add("                    worksets.close();", """                    frozenTrace('store_close_start');
                    worksets.close();""")
add("                    if (database.isTransaction) database.exec('COMMIT');",
    """                    if (database.isTransaction) database.exec('COMMIT');
                    frozenTrace('store_close_commit');""")
path.write_text(source)
