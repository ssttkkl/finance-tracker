import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { captureSnapshotText, replaySnapshotText } from '../../../cli/npm/lib/snapshot-save-diagnostic.mjs';

test('snapshot replay preserves each canonical Unicode segment and fails on truncated or oversized input', () => {
    const root = mkdtempSync(join(tmpdir(), 'ft-save-stream-test-'));
    try {
        const segments = ['{"n":9007199254740993,', '"text":"记账💰"}', '\uFEFF' + '账'.repeat(65535)];
        const file = join(root, 'frames');
        assert.deepEqual([...captureSnapshotText(file, segments)], segments);
        assert.deepEqual([...replaySnapshotText(file)], segments);

        writeFileSync(file, Buffer.from([0, 0, 0, 5, 0x61]));
        assert.throws(() => [...replaySnapshotText(file)], /Truncated/);
        writeFileSync(file, Buffer.from([0, 0, 0, 1, 0xff, 0, 0, 0, 0]));
        assert.throws(() => [...replaySnapshotText(file)], { code: 'ERR_ENCODING_INVALID_ENCODED_DATA' });
        writeFileSync(file, Buffer.from([0, 3, 0, 1]));
        assert.throws(() => [...replaySnapshotText(file)], /Oversized/);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});
