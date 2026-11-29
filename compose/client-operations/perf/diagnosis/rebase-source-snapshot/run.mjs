import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { cp, mkdtemp, rm, writeFile, readFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { DatabaseSync } from 'node:sqlite';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { gunzipSync } from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { ordinaryImportSources } from '../../cli-fixture.mjs';
import { forwardedLoopbackHeaders } from '../../loopback-headers.mjs';
import { openStore } from '../../../../cli/npm/lib/host.mjs';

const installed = resolve(process.env.FT_PERF_BASELINE);
const backendBin = resolve(process.env.FT_PERF_BACKEND);
const archive = resolve(process.env.FT_PERF_ARTIFACTS);
const database = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(database.hostname, '127.0.0.1');
assert.equal(database.protocol, 'postgresql:');
assert.equal(database.pathname, '/ft_rebase_source_test');
assert.equal(basename(dirname(installed)), '.bin');

const work = await mkdtemp(join(tmpdir(), 'ft-resume-rebase-'));
const state = join(work, 'state');
const controlState = join(work, 'separate-account-change');
const bind = '127.0.0.1';
const childEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('FT_') && key !== 'NODE_OPTIONS'));
const env = { ...childEnv, FT_CLI_STORAGE_KEY: randomBytes(32).toString('base64'), FT_CLI_STATE_DIR: state };
const exec = promisify(execFile);
const scopeQueries = [];
const report = { statuses: {}, verified: {}, observed: {}, measurements: {} };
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
let replacement;
let activeArm;
let faultAtPage;
let pageNumber = 0;
let clientWriteProbe = false;
let writableProbes = 0;

function parseExact(text) {
    return JSON.parse(text, (_, value, context) => typeof value === 'number' ? { numericToken: context.source } : value);
}

