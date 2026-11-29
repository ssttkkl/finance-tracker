import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync, readFileSync, readSync, writeFileSync, writeSync } from 'node:fs';
import { createServer } from 'node:net';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

import { requestSequenceHeader } from '../client-request-clock.mjs';
import { readPageBundleHeader } from '../import-request-routes.mjs';
import { openProxy } from '../large-support.mjs';
import { openSerialRssWindows } from '../request-observation.mjs';
import { createServiceMemory } from '../service-memory.mjs';

const [backend, privateDir, artifact] = process.argv.slice(2);
const { FT_TEST_POSTGRES_URL, FT_DIAGNOSTIC_POSTGRES_CONTAINER, FT_PERF_CGROUP_PARENT, FT_DIAGNOSTIC_PG_GROUP } = process.env;
assert(backend && privateDir && artifact && FT_DIAGNOSTIC_POSTGRES_CONTAINER && FT_PERF_CGROUP_PARENT && FT_DIAGNOSTIC_PG_GROUP);
const testDb = new URL(FT_TEST_POSTGRES_URL);
assert.equal(testDb.hostname, '127.0.0.1');
assert.equal(testDb.pathname, '/cash_transaction_snapshot_test');
const budgets = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url))).http;
const groupName = 'adjacent-snapshot';
const groupPath = join(FT_PERF_CGROUP_PARENT, groupName);
const memory = createServiceMemory(FT_PERF_CGROUP_PARENT, groupName);
const workspace = '00000000-0000-4000-8000-000000000007';
const transactionSection = 'cash_transactions';
const transactionCount = 12724;
const totals = {accounts: 2, account_aliases: 0, statement_account_mappings: 7,
    cash_transaction_components: transactionCount,
    cash_categories: 0, cash_transactions: transactionCount};
const token = randomBytes(32).toString('base64url');
const digest = (value) => createHash('sha256').update(value).digest('hex');
const logPath = join(privateDir, 'backend.log');
const report = {
    seed: { source: 'direct synthetic committed PostgreSQL rows', original19FileState: false, transactions: transactionCount },
    historical: { run: 46315307579, version: '3', transactionOffsets: [0, 3151, 6365, 9574] },
    samples: [],
};
let server, proxy, requestNumber = 0;

