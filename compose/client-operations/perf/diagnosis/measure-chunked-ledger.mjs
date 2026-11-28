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

const [installDir, output, size, baselineDir] = process.argv.slice(2);
assert(installDir && output && ['small', 'scale', 'refresh'].includes(size));
assert(size !== 'refresh' || baselineDir);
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
let failSnapshot = null;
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
    else if (path === '/api/v1/ledger/snapshot') {
        if (failSnapshot === 'disconnect') request.socket.destroy();
        else if (failSnapshot === 'bad') response.end('{');
        else if (failSnapshot === 'revoked') {
            network = 'revoked';
            response.writeHead(403).end('{"error":{"code":"workspace_forbidden"}}');
        } else response.end(responseText ?? JSON.stringify(remote));
    }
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
    async function run(directory, label, { args = baseArgs, observe = false, error, extra = {}, binary = ft } = {}) {
        requests = [];
        const trace = join(root, label + '.jsonl');
        const file = join(directory, 'client.sqlite');
        const databaseBefore = statSync(file).size;
        let measured;
        let value;
        try {
            measured = await measureCommand(binary, args, {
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
            entry.fullSourceDecodeCount = phases.filter(p => p.phase === 'ledger_cache_decoded').length;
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
    async function compareRefresh() {
        const old = resolve(baselineDir, 'node_modules/.bin/ft');
        const versionReads = ['/api/v1/auth/session', '/api/v1/ledger/version', '/api/v1/ledger/snapshot'];
        const witness = directory => storage(directory, (store, slot) => {
            const index = store.readLedgerManifest(slot);
            return [index.generation, index.ledgerSeq, store.stateStamp(slot + '.snapshot.manifest')];
        });
        function physical(directory) {
            const db = new DatabaseSync(join(directory, 'client.sqlite'), { readOnly: true });
            try {
                const page = db.prepare('PRAGMA page_size').get().page_size;
                const free = db.prepare('PRAGMA freelist_count').get().freelist_count;
                return { fileBytes: statSync(join(directory, 'client.sqlite')).size, reusablePageBytes: page * free };
            } finally { db.close(); }
        }
        seed(legacy, true);
        const legacySize = physical(legacy);
        const initialPage = await run(legacy, 'seed-once', { binary: old });
        assertFormat(legacy, true);
        reports.migrationDisk = { before: legacySize, after: physical(legacy) };
        const empty = join(root, 'empty');
        seed(empty, false);

        async function compare(name, state) {
            const results = {};
            let same;
            for (const [index, variant] of ['old', 'new', 'new', 'old'].entries()) {
                const target = copy(state, name + '-plain-' + index);
                const sample = await run(target, name + '-' + variant + '-' + index, { binary: variant === 'old' ? old : ft });
                same ??= sample.value;
                parity(untimed(same), untimed(sample.value));
            }
            for (const variant of ['old', 'new']) {
                const target = copy(state, name + '-witness-' + variant);
                const sample = await run(target, name + '-witness-' + variant, { observe: true, binary: variant === 'old' ? old : ft });
                results[variant] = sample.entry;
                parity(untimed(same), untimed(sample.value));
                assertFormat(target, true);
            }
            assert.deepEqual(results.new.requests, versionReads);
            return results;
        }
        network = 'online';
        const first = await compare('initial', empty);
        assert.equal(first.new.sourceDecryptedBytes, 0);
        assert.deepEqual(first.old.requests, versionReads);

        remote = structuredClone(snapshot);
        remote.ledger_seq = String(BigInt(snapshot.ledger_seq) + 1n);
        remote.facts.cash_entries.find(entry => entry.id === initialPage.value.page.items[0].entry_id).note = 'Synthetic version update';
        responseText = JSON.stringify(remote);
        const refresh = await compare('refresh', legacy);
        assert.equal(refresh.old.requests.length, 5);
        assert(refresh.old.sourceDecryptedBytes > 0 && refresh.old.sourceVerifiedBytes > 0);
        assert.equal(refresh.new.sourceDecryptedBytes, 0);
        assert.equal(refresh.new.fullSourceDecodeCount, 0);
        assert.equal(refresh.new.sourceVerifiedBytes, refresh.old.sourceVerifiedBytes);
        assert.equal(refresh.new.sourceWrittenBytes, refresh.old.sourceWrittenBytes);

        const corrupt = copy(legacy, 'corrupt-refresh-source');
        const corruptDb = new DatabaseSync(join(corrupt, 'client.sqlite'));
        try {
            assert.equal(corruptDb.prepare("UPDATE client_state SET payload=zeroblob(length(payload)) WHERE slot LIKE '%.snapshot.blocks.%.1'").run().changes, 1);
        } finally { corruptDb.close(); }
        const rejected = await run(corrupt, 'corrupt-previous-generation', { observe: true, error: 'local_state_unreadable' });
        assert.deepEqual(rejected.entry.requests, versionReads.slice(0, 2));
        assert.equal(rejected.entry.sourceWrittenBytes, 0);

        const failed = copy(legacy, 'failed');
        const previous = witness(failed);
        failSnapshot = 'bad';
        const bad = await run(failed, 'bad-snapshot', { observe: true, error: 'protocol_error' });
        assert.deepEqual(bad.entry.requests, versionReads);
        assert.equal(bad.entry.sourceWrittenBytes, 0);
        assert.deepEqual(witness(failed), previous);
        network = 'offline';
        parity(initialPage.value, (await run(failed, 'offline-after-bad')).value);
        const disconnected = copy(legacy, 'disconnected-during-fetch');
        const prior = witness(disconnected);
        network = 'online';
        failSnapshot = 'disconnect';
        const fallback = await run(disconnected, 'disconnect-after-version', { observe: true });
        assert.deepEqual(fallback.entry.requests.slice(0, 2), versionReads.slice(0, 2));
        assert(fallback.entry.requests.length >= 3 && fallback.entry.requests.slice(2).every(path => path === versionReads[2]));
        parity(initialPage.value, fallback.value);
        assert.deepEqual(witness(disconnected), prior);
        const revoked = copy(legacy, 'revoked-during-fetch');
        network = 'online';
        failSnapshot = 'revoked';
        const refusal = await run(revoked, 'revoke-during-fetch', { observe: true, error: 'workspace_forbidden' });
        assert.deepEqual(refusal.entry.requests, [...versionReads, '/api/v1/auth/session']);
        assert.equal(refusal.entry.sourceWrittenBytes, 0);
        network = 'offline';
        await run(revoked, 'offline-after-revoke', { error: 'offline_sync_required' });
        storage(revoked, (store, slot) => assert.equal(store.readLedgerManifest(slot), null));
        reports.checks.firstAndRefreshExact = true;
        reports.checks.refreshAuthenticatesOldWithoutDecoding = true;
        reports.checks.badResponseKeepsOldAndRevocationRechecksSession = true;
    }

    if (size === 'refresh') {
        await compareRefresh();
    } else {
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
    }
} finally {
    try { writeFileSync(output, JSON.stringify(reports, null, 2)); }
    finally {
        try { await new Promise(resolve => server.close(resolve)); }
        finally { rmSync(root, { recursive: true, force: true }); }
    }
}
