import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { Agent, get } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { promisify } from 'node:util';
import { startRegularHost } from './regular-host.mjs';

test('the ordinary benchmark proxy does not retain a client connection across operations', async () => {
    const directory = mkdtempSync(join(tmpdir(), 'ft-ordinary-proxy-'));
    const executable = join(directory, 'backend.cjs');
    const previousBackend = process.env.FT_PERF_KTOR;
    const previousArtifacts = process.env.FT_PERF_ARTIFACTS;
    process.env.FT_PERF_KTOR = executable;
    process.env.FT_PERF_ARTIFACTS = directory;
    writeFileSync(executable, `#!${process.execPath}
        require('node:http').createServer((_, response) => response.end('ready'))
            .listen(Number(process.env.PORT), '127.0.0.1');\n`, { mode: 0o700 });
    const agent = new Agent({ keepAlive: true });
    let host;
    try {
        host = await startRegularHost();
        const request = (pathname, headers) => new Promise((resolve, reject) => {
            const client = get(host.origin + pathname, { agent, headers }, (response) => {
                response.resume();
                response.on('error', reject);
                response.on('end', () => resolve({ connection: response.headers.connection, reused: client.reusedSocket }));
            });
            client.on('error', reject);
        });
        assert.deepEqual(await request('/first'), { connection: 'close', reused: false });
        assert.deepEqual(await request('/next'), { connection: 'close', reused: false });
        assert.equal(host.requestCount(0, 'GET', '/first'), 1);
        assert.equal(host.requestCount(0, 'GET', '/next'), 1);
        const mark = host.requestMark();
        const pages = '/api/v1/cash-import/write-set/receipt/pages';
        const whole = '/api/v1/cash-import/write-set/receipt';
        const byKey = '/api/v1/cash-mutations/receipts/by-key';
        await request(pages + '?workspace_id=workspace', { 'Idempotency-Key': 'original' });
        await request(pages + '?workspace_id=workspace&receipt_id=pin&section=rows&offset=1', { 'Idempotency-Key': 'original' });
        await request(pages + '?workspace_id=workspace', { 'Idempotency-Key': 'other' });
        await request(pages + '?workspace_id=other', { 'Idempotency-Key': 'original' });
        assert.equal(host.cashImportReceiptStarts(mark, 'workspace', 'original', pages), 1);
        const legacyMark = host.requestMark();
        await request(whole + '?workspace_id=workspace', { 'Idempotency-Key': 'original' });
        assert.equal(host.cashImportReceiptStarts(legacyMark, 'workspace', 'original', pages), 1);
        const byKeyMark = host.requestMark();
        await request(byKey + '?workspace_id=workspace&key=original');
        assert.equal(host.cashImportReceiptStarts(byKeyMark, 'workspace', 'original', pages), 1);

    } finally {
        agent.destroy();
        try { await host?.close(); } finally {
            if (previousBackend === undefined) delete process.env.FT_PERF_KTOR;
            else process.env.FT_PERF_KTOR = previousBackend;
            if (previousArtifacts === undefined) delete process.env.FT_PERF_ARTIFACTS;
            else process.env.FT_PERF_ARTIFACTS = previousArtifacts;
            rmSync(directory, { recursive: true, force: true });
        }
    }
});

test('ordinary client cohorts run in independent processes sharing the controller and state paths', async () => {
    const directory = mkdtempSync(join(tmpdir(), 'ft-ordinary-isolation-'));
    const simulator = join(directory, 'client.mjs');
    const backend = join(directory, 'backend.cjs');
    const trace = join(directory, 'workers.jsonl');
    const runtime = new URL('./regular-runtime.mjs', import.meta.url);
    writeFileSync(backend, `#!${process.execPath}
        require('node:http').createServer((_, response) => response.end('ready'))
            .listen(Number(process.env.PORT), '127.0.0.1');\n`, { mode: 0o700 });
    writeFileSync(simulator, `
        import assert from 'node:assert/strict';
        import { appendFileSync } from 'node:fs';
        import { startClientWorker, controllerCall, beginOperationMemory, endOperationMemory } from ${JSON.stringify(runtime.href)};

        const host = await startClientWorker(['session.register', 'session.status'], async (controller, slot) => {
            controller.stateSlot(slot);
            return { pid: process.pid, state: process.env.FT_CLI_STATE_DIR };
        });
        if (host) {
            host.stateSlot('test-slot');
            if (process.env.FT_PERF_SHARED_GROUP === 'session' ||
                (process.env.FT_PERF_SHARED_GROUP === 'account' && process.env.FT_PERF_SHARED_SECTION === 'operations')) {
                const fixture = await controllerCall('clientFixture', 'test-slot');
                assert.equal(fixture.pid, process.ppid);
                assert.equal(fixture.state, process.env.FT_CLI_STATE_DIR);
            }
            const markRequest = controllerCall('requestMark');
            assert.throws(beginOperationMemory, /Pending fixture request/);
            await assert.rejects(controllerCall('requestMark'), /Overlapping fixture requests/);
            const mark = await markRequest;
            const baselineRss = beginOperationMemory();
            await assert.rejects(controllerCall('requestMark'), /inside the client measurement window/);
            const response = await fetch(host.origin + '/test');
            await response.text();
            assert.ok(endOperationMemory() >= baselineRss);
            assert.equal(await controllerCall('requestCount', mark, 'GET', '/test'), 1);
            appendFileSync(process.env.ISOLATION_TEST_TRACE, JSON.stringify({
                pid: process.pid, controller: process.ppid, group: process.env.FT_PERF_SHARED_GROUP,
                selection: process.env.FT_PERF_SELECT, section: process.env.FT_PERF_SHARED_SECTION, slot: process.env.FT_CLI_STATE_DIR, origin: host.origin, mark
            }) + '\\n');
        }
    `);
    try {
        await promisify(execFile)(process.execPath, [simulator], {
            env: {
                ...process.env,
                FT_PERF_SELECT: 'session.status,account.detail,session.register,import.result',
                FT_PERF_KTOR: backend,
                FT_PERF_ARTIFACTS: directory,
                FT_PERF_SHARED_WORKER: '',
                ISOLATION_TEST_TRACE: trace,
            },
            timeout: 10_000,
        });
        const workers = readFileSync(trace, 'utf8').trim().split('\n').map(JSON.parse);
        assert.deepEqual(workers.map(({ group }) => group), ['session', 'session', 'account', 'account', 'import', 'import']);
        assert.deepEqual(workers.slice(2).map(({ section }) => section), ['snapshot', 'operations', 'fixture', 'operations']);
        assert.deepEqual(workers.slice(0, 2).map(({ selection }) => selection), ['session.register', 'session.status']);
        assert.ok(workers.every(({ pid, controller }) => pid !== controller));
        assert.equal(new Set(workers.map(({ pid }) => pid)).size, workers.length);
        for (const field of ['controller', 'origin', 'slot']) {
            assert.equal(new Set(workers.map((worker) => worker[field])).size, 1);
        }
        assert.deepEqual(workers.map(({ mark }) => mark), [0, 1, 2, 3, 4, 5]);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});
