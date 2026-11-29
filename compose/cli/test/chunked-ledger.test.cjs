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
        assert.throws(() => store.openLedgerSnapshotRanges(slot, store.readLedgerManifest(slot)), /integrity/);
        assert.throws(() => store.readLedgerSnapshot(slot, store.readLedgerManifest(slot)), /integrity/);
        assert.equal(store.read(slot + '.import.batch'), 'durable import');
        store.close(true);
    } finally {
        if (previous === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = previous;
        rmSync(root, { recursive: true, force: true });
    }
});

test('staged authority publishes canonical ranges only after completion', async () => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-staged-ledger-'));
    const key = Buffer.alloc(32, 19).toString('base64');
    const slot = 'synthetic-workspace';
    const meta = { generation: 'first', workspace: 'book', ledgerSeq: '1', rules: 'v1', syncedAt: '2026-11-29' };
    const oldRoot = process.env.FT_CLI_STATE_DIR;
    const open = () => {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = key;
        return openStore('https://stage-ledger.test', true);
    };
    let store;
    try {
        store = open();
        const parts = text => () => { let part = text; return () => { const value = part; part = null; return value; }; };
        store.writeLedgerSnapshot(slot, meta, parts('legacy snapshot'));
        store.write(slot + '.import.batch', 'retained');
        store.checkpoint();
        const old = store.readLedgerManifest(slot);
        const next = { ...meta, generation: 'second', ledgerSeq: '2' };
        const staged = store.stageLedgerSnapshot(slot, next);
        staged.push('[[' + 'a'.repeat(128 * 1024 - 3));
        const start = staged.position();
        const part = '😀来源'.repeat(25000);
        staged.push(part);
        const end = staged.position();
        const peer = new DatabaseSync(join(root, 'client.sqlite'));
        try {
            store.releaseImportRead();
            peer.exec('BEGIN IMMEDIATE; ROLLBACK');
            store.resumeImportWrite();
        } finally {
            peer.close();
        }
        assert.deepEqual(store.readLedgerManifest(slot), old);
        staged.push(']],[');
        const targets = [{ id: '1', coverage: { note: '"}😀\\'.repeat(45000) } }, { id: '2', coverage: null }];
        const rows = targets.map(value => JSON.stringify(value));
        const offsets = staged.pushBindingGroup(rows.join(','), rows.length);
        staged.push(']');
        const saved = staged.publish(meta.syncedAt);
        const readRange = store.openLedgerSnapshotRanges(slot, saved);
        assert.equal(readRange(start, end), part);
        assert.throws(() => readRange(start + 1, end), /integrity/);
        assert.throws(() => readRange(start, start + 1), /integrity/);
        for (const [index, row] of rows.entries()) {
            assert.equal(readRange(offsets[index * 2], offsets[index * 2 + 1]), row);
        }
        assert.throws(() => readRange(-1, offsets[1]), /integrity/);
        assert.throws(() => readRange(offsets[1], offsets[1]), /integrity/);
        assert.throws(() => readRange(offsets[2], saved.bytes + 1), /integrity/);
        assert.equal(store.readLedgerSnapshot(slot, saved), '[[' + 'a'.repeat(128 * 1024 - 3) + part + ']],[' + rows.join(',') + ']');
        const failed = store.stageLedgerSnapshot(slot, { ...meta, generation: 'failed', ledgerSeq: '3' });
        failed.push('partial '.repeat(64000));
        assert.throws(() => failed.publish(meta.syncedAt, () => { throw new Error('failed validation'); }), /failed validation/);
        assert.deepEqual(store.readLedgerManifest(slot), saved);
        store.checkpoint();
        assert.throws(() => readRange(start, end), /lease ended/);
        let expired;
        let counters;
        store.withLedgerSnapshotBlockReuse(slot, saved, true, (read, stats) => {
            expired = read;
            counters = stats;
            assert.equal(read(start + 4, start + 10), part.slice(2, 4));
            assert.equal(read(start + 4, start + 10), part.slice(2, 4));
            assert.equal(stats().decrypted, 1);
            assert.equal(stats().checks, 2);
            assert.equal(stats().retained, 128 * 1024);
            store.checkpoint();
            assert.equal(stats().retained, 0);
            assert.throws(() => read(start + 4, start + 10), /lease ended/);
        });
        assert.equal(counters().retained, 0);
        assert.throws(() => expired(start + 4, start + 10), /lease ended/);
        assert.throws(() => store.withLedgerSnapshotBlockReuse(slot, saved, true, (read, stats) => {
            read(start + 4, start + 10);
            counters = stats;
            throw new Error('synthetic cancellation');
        }), /synthetic cancellation/);
        assert.equal(counters().retained, 0);
        const interrupted = store.stageLedgerSnapshot(slot, { ...meta, generation: 'interrupted', ledgerSeq: '3' });
        interrupted.pushBindingGroup(rows.join(','), rows.length);
        interrupted.discard();
        assert.throws(() => interrupted.publish(meta.syncedAt), /integrity/);
        assert.deepEqual(store.readLedgerManifest(slot), saved);
        assert.equal(store.read(slot + '.import.batch'), 'retained');
        store.close(true);
        store = null;
    } finally {
        if (store) store.close(false);
        if (oldRoot === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = oldRoot;
        rmSync(root, { recursive: true, force: true });
    }
});
