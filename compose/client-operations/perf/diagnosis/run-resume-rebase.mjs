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
import { ordinaryImportSources, ordinaryLedgerCsv } from '../cli-fixture.mjs';

const installed = resolve(process.env.FT_PERF_FT);
const backendBin = resolve(process.env.FT_PERF_BACKEND);
const archive = resolve(process.env.FT_PERF_ARTIFACTS);
const database = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(database.hostname, '127.0.0.1');
assert.equal(database.protocol, 'postgresql:');
assert.match(database.pathname, /^\/[a-z0-9_]+_test$/);
assert.equal(basename(dirname(installed)), '.bin');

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
let replacementCommand;
let auth;
let bumpVersion;
let interruptRefresh = false;
let challengeExecuted = false;
let proxyFailure;

function parseExact(text) {
    return JSON.parse(text, (_, value, context) => typeof value === 'number' ? { numericToken: context.source } : value);
}

async function run(args, { stateDir = state, probe, stdin } = {}) {
    const started = performance.now();
    const specific = { ...env, FT_CLI_STATE_DIR: stateDir };
    if (probe) {
        specific.NODE_OPTIONS = '--import ' + pl;
        specific.FT_RESUME_REBASE_TRACE = probe;
    }
    const child = exec(installed, [...args, '--json'], { env: specific, timeout: 150_000, maxBuffer: 24 * 1024 * 1024 });
    child.child.stdin.end(stdin);
    let outcome;
    try {
        outcome = await child;
    } catch (failure) {
        let code;
        let commitState;
        try {
            const { error } = JSON.parse(failure.stdout);
            code = error?.code;
            commitState = error?.commit_state;
        } catch {}
        return { code: code ?? 'unreadable_cli_failure', commitState, status: failure.code ?? null, ms: performance.now() - started };
    }
    return { value: JSON.parse(outcome.stdout), status: 0, ms: performance.now() - started };
}

