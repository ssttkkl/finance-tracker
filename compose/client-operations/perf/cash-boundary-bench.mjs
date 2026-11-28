import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { cpSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { evaluate } from './gate.mjs';

const [output, legacyBundle, currentBundle] = process.argv.slice(2);
assert(output && legacyBundle && currentBundle);
const backend = fileURLToPath(new URL('../../backend/build/install/backend/bin/backend', import.meta.url));
const scenario = JSON.parse(readFileSync(new URL('budgets.json', import.meta.url))).scenarios.find(({ id }) => id === 'cash.first-page');
assert.ok(scenario && scenario.warmups === 5 && scenario.samples === 30);
const temp = mkdtempSync(join(tmpdir(), 'cash-boundary-'));
const report = { node: process.version, scenario,
    semantics: 'same integrated tree; only the client calendar source differs; one first-page query per window' };
const key = randomBytes(32).toString('base64');

const socket = createServer();
socket.listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise((done) => socket.close(done));

async function command(root, role, bundle, label) {
    const events = join(temp, label + '.jsonl');
    writeFileSync(events, '', { mode: 0o600 });
    const env = { ...process.env, FT_PERF_CASH_BOUNDARY_ROOT: root, FT_PERF_CASH_BOUNDARY_PORT: String(port),
        FT_PERF_CASH_BOUNDARY_KEY: key, FT_PERF_CASH_BOUNDARY_ROLE: role, FT_PERF_KTOR: backend,
        FT_PERF_KEEP_TEST_DATA: '1', FT_PERF_ARTIFACTS: root, FT_PERF_EVENTS: events };
    for (const setting of ['NODE_OPTIONS', 'FT_PERF_SELECT', 'FT_PERF_DIAGNOSTIC', 'FT_PERF_WARMUPS', 'FT_PERF_SAMPLES']) delete env[setting];
    const child = spawn(process.execPath, ['--import', 'data:text/javascript,globalThis.cashBoundaryStartupRss=process.memoryUsage.rss()', join(bundle, 'operations-benchmarks.mjs')],
        { env, stdio: ['ignore', 'inherit', 'inherit'] });
    const [exit] = await once(child, 'exit');
    return { exit, events: readFileSync(events, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse) };
}

function manifest(root, prefix = '') {
    return readdirSync(join(root, prefix), { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name)).flatMap((entry) => {
        const name = join(prefix, entry.name);
        if (entry.isDirectory()) return manifest(root, name);
        assert.ok(entry.isFile());
        return [[name, createHash('sha256').update(readFileSync(join(root, name))).digest('hex')]];
    });
}

function summarize(arm) {
    const samples = arm.events.filter(({ kind }) => kind === 'sample');
    const names = ['client-loaded', 'client-selected', 'client-before-warmup', 'controller-start', 'controller-end', 'traffic'];
    const stages = Object.fromEntries(names.map((name) => [name, arm.events.find(({ kind }) => kind === name) ?? null]));
    return { ...arm, stages, evaluation: evaluate([scenario], samples, arm.exit === 0) };
}

try {
    const root = join(temp, 'seed');
    mkdirSync(root, { mode: 0o700 });
    assert.equal((await command(root, 'seed', currentBundle, 'seed')).exit, 0);
    assert.ok(readdirSync(root).includes('ledger_test.db'));
    assert.ok(readdirSync(join(root, 'state-owner')).includes('client.sqlite'));
    const baseline = join(temp, 'baseline');
    const isolated = join(temp, 'isolated');
    cpSync(root, baseline, { recursive: true, preserveTimestamps: true });
    cpSync(root, isolated, { recursive: true, preserveTimestamps: true });
    assert.deepEqual(manifest(baseline), manifest(isolated));
    report.initialFilesByteIdentical = true;

    report.legacy = summarize(await command(baseline, 'isolated', legacyBundle, 'legacy'));
    report.current = summarize(await command(isolated, 'isolated', currentBundle, 'current'));
    for (const arm of [report.legacy, report.current]) {
        assert.equal(arm.exit, 0);
        assert.ok(arm.evaluation.valid);
        assert.ok(Object.values(arm.stages).every(Boolean));
        const measured = arm.events.filter(({ kind }) => kind === 'sample');
        assert.deepEqual(measured.map(({ index }) => index), Array.from({ length: 35 }, (_, index) => index));
        assert.ok(measured.every((sample) => Number.isSafeInteger(sample.startRssBytes) &&
            sample.startRssBytes > 0 && sample.rssBytes >= sample.startRssBytes));
        assert.equal(new Set(measured.map(({ responseSha256 }) => responseSha256)).size, 1);
    }
    const a = report.legacy.stages.traffic;
    const b = report.current.stages.traffic;
    assert.ok(a.fixtureSha256 === b.fixtureSha256 && a.capture.comparableSha256 === b.capture.comparableSha256);
    assert.ok(a.capture.snapshotBodies.length > 0 && a.capture.snapshotBodies.every(({ bytes }) => bytes > 0));
    assert.deepEqual(a.capture.snapshotBodies, b.capture.snapshotBodies);
    const digestOf = (arm) => arm.events.find(({ kind }) => kind === 'sample').responseSha256;
    assert.ok(digestOf(report.legacy) === digestOf(report.current), 'Complete cash page output changed');
    report.equalRequests = true;
    report.equalOutputs = true;
    if (!report.current.evaluation.ok) process.exitCode = 1;
} finally {
    writeFileSync(resolve(output), JSON.stringify(report, null, 2) + '\n');
    rmSync(temp, { recursive: true, force: true });
}
