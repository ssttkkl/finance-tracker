import assert from 'node:assert/strict';
import { once } from 'node:events';
import { cpSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { cashListFixture } from './cash-list-cache-fixture.mjs';
import { cashListScaleFixture, scaleCounts } from './cash-list-scale-fixture.mjs';
import { measureCommand } from '../large-measure.mjs';

const [installDir, output, size] = process.argv.slice(2);
assert(installDir && output && ['small', 'scale'].includes(size));
const scale = size === 'scale';
const snapshot = scale ? cashListScaleFixture() : cashListFixture();
const root = mkdtempSync(join(tmpdir(), 'private-ft-chunked-ledger-'));
const { openStore } = await import(pathToFileURL(resolve(installDir, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const ft = resolve(installDir, 'node_modules/.bin/ft');
const token = 'synthetic-chunked-ledger';
const key = Buffer.alloc(32, 45).toString('base64');
const session = { user: { email: 'ledger-storage@example.invalid' }, active_workspace_id: snapshot.workspace_id,
    workspaces: [{id: snapshot.workspace_id, name: 'Synthetic', role: 'editor'}] };
const reports = { samples: [], checks: {}, ...(scale ? { scaleCounts } : {}) };
const frozen = '.import.synthetic.file.reviewed';
const receipt = '.import.synthetic.file.archive';
const baseArgs = ['cash', 'list', '--limit', '20', '--json'];
let network = 'offline';
let remote = snapshot;
let responseText;
let requests = [];
const server = createServer((request, response) => {
    if (network === 'offline') return request.socket.destroy();
    assert.equal(request.headers.authorization, 'Bearer ' + token);
    const path = new URL(request.url, 'http://127.0.0.1').pathname;
    requests.push(path);
    response.setHeader('Content-Type', 'application/json');
    if (path === '/api/v1/auth/session') response.end(JSON.stringify(network === 'revoked' ?
        { ...session, active_workspace_id: null, workspaces: [] } : session));
    else if (path === '/api/v1/ledger/version') response.end(JSON.stringify({ ledger_seq: remote.ledger_seq }));
    else if (path === '/api/v1/ledger/snapshot') response.end(responseText ?? JSON.stringify(remote));
    else response.writeHead(404).end('{}');
});

try {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = 'http://127.0.0.1:' + server.address().port;
    const env = { ...process.env, FT_CLI_SERVER: origin, FT_CLI_STORAGE_KEY: key };
    const workspace = snapshot.workspace_id;
    function storage(directory, setup) {
        process.env.FT_CLI_STATE_DIR = directory;
        process.env.FT_CLI_STORAGE_KEY = key;
        const store = openStore(origin, true);
        assert(!store.error);
        let commit = false;
        try {
            const value = setup(store, store.workspaceSlot(token, session.user.email, workspace));
            commit = true;
            return value;
        } finally { store.close(commit); }
    }
    const synced = snapshot.facts.cash_transactions[0].created_at;
    const original = JSON.stringify({ generation: 'legacy', ledger: { snapshot, synced_at: synced } });
    reports.legacyBytes = Buffer.byteLength(original);
    const legacy = join(root, 'old');
    function seed(directory, withLedger) {
        storage(directory, (store, slot) => {
            store.write('session', JSON.stringify({ session, token }));
            if (withLedger) store.write(slot, original);
            if (!scale) {
                store.write(slot + frozen, 'synthetic frozen payload');
                store.write(slot + receipt, 'synthetic original receipt');
            }
        });
    }
    const copy = (directory, label) => {
        const path = join(root, label);
        cpSync(directory, path, { recursive: true });
        return path;
    };
    const parity = (a, b) => assert(isDeepStrictEqual(a, b), 'Results differ from the exact shared query');
    const untimed = ({ synced_at, ...rest }) => rest;
    async function run(directory, label, { args = baseArgs, observe = false, error, extra = {} } = {}) {
        requests = [];
        const trace = join(root, label + '.jsonl');
        const file = join(directory, 'client.sqlite');
        const databaseBefore = statSync(file).size;
        let measured;
        let value;
        try {
            measured = await measureCommand(ft, args, {
                env: { ...env, FT_CLI_STATE_DIR: directory, ...(observe ? { FT_DIAGNOSTIC_CASH_PHASES: trace } : {}), ...extra },
                timeoutMs: 120000, outputDir: root, label,
            });
            assert(!error, 'Expected a failure');
            value = measured.value;
        } catch (failure) {
            if (!failure.measurement || !error) throw failure;
            const pathname = join(root, label + '.json');
            if (error === 'SIGKILL') assert.match(failure.message, /signal=SIGKILL|code=137,/);
            else assert.equal(JSON.parse(readFileSync(pathname, 'utf8')).error.code, error);
            measured = failure.measurement;
        }
        const entry = { label, ms: measured.ms, rssBytes: measured.rssBytes, requests: [...requests], databaseBefore,
            databaseAfter: statSync(file).size, ...(error ? { error } : {}) };
        if (observe) {
            const phases = readFileSync(trace, 'utf8').trim().split('\n').map(line => JSON.parse(line));
            entry.sourceVerifiedBytes = phases.findLast(p => p.phase === 'ledger_snapshot_verified')?.count ?? 0;
            entry.sourceDecryptedBytes = phases.findLast(p => p.phase === 'ledger_snapshot_decrypted')?.count ?? 0;
            entry.sourceWrittenBytes = phases.findLast(p => p.phase === 'ledger_snapshot_written')?.count ?? 0;
            entry.legacyReadBytes = phases.findLast(p => p.phase === 'cache_blob_loaded')?.count ?? 0;
            entry.cacheHit = phases.some(p => p.phase === 'ledger_snapshot_first_hit');
            entry.buffers = phases.filter(p => ['ledger_snapshot_verify_start', 'ledger_snapshot_block_loaded',
                'ledger_snapshot_verified', 'ledger_snapshot_first_hit', 'terminal_output_ready'].includes(p.phase));
        }
        reports.samples.push(entry);
        return { value, entry };
    }
    function assertFiles(directory) {
        if (scale) return;
        storage(directory, (store, slot) => {
            assert.equal(store.read(slot + frozen), 'synthetic frozen payload');
            assert.equal(store.read(slot + receipt), 'synthetic original receipt');
        });
    }
    function assertFormat(directory, chunked) {
        storage(directory, (store, slot) => {
            assert.equal(store.readLedgerManifest(slot) !== null, chunked);
            if (chunked) assert.equal(store.stateStamp(slot), null);
            else assert.equal(store.read(slot), original);
        });
    }
    seed(legacy, true);
    let preparedBatch;
    if (!scale) {
        const prepare = await run(legacy, 'prepare-before-migration', { args: ['import', 'prepare', fileURLToPath(
            new URL('../../../backend/src/test/resources/cash-import-slice/alipay-01.csv', import.meta.url)), '--json'] });
        assert.equal(prepare.value.files[0].status, 'parsed');
        preparedBatch = prepare.value.batch_id;
    }
    const exact = await run(copy(legacy, 'exact-old-page'), 'exact-old-page',
        { args: [...baseArgs, '--hide-zero-amount', 'true'] });
    const upgraded = copy(legacy, 'upgraded');
    const first = await run(upgraded, 'offline-migration', { observe: true });
    parity(exact.value, first.value);
    assert(first.value.offline && first.entry.legacyReadBytes > 0 && first.entry.sourceWrittenBytes > 0);
    assertFormat(upgraded, true);
    assertFiles(upgraded);
    for (const [label, mode] of [['offline-first', 'offline'], ['online-same-version', 'online']]) {
        network = mode;
        for (let index = 0; index < 2; index++) {
            const result = await run(upgraded, label + '-' + index);
            parity({ ...first.value, offline: mode === 'offline' }, result.value);
            assert.equal(result.entry.requests.length, mode === 'online' ? 2 : 0);
        }
        const witness = await run(upgraded, label + '-witness', { observe: true });
        assert(witness.entry.cacheHit && witness.entry.sourceVerifiedBytes > reports.legacyBytes &&
            witness.entry.sourceDecryptedBytes === 0 && witness.entry.legacyReadBytes === 0);
    }

    const fresh = join(root, 'fresh');
    seed(fresh, false);
    network = 'online';
    const initial = await run(fresh, 'initial-sync', { observe: true });
    parity(untimed({ ...first.value, offline: false }), untimed(initial.value));
    assertFormat(fresh, true);
    remote = structuredClone(snapshot);
    remote.ledger_seq = String(BigInt(snapshot.ledger_seq) + 1n);
    remote.facts.cash_entries.find(row => row.id === first.value.page.items[0].entry_id).note = 'Synthetic refresh';
    responseText = JSON.stringify(remote);
    const changed = await run(fresh, 'refresh', { observe: true });
    assert.equal(changed.value.ledger_seq, remote.ledger_seq);
    assert.equal(changed.value.page.items[0].note, 'Synthetic refresh');
    network = 'offline';
    const current = await run(fresh, 'refreshed-offline', { observe: true });
    assert(current.entry.cacheHit);
    parity({ ...changed.value, offline: true }, current.value);
    assertFiles(fresh);
    reports.checks.upgradeFirstSyncRefreshAndCachedRead = true;
    reports.fixedBudget = reports.samples.filter(sample => /^(offline-first|online-same-version)-[01]$/.test(sample.label))
        .map(({ label, ms, rssBytes }) => ({ label, timePass: ms <= 1000, rssPass: rssBytes <= 128 * 1024 * 1024 }));

    if (!scale) {
        const legacyBroken = copy(legacy, 'legacy-broken');
        const killed = copy(legacy, 'killed');
        const script = join(root, 'kill-on-block.cjs');
        writeFileSync(script, `const { DatabaseSync } = require('node:sqlite');
const prepare = DatabaseSync.prototype.prepare;
DatabaseSync.prototype.prepare = function (sql) {
    const statement = prepare.call(this, sql);
    if (sql.startsWith('INSERT OR REPLACE INTO client_state')) {
        const run = statement.run;
        statement.run = function (...args) {
            const value = run.apply(this, args);
            if (args[1].includes('.snapshot.blocks.')) {
                require('node:fs').writeFileSync(process.env.FT_SNAPSHOT_KILL_WITNESS, 'block-written');
                process.kill(process.pid, 'SIGKILL');
            }
            return value;
        };
    }
    return statement;
};`);
        const killWitness = join(root, 'kill-witness');
        await run(killed, 'kill-during-migration', { error: 'SIGKILL',
            extra: { NODE_OPTIONS: '--require=' + script, FT_SNAPSHOT_KILL_WITNESS: killWitness } });
        assert.equal(readFileSync(killWitness, 'utf8'), 'block-written');
        assertFormat(killed, false);
        assertFiles(killed);
        parity(first.value, (await run(killed, 'after-interrupted-migration')).value);
        const compete = copy(legacy, 'compete');
        const readers = await Promise.all([run(compete, 'compete-a'), run(compete, 'compete-b')]);
        for (const { value } of readers) parity(first.value, value);
        assertFormat(compete, true);
        assertFiles(compete);
        function edit(directory, sql) {
            const db = new DatabaseSync(join(directory, 'client.sqlite'));
            try { assert.equal(db.prepare(sql).run().changes, 1); } finally { db.close(); }
        }
        edit(legacyBroken, "UPDATE client_state SET payload=zeroblob(length(payload)) WHERE length(slot)=64");
        await run(legacyBroken, 'legacy-auth-failure', { error: 'local_state_unreadable' });
        const brokenPage = copy(upgraded, 'broken-page');
        edit(brokenPage, "UPDATE client_state SET wrapped_key=zeroblob(65536) WHERE slot LIKE '%.snapshot.first'");
        const rebuilt = await run(brokenPage, 'rebuild-bad-first-page', { observe: true });
        parity(first.value, rebuilt.value);
        assert(!rebuilt.entry.cacheHit && rebuilt.entry.sourceDecryptedBytes > 0);
        assert((await run(brokenPage, 'rebuilt-first-page', { observe: true })).entry.cacheHit);
        for (const [name, sql] of [
            ['missing-block', "DELETE FROM client_state WHERE slot LIKE '%.snapshot.blocks.%.1'"],
            ['changed-block', "UPDATE client_state SET payload=zeroblob(length(payload)) WHERE slot LIKE '%.snapshot.blocks.%.1'"],
            ['wrong-position', "UPDATE client_state SET payload=(SELECT payload FROM client_state WHERE slot LIKE '%.snapshot.blocks.%.0') WHERE slot LIKE '%.snapshot.blocks.%.1'"],
            ['missing-manifest', "DELETE FROM client_state WHERE slot LIKE '%.snapshot.manifest'"],
        ]) {
            const broken = copy(upgraded, name);
            edit(broken, sql);
            await run(broken, name, { error: 'local_state_unreadable' });
            assertFiles(broken);
        }
        const prepared = await run(upgraded, 'offline-preparation-after-migration', { args: ['import', 'batches', '--json'] });
        assert(prepared.value.batches.some(batch => batch.batch_id === preparedBatch));
        assertFiles(upgraded);
        network = 'revoked';
        await run(upgraded, 'revoked', { error: 'workspace_forbidden' });
        network = 'offline';
        await run(upgraded, 'revoked-offline', { error: 'offline_sync_required' });
        reports.checks.failureOldStateAndAuthoritativeTamper = true;
        reports.checks.concurrentUpgradeAndImportMaterials = true;
        reports.checks.knownRevocationPreventsOfflineRead = true;
    }
} finally {
    try { writeFileSync(output, JSON.stringify(reports, null, 2)); }
    finally {
        try { await new Promise(resolve => server.close(resolve)); }
        finally { rmSync(root, { recursive: true, force: true }); }
    }
}
