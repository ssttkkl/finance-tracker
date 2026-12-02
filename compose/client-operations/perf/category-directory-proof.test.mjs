import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { openStore } from '../../cli/npm/lib/host.mjs';

test('category proof is optional and bound to the authenticated current generation', () => {
    const work = mkdtempSync(join(tmpdir(), 'ft-category-proof-'));
    const beforeDirectory = process.env.FT_CLI_STATE_DIR;
    const beforeKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = work;
    process.env.FT_CLI_STORAGE_KEY = randomBytes(32).toString('base64');
    const store = openStore('http://127.0.0.1:30851', true);
    const slot = 'category-auth-test';
    const meta = generation => ({ generation, workspace: 'workspace-1', ledgerSeq: '4', rules: 'cash-rules',
        syncedAt: '2026-01-02T00:00:00Z' });
    const proof = '{"revision":"1","categories":[]}';
    const write = (generation, copy) => store.writeLedgerSnapshot(slot, meta(generation), () => {
        let sent = false;
        return () => sent ? null : (sent = true, '{"test_authoritative":"fact"}');
    }, null, null, copy);
    try {
        write('one', () => proof);
        const first = store.readLedgerManifest(slot);
        assert.equal(store.readCategoryDirectorySidecar(slot, first), proof);
        store.verifyLedgerSnapshot(slot, first);
        store.write(slot + '.snapshot.categories', '{"source":null,"rows":"payload"}');
        assert.equal(store.readCategoryDirectorySidecar(slot, first), null);
        store.verifyLedgerSnapshot(slot, first);

        write('two', null);
        const second = store.readLedgerManifest(slot);
        assert.equal(store.readCategoryDirectorySidecar(slot, second), null);
        assert.equal(store.slots(slot + '.snapshot.categories').length, 0);
        write('three', () => 'x'.repeat(16_385));
        assert.equal(store.readCategoryDirectorySidecar(slot, store.readLedgerManifest(slot)), null);

        write('four', () => proof);
        const fourth = store.readLedgerManifest(slot);
        for (const block of store.slots(slot + '.snapshot.blocks.')) store.remove(block);
        assert.equal(store.readCategoryDirectorySidecar(slot, fourth), proof);
        assert.throws(() => store.verifyLedgerSnapshot(slot, fourth));
    } finally {
        store.close(false);
        if (beforeDirectory === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = beforeDirectory;
        if (beforeKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = beforeKey;
        rmSync(work, { recursive: true, force: true });
    }
});
