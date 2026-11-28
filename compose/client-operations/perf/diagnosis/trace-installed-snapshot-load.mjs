import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { startRegularHost } from '../regular-host.mjs';

const [executable, output] = process.argv.slice(2);
assert(executable && output);
const temp = mkdtempSync(join(tmpdir(), 'snapshot-phases-'));
const phasesPath = join(temp, 'phases.jsonl');
const email = 'perf-owner@example.test';
const report = { node: process.version, operation: 'ft category list', tracesOnly: true, startedSamples: 0 };
process.env.FT_PERF_KTOR = resolve('compose/backend/build/install/backend/bin/backend');
delete process.env.FT_PERF_ARTIFACTS;
delete process.env.FT_PERF_KEEP_TEST_DATA;

async function run(host, args, { input = '', capture = false } = {}) {
    const env = { ...process.env };
    for (const name of ['NODE_OPTIONS', 'FT_DIAGNOSTIC_CASH_PHASES', 'FT_DIAGNOSTIC_COLUMN_HEAP_DIR']) delete env[name];
    if (capture) env.FT_DIAGNOSTIC_CASH_PHASES = phasesPath;
    const child = spawn(executable, ['--json', ...args, '--server', host.origin], { env, stdio: ['pipe', 'pipe', 'ignore'] });
    const chunks = [];
    child.stdout.on('data', (bytes) => chunks.push(bytes));
    child.stdin.end(input);
    const [code] = await once(child, 'close');
    let body;
    try {
        body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
        throw new Error('Installed ft did not return a valid JSON response');
    }
    assert.equal(code, 0, `installed ft failed with ${body.error?.code ?? 'unknown'}`);
    return body;
}

const host = await startRegularHost();
try {
    host.stateSlot();
    const password = 'perf-only synthetic password 832\n';
    const session = await run(host, ['auth', 'register', '--email', email, '--password-stdin'], { input: password });
    const workspace = session.active_workspace_id ??
        (await run(host, ['workspace', 'create', '--name', 'Perf main workspace'])).active_workspace_id;
    assert.ok(typeof workspace === 'string');
    const fixture = host.seed(email, workspace);
    assert.equal(fixture.rows.length, 3000);
    const active = await run(host, ['workspace', 'use', fixture.workspaces[0]]);
    assert.equal(active.active_workspace_id, fixture.workspaces[0]);

    const mark = host.requestMark();
    report.startedSamples = 1;
    const result = await run(host, ['category', 'list', '--workspace', fixture.workspaces[0]], { capture: true });
    assert.ok(Array.isArray(result.items) && result.revision !== undefined);
    report.categoryCount = result.items.length;
    const requests = ['/api/v1/auth/session', '/api/v1/ledger/version', '/api/v1/ledger/snapshot/pages'];
    report.requests = requests.map((path) => ({ path, count: host.requestCount(mark, 'GET', path) }));
    assert.ok(report.requests.every(({ count }) => count === 1) && host.requestMark() - mark === 3);
    report.phases = readFileSync(phasesPath, 'utf8').trim().split('\n').map(JSON.parse);
    const selected = report.phases.filter(({ phase }) => phase.startsWith('snapshot_') || phase === 'ledger_snapshot_written');
    assert.deepEqual(selected.map(({ phase }) => phase), [
        'snapshot_category_start', 'snapshot_body_start', 'snapshot_utf8_ready', 'snapshot_page_json_ready',
        'snapshot_page_typed_ready', 'snapshot_facts_ready', 'snapshot_cache_save_start',
        'ledger_snapshot_written', 'snapshot_cache_save_end', 'snapshot_category_return',
    ]);
    assert.equal(selected.at(-1).count, 3000);
    assert.equal(report.phases.some(({ phase }) => phase === 'ledger_graph_start' || phase === 'ledger_graph_ready'), false);
    report.valid = true;
} finally {
    try {
        await host.close();
    } finally {
        if (!report.phases) {
            try { report.phases = readFileSync(phasesPath, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse); }
            catch (error) { if (error.code !== 'ENOENT') throw error; }
        }
        writeFileSync(output, JSON.stringify(report, null, 2) + '\n');
        rmSync(temp, { recursive: true, force: true });
    }
}
