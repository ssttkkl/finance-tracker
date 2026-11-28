import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, openSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';

import { requestSequenceHeader } from '../client-request-clock.mjs';
import { readPageBundleHeader } from '../import-request-routes.mjs';
import { openProxy } from '../large-support.mjs';
import { openSerialRssWindows } from '../request-observation.mjs';
import { createServiceMemory } from '../service-memory.mjs';

const [backend, observerClasses, privateDir, artifact] = process.argv.slice(2);
const { FT_TEST_POSTGRES_URL, FT_DIAGNOSTIC_POSTGRES_CONTAINER, FT_PERF_CGROUP_PARENT } = process.env;
assert(backend && observerClasses && privateDir && artifact && FT_DIAGNOSTIC_POSTGRES_CONTAINER && FT_PERF_CGROUP_PARENT);
const testDb = new URL(FT_TEST_POSTGRES_URL);
assert.equal(testDb.hostname, '127.0.0.1');
assert.equal(testDb.pathname, '/cash_adjacent_snapshot_test');
const cgroupRoot = '/sys/fs/cgroup';
const groupName = 'first-snapshot';
const group = join(FT_PERF_CGROUP_PARENT, groupName);
const memory = createServiceMemory(FT_PERF_CGROUP_PARENT, groupName);
const budgets = JSON.parse(readFileSync(new URL('../budgets.json', import.meta.url))).http;
const workspace = '00000000-0000-4000-8000-000000000007';
const token = randomBytes(32).toString('base64url');
const idleMs = 2000;
const pollMs = 20;
const clockStart = performance.now();
const elapsed = () => performance.now() - clockStart;
const report = { idleMs, pollMs, seed: { synthetic: true, original19FileState: false },
    instrumentation: { inProcess: 'local JMX agent, reads only outside request windows',
        requestPeak: 'Linux memory.peak per proxy window, no peak timestamp',
        externalSamples: 'memory.current, not synchronized to JVM stages' }, stages: [], requests: [] };
let server, observer, proxy;

