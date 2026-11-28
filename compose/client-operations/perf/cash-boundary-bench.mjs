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

const [output] = process.argv.slice(2);
assert(output);
const benchmark = fileURLToPath(new URL('build/benchmark/operations-benchmarks.mjs', import.meta.url));
const backend = fileURLToPath(new URL('../../backend/build/install/backend/bin/backend', import.meta.url));
const scenario = JSON.parse(readFileSync(new URL('budgets.json', import.meta.url))).scenarios.find(({ id }) => id === 'cash.first-page');
assert.ok(scenario && scenario.warmups === 5 && scenario.samples === 30);
const temp = mkdtempSync(join(tmpdir(), 'cash-boundary-'));
const report = { productSha: '82bb0b03be1a0128f058b055642e9e114c87d700', node: process.version, scenario,
    semantics: 'both arms isolate the same client; only the unrelated query held before warmup changes' };
const key = randomBytes(32).toString('base64');

const socket = createServer();
socket.listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise((done) => socket.close(done));

async function command(root, role, label = role, { retain = false, profile = false } = {}) {
    const events = join(temp, label + '.jsonl');
    writeFileSync(events, '', { mode: 0o600 });
    const env = { ...process.env, FT_PERF_CASH_BOUNDARY_ROOT: root, FT_PERF_CASH_BOUNDARY_PORT: String(port),
        FT_PERF_CASH_BOUNDARY_KEY: key, FT_PERF_CASH_BOUNDARY_ROLE: role, FT_PERF_KTOR: backend,
        FT_PERF_CASH_BOUNDARY_RETAIN: retain ? '1' : '0', FT_PERF_CASH_BOUNDARY_PROFILE: profile ? '1' : '0',
        FT_PERF_KEEP_TEST_DATA: '1', FT_PERF_ARTIFACTS: root, FT_PERF_EVENTS: events };
    for (const setting of ['NODE_OPTIONS', 'FT_PERF_SELECT', 'FT_PERF_DIAGNOSTIC', 'FT_PERF_WARMUPS', 'FT_PERF_SAMPLES']) delete env[setting];
    const child = spawn(process.execPath, ['--import', 'data:text/javascript,globalThis.cashBoundaryStartupRss=process.memoryUsage.rss()', benchmark],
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
    const names = ['client-before-warmup', 'controller-start', 'controller-end', 'traffic'];
    const stages = Object.fromEntries(names.map((name) => [name, arm.events.find(({ kind }) => kind === name) ?? null]));
    return { ...arm, stages, evaluation: evaluate([scenario], samples, arm.exit === 0) };
}

try {
    const root = join(temp, 'seed');
    mkdirSync(root, { mode: 0o700 });
    assert.equal((await command(root, 'seed')).exit, 0);
    assert.ok(readdirSync(root).includes('ledger_test.db'));
    assert.ok(readdirSync(join(root, 'state-owner')).includes('client.sqlite'));
    const baseline = join(temp, 'baseline');
    const isolated = join(temp, 'isolated');
    cpSync(root, baseline, { recursive: true, preserveTimestamps: true });
    cpSync(root, isolated, { recursive: true, preserveTimestamps: true });
    assert.deepEqual(manifest(baseline), manifest(isolated));
    report.initialFilesByteIdentical = true;

    report.retained = summarize(await command(baseline, 'isolated', 'retained', { retain: true }));
    report.firstPageOnly = summarize(await command(isolated, 'isolated', 'first-page-only'));
    for (const arm of [report.retained, report.firstPageOnly]) {
        assert.equal(arm.exit, 0);
        assert.ok(arm.evaluation.valid);
        assert.ok(Object.values(arm.stages).every(Boolean));
        const measured = arm.events.filter(({ kind }) => kind === 'sample');
        assert.deepEqual(measured.map(({ index }) => index), Array.from({ length: 35 }, (_, index) => index));
        assert.ok(measured.every((sample) => Number.isSafeInteger(sample.startRssBytes) &&
            sample.startRssBytes > 0 && sample.rssBytes >= sample.startRssBytes));
        assert.equal(new Set(measured.map(({ responseSha256 }) => responseSha256)).size, 1);
    }
    assert.equal(report.retained.stages['client-before-warmup'].retainsOtherQuery, true);
    assert.equal(report.firstPageOnly.stages['client-before-warmup'].retainsOtherQuery, false);
    const a = report.retained.stages.traffic;
    const b = report.firstPageOnly.stages.traffic;
    assert.ok(a.fixtureSha256 === b.fixtureSha256 && a.capture.comparableSha256 === b.capture.comparableSha256);
    assert.ok(a.capture.routes.some(({ method, path }) => method === 'GET' && path === '/api/v1/ledger/snapshot'));
    const digestOf = (arm) => arm.events.find(({ kind }) => kind === 'sample').responseSha256;
    assert.ok(digestOf(report.retained) === digestOf(report.firstPageOnly), 'Complete cash page output changed');
    report.equalRequests = true;
    report.equalOutputs = true;
    if (!report.retained.evaluation.ok || !report.firstPageOnly.evaluation.ok) process.exitCode = 1;
    if (!report.firstPageOnly.evaluation.ok) {
        const profileSeed = join(temp, 'profile');
        cpSync(root, profileSeed, { recursive: true, preserveTimestamps: true });
        assert.deepEqual(manifest(root), manifest(profileSeed));
        report.profile = await command(profileSeed, 'isolated', 'profile', { profile: true });
        assert.equal(report.profile.exit, 0);
        const phases = report.profile.events.filter(({ kind }) => kind === 'profile-phase');
        assert.deepEqual(phases.map(({ phase }) => phase), ['construct', 'page']);
        assert.ok(phases.every(({ cpuSamples }) => cpuSamples > 0));
        const output = report.profile.events.find(({ kind }) => kind === 'profile-output');
        assert.equal(output?.responseSha256, digestOf(report.firstPageOnly));
        assert.deepEqual(report.profile.events.find(({ kind }) => kind === 'traffic')?.capture.routes, b.capture.routes);
    }
} finally {
    writeFileSync(resolve(output), JSON.stringify(report, null, 2) + '\n');
    rmSync(temp, { recursive: true, force: true });
}
