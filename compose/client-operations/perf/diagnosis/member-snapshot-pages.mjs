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
assert.equal(testDb.pathname, '/cash_member_snapshot_test');
const budgets = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url))).http;
const groupName = 'adjacent-snapshot';
const groupPath = join(FT_PERF_CGROUP_PARENT, groupName);
const memory = createServiceMemory(FT_PERF_CGROUP_PARENT, groupName);
const workspace = '00000000-0000-4000-8000-000000000007';
const memberSection = 'cash_entry_members';
const seedPosition = {section: 'cash_entries', offset: 7427, fragment_offset: 0};
const lastPosition = {section: memberSection, offset: 8192, fragment_offset: 0};
const totals = {cash_entries: 9729, cash_entry_members: 12724, cash_investment_funding_relations: 0};
const token = randomBytes(32).toString('base64url');
const digest = (value) => createHash('sha256').update(value).digest('hex');
const logPath = join(privateDir, 'backend.log');
const report = {
    seed: { source: 'direct synthetic committed PostgreSQL rows', original19FileState: false, transactions: 12724,
        sections: totals, startingCursor: seedPosition },
    historical: { run: 46309088948, version: '2', decodedBytes: [2944030, 1204242], remainingEntries: 2302, members: [8192, 4532] },
    samples: [],
};
let server, proxy, requestNumber = 0;

