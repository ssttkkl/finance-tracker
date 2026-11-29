import { fork } from 'node:child_process';
import { once } from 'node:events';
import { appendFileSync } from 'node:fs';
import { join } from 'node:path';
import { startPeakRss } from './peak-rss.mjs';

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

export async function startClientWorker(sessionOrder, clientFixture) {
    if (process.env.FT_PERF_SHARED_WORKER === '1') {
        return connectClient(await controllerCall('configuration'));
    }

    const { startRegularHost } = await import('./regular-host.mjs');
    const host = await startRegularHost();
    try {
        const selected = process.env.FT_PERF_SELECT?.split(',');
        const sessionCases = sessionOrder.filter((id) => !selected || selected.includes(id));
        const fixtureClient = connectClient(host.configuration());
        const runFixture = (...args) => clientFixture(fixtureClient, ...args);
        for (const scenario of sessionCases) {
            await runWorker(host, 'session', scenario, runFixture);
        }
        for (const group of ['account', 'cash', 'category', 'import']) {
            if (!selected || selected.some((id) => id.startsWith(group + '.'))) {
                if (group === 'account' || group === 'category') {
                    await runWorker(host, group, undefined, undefined, 'snapshot');
                }
                if (group === 'import') {
                    await runWorker(host, group, undefined, undefined, 'fixture');
                }
                const recordCompensation = group === 'category' && process.env.FT_PERF_CATEGORY_RESTORE_EVIDENCE === '1';
                const mark = recordCompensation ? host.requestMark() : null;
                const controllerMemory = recordCompensation ? startPeakRss() : null;
                await runWorker(host, group, undefined, group === 'category' ? runFixture : undefined);
                if (controllerMemory) {
                    const peak = controllerMemory.readPeakBytes();
                    const evidence = host.categoryCompensationEvidence(mark);
                    appendFileSync(join(process.env.FT_PERF_ARTIFACTS, 'category-compensation.json'),
                        JSON.stringify({ controller: { pid: process.pid, baselineRssBytes: controllerMemory.baselineRssBytes,
                            rssBytes: peak }, ...evidence }) + '\n');
                }
            }
        }
    } finally {
        await host.close();
    }
    return null;
}

async function runWorker(host, group, scenario, clientFixture, section = 'operations') {
    const child = fork(process.argv[1], [], {
        env: {
            ...process.env,
            FT_PERF_SHARED_WORKER: '1',
            FT_PERF_SHARED_GROUP: group,
            FT_PERF_SHARED_SECTION: section,
            ...(scenario === undefined ? {} : { FT_PERF_SELECT: scenario }),
        },
        stdio: ['ignore', 'inherit', 'inherit', 'ipc'],
    });
    recordClientProcess({ mode: section === 'fixture' ? 'fixture' : 'isolated', group, scenario, section, pid: child.pid });
    child.on('message', async ({ method, args }) => {
        try {
            const operation = method === 'clientFixture' ? clientFixture : host[method];
            if (typeof operation !== 'function' || method === 'close' ||
                (method !== 'clientFixture' && !Object.hasOwn(host, method))) {
                throw new Error('Unknown fixture operation');
            }
            const value = await operation.apply(host, args);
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

let fixtureRequestInProgress = false;

export async function controllerCall(method, ...args) {
    if (operationMemory) throw new Error('Fixture work cannot run inside the client measurement window');
    if (fixtureRequestInProgress) throw new Error('Overlapping fixture requests are unsupported');
    fixtureRequestInProgress = true;
    try {
        const response = once(process, 'message');
        process.send({ method, args });
        const [{ value, error }] = await response;
        if (error !== undefined) throw new Error(error);
        return value;
    } finally {
        fixtureRequestInProgress = false;
    }
}

let operationMemory;

export function beginOperationMemory() {
    if (operationMemory) throw new Error('overlapping client RSS windows');
    if (fixtureRequestInProgress) throw new Error('Pending fixture request at start of client measurement');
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
