import { appendFileSync, readFileSync } from 'node:fs';

const output = process.env.FT_PERF_REVIEW_PEAK_TRACE;
function fields(contents, names, multiplier) {
    return Object.fromEntries(names.map(name => {
        const match = contents.match(new RegExp(`^${name}:\\s+(\\d+)`, 'm'));
        if (!match) throw new Error(`Missing /proc field ${name}`);
        return [name, Number(match[1]) * multiplier];
    }));
}

globalThis.__ftReviewPeak = (phase, logicalBodyUnits = null) => {
    const timeMs = performance.now();
    const cpu = process.cpuUsage();
    const memory = fields(readFileSync('/proc/self/status', 'utf8'), ['VmRSS', 'VmHWM'], 1024);
    const io = fields(readFileSync('/proc/self/io', 'utf8'), ['rchar', 'wchar', 'read_bytes', 'write_bytes', 'cancelled_write_bytes'], 1);
    appendFileSync(output, JSON.stringify({ phase, timeMs, cpu, memory, io, logicalBodyUnits }) + '\n');
};
globalThis.__ftReviewPeak('process_start');
process.on('exit', () => globalThis.__ftReviewPeak('process_exit'));