async function run(args, { stateDir = state, capture, hostedTrace, staged, stdin, binary = installed } = {}) {
    const started = performance.now();
    const specific = { ...env, FT_CLI_STATE_DIR: stateDir };
    if (staged) specific.FT_DIAGNOSTIC_REBASE_BINDINGS = staged;
    if (hostedTrace) specific.FT_DIAGNOSTIC_CASH_PHASES = hostedTrace;
    const command = capture ? '/usr/bin/time' : binary;
    const options = capture ? ['-f', '%M', '-o', capture, binary, ...args, '--json'] : [...args, '--json'];
    const child = exec(command, options, { env: specific, timeout: 90_000, maxBuffer: 24 * 1024 * 1024 });
    child.child.stdin.end(stdin);
    let outcome;
    let error;
    try { outcome = await child; } catch (failure) { error = failure; }
    const ms = performance.now() - started;
    const rss = capture ? Number((await readFile(capture, 'utf8')).trim().split('\n').at(-1)) * 1024 : null;
    if (error) {
        let code;
        let commitState;
        let httpStatus;
        try {
            const result = JSON.parse(error.stdout).error;
            code = result?.code;
            commitState = result?.commit_state;
            httpStatus = result?.status;
        } catch {}
        return { code: code ?? 'unreadable_cli_failure', commitState, status: error.code ?? null, httpStatus, ms, rss };
    }
    return { value: JSON.parse(outcome.stdout), status: 0, ms, rss };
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
        rules: exact.rules_version, requestBytes: wire.byteLength,
        commandHash: createHash('sha256').update(body).digest('hex'), bindings: exact.changes.source_bindings.length };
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
    outgoing.once('finish', () => {
        event.status = outgoing.statusCode;
        event.wallMs = Number(process.hrtime.bigint() - BigInt(event.monotonicNs)) / 1e6;
    });
    if (phase.startsWith('resume-') && path === '/api/v1/ledger/snapshot/pages') {
        pageNumber++;
        if (clientWriteProbe && pageNumber === 2) {
            const peer = new DatabaseSync(join(activeArm, 'client.sqlite'));
            try { peer.exec('BEGIN IMMEDIATE; ROLLBACK'); writableProbes++; }
            finally { peer.close(); }
        }
        if (pageNumber === 2 && faultAtPage) {
            const forbidden = faultAtPage === 'forbidden';
            outgoing.writeHead(forbidden ? 403 : 200, { 'content-type': 'application/json' });
            outgoing.end(forbidden ? JSON.stringify({ error: { code: 'workspace_forbidden' } }) :
                '{"workspace_id":"invalid-second-page"}');
            return;
        }
        const query = new URL(incoming.url, serverOrigin).searchParams;
        event.cursor = { section: query.get('section') ?? 'accounts',
            offset: Number(query.get('offset')), fragmentOffset: Number(query.get('fragment_offset')) };
        const pin = query.get('ledger_seq');
        assert.equal(incoming.headers['x-ft-read-page-bundle'], '1');
        assert.equal(pin, event.cursor.section === 'accounts' && event.cursor.offset === 0 ? null : bumpVersion);
        assert.equal(query.get('workspace_id'), workspace);
    }
    outgoing.once('close', () => { if (event.status === undefined) event.disconnected = true; });
    if (interruptRefresh && path === '/api/v1/ledger/version') {
        report.observed.interruptedDuringRefresh = true;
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
    if (phase.startsWith('resume-') && writeSet) {
        assert.equal(replacement, undefined, 'expected one replacement attempt');
        replacement = await observeCommand(incoming);
        assert.notEqual(replacement.key, originalCommand.key);
        assert.equal(replacement.ledgerSeq, bumpVersion);
        // This request is complete and generated by the real resume path. Do not send or mutate it.
        outgoing.writeHead(503, { 'content-type': 'application/json' });
        outgoing.end(JSON.stringify({ error: { code: 'diagnostic_replacement_observed' } }));
        return;
    }
    if (phase.startsWith('resume-')) assert.equal(method, 'GET');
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

function assertNotBaseRejected(submission) {
    if (Object.hasOwn(submission, 'baseRejected')) assert.equal(submission.baseRejected, false);
}

function inspect(stateDir, batchId, readSnapshot = true) {
    process.env.FT_CLI_STATE_DIR = stateDir;
    process.env.FT_CLI_STORAGE_KEY = env.FT_CLI_STORAGE_KEY;
    const store = openStore(env.FT_CLI_SERVER, false);
    assert.ok(!store.error);
    try {
        const slot = store.workspaceSlot(auth.slice('Bearer '.length), 'rebase-probe@example.test', workspace);
        const batch = JSON.parse(store.read(slot + '.import.' + batchId) ?? 'null');
        const manifest = store.readLedgerManifest(slot);
        if (manifest === null) return { manifest: null, submission: batch?.submission ?? null };
        const plaintext = readSnapshot ? store.readLedgerSnapshot(slot, manifest) : '';
        const snapshot = readSnapshot ? parseExact(plaintext).ledger.snapshot : null;
        const snapshotStart = plaintext.indexOf('"snapshot":') + '"snapshot":'.length;
        const snapshotEnd = plaintext.lastIndexOf(',"synced_at":');
        if (readSnapshot) assert.ok(snapshotStart > '"snapshot":'.length && snapshotEnd > snapshotStart);
        const snapshotDigest = readSnapshot ? createHash('sha256').update(plaintext.slice(snapshotStart, snapshotEnd)).digest('hex') : null;
        const prior = JSON.parse(batch.review ?? 'null');
        return { submission: batch.submission, manifest, snapshot, snapshotDigest, conclusion: prior?.conclusion ?? null };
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
    await exec('psql', ['-X', '--dbname', database.toString(), '-v', 'ON_ERROR_STOP=1',
        '-v', 'workspace_id=' + workspace, '-v', 'account_id=' + account.account_id,
        '-f', fileURLToPath(new URL('./seed.sql', import.meta.url))]);
    const [entryName, entryBody] = reduced(ordinaryImportSources()[0], [0, 1]);
    const input = [[entryName, entryBody.replace('2026-06-01 10:00:00', '2026-01-01 10:00:00')
        .replaceAll('2000000000000', '1000000000000')]];
    const fixtureHash = createHash('sha256');
    fixtureHash.update(await readFile(new URL('./seed.sql', import.meta.url)));
    for (const [file, body] of input) fixtureHash.update(file).update('\0').update(body);
    report.fixtureSha256 = fixtureHash.digest('hex');
    const { batch, review } = await prepareAndReview(input, account);
    assert.equal(review.summary.create_posted, 1);
    await cp(state, controlState, { recursive: true, preserveTimestamps: true });
    phase = 'original';
    const submitted = await run(['import', 'confirm', batch.batch_id, '--review', review.review_revision, ...selected]);
    report.statuses.original = { code: submitted.code, commitState: submitted.commitState, status: submitted.status };
    if (proxyFailure) throw new Error('original proxy failed: ' + proxyFailure);
    assert.equal(submitted.code, 'ledger_base_changed');
    assert.equal(submitted.commitState, 'not_committed');
    assert.equal(report.observed.interruptedDuringRefresh, true);
    assert.ok(originalCommand.tx.length >= 1);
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

    report.verified.trueRejectedAttempt = true;
    report.measurements.originalRequestBytes = Buffer.byteLength(original.submission.request, 'utf8');
    report.measurements.originalTransactionCount = originalCommand.tx.length;
    assert.match(original.conclusion, /^[a-f0-9]{64}$/);
    let baselineSnapshot;
    let baselineRequest;
    let observedCoverage;
    for (const [variant, staged, faults, observed] of [
        ['baseline-a', null, null, false], ['group-a', '1', null, false], ['rows-a', 'row', null, false],
        ['rows-b', 'row', null, false], ['group-b', '1', null, false], ['baseline-b', null, null, false],
        ['group-observed', '1', null, true], ['rows-observed', 'row', null, true],
        ['rows-malformed', 'row', 'malformed', false], ['rows-forbidden', 'row', 'forbidden', false],
    ]) {
        phase = 'resume-' + variant;
        replacement = undefined;
        pageNumber = 0;
        clientWriteProbe = staged && (observed || faults != null);
        faultAtPage = faults;
        activeArm = join(work, variant);
        await cp(state, activeArm, { recursive: true, preserveTimestamps: true });
        const trace = observed ? join(archive, variant + '-host-trace.jsonl') : null;
        const outcome = await run(['import', 'resume', batch.batch_id, ...selected], {
            stateDir: activeArm, capture: join(work, variant + '.rss'), hostedTrace: trace, staged,
        });
        report.statuses[variant] = { code: outcome.code, commitState: outcome.commitState, status: outcome.status };
        assert.ok(!proxyFailure, 'resume proxy failed');
        assert.ok(Number.isSafeInteger(outcome.rss) && outcome.rss > 0);
        const requests = scopeQueries.filter(item => item.phase === phase);
        const rebuilt = inspect(activeArm, batch.batch_id, !faults);
        report.measurements[variant] = {
            wallMs: outcome.ms, peakRss: outcome.rss, pageCount: pageNumber,
            pageWallMs: requests.filter(item => item.path === '/api/v1/ledger/snapshot/pages').map(item => item.wallMs),
            proxyReplacementPosts: requests.filter(item => item.method === 'POST').length,
            forwardedReplacementPosts: 0,
            persistedVersionAdvanced: rebuilt.manifest?.ledgerSeq === bumpVersion,
        };
        assert.ok(pageNumber >= 2, 'fixture must have pagination after staging has started');
        if (faults) {
            assert.equal(replacement, undefined);
            assert.equal(report.measurements[variant].proxyReplacementPosts, 0);
            if (faults === 'forbidden') {
                assert.equal(outcome.code, 'workspace_forbidden');
                assert.equal(rebuilt.manifest, null);
                assert.equal(rebuilt.submission, null);
                report.verified.forbiddenClearedWorkspace = true;
            } else {
                assert.equal(outcome.code, 'protocol_error');
                assert.deepEqual(rebuilt.manifest, original.manifest);
                assert.deepEqual(rebuilt.submission, original.submission);
                report.verified.malformedKeptOld = true;
            }
            continue;
        }
        assert.equal(outcome.code, 'result_unknown');
        assert.ok(replacement, 'resume must reach the real revised write-set');
        assert.ok(requests.some(item => item.keyKind === 'original' && item.path.includes('/receipt')));
        assert.equal(report.measurements[variant].proxyReplacementPosts, 1);
        assert.equal(rebuilt.manifest.ledgerSeq, bumpVersion);
        assert.equal(rebuilt.snapshot.facts.cash_source_bindings.length, 768);
        assert.equal(rebuilt.conclusion, original.conclusion);
        assert.equal(rebuilt.submission.key, replacement.key);
        assertNotBaseRejected(rebuilt.submission);
        assert.ok(replacement.tx.length >= 1 && replacement.bindings >= 1);
        report.measurements[variant].authorityBytes = rebuilt.manifest.bytes;
        report.measurements[variant].replacementBytes = replacement.requestBytes;
        report.measurements[variant].replacementRows = replacement.tx.length;
        report.measurements[variant].replacementBindings = replacement.bindings;
        if (baselineSnapshot == null) {
            assert.equal(staged, null);
            baselineSnapshot = rebuilt.snapshotDigest;
            baselineRequest = replacement.commandHash;
        } else {
            assert.equal(rebuilt.snapshotDigest, baselineSnapshot);
            assert.equal(replacement.commandHash, baselineRequest);
        }
        if (observed) {
            const stages = (await readFile(trace, 'utf8')).trim().split('\n').map(JSON.parse);
            const counts = phase => stages.filter(value => value.phase === phase).map(value => value.count);
            const sum = values => values.reduce((total, n) => total + n, 0);
            const logical = counts('ledger_snapshot_range_decrypted');
            const requested = counts('ledger_binding_coverage_requested');
            const coverages = counts('ledger_binding_coverage_bytes');
            const groups = requested.map(position => Math.floor(position / 64));
            const switches = groups.filter((group, index) => index === 0 || group !== groups[index - 1]);
            const single = new Map();
            assert.equal(requested.length, coverages.length);
            assert.ok(requested.length > 0 && logical.length > 0);
            for (const [i, position] of requested.entries()) {
                if (single.has(position)) assert.equal(single.get(position), coverages[i]);
                single.set(position, coverages[i]);
            }
            const physical = counts('ledger_snapshot_range_blocks');
            const firstBlock = counts('ledger_snapshot_range_first_block');
            const distinctBlocks = new Set();
            for (const [index, count] of physical.entries()) {
                for (let offset = 0; offset < count; offset++) distinctBlocks.add(firstBlock[index] + offset);
            }
            const clearBytes = counts('ledger_snapshot_range_plaintext');
            const cipherBytes = counts('ledger_snapshot_range_ciphertext');
            assert.equal(physical.length, logical.length);
            assert.equal(firstBlock.length, logical.length);
            assert.equal(clearBytes.length, logical.length);
            assert.equal(cipherBytes.length, logical.length);
            assert.equal(sum(cipherBytes), sum(clearBytes) + 88 * sum(physical));
            assert.ok(sum(clearBytes) >= sum(logical));
            assert.equal(counts('ledger_snapshot_verified').length, 2);
            const decoded = sum(counts('ledger_binding_dto_decoded'));
            if (staged === '1') {
                assert.equal(logical.length, switches.length);
                assert.equal(decoded, 64 * switches.length);
            } else {
                assert.equal(logical.length, decoded);
                assert.equal(decoded, requested.filter((row, i) => i === 0 || row !== requested[i - 1]).length);
            }
            if (observedCoverage == null) observedCoverage = { requested, coverages };
            else assert.deepEqual({ requested, coverages }, observedCoverage);
            Object.assign(report.measurements[variant], {
                coverageCalls: requested.length, uniqueOrdinals: single.size,
                uniqueGroups: new Set(groups).size, groupSwitches: switches.length - 1,
                repeatedGroups: switches.length - new Set(switches).size,
                ordinalSequence: requested, groupSequence: switches, cumulativeCoverageBytes: sum(coverages),
                uniqueCoverageBytes: sum([...single.values()]), rangeReads: logical.length,
                rangeBytes: sum(logical), wholeBlocksDecrypted: sum(physical), distinctBlocksDecrypted: distinctBlocks.size,
                wholeBlockPlaintextBytes: sum(clearBytes), rangeCiphertextBytes: sum(cipherBytes),
                completeCiphertextAuthenticationBytes: counts('ledger_snapshot_verified'),
                decodedBindingRows: decoded,
            });
        }
    }
    assert.equal(writableProbes, 4);
    phase = 'verify_end';
    const endVersion = await production('/api/v1/ledger/version');
    assert.equal((await endVersion.json()).ledger_seq, bumpVersion);
    const endStatus = await production('/api/v1/cash-import/write-set/status', originalCommand.key);
    assert.equal((await endStatus.json()).status, 'rejected');
    const absent = await production('/api/v1/cash-import/write-set/receipt', originalCommand.key);
    assert.equal(absent.status, 404);
    await absent.body.cancel();
    Object.assign(report.verified, { sameCanonicalCache: true, identicalReplacement: true,
        sameConfirmedConclusion: true, validScopedRead: true, zeroForwardedReplacementPosts: true,
        originalStillRejectedAndNoReceipt: true });

} finally {
    await writeFile(join(archive, 'resume-result.json'), JSON.stringify(report, null, 2) + '\n');
    await writeFile(join(archive, 'http-boundaries.json'), JSON.stringify(scopeQueries, null, 2) + '\n');
    if (proxy) await close(proxy);
    if (server) { const done = once(server, 'exit'); if (server.kill()) await done; }
    await rm(work, { recursive: true, force: true });
}
