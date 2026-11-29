import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';

const destination = process.env.FT_REBASE_PHASE_FILE;
assert.ok(destination);
assert.equal(process.platform, 'linux');
const samples = {};
let coverageCalls = 0;

globalThis.recordRebasePhase = phase => {
    if (phase === 'coverage_access') {
        coverageCalls++;
        return;
    }
    assert.ok(!Object.hasOwn(samples, phase), 'unexpected repeat phase ' + phase);
    const status = readFileSync('/proc/self/status', 'utf8');
    const bytes = name => Number(new RegExp('^' + name + ':\\s+(\\d+) kB$', 'm').exec(status)[1]) * 1024;
    samples[phase] = { ms: performance.now(), rss: bytes('VmRSS'), hwm: bytes('VmHWM') };
    if (phase === 'refresh_start' || phase === 'rebase_start') writeFileSync('/proc/self/clear_refs', '5');
};

process.once('exit', () => {
    globalThis.recordRebasePhase('exit');
    writeFileSync(destination, JSON.stringify({ samples, coverageCalls }, null, 2) + '\n');
});
