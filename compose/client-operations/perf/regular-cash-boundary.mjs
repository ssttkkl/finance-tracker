import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

export function loadCashFixture() {
    return JSON.parse(readFileSync(join(process.env.FT_PERF_CASH_BOUNDARY_ROOT, 'fixture.json'), 'utf8'));
}

export function saveCashFixture(fixture) {
    writeFileSync(join(process.env.FT_PERF_CASH_BOUNDARY_ROOT, 'fixture.json'), JSON.stringify(fixture), { mode: 0o600 });
}

export function sha256(value) { return createHash('sha256').update(value).digest('hex'); }
export function bytes(value) { return Buffer.byteLength(value); }
export function processRss() { return process.memoryUsage.rss(); }
export function processHighWater() { return process.resourceUsage().maxRSS * 1024; }
export function startupRss() { return globalThis.cashBoundaryStartupRss; }

export function memoryJson() { return JSON.stringify(process.memoryUsage()); }

export async function askController(index, version, body) {
    assert.equal(typeof process.send, 'function');
    const acknowledged = once(process, 'message');
    process.send({ index, version, body });
    const [reply] = await acknowledged;
    assert.ok(reply?.verified === index, 'operation result was rejected by controller');
}

export async function saveClientEvent(encoded) {
    if (typeof process.send !== 'function') {
        appendFileSync(process.env.FT_PERF_EVENTS, encoded + '\n');
        return;
    }
    const acknowledged = once(process, 'message');
    process.send({ event: encoded });
    const [reply] = await acknowledged;
    assert.ok(reply?.persisted === true, 'controller did not persist the client measurement');
}

export function runCashWorker(origin, workspace, validate) {
    const client = fork(process.argv[1], [], {
        env: { ...process.env, FT_PERF_CASH_BOUNDARY_ROLE: 'worker',
            FT_PERF_CASH_BOUNDARY_ORIGIN: origin, FT_PERF_CASH_BOUNDARY_WORKSPACE: workspace },
        stdio: ['ignore', 'inherit', 'inherit', 'ipc'],
    });
    const profile = process.env.FT_PERF_CASH_BOUNDARY_PROFILE === '1';
    return new Promise((resolve, reject) => {
        let count = 0;
        let problem;
        client.on('message', (request) => {
            try {
                assert.ok(!problem);
                if (typeof request?.event === 'string') {
                    const event = JSON.parse(request.event);
                    assert.ok(['client-loaded', 'client-selected', 'client-before-warmup'].includes(event.kind) ||
                        (profile ? event.kind === 'query-phases' && count === 1
                            : event.kind === 'sample' && event.index === count - 1));
                    appendFileSync(process.env.FT_PERF_EVENTS, request.event + '\n');
                    client.send({ persisted: true });
                    return;
                }
                assert.ok(request?.index === count && typeof request?.body === 'string');
                validate(request.version, request.body);
                count++;
                client.send({ verified: request.index });
            } catch {
                problem = new Error('Original cash first-page assertions failed in controller');
                client.send({ rejected: true });
            }
        });
        client.once('error', reject);
        client.once('exit', (exitCode) => {
            if (problem) reject(problem);
            else if (exitCode !== 0 || count !== (profile ? 1 : 35)) reject(new Error('Client worker did not deliver all validated samples'));
            else resolve();
        });
    });
}
