import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { Session } from 'node:inspector';

const target = process.env.FT_RESUME_REBASE_TRACE;
assert.ok(target);
assert.equal(process.platform, 'linux');
const origin = performance.now();
const boundaries = [];
const allocationPath = process.env.FT_RESUME_REBASE_ALLOCATIONS;
const sampler = allocationPath ? new Session() : null;
sampler?.connect();
let sampling = false;
let allocationClosed = false;
function closeAllocations() {
    if (!sampling || allocationClosed) return;
    allocationClosed = true;
    sampler.post('HeapProfiler.stopSampling', (error, response) => {
        if (error) throw error;
        const groups = {};
        const visit = node => {
            const {functionName, url} = node.callFrame;
            if (node.selfSize > 0 && /FinanceTracker|kotlinx-serialization|kotlin-kotlin-stdlib/.test(url)) {
                const key = functionName.replace(/[^a-zA-Z0-9_$ .-]/g, '');
                groups[key] = (groups[key] ?? 0) + node.selfSize;
            }
            for (const child of node.children ?? []) visit(child);
        };
        visit(response.profile.head);
        const ordered = Object.entries(groups).sort((a, b) => b[1] - a[1]);
        writeFileSync(allocationPath, JSON.stringify({
            sampledBusinessBytes: ordered.reduce((sum, item) => sum + item[1], 0), top: ordered.slice(0, 20),
            samplingInterval: 8192, includesCollectedObjects: true, phase: 'first_page_body_to_append',
        }, null, 2) + '\n');
        sampler.disconnect();
    });
}

function sample(site, extra = {}) {
    const status = readFileSync('/proc/self/status', 'utf8');
    const bytes = name => Number(new RegExp('^' + name + ':\\s+(\\d+) kB$', 'm').exec(status)[1]) * 1024;
    const { heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
    boundaries.push({ site, monotonicNs: process.hrtime.bigint().toString(), ms: performance.now() - origin, rss: bytes('VmRSS'), hwm: bytes('VmHWM'),
        heapUsed, heapTotal, external, arrayBuffers, ...extra });
}
sample('node_bootstrap');
globalThis.useLegacyRebasePageDiagnostic = process.env.FT_RESUME_REBASE_LEGACY === '1';
globalThis.recordCashImportResumeBoundary = site => {
    if (site === 'rejected_base_refresh_start') {
        sample('process_peak_before_reset');
        writeFileSync('/proc/self/clear_refs', '5');
    }
    sample(site);
    if (site.startsWith('page_appended:')) closeAllocations();
};
globalThis.recordCashImportSnapshotBody = body => {
    sample('page_body', { bytes: Buffer.byteLength(body, 'utf8') });
    if (sampler && !sampling) {
        sampler.post('HeapProfiler.startSampling', { samplingInterval: 8192,
            includeObjectsCollectedByMajorGC: true, includeObjectsCollectedByMinorGC: true }, error => {
            if (error) throw error;
            sampling = true;
        });
    }
};
process.once('exit', code => {
    sample('process_exit');
    writeFileSync(target, JSON.stringify({ exitCode: code, boundaries }, null, 2) + '\n');
});
