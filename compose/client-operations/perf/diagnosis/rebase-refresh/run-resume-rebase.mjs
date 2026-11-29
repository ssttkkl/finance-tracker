import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { cp, mkdtemp, rm, writeFile, readFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify, isDeepStrictEqual } from 'node:util';
import { gunzipSync } from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { ordinaryImportSources, ordinaryLedgerCsv } from '../../cli-fixture.mjs';
import { forwardedLoopbackHeaders } from '../../loopback-headers.mjs';
import { openStore } from '../../../../cli/npm/lib/host.mjs';
import { DatabaseSync } from 'node:sqlite';

const installed = resolve(process.env.FT_PERF_BASELINE);
const candidate = resolve(process.env.FT_PERF_CANDIDATE);
const backendBin = resolve(process.env.FT_PERF_BACKEND);
const archive = resolve(process.env.FT_PERF_ARTIFACTS);
const database = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(database.hostname, '127.0.0.1');
assert.equal(database.protocol, 'postgresql:');
assert.match(database.pathname, /^\/[a-z0-9_]+_test$/);
assert.equal(basename(dirname(installed)), '.bin');
assert.equal(basename(dirname(candidate)), '.bin');

const work = await mkdtemp(join(tmpdir(), 'ft-resume-rebase-'));
const state = join(work, 'state');
const controlState = join(work, 'separate-account-change');
const bind = '127.0.0.1';
const pl = fileURLToPath(new URL('./probe-resume-rebase.mjs', import.meta.url));
const childEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('FT_') && key !== 'NODE_OPTIONS'));
const env = { ...childEnv, FT_CLI_STORAGE_KEY: randomBytes(32).toString('base64'), FT_CLI_STATE_DIR: state };
const exec = promisify(execFile);
const scopeQueries = [];
const report = { statuses: {}, verified: {}, measurements: {} };
let server;
let proxy;
let serverOrigin;
let phase = 'seed';
let workspace;
let originalCommand;
let auth;
let bumpVersion;
let interruptRefresh = false;
let challengeExecuted = false;
let proxyFailure;

function parseExact(text) {
    return JSON.parse(text, (_, value, context) => typeof value === 'number' ? { numericToken: context.source } : value);
}

async function run(args, { stateDir = state, probe, hostPhases, stdin, binary = installed } = {}) {
    const started = performance.now();
    const specific = { ...env, FT_CLI_STATE_DIR: stateDir };
    if (probe) {
        specific.NODE_OPTIONS = '--import ' + pl;
        specific.FT_RESUME_REBASE_TRACE = probe;
    }
    if (hostPhases) specific.FT_DIAGNOSTIC_CASH_PHASES = hostPhases;
    const child = exec(binary, [...args, '--json'], { env: specific, timeout: 150_000, maxBuffer: 24 * 1024 * 1024 });
    child.child.stdin.end(stdin);
    let outcome;
    try {
        outcome = await child;
    } catch (failure) {
        let code;
        let commitState;
        let httpStatus;
        try {
            const { error } = JSON.parse(failure.stdout);
            code = error?.code;
            commitState = error?.commit_state;
            httpStatus = error?.status;
        } catch {}
        return { code: code ?? 'unreadable_cli_failure', commitState, status: failure.code ?? null, httpStatus, ms: performance.now() - started };
    }
    return { value: JSON.parse(outcome.stdout), status: 0, ms: performance.now() - started };
}

async function requireCommand(args, options) {
    const outcome = await run(args, options);
    assert.equal(outcome.status, 0, [args[0], args[1], outcome.code, outcome.httpStatus].filter(Boolean).join(' '));
    return outcome.value;
}

function listen(listener) {
    listener.listen(0, bind);
    return once(listener, 'listening').then(() => listener.address().port);
}

function close(listener) {
    return new Promise((done, failure) => listener.close(error => error ? failure(error) : done()));
}

function production(path, key) {
    assert.ok(auth);
    const headers = { authorization: auth };
    if (key) headers['idempotency-key'] = key;
    return fetch(serverOrigin + path + '?workspace_id=' + encodeURIComponent(workspace), { headers });
}

