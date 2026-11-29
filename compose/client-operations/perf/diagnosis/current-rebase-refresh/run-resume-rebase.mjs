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
import { ordinaryImportSources } from '../../cli-fixture.mjs';
import { forwardedLoopbackHeaders } from '../../loopback-headers.mjs';
import { openStore } from '../../../../cli/npm/lib/host.mjs';

const installed = resolve(process.env.FT_PERF_BASELINE);
const backendBin = resolve(process.env.FT_PERF_BACKEND);
const archive = resolve(process.env.FT_PERF_ARTIFACTS);
const database = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(database.hostname, '127.0.0.1');
assert.equal(database.protocol, 'postgresql:');
assert.equal(database.pathname, '/ft_refresh_page_target_test');
assert.equal(basename(dirname(installed)), '.bin');

const work = await mkdtemp(join(tmpdir(), 'ft-resume-rebase-'));
const state = join(work, 'state');
const controlState = join(work, 'separate-account-change');
const targetFile = join(work, 'page-target');
const factsTrace = join(work, 'page-facts.csv');
await writeFile(targetFile, '4', { mode: 0o600 });
await writeFile(factsTrace, '', { mode: 0o600 });
async function pageFacts() {
    return (await readFile(factsTrace, 'utf8')).trim().split('\n').filter(Boolean).map(line => {
        const [target, bytes, rows, fragments] = line.split(',').map(Number);
        return {target, bytes, rows, fragments};
    });
}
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
    outgoing.once('finish', () => {
        event.status = outgoing.statusCode;
        event.wallMs = Number(process.hrtime.bigint() - BigInt(event.monotonicNs)) / 1e6;
    });
    if (phase.startsWith('resume-') && path === '/api/v1/ledger/snapshot/pages') {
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
        if (path.startsWith('/api/v1/cash-import/write-set/receipt')) {
            throw new Error('the diagnostic passed the permitted refresh boundary');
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
        FT_SNAPSHOT_TARGET_DIAGNOSTIC_FILE: targetFile, FT_SNAPSHOT_FACTS_DIAGNOSTIC_FILE: factsTrace,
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
        const plaintext = readSnapshot ? store.readLedgerSnapshot(slot, manifest) : '';
        const snapshot = readSnapshot ? parseExact(plaintext).ledger.snapshot : null;
        const snapshotStart = plaintext.indexOf('"snapshot":') + '"snapshot":'.length;
        const snapshotEnd = plaintext.lastIndexOf(',"synced_at":');
        if (readSnapshot) assert.ok(snapshotStart > '"snapshot":'.length && snapshotEnd > snapshotStart);
        const snapshotDigest = readSnapshot ? createHash('sha256').update(plaintext.slice(snapshotStart, snapshotEnd)).digest('hex') : null;
        return { submission: batch.submission, manifest, snapshot, snapshotDigest };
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
    const [entryName, entryBody] = reduced(ordinaryImportSources()[0], [0]);
    const input = [[entryName, entryBody.replace('2026-06-01 10:00:00', '2026-06-01 10:17:00')]];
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
    assert.equal(report.verified.interruptedAfterOriginalRejection, true);
    assert.equal(originalCommand.tx.length, 1);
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
    let legacySnapshot = null;
    let legacySnapshotDigest;
    let expectedFactBytes;
    const sections = ['accounts','account_aliases','statement_account_mappings','cash_categories','cash_transactions',
        'cash_transaction_components','cash_source_bindings','cash_source_empty_pages','transaction_relations',
        'cash_relation_candidates','cash_transaction_issues','cash_issue_candidates','cash_entries','cash_entry_members',
        'cash_investment_funding_relations'];
    for (const [variant, targetMiB] of [['4mib-1', 4], ['1mib-1', 1], ['1mib-2', 1], ['4mib-2', 4]]) {
        phase = 'resume-' + variant;
        await writeFile(targetFile, String(targetMiB));
        const priorFactCount = (await pageFacts()).length;
        const arm = join(work, variant);
        await cp(state, arm, { recursive: true, preserveTimestamps: true });
        const tracePath = join(archive, variant + '-process.json');
        const hostPhases = join(archive, variant + '-host.jsonl');
        const outcome = await run(['import', 'resume', batch.batch_id, ...selected], { stateDir: arm, probe: tracePath, hostPhases });
        assert.ok(!proxyFailure, 'resume proxy failed');
        assert.equal(outcome.code, 'diagnostic_refresh_complete');
        assert.equal(outcome.commitState, 'not_committed');
        const { boundaries } = JSON.parse(await readFile(tracePath, 'utf8'));
        const phaseReads = (await readFile(hostPhases, 'utf8')).trim().split('\n').map(JSON.parse);
        const at = site => {
            const found = boundaries.filter(item => item.site === site);
            assert.equal(found.length, 1, site);
            return found[0];
        };
        const start = at('rejected_base_refresh_start');
        const end = at('local_commit_finished');
        const decoded = at('fresh_snapshot_decoded');
        const requests = scopeQueries.filter(item => item.phase === phase);
        const pages = requests.filter(item => item.path === '/api/v1/ledger/snapshot/pages');
        const payloads = boundaries.filter(item => item.site === 'page_body');
        const assembled = boundaries.filter(item => item.site.startsWith('page_appended:'));
        assert.ok(pages.length > 0 && pages.every(item => item.status === 200));
        assert.equal(pages.length, payloads.length);
        assert.equal(payloads.length, assembled.length);
        assert.ok(requests.every(item => item.method === 'GET'));
        assert.equal(requests.filter(item => item.keyKind === 'other').length, 0);
        assert.equal(requests.at(-1).path, '/api/v1/ledger/snapshot/pages');
        const rebuilt = inspect(arm, batch.batch_id);
        const direct = boundaries.filter(item => item.site.startsWith('snapshot_direct_rows:'));
        const fallback = boundaries.filter(item => item.site.startsWith('snapshot_direct_fallback:'));
        assert.equal(direct.length, pages.length);
        assert.equal(fallback.length, 0);
        const factPages = (await pageFacts()).slice(priorFactCount);
        assert.equal(factPages.length, pages.length);
        assert.ok(factPages.every(page => page.target === targetMiB * 1024 * 1024 && page.fragments === 0));
        const factBytes = factPages.reduce((total, page) => total + page.bytes, 0);
        assert.equal(factPages.reduce((total, page) => total + page.rows, 0), 21002);
        let position = -1;
        let offset = -1;
        for (const page of pages) {
            const current = sections.indexOf(page.cursor.section);
            assert.ok(current >= 0 && (current > position || (current === position && page.cursor.offset > offset)));
            assert.equal(page.cursor.fragmentOffset, 0);
            position = current;
            offset = page.cursor.offset;
        }
        const entering = boundaries.filter(item => item.site.startsWith('page_request:'));
        assert.equal(entering.length, pages.length);
        for (const [i, page] of pages.entries()) {
            assert.equal(entering[i].site, 'page_request:' + page.cursor.section + ':' + page.cursor.offset);
        }
        assert.equal(rebuilt.manifest.ledgerSeq, bumpVersion);
        assert.notEqual(rebuilt.manifest.generation, original.manifest.generation);
        assert.deepEqual(rebuilt.submission, original.submission);
        const factCounts = Object.fromEntries(Object.entries(rebuilt.snapshot.facts)
            .filter(([, value]) => Array.isArray(value)).map(([collection, rows]) => [collection, rows.length]));
        for (const section of ['cash_transactions', 'cash_transaction_components', 'cash_entries', 'cash_entry_members'])
            assert.equal(factCounts[section], 3000, section);
        assert.equal(factCounts.cash_source_bindings, 9000);
        const verified = phaseReads.filter(item => item.phase === 'ledger_snapshot_verified');
        assert.deepEqual(verified.map(item => item.count), [original.manifest.bytes + 88 * original.manifest.blocks]);
        const oldDecodes = boundaries.filter(item => item.site === 'old_snapshot_cache_decoded');
        assert.equal(oldDecodes.length, 0);
        assert.equal(phaseReads.filter(item => item.phase === 'ledger_snapshot_decrypted').length, 0);
        assert.equal(boundaries.filter(item => item.site.startsWith('pure_')).length, 0);
        const limit = 256 * 1024 * 1024;
        const preceding = boundaries.findIndex(item => item.rss > limit || item.hwm > limit);
        Object.assign(report.verified, { originalAttemptPreserved: true, oldChunksAuthenticated: true,
            newLedgerPublished: true, zeroResumePosts: true, noRecalculation: true, originalReceiptAbsent: true });
        report.measurements[variant] = { targetMiB, factBytes, decodedBytesByPage: payloads.map(item => item.bytes),
            gets: requests.length, getWallMs: pages.map(item => item.wallMs),
            readAndDecodeMs: assembled.reduce((sum, item, i) => sum + item.ms - entering[i].ms, 0),
            refreshMs: end.ms - start.ms, refreshStartRss: start.rss,
            decodedRss: decoded.rss, beforeCommitRss: at('local_commit_start').rss, publishedRss: end.rss, peakRss: Math.max(...boundaries.map(item => Math.max(item.rss, item.hwm))),
            oldDtoDecodes: oldDecodes.length, firstOverLimit: preceding < 0 ? null : boundaries[preceding].site,
            preceding: preceding > 0 ? boundaries[preceding - 1].site : null, facts: factCounts, pages: pages.length,
            decodedBytes: payloads.reduce((acc, item) => acc + item.bytes, 0), oldCipherBytes: verified[0].count,
            oldPlainBytes: original.manifest.bytes, newPlainBytes: rebuilt.manifest.bytes, newBlocks: rebuilt.manifest.blocks, directPageCount: direct.length, fallbackPageCount: fallback.length,
            activeDecodedRows: direct.reduce((total, row) => total + Number(row.site.split(':').at(-1)), 0) };
        if (legacySnapshot === null) {
            legacySnapshot = rebuilt.snapshot;
            legacySnapshotDigest = rebuilt.snapshotDigest;
            expectedFactBytes = factBytes;
        } else {
            assert.ok(isDeepStrictEqual(legacySnapshot, rebuilt.snapshot), 'published snapshot values differ');
            assert.equal(rebuilt.snapshotDigest, legacySnapshotDigest, 'stored snapshot bytes differ');
            assert.equal(expectedFactBytes, factBytes, 'canonical fact bytes differ');
            report.verified.identicalPublishedSnapshot = true;
        }
    }
    const wide = Object.values(report.measurements).filter(sample => sample?.targetMiB === 4);
    const narrow = Object.values(report.measurements).filter(sample => sample?.targetMiB === 1);
    assert.equal(wide.length, 2);
    assert.equal(narrow.length, 2);
    assert.ok(Math.max(...wide.map(sample => sample.pages)) < Math.min(...narrow.map(sample => sample.pages)));
    assert.ok(Math.max(...narrow.flatMap(sample => sample.decodedBytesByPage)) < Math.min(...wide.map(sample => Math.max(...sample.decodedBytesByPage))));
    phase = 'verify_end';
    const endVersion = await production('/api/v1/ledger/version');
    assert.equal((await endVersion.json()).ledger_seq, bumpVersion);
    const endStatus = await production('/api/v1/cash-import/write-set/status', originalCommand.key);
    assert.equal((await endStatus.json()).status, 'rejected');
    assert.equal((await production('/api/v1/cash-import/write-set/receipt', originalCommand.key)).status, 404);

} finally {
    await writeFile(join(archive, 'resume-result.json'), JSON.stringify(report, null, 2) + '\n');
    await writeFile(join(archive, 'http-boundaries.json'), JSON.stringify(scopeQueries, null, 2) + '\n');
    if (proxy) await close(proxy);
    if (server) { const done = once(server, 'exit'); if (server.kill()) await done; }
    await rm(work, { recursive: true, force: true });
}
