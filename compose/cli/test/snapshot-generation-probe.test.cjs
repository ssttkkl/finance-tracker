const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const { once } = require('node:events');
const { mkdtempSync, rmSync } = require('node:fs');
const { createServer } = require('node:http');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');
const { gzipSync } = require('node:zlib');

const names = [
    'accounts', 'account_aliases', 'statement_account_mappings', 'cash_categories', 'cash_transactions',
    'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations',
    'cash_relation_candidates', 'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries',
    'cash_entry_members', 'cash_investment_funding_relations',
];
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const serverGeneration = '2b604d4e-85f0-4642-933d-dd2689648811';

test('bounded generation transfer authenticates parts and atomically switches the workspace snapshot', async t => {
    const { openStore } = await import('../npm/lib/host.mjs');
    const root = mkdtempSync(join(tmpdir(), 'ft-probe-ledger-'));
    const savedEnv = Object.fromEntries(['FT_CLI_STATE_DIR', 'FT_CLI_STORAGE_KEY'].map(name => [name, process.env[name]]));
    process.env.FT_CLI_STATE_DIR = root;
    const slot = 'workspace-slot';
    const workspace = 'demo-workspace';
    const token = 'demo-token';
    const epoch = 'demo-epoch';
    const rules = 'rules';
    const largeSection = JSON.stringify([{ note: '元😀'.repeat(32_000) }]);
    let failure = null;
    let lastReuse;
    const server = createServer((req, res) => {
        assert.equal(req.headers['x-ft-workspace-id'], workspace);
        assert.equal(req.headers.authorization, 'Bearer ' + token);
        const query = new URL(req.url, 'http://localhost').searchParams;
        const seq = query.get('seq');
        const sections = names.map((name, index) => {
            const text = index === 4 ? largeSection : index === 0 ? JSON.stringify([{ v: seq }])
                : index === 14 && failure === 'typed' ? '[{"unexpected":"valid JSON, missing required field"}]' : '[]';
            const raw = Buffer.from(text);
            const blocks = [];
            for (let offset = 0; offset < raw.length; offset += 63_999) blocks.push(raw.subarray(offset, offset + 63_999));
            return {name, rows: text === '[]' ? 0 : 1, bytes: raw.length, blocks, sha256: digest(raw)};
        });
        if (!query.get('generation')) {
            const manifest = {workspace, ledgerSeq: failure === 'version' ? '1' : seq,
                epoch: failure === 'epoch' ? 'wrong-epoch' : epoch, rules, categoryDirectoryRevision: '0',
                generation: serverGeneration, sections: sections.map((s, i) => ({...s, rows: failure === 'rows' && i === 4 ? s.rows + 1 : s.rows, blocks: s.blocks.length}))};
            res.setHeader('X-FT-Probe-Ready', seq !== '1' ? 'true' : 'false');
            res.end(JSON.stringify(manifest));
            return;
        }
        assert.equal(query.get('generation'), serverGeneration);
        if (failure === 'body-404') {
            res.writeHead(404).end();
            return;
        }
        lastReuse = query.get('reuse');
        const reused = new Set((lastReuse ?? '').split(',').filter(Boolean).map(Number));
        for (let section = 0; section < sections.length; section++) {
            if (reused.has(section)) continue;
            for (const [index, raw] of sections[section].blocks.entries()) {
                const compressed = gzipSync(raw);
                const header = Buffer.alloc(48);
                header.writeInt32BE(section, 0);
                header.writeInt32BE(failure === 'ordinal' && section === 8 ? 7 : index, 4);
                header.writeInt32BE(raw.length, 8);
                header.writeInt32BE(compressed.length, 12);
                Buffer.from(digest(raw), 'hex').copy(header, 16);
                if (failure === 'digest' && section === 8) header[16] ^= 1;
                res.write(header.subarray(0, 11));
                res.write(header.subarray(11));
                res.write(compressed);
            }
        }
        res.end(failure === 'missing-terminal' ? undefined : Buffer.from([255, 255, 255, 255]));
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = 'http://127.0.0.1:' + server.address().port;
    t.after(() => {
        server.closeAllConnections();
        server.close();
        for (const [name, value] of Object.entries(savedEnv)) {
            if (value === undefined) delete process.env[name];
            else process.env[name] = value;
        }
        rmSync(root, {recursive: true, force: true});
    });
    const open = () => {
        process.env.FT_CLI_STORAGE_KEY = Buffer.alloc(32, 0x40).toString('base64');
        return openStore(origin, true);
    };
    const store = open();
    const validated = [];
    const validateRow = (index, text) => {
        const row = JSON.parse(text);
        if (index === 14 && typeof row.required !== 'string') throw new Error('missing required typed field');
        validated.push([index, text]);
    };
    const download = (seq, prior) => store.downloadSnapshotProbe(slot, origin, token, workspace, seq, epoch, rules, prior, validateRow);
    const meta = seq => ({workspace, ledgerSeq: seq, epoch, rules, categoryDirectoryRevision: '0',
        generation: 'workspace-version-' + seq, syncedAt: '2026-11-30T00:00:00Z'});
    store.write(slot + '.import.batch', 'unchanged');
    store.releaseImportRead();

    const first = await download('1');
    assert.equal(first.ready, false);
    assert.equal(first.generation, serverGeneration);
    assert.deepEqual(validated, [[0, '{"v":"1"}'], [4, largeSection.slice(1, -1)]]);
    store.resumeImportWrite();
    assert.equal(store.readLedgerManifest(slot), null);
    assert.equal(store.publishSnapshotProbe(slot, null, meta('1'), first), true);
    const old = store.readLedgerManifest(slot);
    store.verifyLedgerSnapshot(slot, old);
    assert.equal(store.readLedgerSection(slot, old, 'cash_transactions'), largeSection);
    assert.equal(old.sections[4].blocks, 2);
    store.releaseImportRead();

    failure = 'typed';
    await assert.rejects(download('2'), /missing required typed field/);
    store.resumeImportWrite();
    assert.deepEqual(store.readLedgerManifest(slot), old);
    store.verifyLedgerSnapshot(slot, old);
    store.releaseImportRead();

    for (const type of ['epoch', 'version', 'ordinal', 'digest', 'rows', 'missing-terminal', 'body-404']) {
        failure = type;
        await assert.rejects(download('2'), {code: 'snapshot_probe_protocol'});
        store.resumeImportWrite();
        assert.deepEqual(store.readLedgerManifest(slot), old);
        store.verifyLedgerSnapshot(slot, old);
        store.releaseImportRead();
    }
    failure = null;
    const changed = await download('2', old);
    assert.equal(changed.ready, true);
    assert.equal(lastReuse, '1,2,3,4,5,6,7,8,9,10,11,12,13,14');
    store.resumeImportWrite();
    assert.equal(store.publishSnapshotProbe(slot, 'stale', meta('2'), changed), false);
    assert.deepEqual(store.readLedgerManifest(slot), old);
    assert.equal(store.publishSnapshotProbe(slot, old.generation, meta('2'), changed), true);
    const updated = store.readLedgerManifest(slot);
    assert.deepEqual(updated.sections[4], old.sections[4]);
    assert.notEqual(updated.sections[0].storageGeneration, old.sections[0].storageGeneration);
    assert.equal(store.read(slot + '.import.batch'), 'unchanged');
    store.checkpoint();
    store.close(true);

    const reopened = open();
    const persisted = reopened.readLedgerManifest(slot);
    reopened.verifyLedgerSnapshot(slot, persisted);
    assert.equal(JSON.parse(reopened.readLedgerSnapshot(slot, persisted)).ledger.snapshot.facts.accounts[0].v, '2');
    assert.equal(reopened.readLedgerSection(slot, persisted, 'cash_transactions'), largeSection);
    const durable = reopened.slots(slot + '.snapshot.probe.');
    assert.equal(durable.length, persisted.sections.reduce((total, s) => total + s.blocks, 0));
    reopened.close(true);

    const peer = new DatabaseSync(join(root, 'client.sqlite'));
    peer.prepare('UPDATE client_state SET payload = zeroblob(length(payload)) WHERE slot = ?').run(durable[0]);
    peer.close();
    const damaged = open();
    assert.throws(() => damaged.verifyLedgerSnapshot(slot, damaged.readLedgerManifest(slot)), /integrity/);
    damaged.close(false);
});
