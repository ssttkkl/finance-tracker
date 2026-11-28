import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

import { requestSequenceHeader } from '../client-request-clock.mjs';
import { readPageBundleHeader } from '../import-request-routes.mjs';
import { openProxy } from '../large-support.mjs';
import { openSerialRssWindows } from '../request-observation.mjs';
import { createServiceMemory } from '../service-memory.mjs';

const [backend, privateDir, artifact] = process.argv.slice(2);
const { FT_TEST_POSTGRES_URL, FT_DIAGNOSTIC_POSTGRES_CONTAINER, FT_PERF_CGROUP_PARENT } = process.env;
assert(backend && privateDir && artifact && FT_DIAGNOSTIC_POSTGRES_CONTAINER && FT_PERF_CGROUP_PARENT);
const testDb = new URL(FT_TEST_POSTGRES_URL);
assert.equal(testDb.hostname, '127.0.0.1');
assert.equal(testDb.pathname, '/cash_adjacent_snapshot_test');
const budgets = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url))).http;
const groupName = 'adjacent-snapshot';
const groupPath = join(FT_PERF_CGROUP_PARENT, groupName);
const memory = createServiceMemory(FT_PERF_CGROUP_PARENT, groupName);
const workspace = '00000000-0000-4000-8000-000000000007';
const wideWorkspace = '00000000-0000-4000-8000-00000000000a';
const sourceSection = 'cash_source_bindings';
const seedPosition = { section: sourceSection, offset: 4029, fragment_offset: 0 };
const token = randomBytes(32).toString('base64url');
const wideToken = randomBytes(32).toString('base64url');
const widePosition = { ...seedPosition, offset: 0 };
const digest = (value) => createHash('sha256').update(value).digest('hex');
const logPath = join(privateDir, 'backend.log');
const report = {
    seed: { source: 'direct synthetic committed PostgreSQL rows', original19FileState: false, transactions: 12724,
        expectedBindings: 38558, expectedDistinctCoverages: 4, startingCursor: seedPosition },
    historicalV3: [
        { offset: 4029, rows: 5051, decodedBytes: 4192493, wireBytes: 223788 },
        { offset: 9080, rows: 4987, decodedBytes: 4192083, wireBytes: 234026 },
    ],
    samples: [],
};
let server, proxy, requestNumber = 0;

