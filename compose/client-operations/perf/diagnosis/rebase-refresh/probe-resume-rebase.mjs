import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';

const target = process.env.FT_RESUME_REBASE_TRACE;
assert.ok(target);
assert.equal(process.platform, 'linux');
const origin = performance.now();
const boundaries = [];

function sample(site) {
    const status = readFileSync('/proc/self/status', 'utf8');
    const bytes = name => Number(new RegExp('^' + name + ':\\s+(\\d+) kB$', 'm').exec(status)[1]) * 1024;
    const { heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
    boundaries.push({ site, monotonicNs: process.hrtime.bigint().toString(), ms: performance.now() - origin, rss: bytes('VmRSS'), hwm: bytes('VmHWM'),
        heapUsed, heapTotal, external, arrayBuffers });
}
sample('node_bootstrap');
globalThis.recordCashImportResumeBoundary = site => {
    if (site === 'rejected_base_refresh_start') {
        sample('process_peak_before_reset');
        writeFileSync('/proc/self/clear_refs', '5');
    }
    sample(site);
};
process.once('exit', code => {
    sample('process_exit');
    writeFileSync(target, JSON.stringify({ exitCode: code, boundaries }, null, 2) + '\n');
});