async function requireCommand(args, options) {
    const outcome = await run(args, options);
    assert.equal(outcome.status, 0, outcome.code);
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
    const headers = { ...incoming.headers };
    if (payload) {
        delete headers['transfer-encoding'];
        headers['content-length'] = String(payload.byteLength);
    }
    const call = request({ hostname: bind, port, method: incoming.method, path: incoming.url, headers }, response => {
        outgoing.writeHead(response.statusCode, response.headers);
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
    if (phase !== 'seed') scopeQueries.push({ phase, method, path: path.replace(/\/receipt\/[^/]+\//, '/receipt/:id/'),
        monotonicNs: process.hrtime.bigint().toString(), keyKind: (phase === 'original' && writeSet && !challengeExecuted) || (originalCommand && incoming.headers['idempotency-key'] === originalCommand.key) ? 'original' :
            incoming.headers['idempotency-key'] ? 'other' : undefined });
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
    if (phase === 'resume' && writeSet) {
        if (replacementCommand) throw new Error('more than one replacement POST');
        replacementCommand = await observeCommand(incoming);
        forward(incoming, outgoing, port, replacementCommand.wire);
        replacementCommand.wire = null;
        return;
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
    const oldLedger = [ordinaryLedgerCsv()];
    const input = ordinaryImportSources();
    const fixtureHash = createHash('sha256');
    for (const [file, body] of [...oldLedger, ...input]) fixtureHash.update(file).update('\0').update(body);
    report.fixtureSha256 = fixtureHash.digest('hex');
    assert.equal(report.fixtureSha256, '9fc4a566e73be378d46ced159d27211b8108895767d98f4b07d7729fa886b3de');
    const seed = await prepareAndReview(oldLedger, account);
    assert.equal(seed.review.summary.create_posted, 3000);
    const saved = await requireCommand(['import', 'confirm', seed.batch.batch_id, '--review', seed.review.review_revision, ...selected]);
    assert.ok(saved.items_complete && saved.receipt.committed);
    assert.equal(saved.receipt.summary.created_posted, 3000);
    const { batch, review } = await prepareAndReview(input, account);
    assert.ok(isDeepStrictEqual(review.file_results.map(file => file.recognized_row_count), [300, 350, 350]));
    assert.equal(review.summary.create_posted, 985);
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
    assert.equal(originalCommand.tx.length, 985);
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

    phase = 'resume';
    const tracePath = join(archive, 'resume-trace.json');
    const outcome = await run(['import', 'resume', batch.batch_id, ...selected], { probe: tracePath });
    if (proxyFailure) throw new Error('resume proxy failed: ' + proxyFailure);
    report.statuses.resume = { code: outcome.code ?? null, commitState: outcome.commitState ?? null, status: outcome.status };
    const trace = JSON.parse(await readFile(tracePath, 'utf8'));
    const start = trace.boundaries.filter(row => row.site === 'pure_start');
    const end = trace.boundaries.filter(row => row.site === 'pure_end');
    assert.ok(start.length <= 1 && end.length === start.length);
    report.measurements.resumeMs = outcome.ms;
    report.measurements.observedResumePeakBytes = Math.max(...trace.boundaries.flatMap(row => [row.rss, row.hwm]));
    report.measurements.rebaseReached = start.length === 1;
    if (start.length) {
        const [first] = start;
        const [last] = end;
        report.measurements.pureMs = last.ms - first.ms;
        report.measurements.pureStartRssBytes = first.rss;
        report.measurements.purePeakBytes = Math.max(first.rss, first.hwm, last.rss, last.hwm);
        assert.equal(scopeQueries.filter(item => item.phase === 'resume' && item.method === 'POST' &&
            BigInt(item.monotonicNs) >= BigInt(first.monotonicNs) && BigInt(item.monotonicNs) <= BigInt(last.monotonicNs)).length, 0);
        report.verified.pureRebaseZeroPost = true;
    }
    const oldPosts = scopeQueries.filter(item => item.phase === 'original' && item.path === '/api/v1/cash-import/write-set' && item.method === 'POST');
    const resumedPosts = scopeQueries.filter(item => item.phase === 'resume' && item.path === '/api/v1/cash-import/write-set' && item.method === 'POST');
    assert.equal(oldPosts.length, 1);
    report.verified.originalPostCount = oldPosts.length;
    report.verified.resumePostCount = resumedPosts.length;
    if (outcome.status !== 0) {
        if (outcome.code === 'plan_changed') assert.equal(resumedPosts.length, 0);
        report.statuses.observed = 'product did not return a committed replacement';
    } else {
        assert.equal(start.length, 1, 'a successful replacement must have executed the real rebase');
        assert.equal(resumedPosts.length, 1);
        assert.ok(replacementCommand.key !== originalCommand.key);
        assert.equal(replacementCommand.ledgerSeq, bumpVersion);
        assert.equal(replacementCommand.rules, originalCommand.rules);
        assert.ok(isDeepStrictEqual(replacementCommand.tx, originalCommand.tx), 'full ordered transaction DTO values changed');
        const receipt = outcome.value.receipt;
        assert.ok(outcome.value.items_complete && receipt.committed && receipt.receipt_id);
        assert.equal(receipt.summary.created_posted, 985);
        assert.ok(BigInt(receipt.ledger_seq) > BigInt(replacementCommand.ledgerSeq));
        phase = 'verify_final';
        const direct = await production('/api/v1/cash-import/write-set/receipt', replacementCommand.key);
        assert.equal(direct.status, 200);
        assert.equal((await direct.json()).receipt_id, receipt.receipt_id);
        const stillAbsent = await production('/api/v1/cash-import/write-set/receipt', originalCommand.key);
        assert.equal(stillAbsent.status, 404);
        await stillAbsent.body.cancel();
        report.verified.fullOrderedTransactions = replacementCommand.tx.length;
        report.verified.uniqueReplacementReceipt = true;
        report.verified.originalKeyRemainedReceiptFree = true;
        report.verified.requestBytes = { original: originalCommand.requestBytes, replacement: replacementCommand.requestBytes };
    }
} finally {
    await writeFile(join(archive, 'resume-result.json'), JSON.stringify(report, null, 2) + '\n');
    await writeFile(join(archive, 'http-boundaries.json'), JSON.stringify(scopeQueries, null, 2) + '\n');
    if (proxy) await close(proxy);
    if (server) { const done = once(server, 'exit'); if (server.kill()) await done; }
    await rm(work, { recursive: true, force: true });
}
