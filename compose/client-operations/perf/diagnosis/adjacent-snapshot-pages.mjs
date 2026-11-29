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
assert.equal(testDb.pathname, '/cash_adjacent_snapshot_test');
const budgets = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url))).http;
const groupName = 'adjacent-snapshot';
const groupPath = join(FT_PERF_CGROUP_PARENT, groupName);
const memory = createServiceMemory(FT_PERF_CGROUP_PARENT, groupName);
const workspace = '00000000-0000-4000-8000-000000000007';
const sourceSection = 'cash_source_bindings';
const seedPosition = { section: sourceSection, offset: 4029, fragment_offset: 0 };
const token = randomBytes(32).toString('base64url');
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
    const [size, ns] = line.slice(prefix.length).trim().split(' ');
    assert.ok(/^(1|16)$/.test(size) && /^\d+$/.test(ns), 'invalid prefetch decision');
    return { selected: Number(size), preflightMs: Number(ns) / 1e6 };
}

function assertPage(page, coordinates, serverTrace, pin) {
    assert.equal(page.workspace_id, workspace);
    assert.equal(page.ledger_seq, pin);
    assert.ok(page.rules_version && page.category_directory_revision);
    assert.equal(page.more_chunks?.length ?? 0, 0);
    const { position, items, next, fragment, total } = page.chunk;
    assert.deepEqual(position, coordinates);
    assert.ok(fragment === null);
    assert.equal(total, report.seed.expectedBindings);
    assert.ok(items.length > 0);
    assert.ok(items.every((row, index) => Number(row.id) === coordinates.offset + index + 1), 'rows missing or out of order');
    assert.deepEqual(next, { ...coordinates, offset: coordinates.offset + items.length });
    assert.deepEqual(serverTrace.pageChunks, [{ section: position.section, offset: position.offset,
        fragmentOffset: 0, total, rows: items.length, fragmentTotal: 0, fragmentBytes: 0 }]);
    return { next, rows: items.length, total };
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

    async function readPage(position, mode, { expectedStatus = 200, errorCode, ledgerVersion = pin } = {}) {
        const sequence = ++requestNumber;
        const headers = { authorization, 'accept-encoding': 'gzip, identity;q=0', [readPageBundleHeader]: '1',
            [requestSequenceHeader]: String(sequence), 'x-ft-diagnostic-source-prefetch': mode,
            'x-ft-diagnostic-snapshot': String(sequence) };
        const params = new URLSearchParams({ workspace_id: workspace, ledger_seq: ledgerVersion,
            section: position.section, offset: String(position.offset) });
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
        assert.equal(response.headers.get('content-encoding'), 'gzip');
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
        const decision = prefetchDecision(sequence);
        assert.ok(mode === 'baseline' ? decision.preflightMs === 0 : decision.preflightMs > 0, 'prefetch check evidence missing');
        return { next: page.next, digest: digest(body), observations: { ...serverTrace, ...page, clientMs, mode, ...decision,
            baselineStat, endStat: serviceMemoryStat(), resourceChecks, ...peak } };
    }

    let reference;
    async function readPair(mode, sampled) {
        const first = await readPage(seedPosition, mode);
        const second = await readPage(first.next, mode);
        const pageDigests = [first.digest, second.digest];
        reference ??= pageDigests;
        assert.ok(pageDigests.every((value, page) => value === reference[page]), 'pinned pages changed between samples');
        const pages = [first.observations, second.observations];
        if (sampled) report.samples.push({ mode, pages });
        assert.ok(pages.every((page) => page.selected === (mode === 'guarded' ? 16 : 1)), 'unexpected narrow-page prefetch');
    }
    for (const mode of ['baseline', 'guarded']) await readPair(mode, false);
    for (const mode of ['baseline', 'guarded', 'guarded', 'baseline']) await readPair(mode, true);

    const [first, second] = report.samples[0].pages;
    report.seed.comparison = [first, second].map((row, index) => {
        const historical = report.historicalV3[index];
        return { offset: row.page.offset, rows: row.rows, decodedBytes: row.responseDecodedBytes,
            wireBytes: row.responseWireBytes, gzipFraction: row.responseWireBytes / row.responseDecodedBytes,
            historicalGzipFraction: historical.wireBytes / historical.decodedBytes };
    });

    const jdbcRowWindow = 8192;
    const wideId = seedPosition.offset + jdbcRowWindow - 1;
    sql(`begin;
        update cash_source_bindings set coverage = json_build_object('evidence', repeat('x', 5 * 1024 * 1024))
        where workspace_id = '${workspace}' and id = ${wideId};
        update workspaces set ledger_seq = ledger_seq + 1 where id = '${workspace}';
        commit;`);
    const changed = '4';
    report.mixed = { wideOrdinal: wideId, inspectedEndOrdinal: seedPosition.offset + jdbcRowWindow, pages: [] };
    const mixedBase = await readPage(seedPosition, 'baseline', { ledgerVersion: changed });
    report.mixed.pages.push(mixedBase.observations);
    const mixedGuarded = await readPage(seedPosition, 'guarded', { ledgerVersion: changed });
    report.mixed.pages.push(mixedGuarded.observations);
    assert.equal(mixedBase.next.offset, first.next.offset);
    assert.ok(mixedBase.next.offset < wideId && wideId <= report.mixed.inspectedEndOrdinal);
    assert.ok(mixedBase.digest === mixedGuarded.digest, 'mixed-window page changed');
    assert.equal(mixedGuarded.observations.selected, 1, 'guard missed wide row near the end of the cursor window');
    const [storageBytes, compression, logicalBytes] = sql(`select pg_column_size(coverage),
        pg_column_compression(coverage), octet_length(coverage::text)
        from cash_source_bindings where workspace_id = '${workspace}' and id = ${wideId}`).split('|');
    assert.ok(compression && Number(logicalBytes) >= 5 * 1024 * 1024 && Number(storageBytes) < 64 * 1024 - 1024,
        'wide compressed row must be small enough on disk to fool a size-only check');
    report.mixed.storage = { storageBytes: Number(storageBytes), compression, logicalBytes: Number(logicalBytes) };

    report.changedVersion = [];
    for (const mode of ['baseline', 'guarded']) report.changedVersion.push(
        await readPage(first.next, mode, { expectedStatus: 409, errorCode: 'read_page_changed' }));
    sql(`delete from workspace_memberships where workspace_id = '${workspace}'`);
    report.revokedWorkspace = [];
    for (const mode of ['baseline', 'guarded']) report.revokedWorkspace.push(
        await readPage(first.next, mode, { expectedStatus: 403, errorCode: 'workspace_forbidden' }));
    const normalPages = report.samples.flatMap(({ pages }) => pages);
    if ([...normalPages, ...report.mixed.pages].some(({ resourceChecks }) => Object.values(resourceChecks).includes(false))) {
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
