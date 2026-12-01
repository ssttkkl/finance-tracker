
import { appendFileSync, readFileSync } from 'node:fs';
import { PerformanceObserver } from 'node:perf_hooks';

const enabled = process.env.FT_PERF_SHARED_WORKER === '1' &&
    process.env.FT_PERF_SHARED_GROUP === 'import' && process.env.FT_PERF_SHARED_SECTION === 'operations';
const destination = process.env.FT_BATCHES_SCALARS;
const watched = [];
let iteration = 0;
let active = false;
let next = 0;
const detailed = () => iteration === 1 || iteration === 5 || iteration === 6;
function write(phase,count,extra = {}) {
    const peak = Number(/^VmHWM:\s+(\d+) kB$/m.exec(readFileSync('/proc/self/status','utf8'))?.[1])*1024;
    appendFileSync(destination, JSON.stringify({ pid:process.pid, iteration, phase, count,
        ms:performance.now(), ...process.memoryUsage(), vmHwm:peak, ...extra })+'\n');
}
globalThis.ftBatchesProbe = {
    start(sample) { if (!enabled) return; iteration = ++next; active = true; write('prepare_start', sample); },
    finish() { active = false; },
    mark(phase,count = null) { if (active) write(phase,count); },
    watch(kind,value) {
        if (!active || !detailed() || !value || typeof value !== 'object') return;
        watched.push({ kind, iteration, reference:new WeakRef(value) });
        write(kind,kind==='raw_input'? value.length:null);
    },
};
if (enabled) {
    const observer = new PerformanceObserver(list => {
        if (!iteration) return;
        for (const entry of list.getEntries()) {
            const surviving = {};
            for (const w of watched) {
                const key = w.iteration + ':' + w.kind;
                surviving[key] = (surviving[key] ?? 0) + Number(w.reference.deref() !== undefined);
            }
            write('natural_gc',entry.detail.kind,{started:entry.startTime,duration:entry.duration,surviving});
        }
    });
    observer.observe({ entryTypes:['gc'] });
}
