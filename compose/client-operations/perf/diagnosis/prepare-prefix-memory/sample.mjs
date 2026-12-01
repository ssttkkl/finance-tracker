import { appendFileSync, readFileSync } from 'node:fs';
import { PerformanceObserver } from 'node:perf_hooks';
import { getHeapSpaceStatistics, getHeapStatistics } from 'node:v8';

const target = process.env.FT_PREPARE_PREFIX_SCALARS;
if (target && process.argv.includes('prepare')) {
    const emit = value => appendFileSync(target, JSON.stringify(value) + '\n');
    const observer = new PerformanceObserver(list => {
        for (const event of list.getEntries()) emit({pid:process.pid, phase:'natural-gc',
            startMs:event.startTime, durationMs:event.duration, kind:event.detail.kind});
    });
    observer.observe({entryTypes:['gc']});
    function sample(phase) {
        const timeMs = performance.now();
        const kernel = readFileSync('/proc/self/status','utf8');
        const peakRss = 1024 * Number(/^VmHWM:[ \t]+(\d+) kB$/m.exec(kernel)?.[1]);
        const mem = process.memoryUsage();
        const heap = getHeapStatistics();
        const spaces = Object.fromEntries(getHeapSpaceStatistics().filter(space =>
            /^(new|old|large_object|new_large_object)_space$/.test(space.space_name)).map(space =>
                [space.space_name,{committed:space.physical_space_size,used:space.space_used_size}]));
        emit({pid:process.pid,file:globalThis.ftPrepareFile??null,phase,timeMs,peakRss,
            ...mem, physicalHeap:heap.total_physical_size, spaces});
    }
    globalThis.ftPrepareSample = sample;
    sample('process-start');
    process.once('exit', () => sample('process-exit'));
}
