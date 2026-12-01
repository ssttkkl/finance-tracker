import { appendFileSync, readFileSync } from 'node:fs';
const output = process.env.FT_REVIEW_SCALARS;
if (output) {
    globalThis.ftReviewScalar = (phase, count = null, field = null) => {
        appendFileSync(output, JSON.stringify({ pid: process.pid, phase, count, field,
            timeMs: performance.now(), epochMs: performance.timeOrigin + performance.now(),
            maxRssBytes: process.resourceUsage().maxRSS * 1024, ...process.memoryUsage() }) + '\n');
    };
    let keyCount = 0, keyBytes = 0, maxKey = 0;
    globalThis.ftReviewKey = length => {
        keyCount++;
        keyBytes += length;
        maxKey = Math.max(maxKey,length);
    };
    globalThis.ftReviewField = (field,start) => {
        globalThis.ftReviewScalar(start ? 'field:start' : 'field:keys-ready',
            start ? null : [keyCount,keyBytes,maxKey], field);
        if (start) keyCount = keyBytes = maxKey = 0;
    };
    globalThis.ftReviewScalar('boot');
    process.once('beforeExit', () => globalThis.ftReviewScalar('output:return'));
}
