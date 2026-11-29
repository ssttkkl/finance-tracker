import { fork } from 'node:child_process';
import { once } from 'node:events';
import { appendFileSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { startPeakRss } from './peak-rss.mjs';

let sameProcessHost;

function connectClient(configuration) {
    return {
        origin: configuration.origin,
        fixtureSeeded: configuration.fixtureSeeded,
        fixturePath(name) { return join(configuration.root, name); },
        stateSlot(name) {
            process.env.FT_CLI_STATE_DIR = name
                ? join(configuration.root, 'state', name)
                : join(configuration.root, 'state-owner');
            process.env.FT_CLI_STORAGE_KEY = configuration.master;
        },
    };
}

export async function startClientWorker() {
    if (process.env.FT_PERF_SHARED_WORKER === '1') {
        return connectClient(await controllerCall('configuration'));
    }

    const { startRegularHost } = await import('./regular-host.mjs');
    const host = await startRegularHost();
    if (process.env.FT_PERF_SHARED_DIAGNOSTIC_COLOCATED === '1') {
        sameProcessHost = host;
        recordClientProcess({ mode: 'colocated', pid: process.pid });
        return connectClient(host.configuration());
    }
    try {
        const selected = process.env.FT_PERF_SELECT?.split(',');
        const manifest = selected
            ? null
            : JSON.parse(readFileSync(new URL('./budgets.json', import.meta.url), 'utf8'));
        const sessionCases = (selected ?? manifest.scenarios.map(({ id }) => id))
            .filter((id) => id.startsWith('session.'));
        for (const scenario of sessionCases) {
            await runWorker(host, 'session', scenario);
        }
        for (const group of ['account', 'cash', 'category', 'import']) {
            if (!selected || selected.some((id) => id.startsWith(group + '.'))) {
                await runWorker(host, group);
            }
        }
    } finally {
        await host.close();
    }
    return null;
}

async function runWorker(host, group, scenario) {
    const child = fork(process.argv[1], [], {
        env: {
            ...process.env,
            FT_PERF_SHARED_WORKER: '1',
            FT_PERF_SHARED_GROUP: group,
            ...(scenario === undefined ? {} : { FT_PERF_SELECT: scenario }),
        },
        stdio: ['ignore', 'inherit', 'inherit', 'ipc'],
    });
    recordClientProcess({ mode: 'isolated', group, scenario, pid: child.pid });
    child.on('message', async ({ method, args }) => {
        try {
            if (typeof host[method] !== 'function' || !Object.hasOwn(host, method) || method === 'close') {
                throw new Error('Unknown fixture operation');
            }
            const value = await host[method](...args);
            if (child.connected) child.send({ value });
        } catch (failure) {
            if (child.connected) child.send({ error: failure.message });
        }
    });
    const [code, signal] = await once(child, 'exit');
    if (code !== 0) throw new Error(`Ordinary ${scenario ?? group} client worker exited (${code ?? signal})`);
}

function recordClientProcess(processInfo) {
    const artifacts = process.env.FT_PERF_ARTIFACTS;
    if (artifacts) appendFileSync(join(artifacts, 'regular-client-processes.jsonl'), JSON.stringify(processInfo) + '\n');
}

export async function controllerCall(method, ...args) {
    if (operationMemory) throw new Error('Fixture work cannot run inside the client measurement window');
    if (sameProcessHost) return sameProcessHost[method](...args);
    const response = once(process, 'message');
    process.send({ method, args });
    const [{ value, error }] = await response;
    if (error !== undefined) throw new Error(error);
    return value;
}

let operationMemory;

export function beginOperationMemory() {
    if (operationMemory) throw new Error('overlapping client RSS windows');
    operationMemory = startPeakRss();
    return operationMemory.baselineRssBytes ?? process.memoryUsage.rss();
}

export function endOperationMemory() {
    if (!operationMemory) throw new Error('missing client RSS window');
    const recording = operationMemory;
    operationMemory = undefined;
    return recording.readPeakBytes();
}

export function nowMs() { return performance.now(); }

export function recordSample(encoded) {
    const output = process.env.FT_PERF_EVENTS;
    if (!output) throw new Error('FT_PERF_EVENTS is required');
    appendFileSync(output, encoded + '\n');
}

export async function closeClientWorker() {
    await sameProcessHost?.close();
}
