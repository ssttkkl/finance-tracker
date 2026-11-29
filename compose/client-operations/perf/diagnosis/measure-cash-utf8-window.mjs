import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as pause } from 'node:timers/promises';
import { gzipSync } from 'node:zlib';
import { createServiceMemory } from '../service-memory.mjs';

const output = resolve(process.argv[2]);
mkdirSync(output, { recursive: true, mode: 0o700 });
const database = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(database.hostname, '127.0.0.1');
assert.match(database.pathname, /^\/[a-z0-9_]+_test$/);
const replayClasspath = readFileSync('compose/backend/build/performance/replay-classpath', 'utf8').trim();
const production = resolve('compose/backend/build/install/backend/bin/backend');
const groupParent = process.env.FT_PERF_CGROUP_PARENT;
assert.ok(groupParent);
const confirmationPath = '/api/v1/cash-import/write-set';
const results = { method: 'Linux cgroup memory.peak', workerDuringSamples: false, samples: [] };
const save = () => writeFileSync(join(output, 'comparison.json'), JSON.stringify(results, null, 2) + '\n');

function sql(statement) {
    try {
        return execFileSync('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', database.href, '-c', statement],
            { encoding: 'utf8', timeout: 10000, stdio: ['ignore', 'pipe', 'pipe'] }).trim();
    } catch (error) {
        throw new Error('PostgreSQL verification failed with exit status ' + error.status);
    }
}

async function freePort() {
    const socket = createServer().listen(0, '127.0.0.1');
    await once(socket, 'listening');
    const { port } = socket.address();
    await new Promise(done => socket.close(done));
    return port;
}

async function waitFor(read, label) {
    const deadline = performance.now() + 15000;
    do {
        const result = await read();
        if (result) return result;
        await pause(30);
    } while (performance.now() < deadline);
    throw new Error('Timed out waiting for ' + label);
}

async function start(label, paged, marked, worker = false) {
    const port = await freePort();
    const origin = 'http://127.0.0.1:' + port;
    const memory = createServiceMemory(groupParent, label);
    const [command, args] = worker ? memory.command(production, [])
        : memory.command('java', ['-cp', replayClasspath, 'com.finance.tracker.backend.PerformanceReplayServerKt']);
    const server = spawn(command, args, {
        stdio: ['ignore', 'pipe', 'pipe'],
        env: {
            ...process.env, PORT: String(port), FT_HOST: '127.0.0.1', FT_DATABASE_URL: database.href,
            FT_WEB_ORIGIN: 'http://127.0.0.1:5173', FT_SENTRY_DSN: '',
            FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1', FT_PERF_REPLAY: '1',
            FT_PERF_UTF8_VIEW: paged ? '1' : '0', FT_PERF_UTF8_MARK: marked ? '1' : '0',
        },
    });
    const progress = new Map();
    const markers = [];
    const stopped = once(server, 'close');
    const log = line => {
        const time = /cash_import_acceptance request_id=([a-f0-9-]+) read_and_parse_ms=(\d+) durable_ms=(\d+)/.exec(line);
        if (time) progress.set(time[1], { readAndParseMs: Number(time[2]), durableMs: Number(time[3]) });
        const marks = /cash_utf8_window size=(\d+) phaseNs=([0-9,]+) phaseAllocation=([0-9,]+) pages=(\d+) loadedBytes=(\d+) leaf=(\d+) heapMax=(\d+)/.exec(line);
        if (marks) markers.push({
            size: Number(marks[1]), stageNs: marks[2].split(',').map(Number), stageAllocation: marks[3].split(',').map(Number),
            pages: Number(marks[4]), loadedBytes: Number(marks[5]), longestLeaf: Number(marks[6]), heapMax: Number(marks[7]),
        });
    };
    for (const stream of [server.stdout, server.stderr]) createInterface({ input: stream }).on('line', log);
    const close = async () => {
        if (server.exitCode === null && server.signalCode === null) server.kill('SIGTERM');
        const kill = setTimeout(() => server.kill('SIGKILL'), 5000);
        try { await stopped; }
        finally { clearTimeout(kill); memory.remove(); }
    };
    try {
        await waitFor(async () => {
            if (server.exitCode !== null) throw new Error('Ktor stopped before health check');
            const response = await fetch(origin + '/health', { signal: AbortSignal.timeout(1000) }).catch(() => null);
            await response?.text();
            return response?.ok;
        }, 'Ktor health');
    } catch (error) {
        await close();
        throw error;
    }
    return { origin, memory, progress, markers, close };
}

let token;
let workspace;
let account;
let version;
let rules;
const sha256 = contents => createHash('sha256').update(contents).digest('hex');
const knownDigests = new Map();
const url = (path, authorization = true) => authorization ? path + '?workspace_id=' + encodeURIComponent(workspace) : path;

