import { createHash } from 'node:crypto';
import { appendFileSync, readFileSync } from 'node:fs';
import { PerformanceObserver } from 'node:perf_hooks';

let scenario;
let iteration;
const measuring = process.env.FT_PERF_SHARED_SECTION === 'operations' && Boolean(process.env.FT_EDIT_ARM);
function write(phase, extra = {}) {
    const status = readFileSync('/proc/self/status', 'utf8');
    const vmHwm = Number(/^VmHWM:\s+(\d+) kB$/m.exec(status)[1]) * 1024;
    appendFileSync(process.env.FT_EDIT_TRACE, JSON.stringify({
        arm: process.env.FT_EDIT_ARM, scenario, iteration, phase,
        pid: process.pid, ms: performance.now(), vmHwm, ...process.memoryUsage(), ...extra,
    }) + '\n');
}
globalThis.ftEditFrontier = {
    start(id, index) { if (measuring) { scenario = id; iteration = index; write('sample_start'); } },
    mark(phase) { if (measuring && scenario) write(phase); },
    digest(text) { return createHash('sha256').update(text).digest('hex'); },
};
if (measuring) {
    new PerformanceObserver((list) => {
        for (const event of list.getEntries()) {
            write('natural_gc', { kind: event.detail.kind, started: event.startTime, duration: event.duration });
        }
    }).observe({ entryTypes: ['gc'] });
}