function sql(input, ...parameters) {
    try {
        return execFileSync('docker', ['exec', '-i', FT_DIAGNOSTIC_POSTGRES_CONTAINER, 'psql', '-X', '-qAt',
            '-U', 'ft_performance', '-d', 'cash_transaction_snapshot_test', '-v', 'ON_ERROR_STOP=1',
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

function requestMemory() {
    const liveRss = (group) => {
        const pids = readFileSync(join(group, 'cgroup.procs'), 'utf8').trim().split('\n');
        return pids.reduce((sum, pid) => {
            try {
                const match = /^VmRSS:\s+(\d+) kB$/m.exec(readFileSync('/proc/' + pid + '/status', 'utf8'));
                return sum + (match ? Number(match[1]) * 1024 : 0);
            } catch (error) {
                if (error.code !== 'ENOENT' && error.code !== 'ESRCH' && error.code !== 'EACCES') throw error;
                return sum;
            }
        }, 0);
    };
    const pgPeak = openSync(join(FT_DIAGNOSTIC_PG_GROUP, 'memory.peak'), 'r+');
    writeSync(pgPeak, 'reset');
    const pgBaselineBytes = Number(readFileSync(join(FT_DIAGNOSTIC_PG_GROUP, 'memory.current'), 'utf8'));
    const counts = { pgRssBytes: 0, ktorRssBytes: 0, sampled: 0 };
    const sample = () => {
        counts.pgRssBytes = Math.max(counts.pgRssBytes, liveRss(FT_DIAGNOSTIC_PG_GROUP));
        counts.ktorRssBytes = Math.max(counts.ktorRssBytes, liveRss(groupPath));
        counts.sampled++;
    };
    sample();
    const timer = setInterval(sample, 20);
    return () => {
        clearInterval(timer);
        try {
            sample();
            const data = Buffer.alloc(64);
            const length = readSync(pgPeak, data, 0, data.length, 0);
            return { pgBaselineBytes, pgPeakBytes: Number(data.subarray(0, length).toString().trim()), ...counts };
        } finally { closeSync(pgPeak); }
    };
}

function prefetchDecision(sequence) {
    const prefix = 'FT_SNAPSHOT_PREFETCH ' + sequence + ' ';
    const line = readFileSync(logPath, 'utf8').split('\n').find((entry) => entry.startsWith(prefix));
    assert.ok(line, 'missing prefetch decision');
    const fields = line.slice(prefix.length).trim().split(' ');
    assert.equal(fields.length, 6);
    assert.match(fields[0], /^(1|16)$/);
    assert.ok(fields.slice(1).every(field => /^\d+$/.test(field)));
    const [selected, ...milliseconds] = fields.map(Number);
    const [preflightMs, countSqlMs, preflightSqlMs, cursorOpenMs, cursorNextMs] = milliseconds.map(ns => ns / 1e6);
    return { selected, preflightMs, countSqlMs, preflightSqlMs, cursorOpenMs, cursorNextMs };
}

function assertPage(page, coordinates, serverTrace, pin) {
    assert.equal(page.workspace_id, workspace);
    assert.equal(page.ledger_seq, pin);
    assert.ok(page.rules_version && page.category_directory_revision);
    const chunks = [page.chunk, ...(page.more_chunks ?? [])];
    assert.deepEqual(chunks[0].position, coordinates ?? {section: 'accounts', offset: 0, fragment_offset: 0});
    const summary = chunks.map(({position, total, items, fragment, next}, index) => {
        assert.equal(total, totals[position.section] ?? 0);
        if (position.section === transactionSection) {
            assert.ok(items.every((row, i) => Number(row.id) === position.offset + i + 1), 'transactions missing or out of order');
            for (const row of items) {
                const id = Number(row.id);
                assert.equal(row.amount, '-10.120000000000000001');
                assert.equal(row.currency, 'CNY');
                assert.equal(row.deleted_at, null);
                if (id === transactionCount) {
                    assert.equal(row.source_payload, null);
                    assert.equal(row.relation_metadata, null);
                    assert.equal(row.manual_overrides, null);
                } else {
                    const body = row.source_payload;
                    assert.ok(body && row.relation_metadata);
                    if (id !== 1 || pin === '2')
                        assert.deepEqual(body.fixture_open.unrecognized, ['保留', id, null]);
                }
            }
        }
        if (index < chunks.length - 1) assert.deepEqual(next, chunks[index + 1].position);
        const fragmentBytes = fragment ? Buffer.from(fragment.base64, 'base64').length : 0;
        return {section: position.section, offset: position.offset, fragmentOffset: position.fragment_offset,
            total, rows: items.length, fragmentTotal: fragment?.total_bytes ?? 0, fragmentBytes};
    });
    if (serverTrace.bundled) assert.deepEqual(serverTrace.pageChunks, summary);
    return { next: chunks.at(-1).next, chunks: summary };
}

try {
    const reservation = createServer();
    const backendPort = await listen(reservation);
    await new Promise((done) => reservation.close(done));
    const [bin, args] = memory.command(resolve(backend), []);
    const log = openSync(logPath, 'w', 0o600);
    try {
        server = spawn(bin, args, {
            env: { ...process.env, PORT: String(backendPort), FT_HOST: '127.0.0.1', FT_DIAGNOSTIC_TRANSACTION_SNAPSHOT: '1',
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

    sql(readFileSync(new URL('transaction-snapshot-seed.sql', import.meta.url), 'utf8'), '-v', 'token_digest=' + digest(token));
    const seedFacts = sql('select count(*), min(id), max(id), count(pg_column_compression(source_payload)), count(*) filter(where record_id <> id::text) from cash_transactions')
        .split('|').map(Number);
    assert.deepEqual(seedFacts, [transactionCount, 1, transactionCount, 0, 0]);
    const boundaryIds = [1, ...report.historical.transactionOffsets.slice(1).map(offset => offset + 1), transactionCount];
    const boundaries = sql(`select id, record_id, source_payload->'fixture_open'->'unrecognized'->>1
        from cash_transactions where id in (${boundaryIds.join(',')}) order by id`).split('\n').map(row => row.split('|'));
    assert.deepEqual(boundaries, boundaryIds.map(id => [String(id), String(id), id === transactionCount ? '' : String(id)]));
    report.seed.verifiedBoundaryIds = boundaryIds;

    report.seed.database = sql('show server_version');
    const serviceWindows = openSerialRssWindows(() => memory.start());
    let flow;
    proxy = openProxy(readFileSync(join(privateDir, 'cert.pem')), readFileSync(join(privateDir, 'key.pem')),
        backendPort, [], () => flow);
    const origin = 'https://127.0.0.1:' + await listen(proxy);
    const authorization = 'Bearer ' + token;
    const version = await fetch(origin + '/api/v1/ledger/version?changes=1&workspace_id=' + workspace, {
        headers: { authorization }, signal: AbortSignal.timeout(8_000),
    });
    assert.equal(version.status, 200);
    const { ledger_seq: pin, epoch } = await version.json();
    assert.equal(pin, '2');
    assert.ok(epoch);
    report.seed.epochHash = digest(epoch);
    report.seed.ledgerVersion = pin;

    async function readPage(position, mode, { expectedStatus = 200, errorCode, ledgerVersion = pin, traced = false, bundled = true } = {}) {
        const sequence = ++requestNumber;
        const headers = { authorization, 'accept-encoding': 'gzip, identity',
            ...(bundled ? {[readPageBundleHeader]: '1'} : {}),
            [requestSequenceHeader]: String(sequence), 'x-ft-diagnostic-transaction-prefetch': mode,
            ...(traced ? {'x-ft-diagnostic-transaction-snapshot': String(sequence)} : {}) };
        const params = new URLSearchParams({ workspace_id: workspace });
        if (position) {
            params.set('ledger_seq', ledgerVersion);
            params.set('section', position.section);
            params.set('offset', String(position.offset));
            if (position.fragment_offset) params.set('fragment_offset', String(position.fragment_offset));
        }
        flow = { id: 'adjacent', errors: [], pending: [], started: 0, concurrent: false,
            beginRss: expectedStatus === 200 ? serviceWindows : undefined };
        const baselineStat = serviceMemoryStat();
        const start = performance.now();
        const finishMemory = requestMemory();
        let response, body, peak;
        try {
            response = await fetch(origin + '/api/v1/ledger/snapshot/pages?' + params, {
                headers, signal: AbortSignal.timeout(8_000),
            });
            body = await response.text();
        } finally { peak = finishMemory(); }
        const clientMs = performance.now() - start;
        const [serverTrace] = await Promise.all(flow.pending);
        assert.deepEqual(flow.errors, []);
        assert.equal(flow.started, 1);
        assert.ok(serverTrace && serverTrace.sequence === sequence);
        assert.equal(response.status, expectedStatus);
        if (errorCode) {
            assert.equal(JSON.parse(body).error.code, errorCode);
            return { mode, status: response.status, code: errorCode };
        }
        const contentEncoding = response.headers.get('content-encoding') ?? 'identity';
        if (bundled) assert.equal(contentEncoding, 'gzip');
        else assert.ok(['gzip', 'identity'].includes(contentEncoding));
        assert.equal(Buffer.byteLength(body), serverTrace.responseDecodedBytes);
        assert.equal(serverTrace.requestWireBytes, 0);
        assert.equal(serverTrace.requestDecodedBytes, 0);
        assert.ok(serverTrace.baselineServiceBytes > 0 && serverTrace.peakServiceBytes >= serverTrace.baselineServiceBytes);
        const page = assertPage(JSON.parse(body), position, serverTrace, ledgerVersion);
        const budget = budgets.routes.snapshotPage;
        const resourceChecks = {
            serverMs: serverTrace.serverMs <= budget.maxServerMs,
            servicePeak: serverTrace.peakServiceBytes <= budgets.maxPeakServiceBytes,
            serviceIncrease: serverTrace.peakServiceBytes - serverTrace.baselineServiceBytes <= budget.maxServiceIncreaseBytes,
            responseWire: serverTrace.responseWireBytes <= budget.maxResponseBytes,
            responseDecoded: serverTrace.responseDecodedBytes <= budget.maxResponseBytes,
        };
        const decision = traced ? prefetchDecision(sequence) : {};
        if (traced) {
            const shouldCheck = mode === 'guarded' && !position?.fragment_offset;
            assert.equal(decision.preflightMs > 0, shouldCheck, 'wrong preflight check evidence');
        }
        return { next: page.next, digest: digest(body), observations: { ...serverTrace, ...page, clientMs, mode, contentEncoding, ...decision,
            baselineStat, endStat: serviceMemoryStat(), resourceChecks, ...peak } };
    }

    let reference;
    async function compare(mode, sampled, traced = false) {
        let position = null;
        const pages = [];
        for (let index = 0; index < 4; index++) {
            const page = await readPage(position, mode, {traced});
            pages.push(page);
            position = page.next;
            if (index < 3) assert.equal(position?.section, transactionSection);
        }
        const facts = pages.flatMap(page => page.observations.chunks).filter(chunk => chunk.section === transactionSection);
        assert.equal(facts.length, 4);
        assert.equal(facts.reduce((count, item) => count + item.rows, 0), transactionCount);
        assert.deepEqual(pages[0].observations.chunks.slice(0, 4).map(chunk => [chunk.section, chunk.rows]),
            [['accounts', 2], ['account_aliases', 0], ['statement_account_mappings', 7], ['cash_categories', 0]]);
        assert.ok(pages[3].observations.chunks.some(chunk => chunk.section === 'cash_transaction_components' && chunk.rows > 0));
        const digests = pages.map(page => page.digest);
        const positions = [null, ...pages.slice(0, 3).map(page => page.next)];
        reference ??= {digests, positions};
        assert.deepEqual({digests, positions}, reference);
        if (traced) for (const page of pages) {
            const observed = page.observations;
            assert.equal(observed.selected, mode === 'guarded' ? 16 : 1);
            assert.ok(observed.countSqlMs > 0 && observed.cursorNextMs > 0);
            assert.equal(observed.preflightSqlMs > 0, mode === 'guarded');
        }
        if (sampled) (traced ? report.traced : report.samples).push({mode, pages: pages.map(page => page.observations), digests});
    }
    for (const mode of ['baseline', 'guarded']) await compare(mode, false);
    for (const mode of ['baseline', 'guarded', 'guarded', 'baseline']) await compare(mode, true);
    report.traced = [];
    for (const mode of ['guarded', 'baseline']) await compare(mode, true, true);
    const [guardedTrace, baselineTrace] = report.traced.map(sample => sample.pages);
    report.transactionCursorAttribution = guardedTrace.map((guarded, index) => {
        const baseline = baselineTrace[index];
        const cursorSavingsMs = baseline.cursorOpenMs + baseline.cursorNextMs - guarded.cursorOpenMs - guarded.cursorNextMs;
        return {page: index + 1, extraGuardMs: guarded.preflightMs, extraGuardQueryMs: guarded.preflightSqlMs,
            baselineCountSqlMs: baseline.countSqlMs, guardedCountSqlMs: guarded.countSqlMs,
            cursorSavingsMs, cursorSavingsAfterGuardMs: cursorSavingsMs - guarded.preflightMs};
    });
    const late = reference.positions[3];
    report.seed.transactionPositions = reference.positions;

    function widen(id, field, value) {
        assert.ok(['source_payload', 'note'].includes(field));
        sql(`begin;
            update cash_transactions set ${field}=${value} where workspace_id='${workspace}' and id=${id};
            update workspaces set ledger_seq=ledger_seq+1 where id='${workspace}';
            commit;`);
        const [physical, compression, logical] = sql(`select pg_column_size(${field}), pg_column_compression(${field}),
            octet_length(${field}::text) from cash_transactions where workspace_id='${workspace}' and id=${id}`).split('|');
        return {physical: Number(physical), compression: compression || null, logical: Number(logical)};
    }
    async function controlPair(position, ledgerVersion, guardedSize, bundled = true) {
        const base = await readPage(position, 'baseline', {ledgerVersion, traced: true, bundled});
        const guarded = await readPage(position, 'guarded', {ledgerVersion, traced: true, bundled});
        assert.equal(base.digest, guarded.digest);
        assert.deepEqual(base.next, guarded.next);
        assert.equal(base.observations.contentEncoding, guarded.observations.contentEncoding);
        assert.equal(base.observations.selected, 1);
        assert.equal(guarded.observations.selected, guardedSize);
        return {next: guarded.next, pages: [base.observations, guarded.observations]};
    }
    report.historicalCursorControls = [];
    for (const offset of report.historical.transactionOffsets.slice(1)) {
        const position = {section: transactionSection, offset, fragment_offset: 0};
        report.historicalCursorControls.push(await controlPair(position, pin, 16));
    }
    const oneRow = {section: transactionSection, offset: transactionCount - 1, fragment_offset: 0};
    report.thin = await controlPair(oneRow, pin, 16, false);
    const thin = report.thin.pages[1];
    assert.equal(thin.chunks[0].rows, 1);
    assert.ok(thin.responseDecodedBytes < 6 * 1024);

    const wideJson = "json_build_object('witness',repeat('x',5 * 1024 * 1024))";
    const outside = widen(1, 'source_payload', wideJson);
    assert.ok(outside.compression && outside.logical >= 5 * 1024 * 1024 && outside.physical < 64 * 1024);
    report.outside = {wide: outside, ...(await controlPair(late, '3', 16))};
    const compressed = widen(transactionCount, 'source_payload', wideJson);
    assert.ok(compressed.compression && compressed.logical >= 5 * 1024 * 1024 && compressed.physical < 64 * 1024);
    report.tailCompression = {wide: compressed, ...(await controlPair(late, '4', 1))};
    assert.equal(report.tailCompression.next.offset, transactionCount - 1);
    const firstFragment = await controlPair(report.tailCompression.next, '4', 1);
    assert.ok(firstFragment.next.fragment_offset > 0);
    const continuation = await controlPair(firstFragment.next, '4', 1);
    assert.equal(continuation.pages[1].preflightMs, 0);
    report.fragments = [firstFragment, continuation];

    sql(`alter table cash_transactions alter column note set storage external;
        update cash_transactions set source_payload=NULL where id=${transactionCount};`);
    const externalToast = widen(transactionCount, 'note', "repeat('z',5 * 1024 * 1024)");
    assert.ok(!externalToast.compression && externalToast.physical > 64 * 1024 && externalToast.logical >= 5 * 1024 * 1024);
    report.tailExternal = {wide: externalToast, ...(await controlPair(late, '5', 1))};

    report.changedVersion = [];
    for (const mode of ['baseline', 'guarded']) report.changedVersion.push(
        await readPage(late, mode, { expectedStatus: 409, errorCode: 'read_page_changed', ledgerVersion: '4' }));
    sql(`delete from workspace_memberships where workspace_id = '${workspace}'`);
    report.revokedWorkspace = [];
    for (const mode of ['baseline', 'guarded']) report.revokedWorkspace.push(
        await readPage(late, mode, { expectedStatus: 403, errorCode: 'workspace_forbidden', ledgerVersion: '5' }));
    report.complete = true;
    const checked = [...report.samples.flatMap(({pages}) => pages), ...report.historicalCursorControls.flatMap(({pages}) => pages), ...report.thin.pages,
        ...report.outside.pages, ...report.tailCompression.pages, ...report.tailExternal.pages, ...report.fragments.flatMap(({pages}) => pages)];
    if (checked.some(({resourceChecks}) => Object.values(resourceChecks).includes(false))) process.exitCode = 1;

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