async function request(service, path, { method = 'GET', key, bytes, compressed = false, expected, bound = true, onResponse } = {}) {
    const response = await fetch(service.origin + (bound ? url(path) : path), {
        method, body: bytes, signal: AbortSignal.timeout(20000),
        headers: {
            ...(token ? { Authorization: 'Bearer ' + token } : {}),
            ...(key ? { 'Idempotency-Key': key } : {}),
            ...(bytes ? { 'Content-Type': 'application/json' } : {}),
            ...(compressed ? { 'Content-Encoding': 'gzip' } : {}),
        },
    });
    const body = await response.text();
    onResponse?.(response.headers.get('X-Request-ID'));
    assert.equal(response.status, expected, method + ' ' + path);
    return JSON.parse(body);
}

async function prepare(service) {
    const send = (path, value, expected, bound, key) =>
        request(service, path, { method: 'POST', expected, key, bound, bytes: Buffer.from(JSON.stringify(value)) });
    const { access_token: registeredToken } = await send('/api/v1/auth/register',
        { email: 'utf8-view-diagnostic@example.invalid', password: 'Disposable fixture password 5G6Fn2' }, 200, false);
    assert.ok(registeredToken);
    token = registeredToken;
    const created = await send('/api/v1/auth/workspaces', { name: 'UTF-8 synthetic' }, 200, false);
    workspace = created.active_workspace_id;
    assert.match(workspace, /^[A-Za-z0-9_-]+$/);
    account = (await send('/api/v1/accounts', { name: 'Synthetic cash', type: 'cash', currencies: ['CNY'] },
        201, true, 'utf8-test-account')).account_id;
    assert.match(account, /^[0-9]+$/);
    ({ ledger_seq: version } = await request(service, '/api/v1/ledger/version', { expected: 200 }));
    assert.match(String(version), /^[0-9]+$/);
    ({ rules_version: rules } = await request(service, '/api/v1/ledger/snapshot', { expected: 200 }));
    assert.ok(rules);
}

function payload(rows, padding = 0, exact = false) {
    const transactions = [];
    const entries = [];
    const publicFields = { category_id: null, note: 'Synthetic note', counterparty: 'Synthetic payee',
        counterparty_account: '', counterparty_account_attrs: [] };
    for (let index = 0; index < rows; index++) {
        const target = { reference: { type: 'new', ref: 'source-' + index }, expected_revision: null };
        const sourcePayload = padding > 0 ? {
            z: 'Synthetic multicurrency line 🦔 字 / '.repeat(padding),
            a: [{ a: 'A', z: 'Z' }, { a: 'X', z: 'Y' }],
            t: exact ? ['__digits__', '__negative_zero__', '__exponent__'] : [12, 34, 56],
        } : {};
        transactions.push({
            target, values: {
                account_id: account, state: 'posted', record_origin: 'import', manual_transfer_id: null,
                cash_granularity: 'atomic', source_type: 'ccb_debit', record_id: 'source-' + index,
                source_payload: sourcePayload, relation_metadata: {}, source_fingerprint: null, manual_overrides: {},
                occurred_at: '2026-11-14T00:00:00Z', amount: '-12.30', currency: 'CNY', ...publicFields,
                record_type: 'consumption', record_subtype: 'not_applicable',
            },
            components: [{
                reference: { type: 'new', ref: 'part-' + index }, account_id: account,
                amount: '-12.30', currency: 'CNY', ordinal: '0', label: '', source_key: '', metadata_json: {},
            }],
        });
        entries.push({
            root_transaction: target, ...publicFields, manual_fields: [],
            members: [{ transaction: target, standalone_values: publicFields, standalone_manual_fields: [] }],
        });
    }
    const text = JSON.stringify({ changes: { entries, transactions }, rules_version: rules, base_ledger_seq: String(version) })
        .replaceAll('"__digits__"', '9007199254740993').replaceAll('"__negative_zero__"', '-0').replaceAll('"__exponent__"', '1e9999');
    return { text, raw: Buffer.from(' \r\n' + text + '\t ') };
}

async function cancel(service, key) {
    const result = await request(service, confirmationPath + '/cancel', { method: 'POST', expected: 200, key });
    assert.equal(result.status, 'cancelled');
}

async function queued(service, raw, key, { measured = false, marked = false } = {}) {
    let responseId;
    const markerIndex = service.markers.length;
    const memory = measured ? service.memory.start() : null;
    let observed;
    let end;
    const start = performance.now();
    try {
        observed = await request(service, confirmationPath, { method: 'POST', expected: 202, key, bytes: raw,
            onResponse: id => { responseId = id; } });
        end = performance.now();
    } finally {
        if (memory) memory.peak = memory.finish();
    }
    assert.equal(observed.status, 'accepted');
    assert.ok(responseId);
    const metrics = await waitFor(() => service.progress.get(responseId), 'acceptance stage log');
    const marker = marked ? await waitFor(() => service.markers[markerIndex], 'UTF-16 marked stages') : null;
    if (marker) assert.equal(marker.size, raw.length);
    const [bodyHash, digest] = sql(`SELECT encode(sha256(convert_to(payload, 'UTF8')), 'hex'), request_digest
        FROM cash_import_confirmations WHERE workspace_id='${workspace}' AND operation_key='${key}'`).split('|');
    assert.equal(bodyHash, sha256(raw));
    assert.match(digest, /^[a-f0-9]{64}$/);
    const expectedDigest = knownDigests.get(bodyHash);
    if (expectedDigest) assert.equal(digest, expectedDigest);
    else knownDigests.set(bodyHash, digest);
    return { requestBytes: raw.length, bodyHash, digest, elapsedMs: end - start, ...metrics,
        ...(memory ? { baselineBytes: memory.baselineBytes, peakBytes: memory.peak, increaseBytes: memory.peak - memory.baselineBytes } : {}),
        ...(marker ? { marker } : {}) };
}

