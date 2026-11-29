import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { evaluate, readEvents, readSignatures, inventory } from '../gate.mjs';

const [directory, mode] = process.argv.slice(2);
const manifest = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url)));
const scenario = manifest.scenarios.find(row => row.id === 'import.rebase');
assert.ok(scenario);
const fixture = new Set();

function summarize(label, warmups, samples) {
    const expected = { ...scenario, warmups, samples };
    const events = readEvents(join(directory, label, 'measurements.jsonl'));
    const result = evaluate([expected], events);
    assert.equal(result.valid, true, result.errors.join('\n'));
    for (const event of events) {
        assert.equal(event.fixture?.sourceFiles, 3);
        assert.equal(event.fixture?.sourceRows, 1000);
        assert.equal(event.fixture?.ledgerRows, 3000);
        assert.equal(event.fixture?.posted, 985);
        assert.equal(event.fixture?.duplicates, 10);
        assert.equal(event.fixture?.unpaidClosed, 5);
        assert.match(event.fixture?.sha256 ?? '', /^[0-9a-f]{64}$/);
        fixture.add(event.fixture.sha256);
    }
    const rows = events.filter(event => event.warmup !== true);
    const times = rows.map(row => row.ms).sort((a, b) => a - b);
    const memory = rows.map(row => row.rssBytes);
    return { label, minMs: times[0], medianMs: (times[(times.length - 1) >> 1] + times[times.length >> 1]) / 2,
        maxMs: times.at(-1), minRss: Math.min(...memory), maxRss: Math.max(...memory), gate: result };
}

if (mode === 'pilot') {
    inventory(manifest, readSignatures(join(directory, 'candidate.abi')));
    const baseline = ['pilot-a1', 'pilot-a2'].map(label => summarize(label, 2, 4));
    const candidate = ['pilot-b1', 'pilot-b2'].map(label => summarize(label, 2, 4));
    assert.equal(fixture.size, 1);
    const minBaseMs = Math.min(...baseline.map(row => row.minMs));
    const maxBaseMs = Math.max(...baseline.map(row => row.maxMs));
    const minBaseRss = Math.min(...baseline.map(row => row.minRss));
    const maxBaseRss = Math.max(...baseline.map(row => row.maxRss));
    const maxCandidateMs = Math.max(...candidate.map(row => row.maxMs));
    const maxCandidateRss = Math.max(...candidate.map(row => row.maxRss));
    // A separated pilot range avoids promoting timing noise. The other resource must stay within base variation.
    const advance = (maxCandidateMs < minBaseMs && maxCandidateRss <= maxBaseRss) ||
        (maxCandidateRss < minBaseRss && maxCandidateMs <= maxBaseMs);
    const report = { baseline, candidate, advance, fixture: [...fixture][0] };
    writeFileSync(join(directory, 'pilot.json'), JSON.stringify(report, null, 2) + '\n');
    writeFileSync(join(directory, 'advance.txt'), advance ? 'yes\n' : 'no\n');
    console.log(JSON.stringify(report));
} else if (mode === 'formal') {
    const baseline = summarize('formal-a', 5, 30);
    const candidate = summarize('formal-b', 5, 30);
    assert.equal(fixture.size, 1);
    const report = { baseline, candidate, fixture: [...fixture][0] };
    writeFileSync(join(directory, 'formal.json'), JSON.stringify(report, null, 2) + '\n');
    console.log(JSON.stringify(report));
} else {
    throw new Error('Expected pilot or formal mode');
}