async function observeCommand(incoming) {
    const chunks = [];
    for await (const chunk of incoming) chunks.push(chunk);
    const wire = Buffer.concat(chunks);
    const encoding = incoming.headers['content-encoding'];
    assert.ok(!encoding || encoding === 'gzip' || encoding === 'identity');
    const body = encoding === 'gzip' ? gunzipSync(wire) : wire;
    const exact = parseExact(body.toString('utf8'));
    return { wire, key: incoming.headers['idempotency-key'], ledgerSeq: exact.base_ledger_seq, tx: exact.changes.transactions,
        rules: exact.rules_version, requestBytes: wire.byteLength };
}

function forward(incoming, outgoing, port, payload) {
    const headers = { ...forwardedLoopbackHeaders(incoming.headers), connection: 'close' };
    if (payload) {
        delete headers['transfer-encoding'];
        headers['content-length'] = String(payload.byteLength);
    }
    const call = request({ hostname: bind, port, method: incoming.method, path: incoming.url, headers }, response => {
        outgoing.writeHead(response.statusCode, { ...forwardedLoopbackHeaders(response.headers), connection: 'close' });
        response.pipe(outgoing);
    });
    call.on('error', error => outgoing.destroy(error));
    if (payload) call.end(payload);
    else incoming.pipe(call);
}