function sql(input, ...parameters) {
    try {
        return execFileSync('docker', ['exec', '-i', FT_DIAGNOSTIC_POSTGRES_CONTAINER, 'psql', '-X', '-qAt',
            '-U', 'ft_performance', '-d', 'cash_adjacent_snapshot_test', '-v', 'ON_ERROR_STOP=1',
            '-v', 'VERBOSITY=verbose', ...parameters],
        { input, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'], timeout: 30_000 }).trim();
    } catch (error) {
        const sqlState = /(?:ERROR|FATAL):\s+([0-9A-Z]{5}):/.exec(error.stderr)?.[1] ?? 'unknown';
        throw new Error('Dedicated PostgreSQL command failed, SQLSTATE ' + sqlState);
    }
}

function listen(socket) {
    socket.listen(0, '127.0.0.1');
    return once(socket, 'listening').then(() => socket.address().port);
}

function cgroupOf(pid) {
    const value = readFileSync(`/proc/${pid}/cgroup`, 'utf8').split('\n').find((line) => line.startsWith('0::'));
    return value?.slice(3);
}

function limits() {
    const directories = [];
    for (let path = group; ; path = dirname(path)) {
        const levels = Object.fromEntries(['memory.max', 'memory.high', 'memory.swap.max'].map((file) => {
            try {
                const value = readFileSync(join(path, file), 'utf8').trim();
                return [file, value === 'max' ? value : Number(value)];
            } catch (error) {
                if (error.code !== 'ENOENT') throw error;
                return [file, null];
            }
        }));
        directories.push(levels);
        if (path === cgroupRoot) break;
    }
    const effectiveMax = directories.map((limits) => limits['memory.max']).filter(Number.isFinite);
    const effectiveHigh = directories.map((limits) => limits['memory.high']).filter(Number.isFinite);
    return { leafToRoot: directories, effectiveMax: effectiveMax.length ? Math.min(...effectiveMax) : 'max',
        effectiveHigh: effectiveHigh.length ? Math.min(...effectiveHigh) : 'max' };
}

function statistics(path, fields, separator = ' ', multiplier = 1) {
    const result = {};
    for (const line of readFileSync(path, 'utf8').trim().split('\n')) {
        const at = line.indexOf(separator);
        if (at < 0) continue;
        const name = line.slice(0, at);
        if (fields.includes(name)) result[name] = Number.parseInt(line.slice(at + separator.length).trim(), 10) * multiplier;
    }
    assert.ok(fields.every((name) => Number.isSafeInteger(result[name])), 'missing process or cgroup statistic');
    return result;
}

const memoryCurrent = () => Number(readFileSync(join(group, 'memory.current'), 'utf8').trim());

function systemSnapshot() {
    const result = { atMs: elapsed(), currentBytes: memoryCurrent(),
        service: statistics(`/proc/${server.pid}/status`, ['VmRSS', 'RssAnon', 'RssFile', 'RssShmem'], ':', 1024),
        cgroup: statistics(join(group, 'memory.stat'), ['anon', 'file', 'kernel', 'shmem', 'pgmajfault']),
        host: statistics('/proc/meminfo', ['MemTotal', 'MemAvailable', 'SwapTotal', 'SwapFree'], ':', 1024) };
    try {
        result.smaps = statistics(`/proc/${server.pid}/smaps_rollup`, ['Rss', 'Anonymous', 'Private_Clean', 'Private_Dirty'], ':', 1024);
    } catch (error) {
        if (!['EACCES', 'EPERM', 'ENOENT'].includes(error.code)) throw error;
        result.smapsUnavailable = error.code;
    }
    return result;
}

function deadline(operation, label) {
    let timeout;
    return Promise.race([operation, new Promise((_, reject) => {
        timeout = setTimeout(() => reject(new Error(label + ' timed out')), 15_000);
    })]).finally(() => clearTimeout(timeout));
}

function readJvmRecord(lines) {
    return deadline((async () => {
        const records = [];
        while (true) {
            const line = await lines.next();
            assert.ok(!line.done, 'JVM monitor stopped');
            if (line.value === 'end') return records;
            records.push(line.value.split('\t'));
        }
    })(), 'JVM read');
}

function decodeJvm(records) {
    const result = { memory: {}, pools: {}, buffers: {}, gc: {} };
    const usage = (values) => Object.fromEntries(['init', 'used', 'committed', 'max'].map((key, index) => [key, Number(values[index])]));
    for (const [type, name, ...values] of records) {
        if (type === 'usage') result.memory[name] = usage(values);
        if (type === 'pool') result.pools[name] = { type: values[0], ...usage(values.slice(1)) };
        if (type === 'buffer') result.buffers[name] = { count: Number(values[0]), used: Number(values[1]), capacity: Number(values[2]) };
        if (type === 'gc') result.gc[name] = { count: Number(values[0]), elapsedMs: Number(values[1]) };
    }
    assert.ok(result.memory.heap && result.memory.nonheap && Object.keys(result.pools).length && Object.keys(result.gc).length);
    assert.ok(result.buffers.direct && result.buffers.mapped);
    return result;
}

try {
    const reservation = createServer();
    const backendPort = await listen(reservation);
    await new Promise((done) => reservation.close(done));
    const [bin, args] = memory.command(resolve(backend), []);
    const log = openSync(join(privateDir, 'backend.log'), 'w', 0o600);
    try {
        server = spawn(bin, args, {
            env: { ...process.env, PORT: String(backendPort), FT_HOST: '127.0.0.1',
                FT_DATABASE_URL: FT_TEST_POSTGRES_URL, FT_WEB_ORIGIN: 'https://127.0.0.1:5173',
                FT_SENTRY_DSN: '', FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1' },
            stdio: ['ignore', log, log],
        });
    } finally { closeSync(log); }
    const healthDeadline = performance.now() + 60_000;
    while (!(await fetch(`http://127.0.0.1:${backendPort}/health`, { signal: AbortSignal.timeout(1000) })
        .then(async (response) => { const ok = response.ok; await response.body?.cancel(); return ok; }, () => false))) {
        assert.ok(server.exitCode === null && performance.now() < healthDeadline, 'production backend did not become ready');
        await delay(200);
    }
    assert.equal(readFileSync(`/proc/${server.pid}/comm`, 'utf8').trim(), 'java');
    assert.equal(cgroupOf(server.pid), group.slice(cgroupRoot.length));
    assert.notEqual(cgroupOf(server.pid), cgroupOf(process.pid));
    report.instrumentation.proxyAndPollInServiceCgroup = false;
    report.cgroupLimits = limits();
    report.stages.push({ name: 'health-ready-before-seed', os: systemSnapshot() });

    const tokenDigest = createHash('sha256').update(token).digest('hex');
    sql(readFileSync(new URL('adjacent-snapshot-seed.sql', import.meta.url), 'utf8'), '-v', 'token_digest=' + tokenDigest);
    report.seed.database = sql('show server_version');
    [report.seed.bindings, report.seed.coverageVariants] =
        sql('select count(*), count(distinct coverage::text) from cash_source_bindings').split('|').map(Number);
    assert.deepEqual([report.seed.bindings, report.seed.coverageVariants], [38558, 4]);
    report.seed.transactions = Number(sql('select count(*) from cash_transactions'));
    assert.equal(report.seed.transactions, 12724);
    report.stages.push({ name: 'after-seed-before-attach', os: systemSnapshot() });

    observer = spawn('java', ['--add-modules', 'jdk.attach', '-cp', resolve(observerClasses), 'JvmMemoryObserver', String(server.pid)],
        { stdio: ['pipe', 'pipe', 'inherit'] });
    const lines = createInterface({ input: observer.stdout })[Symbol.asyncIterator]();
    const [runtime] = await readJvmRecord(lines);
    assert.equal(runtime?.[0], 'runtime');
    assert.notEqual(cgroupOf(observer.pid), cgroupOf(server.pid));
    report.instrumentation.observerProcessInServiceCgroup = false;
    const flags = execFileSync('jcmd', [String(server.pid), 'VM.flags'], { encoding: 'utf8', timeout: 10_000 })
        .split(/\s+/).filter((flag) => /^-XX:[+-]?[A-Za-z][A-Za-z0-9]*(?:=\d+)?$/.test(flag));
    assert.ok(flags.some((flag) => flag.startsWith('-XX:MaxHeapSize=')));
    report.runtime = { name: runtime[1], version: runtime[2], flags };

    async function stage(name) {
        const os = systemSnapshot();
        observer.stdin.write('sample\n');
        const jvm = decodeJvm(await readJvmRecord(lines));
        const afterObservation = systemSnapshot();
        report.stages.push({ name, os, jvm, afterObservation });
    }
    await stage('after-attach');
    await delay(idleMs);
    await stage('after-idle-before-version');

    let flow;
    const serviceWindows = openSerialRssWindows(() => memory.start());
    proxy = openProxy(readFileSync(join(privateDir, 'cert.pem')), readFileSync(join(privateDir, 'key.pem')), backendPort, [], () => flow);
    const origin = 'https://127.0.0.1:' + await listen(proxy);

    async function timeRequest(path, sequence, route) {
        flow = { id: route, errors: [], pending: [], started: 0, concurrent: false, beginRss: serviceWindows };
        const headers = { authorization: 'Bearer ' + token, 'accept-encoding': 'gzip', [readPageBundleHeader]: '1',
            [requestSequenceHeader]: String(sequence) };
        const samples = [];
        const start = elapsed();
        const poll = () => samples.push({ sinceRequestMs: elapsed() - start, currentBytes: memoryCurrent() });
        poll();
        const interval = setInterval(poll, pollMs);
        let response, body;
        try {
            response = await fetch(origin + path, { headers, signal: AbortSignal.timeout(8_000) });
            body = await response.text();
        } finally { clearInterval(interval); }
        const clientMs = elapsed() - start;
        const [trace] = await Promise.all(flow.pending);
        assert.deepEqual(flow.errors, []);
        assert.equal(flow.started, 1);
        assert.ok(trace && trace.route === route && trace.sequence === sequence);
        assert.equal(response.status, 200);
        assert.ok(Number.isSafeInteger(trace.baselineServiceBytes) && trace.baselineServiceBytes > 0 &&
            Number.isSafeInteger(trace.peakServiceBytes) && trace.peakServiceBytes >= trace.baselineServiceBytes);
        assert.equal(trace.requestWireBytes, 0);
        assert.equal(trace.requestDecodedBytes, 0);
        assert.equal(Buffer.byteLength(body), trace.responseDecodedBytes);
        const routeBudget = budgets.routes[route];
        const checks = { peak: trace.peakServiceBytes <= budgets.maxPeakServiceBytes,
            increase: trace.peakServiceBytes - trace.baselineServiceBytes <= routeBudget.maxServiceIncreaseBytes,
            serverMs: trace.serverMs <= routeBudget.maxServerMs,
            wire: trace.responseWireBytes <= routeBudget.maxResponseBytes,
            decoded: trace.responseDecodedBytes <= routeBudget.maxResponseBytes };
        report.requests.push({ ...trace, prewarmed: false, clientMs, checks, sinceStartMs: start, externalCurrent: samples });
        return JSON.parse(body);
    }

    const version = await timeRequest('/api/v1/ledger/version?workspace_id=' + workspace, 1, 'version');
    assert.equal(version.ledger_seq, '3');
    await stage('after-version-before-first-page');

    const params = new URLSearchParams({ workspace_id: workspace, ledger_seq: version.ledger_seq,
        section: 'cash_source_bindings', offset: '4029' });
    const page = await timeRequest('/api/v1/ledger/snapshot/pages?' + params, 2, 'snapshotPage');
    assert.equal(page.workspace_id, workspace);
    assert.equal(page.ledger_seq, version.ledger_seq);
    assert.equal(page.chunk.total, 38558);
    assert.equal(page.chunk.position.offset, 4029);
    assert.ok(page.chunk.items.length > 0 && page.chunk.next.offset === 4029 + page.chunk.items.length);
    report.page = { rows: page.chunk.items.length, next: page.chunk.next };
    await stage('immediately-after-first-page');
    await delay(idleMs);
    await stage('after-post-page-idle');

    if (report.requests.some(({ checks }) => Object.values(checks).includes(false))) process.exitCode = 1;
} finally {
    writeFileSync(artifact, JSON.stringify(report, null, 2) + '\n');
    if (observer && observer.exitCode === null && observer.signalCode === null) {
        const exited = once(observer, 'exit');
        observer.stdin.end();
        await deadline(exited, 'JVM monitor exit');
    }
    proxy?.closeAllConnections();
    if (proxy) await new Promise((done) => proxy.close(done));
    if (server && server.exitCode === null && server.signalCode === null) {
        const exited = once(server, 'exit');
        server.kill('SIGTERM');
        await exited;
    }
    memory.remove();
}