function sql(input, ...parameters) {
    try {
        return execFileSync('docker', ['exec', '-i', FT_DIAGNOSTIC_POSTGRES_CONTAINER, 'psql', '-X', '-qAt',
            '-U', 'ft_performance', '-d', 'cash_adjacent_snapshot_test', '-v', 'ON_ERROR_STOP=1',
            '-v', 'VERBOSITY=verbose', ...parameters],
        { input, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'] }).trim();
    } catch (error) {
        const sqlState = /(?:ERROR|FATAL):\s+([0-9A-Z]{5}):/.exec(error.stderr)?.[1] ?? 'unknown';
        throw new Error('Dedicated PostgreSQL command failed, SQLSTATE ' + sqlState);
    }
}

function listen(socket) {
    socket.listen(0, '127.0.0.1');
    return once(socket, 'listening').then(() => socket.address().port);
}

function serviceMemoryStat() {
    const wanted = new Set(['anon', 'file', 'kernel']);
    return Object.fromEntries(readFileSync(join(groupPath, 'memory.stat'), 'utf8').trim().split('\n').flatMap((line) => {
        const [name, bytes] = line.split(' ');
        return wanted.has(name) ? [[name, Number(bytes)]] : [];
    }));
}

const enabledStages = ['database_count', 'jdbc_cursor_open', 'jdbc_cursor_next', 'dto_json_tree',
    'row_json_and_size', 'page_envelope_utf8', 'page_gzip'];

function requestPhases(sequence) {
    const prefix = 'FT_SNAPSHOT_PHASES ' + sequence + ' ';
    const line = readFileSync(logPath, 'utf8').split('\n').find((entry) => entry.startsWith(prefix));
    assert.ok(line, 'missing application timing line');
    const [duration, portalExecutes, ...parts] = line.slice(prefix.length).trim().split(' ');
    const phases = Object.fromEntries(parts.map((part) => {
        const [name, calls, ns] = part.split(/[=:]/);
        assert.ok(enabledStages.includes(name) && /^\d+$/.test(ns) && /^[1-9]\d*$/.test(calls));
        return [name, { calls: Number(calls), ms: Number(ns) / 1e6 }];
    }));
    assert.ok(enabledStages.every((stage) => phases[stage]), 'application stage missing');
    assert.equal(phases.database_count.calls, 1);
    assert.ok(/^[1-9]\d*$/.test(portalExecutes), 'no pgJDBC portal Execute messages observed');
    return { applicationMs: Number(duration) / 1e6, portalExecutes: Number(portalExecutes), phases };
}

function assertPage(page, coordinates, serverTrace, pin, widthControl) {
    assert.equal(page.workspace_id, widthControl ? wideWorkspace : workspace);
    assert.equal(page.ledger_seq, pin);
    assert.ok(page.rules_version && page.category_directory_revision);
    assert.equal(page.more_chunks?.length ?? 0, 0);
    const { position, items, next, fragment, total } = page.chunk;
    assert.deepEqual(position, coordinates);
    if (widthControl) {
        assert.equal(total, 8);
        assert.equal(items.length, 0);
        assert.ok(fragment?.total_bytes >= 5 * 1024 * 1024);
        const fragmentBytes = Buffer.from(fragment.base64, 'base64').length;
        assert.ok(fragmentBytes > 0 && fragmentBytes < fragment.total_bytes);
        assert.deepEqual(next, { ...coordinates, fragment_offset: fragmentBytes });
        assert.deepEqual(serverTrace.pageChunks, [{ section: position.section, offset: position.offset,
            fragmentOffset: 0, total, rows: 0, fragmentTotal: fragment.total_bytes, fragmentBytes }]);
        return { next, rows: 0, total, fragmentBytes, fragmentTotal: fragment.total_bytes };
    }
    assert.ok(fragment === null);
    assert.equal(total, report.seed.expectedBindings);
    assert.ok(items.length > 0);
    assert.ok(items.every((row, index) => Number(row.id) === coordinates.offset + index + 1), 'rows missing or out of order');
    assert.deepEqual(next, { ...coordinates, offset: coordinates.offset + items.length });
    assert.deepEqual(serverTrace.pageChunks, [{ section: position.section, offset: position.offset,
        fragmentOffset: 0, total, rows: items.length, fragmentTotal: 0, fragmentBytes: 0 }]);
    return { next, rows: items.length, total };
}

function statementPlans(offsets) {
    const fields = ['Node Type', 'Actual Rows', 'Actual Loops', 'Shared Hit Blocks', 'Shared Read Blocks', 'Heap Fetches', 'Plan Rows'];
    function summary(plan) {
        const selected = Object.fromEntries(fields.flatMap((field) => Object.hasOwn(plan, field) ? [[field, plan[field]]] : []));
        if (plan.Plans) selected.children = plan.Plans.map(summary);
        return selected;
    }
    const read = `select id, transaction_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key,
        identity_strength, stable_evidence_key, strategy_version, coverage, revision, created_at, updated_at
        from cash_source_bindings where workspace_id = '${workspace}' order by id`;
    const [count] = JSON.parse(sql(`explain (analyze, buffers, format json) select count(*) from (${read}) t`));
    const cursors = offsets.map((offset) => {
        const [{ Plan }] = JSON.parse(sql(`explain (format json) ${read} limit 8192 offset ${offset}`));
        return { offset, plan: summary(Plan) };
    });
    return { scope: 'separate direct SQL equivalent; cursor plans are estimates', cursors,
        count: { plan: summary(count.Plan), planningMs: count['Planning Time'], ownExecutionMs: count['Execution Time'] } };
}

try {
    const reservation = createServer();
    const backendPort = await listen(reservation);
    await new Promise((done) => reservation.close(done));
    const [bin, args] = memory.command(resolve(backend), []);
    const log = openSync(logPath, 'w', 0o600);
    try {
        server = spawn(bin, args, {
            env: { ...process.env, PORT: String(backendPort), FT_HOST: '127.0.0.1', FT_DIAGNOSTIC_ADJACENT_SNAPSHOT: '1',
                FT_DATABASE_URL: FT_TEST_POSTGRES_URL, FT_WEB_ORIGIN: 'https://127.0.0.1:5173',
                FT_SENTRY_DSN: '', FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1' },
            stdio: ['ignore', log, log],
        });
    } finally { closeSync(log); }
    const deadline = performance.now() + 60_000;
    while (!(await fetch(`http://127.0.0.1:${backendPort}/health`, { signal: AbortSignal.timeout(1000) })
        .then((response) => response.ok, () => false))) {
        assert.ok(server.exitCode === null && performance.now() < deadline, 'production backend failed to become ready');
        await delay(200);
    }

    sql(readFileSync(new URL('adjacent-snapshot-seed.sql', import.meta.url), 'utf8'), '-v', 'token_digest=' + digest(token));
    const seedFacts = sql(`select count(*), count(distinct coverage::text), min(id), max(id) from cash_source_bindings`)
        .split('|').map(Number);
    assert.deepEqual(seedFacts, [38558, 4, 1, 38558]);
    report.seed.actualBindings = seedFacts[0];
    report.seed.distinctCoverages = seedFacts[1];
    report.seed.database = sql('show server_version');
    const serviceWindows = openSerialRssWindows(() => memory.start());
    let flow;
    proxy = openProxy(readFileSync(join(privateDir, 'cert.pem')), readFileSync(join(privateDir, 'key.pem')),
        backendPort, [], () => flow);
    const origin = 'https://127.0.0.1:' + await listen(proxy);
    const authorization = 'Bearer ' + token;
    const version = await fetch(origin + '/api/v1/ledger/version?workspace_id=' + workspace, {
        headers: { authorization }, signal: AbortSignal.timeout(8_000),
    });
    assert.equal(version.status, 200);
    const pin = (await version.json()).ledger_seq;
    assert.equal(pin, '3');
    report.seed.ledgerVersion = pin;

    async function readPage(position, fetchSize, instrumentation, { expectedStatus = 200, errorCode, widthControl = false } = {}) {
        const sequence = ++requestNumber;
        const headers = { authorization: widthControl ? 'Bearer ' + wideToken : authorization, 'accept-encoding': 'gzip, identity;q=0', [readPageBundleHeader]: '1',
            [requestSequenceHeader]: String(sequence), 'x-ft-diagnostic-source-prefetch': String(fetchSize) };
        if (instrumentation) headers['x-ft-diagnostic-snapshot'] = String(sequence);
        const params = new URLSearchParams({ workspace_id: widthControl ? wideWorkspace : workspace, ledger_seq: pin,
            section: position.section,
            offset: String(position.offset) });
        flow = { id: 'adjacent', errors: [], pending: [], started: 0, concurrent: false,
            beginRss: expectedStatus === 200 ? serviceWindows : undefined };
        const baselineStat = serviceMemoryStat();
        const start = performance.now();
        const response = await fetch(origin + '/api/v1/ledger/snapshot/pages?' + params, {
            headers, signal: AbortSignal.timeout(8_000),
        });
        const body = await response.text();
        const clientMs = performance.now() - start;
        const [serverTrace] = await Promise.all(flow.pending);
        assert.deepEqual(flow.errors, []);
        assert.equal(flow.started, 1);
        assert.ok(serverTrace && serverTrace.sequence === sequence);
        assert.equal(response.status, expectedStatus);
        if (errorCode) {
            assert.equal(JSON.parse(body).error.code, errorCode);
            return { fetchSize, status: response.status, code: errorCode };
        }
        assert.equal(response.headers.get('content-encoding'), 'gzip');
        assert.equal(Buffer.byteLength(body), serverTrace.responseDecodedBytes);
        assert.equal(serverTrace.requestWireBytes, 0);
        assert.equal(serverTrace.requestDecodedBytes, 0);
        assert.ok(serverTrace.baselineServiceBytes > 0 && serverTrace.peakServiceBytes >= serverTrace.baselineServiceBytes);
        const page = assertPage(JSON.parse(body), position, serverTrace, pin, widthControl);
        const budget = budgets.routes.snapshotPage;
        const resourceChecks = {
            serverMs: serverTrace.serverMs <= budget.maxServerMs,
            servicePeak: serverTrace.peakServiceBytes <= budgets.maxPeakServiceBytes,
            serviceIncrease: serverTrace.peakServiceBytes - serverTrace.baselineServiceBytes <= budget.maxServiceIncreaseBytes,
            responseWire: serverTrace.responseWireBytes <= budget.maxResponseBytes,
            responseDecoded: serverTrace.responseDecodedBytes <= budget.maxResponseBytes,
        };
        return { next: page.next, digest: digest(body), observations: { ...serverTrace, ...page, clientMs, fetchSize,
            baselineStat, endStat: serviceMemoryStat(), resourceChecks, ...(instrumentation ? requestPhases(sequence) : {}) } };
    }

    let reference;
    async function readPair(mode, fetchSize) {
        const instrumented = mode === 'probed';
        const first = await readPage(seedPosition, fetchSize, instrumented);
        const second = await readPage(first.next, fetchSize, instrumented);
        const pageDigests = [first.digest, second.digest];
        reference ??= pageDigests;
        assert.ok(pageDigests.every((value, page) => value === reference[page]), 'pinned pages changed between samples');
        if (mode !== 'warmup') report.samples.push({ mode, fetchSize, pages: [first.observations, second.observations] });
    }
    for (const fetchSize of [1, 8]) await readPair('warmup', fetchSize);
    for (const fetchSize of [1, 8, 8, 1]) await readPair('plain', fetchSize);

    sql(readFileSync(new URL('adjacent-snapshot-wide-seed.sql', import.meta.url), 'utf8'),
        '-v', 'token_digest=' + digest(wideToken));
    report.wide = [];
    let wideDigest;
    for (const fetchSize of [1, 8]) {
        const width = await readPage(widePosition, fetchSize, false, { widthControl: true });
        wideDigest ??= width.digest;
        assert.ok(width.digest === wideDigest, 'fragment changed between fetch sizes');
        report.wide.push(width.observations);
    }

    for (const fetchSize of [8, 1]) await readPair('probed', fetchSize);
    const [probed8, probed1] = report.samples.filter(({ mode }) => mode === 'probed');
    assert.ok(probed8.pages.every((page, index) => page.portalExecutes < probed1.pages[index].portalExecutes),
        'larger JDBC window did not reduce portal Execute counts');
    const [first, second] = report.samples[0].pages;
    report.seed.comparison = [first, second].map((row, index) => {
        const historical = report.historicalV3[index];
        return { offset: row.page.offset, rows: row.rows, decodedBytes: row.responseDecodedBytes,
            wireBytes: row.responseWireBytes, gzipFraction: row.responseWireBytes / row.responseDecodedBytes,
            historicalGzipFraction: historical.wireBytes / historical.decodedBytes };
    });
    report.queryPlans = statementPlans([first.page.offset, second.page.offset]);

    sql(`update workspaces set ledger_seq = ledger_seq + 1 where id = '${workspace}'`);
    report.changedVersion = [];
    for (const fetchSize of [1, 8]) report.changedVersion.push(
        await readPage(first.next, fetchSize, false, { expectedStatus: 409, errorCode: 'read_page_changed' }));
    sql(`delete from workspace_memberships where workspace_id = '${workspace}'`);
    report.revokedWorkspace = [];
    for (const fetchSize of [1, 8]) report.revokedWorkspace.push(
        await readPage(first.next, fetchSize, false, { expectedStatus: 403, errorCode: 'workspace_forbidden' }));
    const normalPages = report.samples.filter(({ mode }) => mode === 'plain').flatMap(({ pages }) => pages);
    if ([...normalPages, ...report.wide].some(({ resourceChecks }) => Object.values(resourceChecks).includes(false))) {
        process.exitCode = 1;
    }
} finally {
    writeFileSync(artifact, JSON.stringify(report, null, 2) + '\n');
    proxy?.closeAllConnections();
    if (proxy) await new Promise((done) => proxy.close(done));
    if (server && server.exitCode === null && server.signalCode === null) {
        const exited = once(server, 'exit');
        server.kill('SIGTERM');
        await exited;
    }
    memory.remove();
}
