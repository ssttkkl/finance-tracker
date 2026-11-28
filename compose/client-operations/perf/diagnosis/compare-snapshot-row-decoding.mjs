import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { cpSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { startRegularHost } from '../regular-host.mjs';

const [executable, output] = process.argv.slice(2);
assert(executable && output);
const { openStore } = await import(pathToFileURL(join(dirname(realpathSync(executable)), '../lib/host.mjs')));
const temp = mkdtempSync(join(tmpdir(), 'direct-snapshot-rows-'));
const email = 'perf-owner@example.test';
const report = { node: process.version, samples: [], stages: [] };
process.env.FT_PERF_KTOR = resolve('compose/backend/build/install/backend/bin/backend');
delete process.env.FT_PERF_ARTIFACTS;
delete process.env.FT_PERF_KEEP_TEST_DATA;

const sha256 = (text) => createHash('sha256').update(text).digest('hex');

async function run(host, args, options = {}) {
    const { input = '', state, direct, trace, rssPath } = options;
    const env = { ...process.env };
    for (const name of ['NODE_OPTIONS', 'FT_DIAGNOSTIC_CASH_PHASES', 'FT_DIAGNOSTIC_COLUMN_HEAP_DIR',
        'FT_DIAGNOSTIC_DIRECT_SNAPSHOT_ROWS']) delete env[name];
    if (state) env.FT_CLI_STATE_DIR = state;
    if (direct) env.FT_DIAGNOSTIC_DIRECT_SNAPSHOT_ROWS = '1';
    if (trace) env.FT_DIAGNOSTIC_CASH_PHASES = trace;
    const command = ['--json', ...args, '--server', host.origin];
    const start = performance.now();
    const child = rssPath
        ? spawn('/usr/bin/time', ['-f', '%M', '-o', rssPath, executable, ...command], { env, stdio: ['pipe', 'pipe', 'ignore'] })
        : spawn(executable, command, { env, stdio: ['pipe', 'pipe', 'ignore'] });
    const chunks = [];
    child.stdout.on('data', (bytes) => chunks.push(bytes));
    child.stdin.end(input);
    const [code] = await once(child, 'close');
    const durationMs = performance.now() - start;
    let body;
    try {
        body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
        throw new Error('Installed ft did not return a valid JSON response');
    }
    assert.equal(code, 0, `Installed ft failed with ${body.error?.code ?? 'unknown'}`);
    return { body, durationMs };
}

function authenticatedSnapshotDigest(host, state, initial, master, workspace) {
    process.env.FT_CLI_STATE_DIR = state;
    process.env.FT_CLI_STORAGE_KEY = master;
    const store = openStore(host.origin, false);
    assert.ok(!store.error);
    try {
        const binding = JSON.parse(store.read('session'));
        const slot = store.workspaceSlot(binding.token, binding.session.user.email, workspace);
        const manifest = store.readLedgerManifest(slot);
        assert.ok(manifest?.workspace === workspace);
        const plaintext = store.readLedgerSnapshot(slot, manifest);
        // Select the exact emitted value between the cache envelope's snapshot and last synced_at.
        const start = plaintext.indexOf('"ledger":{"snapshot":') + '"ledger":{"snapshot":'.length;
        const end = plaintext.lastIndexOf(',"synced_at":');
        assert.ok(start > '"ledger":{"snapshot":'.length && end > start && plaintext[start] === '{');
        const exactSnapshot = plaintext.slice(start, end);
        return { bytes: Buffer.byteLength(exactSnapshot), digest: sha256(exactSnapshot), ledgerSeq: manifest.ledgerSeq };
    } finally {
        try { store.close(false); } finally {
            process.env.FT_CLI_STATE_DIR = initial;
            process.env.FT_CLI_STORAGE_KEY = master;
        }
    }
}

const host = await startRegularHost();
try {
    host.stateSlot();
    const seed = process.env.FT_CLI_STATE_DIR;
    const master = process.env.FT_CLI_STORAGE_KEY;
    const { body: session } = await run(host, ['auth', 'register', '--email', email, '--password-stdin'],
        { input: 'perf-only synthetic password 832\n' });
    const workspace = session.active_workspace_id ??
        (await run(host, ['workspace', 'create', '--name', 'Perf main workspace'])).body.active_workspace_id;
    assert.ok(typeof workspace === 'string');
    const fixture = host.seed(email, workspace);
    assert.equal(fixture.rows.length, 3000);
    const selectedWorkspace = fixture.workspaces[0];
    const { body: selected } = await run(host, ['workspace', 'use', selectedWorkspace]);
    assert.equal(selected.active_workspace_id, selectedWorkspace);

    let expected;
    async function observe(tag, direct, trace) {
        const directory = join(temp, tag);
        cpSync(seed, directory, { recursive: true, preserveTimestamps: true });
        const tracePath = trace ? join(temp, tag + '.jsonl') : undefined;
        const rssPath = join(temp, tag + '.rss');
        const mark = host.requestMark();
        const result = await run(host, ['category', 'list', '--workspace', selectedWorkspace],
            { state: directory, direct, trace: tracePath, rssPath });
        assert.ok(Array.isArray(result.body.items) && result.body.revision !== undefined);
        const rssBytes = Number(readFileSync(rssPath, 'utf8').trim()) * 1024;
        assert.ok(Number.isSafeInteger(rssBytes) && rssBytes > 0);
        const requests = ['/api/v1/auth/session', '/api/v1/ledger/version', '/api/v1/ledger/snapshot/pages'];
        assert.equal(host.requestMark() - mark, 3);
        assert.ok(requests.every((path) => host.requestCount(mark, 'GET', path) === 1));
        const proof = { snapshot: authenticatedSnapshotDigest(host, directory, seed, master, selectedWorkspace),
            output: sha256(JSON.stringify(result.body)) };
        if (expected === undefined) expected = proof;
        else assert.deepEqual(proof, expected);
        const record = { tag, direct, rssBytes, durationMs: result.durationMs, requests, proof };
        if (tracePath) {
            const phases = readFileSync(tracePath, 'utf8').trim().split('\n').map(JSON.parse);
            const path = phases.find(({ phase }) => phase === (direct ? 'snapshot_direct_rows' : 'snapshot_page_json_ready'));
            assert.equal(path?.count, 12050);
            assert.equal(phases.some(({ phase }) => phase === 'snapshot_direct_fallback' || phase === 'ledger_graph_start'), false);
            assert.equal(phases.find(({ phase }) => phase === 'snapshot_category_return')?.count, 3000);
            report.stages.push({ ...record, phases });
        }
        return record;
    }

    report.warmup = await observe('warmup', false, false);
    for (const [tag, direct] of [['legacy-1', false], ['direct-1', true], ['direct-2', true], ['legacy-2', false]]) {
        report.samples.push(await observe(tag, direct, false));
    }
    await observe('legacy-phases', false, true);
    await observe('direct-phases', true, true);
    report.valid = true;
} finally {
    try { await host.close(); }
    finally {
        writeFileSync(output, JSON.stringify(report, null, 2) + '\n');
        rmSync(temp, { recursive: true, force: true });
    }
}
