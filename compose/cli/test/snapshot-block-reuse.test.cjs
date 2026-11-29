const assert = require('node:assert/strict');
const { createCipheriv, createDecipheriv, randomBytes } = require('node:crypto');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');

const block = 128 * 1024;
const cursor = text => {
    let next = text;
    return () => { const value = next; next = null; return value; };
};
const meta = { generation: 'g', workspace: 'synthetic', ledgerSeq: '4', rules: 'v1', syncedAt: '2026-11-29' };

function seal(k, aad, bytes) {
    const iv = randomBytes(12);
    const cipher = createCipheriv('aes-256-gcm', k, iv);
    cipher.setAAD(aad);
    const body = cipher.update(bytes);
    const tail = cipher.final();
    return Buffer.concat([iv, cipher.getAuthTag(), body, tail]);
}
function open(k, aad, data) {
    const decipher = createDecipheriv('aes-256-gcm', k, data.subarray(0, 12));
    decipher.setAAD(aad);
    decipher.setAuthTag(data.subarray(12, 28));
    return Buffer.concat([decipher.update(data.subarray(28)), decipher.final()]);
}

test('same-transaction replacement of the cached ciphertext still fails before returning bytes', async () => {
    const { ledgerSnapshots } = await import('../npm/lib/ledger-snapshot.mjs');
    const database = new DatabaseSync(':memory:');
    const slot = 'workspace';
    const key = Buffer.alloc(32, 12);
    try {
        database.exec('CREATE TABLE client_state (server TEXT, slot TEXT, wrapped_key BLOB, payload BLOB, PRIMARY KEY (server, slot)); BEGIN IMMEDIATE');
        const reader = ledgerSnapshots({
            database, server: 'test', key, aad: name => Buffer.from(name),
            seal, open, generatedStateText: function* (start) { yield start()(); }, trace: () => {},
        });
        reader.writeLedgerSnapshot(slot, meta, () => cursor('q'.repeat(block + 16)));
        const manifest = reader.readLedgerManifest(slot);
        const read = reader.openLedgerSnapshotRanges(slot, manifest, { reuseBlock: true });
        assert.equal(read(0, 8), 'qqqqqqqq');
        assert.equal(read.stats().retained, block);
        const name = slot + '.snapshot.blocks.g.0';
        database.prepare('UPDATE client_state SET payload = zeroblob(length(payload)) WHERE slot = ?').run(name);
        assert.throws(() => read(2, 10), /integrity/);
        assert.equal(read.stats().retained, 0);
        assert.throws(() => read(0, 8), /integrity/);
    } finally {
        key.fill(0);
        database.close();
    }
});

test('switch, revoke and close discard a borrowed block before further reads', async () => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-one-block-scope-'));
    const slot = 'workspace';
    const oldRoot = process.env.FT_CLI_STATE_DIR;
    let store;
    function wrap(mutate) {
        store.withLedgerSnapshotBlockReuse(slot, store.readLedgerManifest(slot), true, (read, stats) => {
            assert.equal(read(0, 4), 'data');
            assert.equal(stats().retained, block);
            mutate();
            assert.equal(stats().retained, 0);
            assert.throws(() => read(0, 4), /lease ended/);
        });
    }
    try {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 6).toString('base64');
        store = openStore('https://workspace-scope.test', true);
        store.writeLedgerSnapshot(slot, meta, () => cursor('data'.repeat(block)));
        wrap(() => store.write('session', 'new workspace'));
        wrap(() => {
            store.releaseImportRead();
            store.resumeImportWrite();
        });
        wrap(() => store.removeByPrefix(slot + '.'));
        assert.equal(store.readLedgerManifest(slot), null);
        store.writeLedgerSnapshot(slot, meta, () => cursor('data'.repeat(block)));
        wrap(() => store.clear());
        assert.equal(store.readLedgerManifest(slot), null);
        store.writeLedgerSnapshot(slot, meta, () => cursor('data'.repeat(block)));
        wrap(() => { store.close(true); store = null; });
    } finally {
        if (store) store.close(false);
        if (oldRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = oldRoot;
        rmSync(root, { recursive: true, force: true });
    }
});
