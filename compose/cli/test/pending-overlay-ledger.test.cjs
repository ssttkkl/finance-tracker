const assert = require('node:assert/strict');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');

test('a pending overlay authenticates the old blocks and rolls back or compacts as one generation', async t => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-pending-overlay-'));
    const oldDirectory = process.env.FT_CLI_STATE_DIR;
    const oldKey = process.env.FT_CLI_STORAGE_KEY;
    t.after(() => {
        if (oldDirectory === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = oldDirectory;
        if (oldKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = oldKey;
        rmSync(root, { recursive: true, force: true });
    });
    const open = () => {
        process.env.FT_CLI_STATE_DIR = root;
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 19).toString('base64');
        return openStore('https://pending-overlay.test', true);
    };
    const slot = 'workspace';
    const manifestSlot = slot + '.snapshot.manifest';
    const base = { workspace: 'book', ledgerSeq: '1', generation: 'base', rules: 'r', syncedAt: 'time',
        categoryDirectoryRevision: '0', epoch: 'original-epoch' };
    const next = { ...base, ledgerSeq: '2', generation: 'next' };
    const names = [
        'accounts', 'account_aliases', 'statement_account_mappings', 'cash_categories', 'cash_transactions',
        'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations',
        'cash_relation_candidates', 'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries',
        'cash_entry_members', 'cash_investment_funding_relations',
    ];
    const cursor = text => () => { let value = text; return () => { const part = value; value = null; return part; }; };
    const wide = '[{"value":"' + '来源😀'.repeat(33000) + '"}]';
    const sections = names.map(name => ({ name, cursor: cursor(name === 'cash_transactions' ? wide : '[]') }));
    const changes = '{"base_ledger_seq":"1","ledger_seq":"2","changes":[]}';
    const indexSlot = slot + '.snapshot.pending-key-index';
    let store = open();
    store.close(true);
    store = open();
    const inspect = new DatabaseSync(join(root, 'client.sqlite'));
    t.after(() => inspect.close());
    const rootExists = inspect.prepare("SELECT 1 FROM client_state WHERE slot = ?");
    let indexStamp;
    let publishedDuringIndexWrite;
    assert.equal(store.publishLedgerSections(slot, null, base, sections, null, () => {
        publishedDuringIndexWrite = rootExists.get(manifestSlot) !== undefined;
        indexStamp = store.stateStamp(manifestSlot, true);
        store.write(indexSlot, JSON.stringify({stamp: indexStamp}));
    }), true);
    const stamp = store.stateStamp(manifestSlot, true);
    assert.ok(stamp);
    assert.equal(indexStamp, stamp);
    assert.equal(publishedDuringIndexWrite, false);
    assert.equal(rootExists.get(indexSlot), undefined);
    let staleIndexerCalled = false;
    assert.equal(store.publishLedgerSections(slot, null, next, sections, null, () => { staleIndexerCalled = true; }), false);
    assert.equal(staleIndexerCalled, false);
    assert.equal(store.publishLedgerOverlay(slot, 'base', 'different', next, changes), false);
    store.close(true);
    assert.ok(rootExists.get(indexSlot));
    const baseBlocks = inspect.prepare("SELECT slot, wrapped_key, payload FROM client_state WHERE slot LIKE '%.sections.%' ORDER BY slot");
    const sealed = baseBlocks.all();
    inspect.exec(`CREATE TRIGGER abort_overlay BEFORE INSERT ON client_state
        WHEN NEW.slot = 'workspace.snapshot.manifest'
        BEGIN SELECT RAISE(ABORT, 'simulated overlay commit failure'); END`);
    store = open();
    assert.throws(() => store.publishLedgerOverlay(slot, 'base', stamp, next, changes), /simulated overlay commit failure/);
    assert.equal(store.readLedgerManifest(slot).generation,'base');
    assert.doesNotThrow(() => store.verifyLedgerSnapshot(slot, store.readLedgerManifest(slot)));
    store.close(true);
    assert.deepEqual(baseBlocks.all(),sealed);
    inspect.exec('DROP TRIGGER abort_overlay');

    store = open();
    assert.equal(store.publishLedgerOverlay(slot, 'base', stamp, next, changes), true);
    store.close(true);
    assert.deepEqual(baseBlocks.all(),sealed);
    store = open();
    const overlay = store.readLedgerManifest(slot);
    assert.equal(overlay.format,5);
    assert.equal(overlay.baseStamp,stamp);
    assert.equal(overlay.base.generation,'base');
    assert.equal(store.readLedgerOverlay(slot,overlay),changes);
    assert.equal(store.readLedgerSection(slot,overlay.base,'cash_transactions'),wide);
    assert.doesNotThrow(() => store.verifyLedgerSnapshot(slot,overlay));
    assert.equal(store.publishLedgerOverlay(slot,'next',store.stateStamp(manifestSlot,true),next,changes),false);
    assert.equal(store.publishLedgerSections(slot,'next',{...next,generation:'compacted',ledgerSeq:'3'},sections,null,() => {
        store.write(indexSlot, JSON.stringify({stamp:store.stateStamp(manifestSlot,true)}));
        throw Error('optional index savepoint failed');
    }),true);
    assert.equal(store.readLedgerManifest(slot).generation,'compacted');
    assert.equal(store.stateStamp(indexSlot,true),null);
    store.close(true);
    assert.equal(rootExists.get(indexSlot),undefined);
    assert.equal(inspect.prepare("SELECT count(*) c FROM client_state WHERE slot LIKE '%.pending-overlay.snapshot.blocks.%'").get().c,0);
});