async function onRequest(incoming, outgoing, port) {
    const path = new URL(incoming.url, serverOrigin).pathname;
    const method = incoming.method;
    const writeSet = method === 'POST' && path === '/api/v1/cash-import/write-set';
    const event = { phase, method, path: path.replace(/\/receipt\/[^/]+\//, '/receipt/:id/'),
        monotonicNs: process.hrtime.bigint().toString(), keyKind: (phase === 'original' && writeSet && !challengeExecuted) ||
            (originalCommand && incoming.headers['idempotency-key'] === originalCommand.key) ? 'original' :
            incoming.headers['idempotency-key'] ? 'other' : undefined };
    scopeQueries.push(event);
    outgoing.once('finish', () => { event.status = outgoing.statusCode; });
    outgoing.once('close', () => { if (event.status === undefined) event.disconnected = true; });
    if (interruptRefresh && path === '/api/v1/ledger/version') {
        report.verified.interruptedAfterOriginalRejection = true;
        outgoing.destroy();
        return;
    }
    if (phase === 'original' && writeSet && !challengeExecuted) {
        challengeExecuted = true;
        originalCommand = await observeCommand(incoming);
        auth = incoming.headers.authorization;
        assert.ok(originalCommand.key && auth);
        const account = await requireCommand(['account', 'create', '--name', 'Synthetic new ledger version',
            '--type', 'cash', '--currency', 'CNY', '--workspace', workspace], { stateDir: controlState });
        assert.ok(account.account?.account_id);
        const checked = await production('/api/v1/ledger/version');
        assert.equal(checked.status, 200);
        bumpVersion = (await checked.json()).ledger_seq;
        assert.ok(BigInt(bumpVersion) > BigInt(originalCommand.ledgerSeq));
        interruptRefresh = true;
        forward(incoming, outgoing, port, originalCommand.wire);
        originalCommand.wire = null;
        return;
    }
    if (phase.startsWith('resume-')) {
        assert.equal(method, 'GET', 'the comparison after seed is read only');
        if (path === '/api/v1/cash-import/write-set/status' && incoming.headers['idempotency-key'] !== originalCommand.key) {
            outgoing.writeHead(503, { 'content-type': 'application/json' }).end('{"error":{"code":"diagnostic_read_only_stop"}}');
            return;
        }
    }
    forward(incoming, outgoing, port);
}

async function boot() {
    const reservation = createServer();
    const port = await listen(reservation);
    await close(reservation);
    serverOrigin = `http://${bind}:${port}`;
    server = spawn(backendBin, [], { env: { ...childEnv, PORT: String(port), FT_HOST: bind,
        FT_WEB_ORIGIN: 'http://127.0.0.1:5173', FT_DATABASE_URL: database.toString(),
        FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1' }, stdio: 'ignore' });
    for (let attempt = 0; attempt < 160; attempt++) {
        assert.equal(server.exitCode, null, 'synthetic Ktor exited while starting');
        if (await fetch(serverOrigin + '/health', { signal: AbortSignal.timeout(500) }).then(r => r.ok, () => false)) break;
        if (attempt === 159) throw new Error('backend did not become ready');
        await delay(250);
    }
    proxy = createServer((incoming, outgoing) => {
        onRequest(incoming, outgoing, port).catch(error => { proxyFailure = error.message; outgoing.destroy(); });
    });
    env.FT_CLI_SERVER = `http://${bind}:${await listen(proxy)}`;
}

async function prepareAndReview(files, account) {
    const paths = [];
    for (const [name, contents] of files) {
        const path = join(work, name);
        await writeFile(path, contents, { flag: 'wx' });
        paths.push(path);
    }
    const batch = await requireCommand(['import', 'prepare', ...paths, '--workspace', workspace]);
    assert.ok(batch.files.length === files.length && batch.files.every(file => file.status === 'parsed'));
    assert.equal(batch.source_accounts.length, 1);
    const choices = join(work, `choices-${paths.length}.json`);
    await writeFile(choices, JSON.stringify({ expected_session_revision: Number(batch.revision), previous_plan_id: null,
        account_selections: batch.source_accounts.map(group => ({
            source_account_ref: group.source_account_ref, account_id: account.account_id,
            expected_account_revision: Number(account.account_revision),
        })), row_choices: [], relation_choices: [], entry_choices: [] }));
    const review = await requireCommand(['import', 'review', batch.batch_id, '--choices', choices, '--workspace', workspace]);
    assert.equal(review.can_commit, true);
    return { batch, review };
}

function reduced([file, body], offsets) {
    const lines = body.trimEnd().split('\n');
    return [file, [...lines.slice(0, 5), '共' + offsets.length + '笔记录', lines[6],
        ...offsets.map(index => lines[7 + index])].join('\n') + '\n'];
}

function inspect(stateDir, batchId, readSnapshot = true) {
    process.env.FT_CLI_STATE_DIR = stateDir;
    process.env.FT_CLI_STORAGE_KEY = env.FT_CLI_STORAGE_KEY;
    const store = openStore(env.FT_CLI_SERVER, false);
    assert.ok(!store.error);
    try {
        const slot = store.workspaceSlot(auth.slice('Bearer '.length), 'rebase-probe@example.test', workspace);
        const batch = JSON.parse(store.read(slot + '.import.' + batchId));
        const manifest = store.readLedgerManifest(slot);
        assert.ok(manifest);
        const snapshot = readSnapshot ? parseExact(store.readLedgerSnapshot(slot, manifest)).ledger.snapshot : null;
        return { submission: batch.submission, manifest, snapshot };
    } finally {
        store.close(false);
    }
}

try {
    await boot();
    await requireCommand(['auth', 'register', '--email', 'rebase-probe@example.test', '--password-stdin'],
        { stdin: 'synthetic-resume-password' });
    const workspaces = await requireCommand(['workspace', 'create', '--name', 'Synthetic rebase']);
    workspace = workspaces.active_workspace_id;
    assert.ok(workspace);
    const selected = ['--workspace', workspace];
    const { account } = await requireCommand(['account', 'create', '--name', 'Synthetic settlement', '--type', 'cash',
        '--currency', 'CNY', ...selected]);
    const oldLedger = [reduced(ordinaryLedgerCsv(), [...Array(256).keys()])];
    const sources = ordinaryImportSources();
    const range = (start, count) => Array.from({ length: count }, (_, offset) => start + offset);
    const input = [reduced(sources[0], range(0, 10)), reduced(sources[1], range(340, 10)),
        reduced(sources[2], [...range(0, 10), ...range(345, 5)])];
    const fixtureHash = createHash('sha256');
    for (const [file, body] of [...oldLedger, ...input]) fixtureHash.update(file).update('\0').update(body);
    report.fixtureSha256 = fixtureHash.digest('hex');
    const seed = await prepareAndReview(oldLedger, account);
    assert.equal(seed.review.summary.create_posted, 256);
    const saved = await requireCommand(['import', 'confirm', seed.batch.batch_id, '--review', seed.review.review_revision, ...selected]);
    assert.ok(saved.items_complete && saved.receipt.committed);
    assert.equal(saved.receipt.summary.created_posted, 256);
    const { batch, review } = await prepareAndReview(input, account);
    assert.ok(isDeepStrictEqual(review.file_results.map(file => file.recognized_row_count), [10, 10, 15]));
    assert.equal(review.summary.create_posted, 20);
    assert.equal(review.summary.duplicate, 10);
    assert.equal(review.summary.skip, 5);
    await cp(state, controlState, { recursive: true, preserveTimestamps: true });
    phase = 'original';
    const submitted = await run(['import', 'confirm', batch.batch_id, '--review', review.review_revision, ...selected]);
    report.statuses.original = { code: submitted.code, commitState: submitted.commitState, status: submitted.status };
    if (proxyFailure) throw new Error('original proxy failed: ' + proxyFailure);
    assert.equal(submitted.code, 'ledger_base_changed');
    assert.equal(submitted.commitState, 'not_committed');
    assert.equal(report.verified.interruptedAfterOriginalRejection, true);
    assert.equal(originalCommand.tx.length, 20);
    interruptRefresh = false;
    phase = 'verify_rejection';
    const status = await production('/api/v1/cash-import/write-set/status', originalCommand.key);
    assert.equal(status.status, 200);
    const rejected = await status.json();
    assert.equal(rejected.operation_id, originalCommand.key);
    assert.equal(rejected.status, 'rejected');
    assert.equal(rejected.rejection.code, 'ledger_base_changed');
    const oldReceipt = await production('/api/v1/cash-import/write-set/receipt', originalCommand.key);
    assert.equal(oldReceipt.status, 404);
    await oldReceipt.body.cancel();
    report.verified.provenOldRejectionAndNoReceipt = true;

    const original = inspect(state, batch.batch_id);
    assert.equal(original.submission.key, originalCommand.key);
    assert.equal(original.submission.baseRejected, true);
    assert.equal(original.manifest.ledgerSeq, originalCommand.ledgerSeq);
    assert.ok(original.manifest.blocks > 1);

    const results = [];
    for (const [variant, binary] of [['baseline', installed], ['candidate', candidate]]) {
        phase = 'resume-' + variant;
        const stateDir = join(work, variant);
        await cp(state, stateDir, { recursive: true, preserveTimestamps: true });
        const tracePath = join(archive, variant + '-process.json');
        const hostPhases = join(archive, variant + '-host.jsonl');
        const outcome = await run(['import', 'resume', batch.batch_id, ...selected], { stateDir, binary, probe: tracePath, hostPhases });
        if (proxyFailure) throw new Error('comparison proxy failed');
        assert.equal(outcome.code, 'result_unknown');
        const trace = JSON.parse(await readFile(tracePath, 'utf8')).boundaries;
        const phaseReads = (await readFile(hostPhases, 'utf8')).trim().split('\n').map(JSON.parse);
        const at = site => {
            const found = trace.filter(item => item.site === site);
            assert.equal(found.length, 1, site);
            return found[0];
        };
        const start = at('rejected_base_refresh_start');
        const end = at('fresh_ledger_retained');
        const window = trace.filter(item => item.ms >= start.ms && item.ms <= end.ms);
        const snapshotDecodes = window.filter(item => item.site === 'old_snapshot_cache_decoded').length;
        const reads = phaseReads.filter(item => item.phase === 'ledger_snapshot_verified');
        const decrypts = phaseReads.filter(item => item.phase === 'ledger_snapshot_decrypted');
        report.measurements[variant] = { resumeMs: outcome.ms, authCipherBytes: reads.map(item => item.count),
            decryptedSnapshotBytes: decrypts.map(item => item.count), oldDtoDecodes: snapshotDecodes,
            refreshMs: end.ms - start.ms, refreshStartRss: start.rss, refreshEndRss: end.rss,
            refreshPeakRss: Math.max(...window.flatMap(item => [item.rss, item.hwm])),
            overallPeakRss: Math.max(...trace.flatMap(item => [item.rss, item.hwm])),
            rebaseMs: at('pure_end').ms - at('pure_start').ms, status: outcome.code };
        assert.equal(snapshotDecodes, variant === 'baseline' ? 1 : 0);
        assert.deepEqual(reads.map(item => item.count), [original.manifest.bytes + 88 * original.manifest.blocks]);
        assert.deepEqual(decrypts.map(item => item.count), variant === 'baseline' ? [original.manifest.bytes] : []);
        const requests = scopeQueries.filter(item => item.phase === phase);
        assert.equal(requests.at(-1).path, '/api/v1/cash-import/write-set/status');
        assert.equal(requests.at(-1).keyKind, 'other');
        assert.equal(requests.filter(item => item.method === 'POST').length, 0);
        at('replacement_cas_checkpointed');
        const after = inspect(stateDir, batch.batch_id);
        assert.equal(after.manifest.ledgerSeq, bumpVersion);
        assert.ok(after.submission.key !== originalCommand.key);
        assert.equal(after.submission.baseRejected ?? false, false);
        const request = parseExact(after.submission.request);
        assert.equal(request.base_ledger_seq, bumpVersion);
        results.push({ ...after, orderedTransactionsMatch: isDeepStrictEqual(request.changes.transactions, originalCommand.tx) });
    }
    assert.ok(isDeepStrictEqual(results[0].snapshot, results[1].snapshot), 'fresh ledger differs');
    assert.equal(results[0].submission.key === results[1].submission.key, true);
    assert.equal(results[0].submission.request === results[1].submission.request, true, 'frozen replacement differs');
    report.verified.identicalFreshSnapshot = true;
    report.verified.identicalReplacement = true;
    assert.ok(results.every(result => result.orderedTransactionsMatch), 'ordered transaction DTO mismatch');
    report.verified.orderedTransactions = originalCommand.tx.length;

    phase = 'resume-corrupt';
    const damagedDir = join(work, 'damaged');
    await cp(state, damagedDir, { recursive: true, preserveTimestamps: true });
    const peer = new DatabaseSync(join(damagedDir, 'client.sqlite'));
    const changed = peer.prepare("UPDATE client_state SET payload = zeroblob(length(payload)) " +
        "WHERE slot = (SELECT slot FROM client_state WHERE slot LIKE '%.snapshot.blocks.%' ORDER BY slot DESC LIMIT 1)").run();
    peer.close();
    assert.equal(changed.changes, 1);
    const damaged = await run(['import', 'resume', batch.batch_id, ...selected], { stateDir: damagedDir, binary: candidate });
    assert.equal(damaged.code, 'local_state_unreadable');
    assert.equal(scopeQueries.some(item => item.phase === phase && (item.method === 'POST' || item.path === '/api/v1/ledger/version')), false);
    const damagedAfter = inspect(damagedDir, batch.batch_id, false);
    assert.equal(damagedAfter.manifest.generation === original.manifest.generation, true);
    assert.equal(damagedAfter.submission.request === original.submission.request, true, 'frozen old request changed');
    report.verified.corruptionPreservedOriginalAttempt = true;

    const remote = await production('/api/v1/ledger/version');
    assert.equal((await remote.json()).ledger_seq, bumpVersion);
    const newReceipt = await production('/api/v1/cash-import/write-set/receipt', results[0].submission.key);
    assert.equal(newReceipt.status, 404);
    await newReceipt.body.cancel();
    const preserved = await production('/api/v1/cash-import/write-set/status', originalCommand.key);
    assert.equal((await preserved.json()).status, 'rejected');
    const originalPosts = scopeQueries.filter(item => item.phase === 'original' && item.method === 'POST');
    assert.deepEqual(originalPosts.map(item => item.path).sort(), ['/api/v1/accounts', '/api/v1/cash-import/write-set']);
    report.verified.originalPostCount = 1;
    report.verified.replacementPostCount = 0;
    report.verified.productionLedgerUnchangedAfterRejection = true;
} finally {
    await writeFile(join(archive, 'resume-result.json'), JSON.stringify(report, null, 2) + '\n');
    await writeFile(join(archive, 'http-boundaries.json'), JSON.stringify(scopeQueries, null, 2) + '\n');
    if (proxy) await close(proxy);
    if (server) { const done = once(server, 'exit'); if (server.kill()) await done; }
    await rm(work, { recursive: true, force: true });
}