function sql(input, ...parameters) {
    try {
        return execFileSync('docker', ['exec', '-i', FT_DIAGNOSTIC_POSTGRES_CONTAINER, 'psql', '-X', '-qAt',
            '-U', 'ft_performance', '-d', 'cash_member_snapshot_test', '-v', 'ON_ERROR_STOP=1',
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
    const chunks = [page.chunk, ...(page.more_chunks ?? [])];
    assert.deepEqual(chunks[0].position, coordinates);
    const summary = chunks.map(({position, total, items, fragment, next}, index) => {
        assert.equal(total, totals[position.section]);
        if (position.section === memberSection) {
            assert.ok(items.every((row, i) => Number(row.transaction_id) === position.offset + i + 1), 'members missing or out of order');
            assert.ok(items.every(row => typeof row.entry_id === 'string' && row.standalone_values &&
                Array.isArray(row.standalone_manual_fields)));
        } else if (position.section === 'cash_entries') {
            assert.ok(items.every((row, i) => typeof row.id === 'string' && (i === 0 || items[i - 1].id < row.id)), 'entries not sorted');
        }
        if (index < chunks.length - 1) assert.deepEqual(next, chunks[index + 1].position);
        const fragmentBytes = fragment ? Buffer.from(fragment.base64, 'base64').length : 0;
        return {section: position.section, offset: position.offset, fragmentOffset: position.fragment_offset,
            total, rows: items.length, fragmentTotal: fragment?.total_bytes ?? 0, fragmentBytes};
    });
    assert.deepEqual(serverTrace.pageChunks, summary);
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
            env: { ...process.env, PORT: String(backendPort), FT_HOST: '127.0.0.1', FT_DIAGNOSTIC_MEMBER_SNAPSHOT: '1',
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

    sql(readFileSync(new URL('member-snapshot-seed.sql', import.meta.url), 'utf8'), '-v', 'token_digest=' + digest(token));
    const seedFacts = sql('select (select count(*) from cash_entries), count(*), min(transaction_id), max(transaction_id) from cash_entry_members')
        .split('|').map(Number);
    assert.deepEqual(seedFacts, [9729, 12724, 1, 12724]);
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

    async function readPage(position, mode, { expectedStatus = 200, errorCode, ledgerVersion = pin, traced = false } = {}) {
        const sequence = ++requestNumber;
        const headers = { authorization, 'accept-encoding': 'gzip, identity', [readPageBundleHeader]: '1',
            [requestSequenceHeader]: String(sequence), 'x-ft-diagnostic-member-prefetch': mode,
            ...(traced ? {'x-ft-diagnostic-member-snapshot': String(sequence)} : {}) };
        const params = new URLSearchParams({ workspace_id: workspace, ledger_seq: ledgerVersion,
            section: position.section, offset: String(position.offset) });
        if (position.fragment_offset) params.set('fragment_offset', String(position.fragment_offset));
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
        const decision = traced ? prefetchDecision(sequence) : {};
        if (traced) {
            const shouldCheck = mode === 'guarded' && position.fragment_offset === 0;
            assert.equal(decision.preflightMs > 0, shouldCheck, 'wrong preflight check evidence');
        }
        return { next: page.next, digest: digest(body), observations: { ...serverTrace, ...page, clientMs, mode, ...decision,
            baselineStat, endStat: serviceMemoryStat(), resourceChecks, ...peak } };
    }

    let reference;
    async function compare(mode, sampled, traced = false) {
        const first = await readPage(seedPosition, mode, {traced});
        assert.deepEqual(first.observations.chunks.map(row => [row.section, row.offset, row.rows]),
            [['cash_entries', 7427, 2302], [memberSection, 0, 8192]]);
        assert.deepEqual(first.next, lastPosition);
        const second = await readPage(first.next, mode, {traced});
        assert.deepEqual(second.observations.chunks.map(row => [row.section, row.offset, row.rows]),
            [[memberSection, 8192, 4532], ['cash_investment_funding_relations', 0, 0]]);
        assert.equal(second.next, null);
        const digests = [first.digest, second.digest];
        reference ??= digests;
        assert.deepEqual(digests, reference);
        if (traced) for (const page of [first, second]) assert.equal(page.observations.selected, mode === 'guarded' ? 16 : 1);
        if (sampled) (traced ? report.traced : report.samples).push({mode, pages: [first.observations, second.observations], digests});
    }
    for (const mode of ['baseline', 'guarded']) await compare(mode, false);
    for (const mode of ['baseline', 'guarded', 'guarded', 'baseline']) await compare(mode, true);
    report.traced = [];
    for (const mode of ['guarded', 'baseline']) await compare(mode, true, true);

    function widenMember(id) {
        sql(`begin;
             update cash_entry_members set standalone_values=json_build_object('witness',repeat('x',5 * 1024 * 1024))
                 where workspace_id = '${workspace}' and transaction_id = ${id};
             update workspaces set ledger_seq = ledger_seq + 1 where id = '${workspace}';
             commit;`);
        const [storageBytes, compression, logicalBytes] = sql(`select pg_column_size(standalone_values),
             pg_column_compression(standalone_values), octet_length(standalone_values::text)
             from cash_entry_members where workspace_id = '${workspace}' and transaction_id = ${id}`).split('|');
        assert.ok(compression && Number(logicalBytes) >= 5 * 1024 * 1024 && Number(storageBytes) < 64 * 1024 - 1024);
        return { id, storageBytes: Number(storageBytes), compression, logicalBytes: Number(logicalBytes) };
    }
    report.outside = {wide: widenMember(1), pages: []};
    const outsideBase = await readPage(lastPosition, 'baseline', {ledgerVersion: '3', traced: true});
    report.outside.pages.push(outsideBase.observations);
    const outsideGuarded = await readPage(lastPosition, 'guarded', {ledgerVersion: '3', traced: true});
    report.outside.pages.push(outsideGuarded.observations);
    assert.equal(outsideBase.digest, outsideGuarded.digest);
    assert.equal(outsideGuarded.observations.selected, 16);
    assert.equal(outsideGuarded.next, null);

    report.tail = {wide: widenMember(totals.cash_entry_members), pages: []};
    const tailBase = await readPage(lastPosition, 'baseline', {ledgerVersion: '4', traced: true});
    report.tail.pages.push(tailBase.observations);
    const tailGuarded = await readPage(lastPosition, 'guarded', {ledgerVersion: '4', traced: true});
    report.tail.pages.push(tailGuarded.observations);
    assert.equal(tailBase.digest, tailGuarded.digest);
    assert.equal(tailGuarded.observations.selected, 1);
    assert.deepEqual(tailGuarded.next, {section: memberSection, offset: 12723, fragment_offset: 0});

    const fragmentBase = await readPage(tailBase.next, 'baseline', {ledgerVersion: '4', traced: true});
    const fragmentGuarded = await readPage(tailGuarded.next, 'guarded', {ledgerVersion: '4', traced: true});
    report.fragments = [fragmentBase.observations, fragmentGuarded.observations];
    assert.equal(fragmentBase.digest, fragmentGuarded.digest);
    assert.equal(fragmentGuarded.observations.selected, 1);
    assert.ok(fragmentGuarded.next.fragment_offset > 0);
    const continuationBase = await readPage(fragmentBase.next, 'baseline', {ledgerVersion: '4', traced: true});
    const continuationGuarded = await readPage(fragmentGuarded.next, 'guarded', {ledgerVersion: '4', traced: true});
    report.fragments.push(continuationBase.observations, continuationGuarded.observations);
    assert.equal(continuationBase.digest, continuationGuarded.digest);
    assert.equal(continuationGuarded.observations.selected, 1);
    assert.equal(continuationGuarded.observations.preflightMs, 0);

    report.changedVersion = [];
    for (const mode of ['baseline', 'guarded']) report.changedVersion.push(
        await readPage(lastPosition, mode, { expectedStatus: 409, errorCode: 'read_page_changed' }));
    sql(`delete from workspace_memberships where workspace_id = '${workspace}'`);
    report.revokedWorkspace = [];
    for (const mode of ['baseline', 'guarded']) report.revokedWorkspace.push(
        await readPage(lastPosition, mode, { expectedStatus: 403, errorCode: 'workspace_forbidden', ledgerVersion: '4' }));
    report.complete = true;
    const checked = [...report.samples.flatMap(({pages}) => pages), ...report.outside.pages, ...report.tail.pages, ...report.fragments];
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
