import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { Session } from 'node:inspector/promises';
import { performance } from 'node:perf_hooks';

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

let heldQuery;
export function holdQuery(value) {
    assert.equal(heldQuery, undefined);
    heldQuery = value;
}
export function releaseQuery() {
    assert.ok(heldQuery);
    heldQuery = undefined;
}

let activeProfile;

export async function startProfile(phase) {
    assert.equal(activeProfile, undefined);
    const inspector = new Session();
    inspector.connect();
    await inspector.post('Profiler.enable');
    await inspector.post('Profiler.start');
    activeProfile = { phase, inspector, before: process.memoryUsage(), start: performance.now() };
}

export async function endProfile() {
    const end = performance.now();
    const after = process.memoryUsage();
    const processHighWaterBytes = processHighWater();
    const { phase, inspector, before, start } = activeProfile;
    activeProfile = undefined;
    const { profile } = await inspector.post('Profiler.stop');
    inspector.disconnect();
    const parents = new Map();
    const nodes = new Map(profile.nodes.map((node) => [node.id, node]));
    for (const { id, children } of nodes.values()) {
        for (const child of children ?? []) parents.set(child, id);
    }
    const times = new Map();
    for (const [index, id] of profile.samples.entries()) {
        const delta = profile.timeDeltas[index];
        const stack = new Set();
        for (let frame = id; frame !== undefined; frame = parents.get(frame)) {
            const { functionName, url, lineNumber } = nodes.get(frame).callFrame;
            const name = functionName || '(anonymous)';
            const location = url ? basename(url) : '';
            const key = JSON.stringify([name, location, lineNumber + 1]);
            if (stack.has(key)) continue;
            stack.add(key);
            const entry = times.get(key) ?? { name, location, line: lineNumber + 1, inclusiveUs: 0, selfUs: 0 };
            entry.inclusiveUs += delta;
            if (frame === id) entry.selfUs += delta;
            times.set(key, entry);
        }
    }
    const frames = [...times.values()];
    const inclusive = frames.toSorted((a, b) => b.inclusiveUs - a.inclusiveUs).slice(0, 20);
    const self = frames.toSorted((a, b) => b.selfUs - a.selfUs).slice(0, 20);
    await saveClientEvent(JSON.stringify({ kind: 'profile-phase', phase, elapsedMs: end - start, before, after,
        processHighWaterBytes, cpuSamples: profile.samples.length, inclusive, self }));
}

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
    const profiling = process.env.FT_PERF_CASH_BOUNDARY_PROFILE === '1';
    return new Promise((resolve, reject) => {
        let count = 0;
        let problem;
        client.on('message', (request) => {
            try {
                assert.ok(!problem);
                if (typeof request?.event === 'string') {
                    const event = JSON.parse(request.event);
                    assert.ok(profiling
                        ? event.kind === 'profile-phase' || (event.kind === 'profile-output' && count === 1)
                        : event.kind === 'client-before-warmup' || (event.kind === 'sample' && event.index === count - 1));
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
            else if (exitCode !== 0 || count !== (profiling ? 1 : 35)) reject(new Error('Client worker did not deliver all validated samples'));
            else resolve();
        });
    });
}
