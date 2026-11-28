const assert = require('node:assert/strict');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');

test('snapshot blocks authenticate order, replace only the ledger, and roll back a partial generation', async () => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-chunk-ledger-'));
    const key = Buffer.alloc(32, 17).toString('base64');
    const origin = 'https://chunked-ledger.test';
    const slot = 'workspace';
    const meta = { generation: 'generation-a', workspace: 'book', ledgerSeq: '9007199254740993', rules: 'v1', syncedAt: '2026-11-27T12:34:00Z' };
    const original = 'old state';
    const text = '来源😀'.repeat(33000);
    const open = () => {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = key;
        return openStore(origin, true);
    };
    const parts = values => () => {
        const iterator = values[Symbol.iterator]();
        return () => iterator.next().value ?? null;
    };
    const previous = process.env.FT_CLI_STATE_DIR;
    try {
        let store = open();
        store.write(slot, original);
        store.write(slot + '.import.batch', 'durable import');
        store.write(slot + '.result.receipt', 'original receipt');
        store.checkpoint();
        assert.throws(() => store.writeLedgerSnapshot(slot, meta, parts([text, 42])), /state text/);
        assert.equal(store.read(slot), original);
        assert.equal(store.readLedgerManifest(slot), null);
        store.writeLedgerSnapshot(slot, meta, parts([text]));
        const manifest = store.readLedgerManifest(slot);
        assert.deepEqual(store.readLedgerSnapshot(slot, manifest), text);
        assert.equal(store.read(slot), null);
        assert.equal(store.read(slot + '.import.batch'), 'durable import');
        assert.equal(store.read(slot + '.result.receipt'), 'original receipt');
        assert.throws(() => store.writeLedgerSnapshot(slot, { ...meta, generation: 'generation-b' }, parts([text, 42])), /state text/);
        assert.deepEqual(store.readLedgerManifest(slot), manifest);
        assert.equal(store.readLedgerSnapshot(slot, manifest), text);
        store.close(true);
        const peer = new DatabaseSync(join(root, 'client.sqlite'));
        peer.prepare("UPDATE client_state SET payload = zeroblob(length(payload)) WHERE slot LIKE '%.snapshot.blocks.%.1'").run();
        peer.close();
        store = open();
        assert.throws(() => store.verifyLedgerSnapshot(slot, store.readLedgerManifest(slot)), /integrity/);
        assert.throws(() => store.readLedgerSnapshot(slot, store.readLedgerManifest(slot)), /integrity/);
        assert.equal(store.read(slot + '.import.batch'), 'durable import');
        store.close(true);
    } finally {
        if (previous === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previous;
        rmSync(root, { recursive: true, force: true });
    }
});
