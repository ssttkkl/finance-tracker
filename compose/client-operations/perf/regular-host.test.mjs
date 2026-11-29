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
        const request = (pathname) => new Promise((resolve, reject) => {
            const client = get(host.origin + pathname, { agent }, (response) => {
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

        const host = await startClientWorker();
        if (host) {
            host.stateSlot('test-slot');
            const mark = await controllerCall('requestMark');
            const baselineRss = beginOperationMemory();
            await assert.rejects(controllerCall('requestMark'), /inside the client measurement window/);
            const response = await fetch(host.origin + '/test');
            await response.text();
            assert.ok(endOperationMemory() >= baselineRss);
            assert.equal(await controllerCall('requestCount', mark, 'GET', '/test'), 1);
            appendFileSync(process.env.ISOLATION_TEST_TRACE, JSON.stringify({
                pid: process.pid, controller: process.ppid, group: process.env.FT_PERF_SHARED_GROUP,
                slot: process.env.FT_CLI_STATE_DIR, origin: host.origin, mark
            }) + '\\n');
        }
    `);
    try {
        await promisify(execFile)(process.execPath, [simulator], {
            env: {
                ...process.env,
                FT_PERF_SELECT: 'session.status,account.detail',
                FT_PERF_KTOR: backend,
                FT_PERF_ARTIFACTS: directory,
                FT_PERF_SHARED_WORKER: '',
                FT_PERF_SHARED_DIAGNOSTIC_COLOCATED: '',
                ISOLATION_TEST_TRACE: trace,
            },
            timeout: 10_000,
        });
        const [session, account, unexpected] = readFileSync(trace, 'utf8').trim().split('\n').map(JSON.parse);
        assert.equal(unexpected, undefined);
        assert.equal(session.group, 'session');
        assert.equal(account.group, 'account');
        assert.notEqual(session.pid, session.controller);
        assert.notEqual(session.pid, account.pid);
        assert.equal(session.controller, account.controller);
        assert.equal(session.origin, account.origin);
        assert.equal(session.slot, account.slot);
        assert.deepEqual([session.mark, account.mark], [0, 1]);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});
