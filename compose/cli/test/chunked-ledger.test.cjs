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
        const positionPage = slot + '.snapshot.position-first';
        const cancelProof = slot + '.snapshot.import-cancel';
        store.writeCashPositionPage(positionPage, 'previous position page');
        store.writeCashPositionPage(cancelProof, 'previous cancel proof');
        store.checkpoint();
        assert.throws(() => store.writeLedgerSnapshot(slot, meta, parts([text, 42])), /state text/);
        assert.equal(store.read(slot), original);
        assert.equal(store.readLedgerManifest(slot), null);
        assert.equal(store.read(positionPage), 'previous position page');
        assert.equal(store.read(cancelProof), 'previous cancel proof');
        store.writeLedgerSnapshot(slot, meta, parts([text]));
        const manifest = store.readLedgerManifest(slot);
        assert.deepEqual(store.readLedgerSnapshot(slot, manifest), text);
        assert.equal(store.read(slot), null);
        assert.equal(store.read(positionPage), null);
        assert.equal(store.read(cancelProof), null);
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

test('section publication reuses verified ciphertext and preserves the last committed ledger on failure', async t => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-section-ledger-'));
    const oldEnv = Object.fromEntries(['FT_CLI_STATE_DIR', 'FT_CLI_STORAGE_KEY'].map(k => [k, process.env[k]]));
    t.after(() => {
        for (const [k, v] of Object.entries(oldEnv)) {
            if (v === undefined) delete process.env[k];
            else process.env[k] = v;
        }
        rmSync(root, { recursive: true, force: true });
    });
    process.env.FT_CLI_STATE_DIR = root;
    const open = () => {
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 8).toString('base64');
        return openStore('https://sections.test', true);
    };
    const names = ['accounts','account_aliases','statement_account_mappings','cash_categories','cash_transactions',
        'cash_transaction_components','cash_source_bindings','cash_source_empty_pages','transaction_relations',
        'cash_relation_candidates','cash_transaction_issues','cash_issue_candidates','cash_entries','cash_entry_members',
        'cash_investment_funding_relations'];
    const cursor = (...parts) => () => { const it = parts[Symbol.iterator](); return () => it.next().value ?? null; };
    const slot = 'book';
    const meta = { workspace: 'w', generation: 'a', ledgerSeq: '1', rules: 'r', syncedAt: 'time',
        categoryDirectoryRevision: '0', epoch: 'test-epoch' };
    const next = { ...meta, generation: 'b', ledgerSeq: '2' };
    const raw = '[{"amount":9007199254740993,"text":"' + '账😀'.repeat(30000) + '"}]';
    const initial = names.map(name => ({ name, cursor: cursor(name === 'cash_source_bindings' ? raw : '[]') }));
    const update = names.map(name => name === 'cash_entries' ? { name, cursor: cursor('[1]') } : { name, sourceGeneration: 'a' });
    let store = open();
    for (const payload of ['{"generation":"old","ledger":{}}', '{"generation":"revoked"}']) {
        store.write(slot, payload);
        assert.equal(store.publishLedgerSections(slot, null, meta, initial), false);
        assert.equal(store.read(slot), payload);
    }
    const migratedSlot = 'legacy-book';
    store.write(migratedSlot, '{"generation":"old","ledger":{}}');
    const observed = store.stateStamp(migratedSlot);
    store.write(migratedSlot, '{"generation":"revoked"}');
    assert.equal(store.publishLedgerSections(migratedSlot, null, meta, initial, observed), false);
    assert.equal(store.read(migratedSlot), '{"generation":"revoked"}');
    assert.equal(store.publishLedgerSections('absent', null, meta, initial, observed), false);
    store.write(migratedSlot, '{"generation":"restored","ledger":{}}');
    const verified = store.stateStamp(migratedSlot);
    const failing = initial.map(s => s.name === 'cash_entry_members' ? { name:s.name, cursor:cursor('[]',42) } : s);
    assert.throws(() => store.publishLedgerSections(migratedSlot, null, meta, failing, verified));
    assert.equal(store.stateStamp(migratedSlot), verified);
    assert.equal(store.readLedgerManifest(migratedSlot), null);
    assert.equal(store.publishLedgerSections(migratedSlot, null, meta, initial, verified), true);
    assert.equal(store.read(migratedSlot), null);
    assert.equal(store.readLedgerSection(migratedSlot, store.readLedgerManifest(migratedSlot), 'cash_source_bindings'), raw);
    assert.equal(store.publishLedgerSections(migratedSlot, 'a', next, update, verified), false);
    store.writeLedgerSnapshot(slot, {...meta, generation:'legacy'}, cursor('{"generation":"legacy"}'));
    initial.push({name:'binding_index', cursor:cursor('[]')});
    assert.equal(store.publishLedgerSections(slot, 'legacy', meta, initial), true);
    assert.throws(() => store.publishLedgerSections(slot, 'a', next, [
        ...names.map(name => name === 'cash_source_bindings' ? {name, cursor:cursor('[2]')} : {name, sourceGeneration:'a'}),
        {name:'binding_index', sourceGeneration:'a'},
    ]), /integrity/);
    store.close(true);
    const brokenIndex = new DatabaseSync(join(root, 'client.sqlite'));
    assert.equal(brokenIndex.prepare("DELETE FROM client_state WHERE slot LIKE '%.snapshot.binding_index.snapshot.blocks.%'").run().changes, 1);
    brokenIndex.close();
    store = open();
    const a = store.readLedgerManifest(slot);
    assert.doesNotThrow(() => store.verifyLedgerSnapshot(slot, a));
    assert.throws(() => store.readLedgerSection(slot, a, 'binding_index'), /integrity/);
    assert.equal(a.format, 2);
    const old = store.readLedgerSnapshot(slot, a);
    const facts = names.map(name => JSON.stringify(name) + ':' + (name === 'cash_source_bindings' ? raw : '[]'));
    facts.push('"category_directory_revision":"0"');
    assert.equal(old, '{"generation":"a","ledger":{"snapshot":{"workspace_id":"w","ledger_seq":"1","rules_version":"r","facts":{' +
        facts.join(',') + '}},"synced_at":"time"}}');
    const positionPage = slot + '.snapshot.position-first';
    store.writeCashPositionPage(positionPage, 'derived from a');
    store.writeCashPositionPage(positionPage, 'x'.repeat(1024 * 1024 + 1));
    store.checkpoint();
    assert.equal(store.publishLedgerSections(slot, 'wrong', next, update), false);
    assert.throws(() => store.publishLedgerSections(slot, 'a', next, update.map(s =>
        s.name === 'cash_entry_members' ? { name: s.name, cursor: cursor('[]', 42) } : s)));
    assert.equal(store.readLedgerSnapshot(slot, store.readLedgerManifest(slot)), old);
    assert.equal(store.read(positionPage), 'derived from a');
    assert.equal(store.publishLedgerSections(slot, 'a', next, update), true);
    assert.equal(store.read(positionPage), null);
    store.close(true);
    store = open();
    const b = store.readLedgerManifest(slot);
    assert.equal(b.generation, 'b');
    assert.equal(store.readLedgerSection(slot, b, 'cash_entries'), '[1]');
    assert.equal(store.readLedgerSection(slot, b, 'cash_source_bindings'), raw);
    assert.ok(store.readLedgerSnapshot(slot, b).includes(raw));
    const lookup = m => m.sections.find(s => s.name === 'cash_source_bindings');
    assert.deepEqual(lookup(a), lookup(b));
    store.close(true);
    // publishLedgerSections releases its savepoint; the outer transaction still belongs to the command.
    const child = require('node:child_process').spawnSync(process.execPath, ['--input-type=module', '--eval', `
        import { openStore } from ${JSON.stringify(require('node:url').pathToFileURL(join(__dirname, '../npm/lib/host.mjs')).href)};
        const store = openStore('https://sections.test', false);
        const current = store.readLedgerManifest('book');
        const sections = current.sections.map(({name}) => ({name, sourceGeneration:current.generation}));
        const entries = sections.find(s => s.name === 'cash_entries');
        delete entries.sourceGeneration;
        entries.cursor = () => { const it = ['[2]'][Symbol.iterator](); return () => it.next().value ?? null; };
        if (!store.publishLedgerSections('book', 'b', {...current, generation:'uncommitted', ledgerSeq:'3'}, sections))
            throw Error('Publication did not reach the outer transaction');
        process.kill(process.pid, 'SIGKILL');
    `], { env: {...process.env, FT_CLI_STORAGE_KEY: Buffer.alloc(32, 8).toString('base64')}, timeout:5000 });
    assert.equal(child.signal, 'SIGKILL', String(child.stderr));
    store = open();
    const recovered = store.readLedgerManifest(slot);
    assert.deepEqual(recovered, b);
    assert.equal(store.readLedgerSection(slot, recovered, 'cash_entries'), '[1]');
    assert.doesNotThrow(() => store.verifyLedgerSnapshot(slot, recovered));
    store.close(true);
    const db = new DatabaseSync(join(root, 'client.sqlite'));
    const result = db.prepare("UPDATE client_state SET payload = zeroblob(length(payload)) WHERE slot LIKE '%cash_source_bindings%' AND length(payload)>10000").run();
    db.close();
    assert.ok(result.changes > 0);
    store = open();
    try {
        assert.throws(() => store.verifyLedgerSnapshot(slot, store.readLedgerManifest(slot)), /integrity/);
        assert.throws(() => store.publishLedgerSections(slot, 'b', {...next, generation:'c', ledgerSeq:'3'},
            names.map(name => ({name,sourceGeneration:'b'}))), /integrity/);
        assert.equal(store.readLedgerManifest(slot).generation, 'b');
    } finally { store.close(false); }
});

