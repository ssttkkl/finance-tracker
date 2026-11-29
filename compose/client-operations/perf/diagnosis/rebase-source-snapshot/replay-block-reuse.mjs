import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { openStore } from '../../../../cli/npm/lib/host.mjs';

const blockSize = 128 * 1024;
const reportDir = process.argv[2];
const output = process.argv[3];
const original = JSON.parse(readFileSync(join(reportDir, 'resume-result.json'), 'utf8'));
const stages = readFileSync(join(reportDir, 'rows-observed-host-trace.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
const sizes = name => stages.filter(item => item.phase === name).map(item => item.count);
const firstBlocks = sizes('ledger_snapshot_range_first_block');
const blockCounts = sizes('ledger_snapshot_range_blocks');
const logical = sizes('ledger_snapshot_range_decrypted');
const bytes = original.measurements['rows-observed'].authorityBytes;
assert.equal(firstBlocks.length, 40);
assert.equal(blockCounts.length, 40);
assert.equal(logical.length, 40);
const ranges = logical.map((length, index) => {
    assert.ok(length > 0 && length < blockSize && [1, 2].includes(blockCounts[index]));
    const firstBlock = firstBlocks[index];
    // The archived trace has no within-block offset. Preserve the exact touched blocks, their order and range lengths.
    const start = firstBlock * blockSize + (blockCounts[index] === 1 ? 73 : blockSize - Math.floor(length / 2));
    const end = start + length;
    assert.equal(Math.floor((end - 1) / blockSize) - firstBlock + 1, blockCounts[index]);
    assert.ok(end <= bytes);
    return [start, end];
});
const blockSequence = firstBlocks.flatMap((id, index) => blockCounts[index] === 1 ? [id] : [id, id + 1]);
const files = mkdtempSync(join(tmpdir(), 'ft-block-storage-replay-'));
const key = Buffer.alloc(32, 24).toString('base64');
const slot = 'synthetic';
const meta = { generation: 'generation', workspace: 'synthetic', ledgerSeq: '3', rules: 'v1', syncedAt: '2026-11-29' };
function using(action) {
    process.env.FT_CLI_STATE_DIR = files;
    process.env.FT_CLI_STORAGE_KEY = key;
    const store = openStore('https://synthetic.block-replay.test', true);
    assert.equal(store.error, undefined);
    try { return action(store); } finally { store.close(true); }
}
const writeHistory = [];
const readHistory = [];
const canonicalGroups = Array.from({ length: 12 }, (_, group) => Array.from({ length: 64 }, (_, offset) => ({
    id: String(group * 64 + offset + 1),
    coverage: { open: 'g'.repeat(9110), code: 'x'.repeat(440) },
})).map(row => JSON.stringify(row)).join(','));
const prefix = '{"bindings":[';
const startPadding = '],"padding":"';
const endPadding = '"}';
const rawLength = Buffer.byteLength(canonicalGroups.join(',') + prefix + startPadding + endPadding);
assert.ok(bytes > rawLength);
const padding = 'z'.repeat(bytes - rawLength);
const parts = [prefix, ...canonicalGroups.flatMap((group, index) => index === 0 ? [group] : [',', group]),
    startPadding, padding, endPadding];
const cursor = values => () => { let i = 0; return () => values[i++] ?? null; };

try {
    for (const staged of [false, true, true, false]) {
        using(store => {
            const t0 = performance.now();
            let appendMs;
            let publishMs;
            let authenticateMs;
            if (!staged) {
                store.writeLedgerSnapshot(slot, meta, cursor(parts));
                publishMs = performance.now() - t0;
                const verifyStarted = performance.now();
                store.verifyLedgerSnapshot(slot, store.readLedgerManifest(slot));
                authenticateMs = performance.now() - verifyStarted;
            } else {
                const candidate = store.stageLedgerSnapshot(slot, meta);
                candidate.push(prefix);
                for (const [index, group] of canonicalGroups.entries()) {
                    if (index > 0) candidate.push(',');
                    assert.equal(candidate.pushBindingGroup(group, 64).length, 128);
                    if (index === canonicalGroups.length / 2 - 1) {
                        store.releaseImportRead();
                        store.resumeImportWrite();
                    }
                }
                candidate.push(startPadding);
                candidate.push(padding);
                candidate.push(endPadding);
                const publication = performance.now();
                appendMs = publication - t0;
                candidate.publish(meta.syncedAt, manifest => {
                    const verifyStarted = performance.now();
                    store.verifyLedgerSnapshot(slot, manifest);
                    authenticateMs = performance.now() - verifyStarted;
                });
                publishMs = performance.now() - publication - authenticateMs;
            }
            const finish = performance.now();
            const finalValue = store.readLedgerManifest(slot);
            assert.equal(finalValue.bytes, bytes);
            assert.equal(store.readLedgerSnapshot(slot, finalValue), parts.join(''));
            writeHistory.push({ staged, appendMs, publishMs, authenticateMs, totalMs: finish - t0 });
        });
    }
    let expected;
    for (const reuse of [false, true, true, false, false, true, true, false]) {
        using(store => {
            const manifest = store.readLedgerManifest(slot);
            const outputRanges = [];
            const started = performance.now();
            const read = store.withLedgerSnapshotBlockReuse(slot, manifest, reuse, (readRange, stats) => {
                const verified = performance.now();
                for (const [start, end] of ranges) outputRanges.push(readRange(start, end));
                const done = performance.now();
                return { ...stats(), wholeAuthMs: verified - started, readMs: done - verified, withAuthMs: done - started };
            });
            assert.equal(read.checks, original.measurements['rows-observed'].wholeBlocksDecrypted);
            assert.equal(read.checkedBytes, original.measurements['rows-observed'].rangeCiphertextBytes);
            const count = blockSequence.filter((id, i) => i === 0 || id !== blockSequence[i - 1]).length;
            assert.equal(read.decrypted, reuse ? count : read.checks);
            const digest = createHash('sha256').update(outputRanges.join('')).digest('hex');
            assert.equal(outputRanges.join('').length, logical.reduce((sum, n) => sum + n, 0));
            assert.equal(digest, expected ?? digest);
            expected = digest;
            readHistory.push({ reuse, ...read });
        });
    }
    writeFileSync(output, JSON.stringify({ node: process.version, authorityBytes: bytes,
        logicalBytes: logical.reduce((sum, n) => sum + n, 0), writeHistory, readHistory }, null, 2) + '\n');
} finally {
    rmSync(files, { recursive: true, force: true });
}
