import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';

const target = process.env.FT_REBASE_FACT_PROBE;
assert.ok(target);
assert.equal(process.platform, 'linux');

const boundaries = [];
const collectionCounts = new Map();
const retained = [];
let phase = 'node_bootstrap';
const wallOrigin = performance.now();

function boundary(site) {
    phase = site;
    const status = readFileSync('/proc/self/status', 'utf8');
    const fields = all => Number(all[1]) * 1024;
    const resident = fields(/^VmRSS:\s+(\d+) kB$/m.exec(status));
    const highWater = fields(/^VmHWM:\s+(\d+) kB$/m.exec(status));
    const { heapUsed, heapTotal, external, arrayBuffers } = process.memoryUsage();
    boundaries.push({ site, wallMs: performance.now() - wallOrigin, resident, highWater, heapUsed, heapTotal, external, arrayBuffers });
}
boundary(phase);

globalThis.recordRebaseFactRead = (mode, site, collection, size) => {
    if (mode === 'phase') {
        boundary(site);
        return;
    }
    if (mode === 'retained') {
        retained.push({ phase, collection, count: size });
        return;
    }
    const key = phase + '\0' + site + '\0' + collection + '\0' + mode;
    const prior = collectionCounts.get(key);
    if (prior) {
        prior.invocations++;
        prior.inputRows += size;
    } else {
        collectionCounts.set(key, { phase, site, collection, mode, invocations: 1, inputRows: size });
    }
};

process.once('exit', code => {
    writeFileSync(target, JSON.stringify({ exitCode: code, boundaries, collectionCounts: [...collectionCounts.values()], retained }, null, 2) + '\n');
});
