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
const bundle = fileURLToPath(new URL('build/benchmark', import.meta.url));
const backend = fileURLToPath(new URL('../../backend/build/install/backend/bin/backend', import.meta.url));
const scenario = JSON.parse(readFileSync(new URL('budgets.json', import.meta.url))).scenarios.find(({ id }) => id === 'cash.first-page');
assert.ok(scenario && scenario.warmups === 5 && scenario.samples === 30 &&
    scenario.budgetMs === 500 && scenario.maxRssBytes === 201326592);
const temp = mkdtempSync(join(tmpdir(), 'cash-boundary-'));
const report = { node: process.version, scenario,
    semantics: 'one current direct-reading cohort; construct and page in the original shared-client window' };
const key = randomBytes(32).toString('base64');

const socket = createServer();
socket.listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise((done) => socket.close(done));

async function command(root, role, label, profile = false) {
    const events = join(temp, label + '.jsonl');
    writeFileSync(events, '', { mode: 0o600 });
    const env = { ...process.env, FT_PERF_CASH_BOUNDARY_ROOT: root, FT_PERF_CASH_BOUNDARY_PORT: String(port),
        FT_PERF_CASH_BOUNDARY_KEY: key, FT_PERF_CASH_BOUNDARY_ROLE: role, FT_PERF_KTOR: backend,
        FT_DIAGNOSTIC_DIRECT_SNAPSHOT_ROWS: '1', FT_PERF_CASH_BOUNDARY_PROFILE: profile ? '1' : '0',
        FT_PERF_KEEP_TEST_DATA: '1', FT_PERF_ARTIFACTS: root, FT_PERF_EVENTS: events };
    for (const setting of ['NODE_OPTIONS', 'FT_PERF_SELECT', 'FT_PERF_DIAGNOSTIC', 'FT_PERF_WARMUPS', 'FT_PERF_SAMPLES', 'FT_DIAGNOSTIC_CASH_PHASES']) delete env[setting];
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
    assert.equal((await command(root, 'seed', 'seed')).exit, 0);
    assert.ok(readdirSync(root).includes('ledger_test.db'));
    assert.ok(readdirSync(join(root, 'state-owner')).includes('client.sqlite'));
    const current = join(temp, 'current');
    const phaseRoot = join(temp, 'phase');
    cpSync(root, current, { recursive: true, preserveTimestamps: true });
    cpSync(root, phaseRoot, { recursive: true, preserveTimestamps: true });
    assert.deepEqual(manifest(current), manifest(phaseRoot));
    report.initialFilesByteIdentical = true;

    report.current = summarize(await command(current, 'isolated', 'direct'));
    const { current: arm } = report;
    assert.equal(arm.exit, 0);
    assert.ok(arm.evaluation.valid && Object.values(arm.stages).every(Boolean));
    const measured = arm.events.filter(({ kind }) => kind === 'sample');
    assert.deepEqual(measured.map(({ index }) => index), Array.from({ length: 35 }, (_, index) => index));
    assert.ok(measured.every(({ startRssBytes, rssBytes, verifyPayloadBytes }) =>
        Number.isSafeInteger(startRssBytes) && startRssBytes > 0 && rssBytes >= startRssBytes &&
        verifyPayloadBytes === 17698));
    assert.equal(new Set(measured.map(({ responseSha256 }) => responseSha256)).size, 1);
    assert.equal(measured[0].responseSha256, '0e32e3fc7a521031e512edeb8433c7e558d9106f5bbc27f52f19d3bebb58a46f');

    const loaded = arm.stages['client-before-warmup'];
    const traffic = arm.stages.traffic;
    assert.equal(loaded.directRows, 12050);
    assert.equal(loaded.fallbacks, 0);
    assert.deepEqual(traffic.capture.routes.map(({ method, path, status }) =>
        [method, path.startsWith('/api/v1/auth/workspaces/') && path.endsWith('/select') ? 'workspace-select' : path, status]), [
        ['POST', 'workspace-select', 200], ['GET', '/api/v1/auth/session', 200],
        ['GET', '/api/v1/ledger/version', 200], ['GET', '/api/v1/ledger/snapshot/pages', 200],
    ]);
    assert.equal(traffic.capture.snapshotBodies.length, 1);
    assert.ok(traffic.capture.snapshotBodies[0].bytes > 0);

    if (!arm.evaluation.ok) {
        process.exitCode = 1;
        if (loaded.memory.rss <= scenario.maxRssBytes) {
            report.diagnostic = await command(phaseRoot, 'isolated', 'phases', true);
            assert.equal(report.diagnostic.exit, 0);
            const phase = report.diagnostic.events.find(({ kind }) => kind === 'query-phases');
            assert.equal(phase?.responseSha256, measured[0].responseSha256);
            assert.ok(phase.constructionPeakRss >= phase.constructionStartRss &&
                phase.pagingPeakRss >= phase.pagingStartRss);
            const setup = report.diagnostic.events.find(({ kind }) => kind === 'client-before-warmup');
            const phaseTraffic = report.diagnostic.events.find(({ kind }) => kind === 'traffic');
            assert.equal(setup?.directRows, 12050);
            assert.equal(setup?.fallbacks, 0);
            assert.deepEqual(phaseTraffic?.capture, traffic.capture);
        }
    }
} finally {
    writeFileSync(resolve(output), JSON.stringify(report, null, 2) + '\n');
    rmSync(temp, { recursive: true, force: true });
}