test('optional cancel proof failure cannot roll back a committed cancellation', async t => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const previous = Object.fromEntries(['FT_CLI_STATE_DIR', 'FT_CLI_STORAGE_KEY'].map(name => [name, process.env[name]]));
    const root = mkdtempSync(join(tmpdir(), 'ft-cancel-ledger-'));
    t.after(() => {
        for (const [name, value] of Object.entries(previous)) {
            if (value === undefined) delete process.env[name];
            else process.env[name] = value;
        }
        rmSync(root, { recursive: true, force: true });
    });
    process.env.FT_CLI_STATE_DIR = root;
    const open = () => {
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 9).toString('base64');
        const store = openStore('https://cancel-ledger.test', true);
        assert.equal(store.error, undefined);
        return store;
    };
    const manifest = 'book.snapshot.manifest';
    const proof = 'book.snapshot.import-cancel';
    let store = open();
    store.write('session', 'current session');
    store.write(manifest, 'manifest');
    store.write('book.import.batch', 'pending');
    store.close(true);

    const peer = new DatabaseSync(join(root, 'client.sqlite'));
    peer.exec(`CREATE TRIGGER reject_proof BEFORE INSERT ON client_state
        WHEN NEW.slot = 'book.snapshot.import-cancel' BEGIN SELECT RAISE(ROLLBACK, 'proof fault'); END`);
    store = open();
    store.remove('book.import.batch');
    store.stageCancelLedgerProof('book', store.stateStamp(manifest), store.stateStamp('session'), 'optional');
    store.close(true);
    store = open();
    assert.equal(store.read('book.import.batch'), null);
    assert.equal(store.read(proof), null);
    assert.equal(store.read(manifest), 'manifest');
    store.close(true);

    peer.exec('DROP TRIGGER reject_proof');
    peer.close();
    store = open();
    store.stageCancelLedgerProof('book', store.stateStamp(manifest), store.stateStamp('session'), 'no longer current');
    store.write('session', 'new session');
    store.close(true);
    store = open();
    assert.equal(store.read(proof), null);
    store.stageCancelLedgerProof('book', store.stateStamp(manifest), store.stateStamp('session'), 'current proof');
    store.close(true);
    store = open();
    assert.equal(store.read(proof), 'current proof');
    store.close(true);
});
