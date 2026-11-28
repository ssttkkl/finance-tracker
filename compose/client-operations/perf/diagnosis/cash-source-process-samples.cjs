const { appendFileSync } = require('node:fs');

const trace = process.env.FT_DIAGNOSTIC_CASH_PHASES;
function snapshot(phase) {
    const { rss, heapUsed, external, arrayBuffers } = process.memoryUsage();
    appendFileSync(trace, JSON.stringify({
        phase, timeMs: performance.now(), rss, heapUsed, external, arrayBuffers,
        maxRssBytes: process.resourceUsage().maxRSS * 1024,
    }) + '\n');
}
if (trace && process.env.GITHUB_ACTIONS === 'true' && process.platform === 'linux') {
    snapshot('process_start');
    process.on('exit', () => snapshot('process_output_complete'));
}