async function testReadContract(service, key, small) {
    let responseId;
    const result = await request(service, confirmationPath, { method: 'POST', key, expected: 202,
        bytes: gzipSync(Buffer.from(small.text)), compressed: true, onResponse: id => { responseId = id; } });
    assert.ok(responseId);
    await waitFor(() => service.progress.get(responseId), 'gzip replay log');
    assert.equal(result.status, 'accepted');
    assert.equal(await sql(`SELECT count(*) FROM cash_import_confirmations WHERE workspace_id='${workspace}' AND operation_key='${key}'`), '1');
}

async function testMalformedInput(service, label) {
    const tail = Buffer.from('{"a":0,"\\u0061":1,"tail":"');
    const cases = [
        Buffer.concat([tail, Buffer.from([0xf0, 0x9f, 0xa6])]),
        Buffer.from('{"a":0,"\\u0061":1}'),
    ];
    for (const [index, bytes] of cases.entries()) {
        const key = label + '-bad-' + index;
        const result = await request(service, confirmationPath, { method: 'POST', expected: 422, key, bytes });
        assert.equal(result.error_code ?? result.error?.code ?? result.code, 'import_payload_invalid');
        assert.equal(await sql(`SELECT count(*) FROM cash_import_confirmations WHERE workspace_id='${workspace}' AND operation_key='${key}'`), '0');
    }
}

let small;
let workloads;
try {
    for (const [label, paged, marked] of [
        ['old-first', false, false], ['window-first', true, false], ['window-second', true, false], ['old-second', false, false],
        ['old-marked', false, true], ['window-marked', true, true],
    ]) {
        const service = await start(label, paged, marked);
        try {
            if (small === undefined) {
                await prepare(service);
                small = payload(1);
                workloads = [payload(250, 18, true), payload(1200, 36, true)];
            }
            for (let i = 0; i < 3; i++) {
                const warm = label + '-warm-' + i;
                await queued(service, small.raw, warm);
                await cancel(service, warm);
            }
            for (const [index, workload] of workloads.entries()) {
                const key = label + '-body-' + index;
                const sample = await queued(service, workload.raw, key, { measured: true, marked });
                results.samples.push({ label, paged, marked, rows: index === 0 ? 250 : 1200, ...sample });
                save();
                await testReadContract(service, key, workload);
                await cancel(service, key);
            }
            await testMalformedInput(service, label);
            assert.equal(String((await request(service, '/api/v1/ledger/version', { expected: 200 })).ledger_seq), String(version));
            if (label === 'window-marked') await queued(service, small.raw, 'utf8-original-commit');
        } finally {
            await service.close();
        }
    }
    const worker = await start('receipt-worker', true, false, true);
    try {
        const originalKey = 'utf8-original-commit';
        const committed = await waitFor(async () => {
            const row = await request(worker, confirmationPath + '/status', { expected: 200, key: originalKey });
            assert.notEqual(row.status, 'rejected');
            return row.status === 'committed' ? row : null;
        }, 'actual worker committed original key');
        assert.ok(committed.receipt_id);
        const original = await request(worker, confirmationPath + '/receipt', { expected: 200, key: originalKey });
        const repeated = await request(worker, confirmationPath, { method: 'POST', expected: 200, key: originalKey,
            bytes: gzipSync(Buffer.from(small.text)), compressed: true });
        assert.equal(repeated.receipt_id, committed.receipt_id);
        assert.equal(original.receipt_id, committed.receipt_id);
        assert.equal(original.write_set_result.transactions.length, 1);
        assert.equal(await sql(`SELECT count(*) FROM cash_mutation_receipts WHERE workspace_id='${workspace}' AND idempotency_key='${originalKey}'`), '1');
        assert.equal(await sql(`SELECT count(*) FROM cash_transactions WHERE workspace_id='${workspace}' AND amount=-12.30 AND currency='CNY'`), '1');
        results.checked = ['originalBytes', 'exactDigest', 'gzipReplay', 'malformedZeroJobs', 'cancelZeroWrites',
            'workerOriginalReceipt', 'sameKeyUnique', 'amountAndCurrency'];
        save();
    } finally {
        await worker.close();
    }
} finally {
    save();
}
