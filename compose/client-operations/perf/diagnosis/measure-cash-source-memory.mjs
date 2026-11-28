import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { cashListFixture } from './cash-list-cache-fixture.mjs';
import { measureCommand } from '../large-measure.mjs';

const [installDir, report] = process.argv.slice(2);
assert(installDir && report && process.env.GITHUB_ACTIONS === 'true' && process.env.FT_DIAGNOSTIC_SQLITE_EXTENSION);
const host = await import(pathToFileURL(resolve(installDir, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const ft = resolve(installDir, 'node_modules/.bin/ft');
const preload = fileURLToPath(new URL('./cash-source-process-samples.cjs', import.meta.url));
const control = fileURLToPath(new URL('./cash-source-read-control.mjs', import.meta.url));
const email = 'memory-sample@example.invalid';
const token = 'synthetic-source-memory';
const key = Buffer.alloc(32, 19).toString('base64');
const root = mkdtempSync(join(tmpdir(), 'private-ft-source-memory-'));
const evidence = { checks: {}, sizes: [] };
const server = createServer(request => request.socket.destroy());
const cliArguments = ['cash', 'list', '--limit', '20', '--json'];
const mib = 1024 * 1024;

function prepare(directory, origin, desiredBytes) {
    const snapshot = cashListFixture();
    const bindings = snapshot.facts.cash_source_bindings;
    const syncedAt = snapshot.facts.cash_transactions[0].created_at;
    const session = { user: { email }, active_workspace_id: snapshot.workspace_id,
        workspaces: [{ id: snapshot.workspace_id, name: 'Synthetic', role: 'editor' }] };
    const state = { generation: 'synthetic', ledger: { snapshot, synced_at: syncedAt } };
    for (const row of bindings) row.coverage = { fixture: '' };
    const empty = Buffer.byteLength(JSON.stringify(state));
    const pad = 's'.repeat(Math.ceil((desiredBytes - empty) / bindings.length));
    for (const row of bindings) row.coverage.fixture = pad;
    const payload = JSON.stringify(state);
    assert(Buffer.byteLength(payload) >= desiredBytes && Buffer.byteLength(payload) - desiredBytes < bindings.length);
    process.env.FT_CLI_STATE_DIR = directory;
    process.env.FT_CLI_STORAGE_KEY = key;
    const store = host.openStore(origin, true);
    assert(!store.error);
    let saved = false;
    try {
        store.write('session', JSON.stringify({ token, session }));
        const slot = store.workspaceSlot(token, email, snapshot.workspace_id);
        store.write(slot, payload);
        saved = true;
        return { sourceBytes: Buffer.byteLength(payload), workspace: snapshot.workspace_id };
    } finally {
        store.close(saved);
    }
}

try {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const origin = 'http://127.0.0.1:' + server.address().port;
    let expected;
    for (const size of [2, 16, 32, 60]) {
        const directory = join(root, 'fixture-' + size);
        const { sourceBytes, workspace } = prepare(directory, origin, size * mib);
        const fixture = { sourceBytes, rows: 512, samples: {} };
        evidence.sizes.push(fixture);
        const env = { ...process.env, FT_CLI_STATE_DIR: directory, FT_CLI_SERVER: origin,
            FT_CLI_STORAGE_KEY: key, FT_DIAGNOSTIC_CASH_DEFAULT: '1' };
        const build = await measureCommand(ft, cliArguments, { env: { ...env, FT_DIAGNOSTIC_CASH_LIST: 'build' },
            timeoutMs: 120_000, outputDir: root, label: 'seed-' + size });
        expected ??= build.value;
        assert(isDeepStrictEqual(expected, build.value), 'Varying only source evidence must not change the page');
        for (const [name, mode] of [['plain', 'cli'], ['trace', 'cli'], ['readControl', 'host']]) {
            const trace = join(root, size + '-' + name + '.jsonl');
            const sample = await measureCommand(mode === 'cli' ? ft : process.execPath,
                mode === 'cli' ? cliArguments : [control, installDir, origin, token, email, workspace],
                { env: { ...env, FT_DIAGNOSTIC_CASH_LIST: 'strict', ...(name === 'plain' ? {} : {
                    NODE_OPTIONS: '--require=' + preload,
                    FT_DIAGNOSTIC_CASH_PHASES: trace, FT_DIAGNOSTIC_SOURCE_MEMORY: '1',
                }) }, timeoutMs: 30_000, outputDir: root, label: name + '-' + size });
            assert(mode === 'cli' ? isDeepStrictEqual(expected, sample.value) : sample.value.read,
                'Measured process must preserve the complete sovereign query result or read only the sealed source');
            const entry = { ms: sample.ms, peakRssBytes: sample.rssBytes };
            fixture.samples[name] = entry;
            if (name === 'plain') continue;
            entry.phases = readFileSync(trace, 'utf8').trim().split('\n').map(line => JSON.parse(line));
            const bytes = phase => entry.phases.filter(sample => sample.phase === phase)
                .reduce((total, sample) => total + sample.count, 0);
            assert.equal(entry.phases[0].phase, 'process_start');
            assert.equal(entry.phases.at(-1).phase, 'process_output_complete');
            assert.equal(bytes('diagnostic_source_chunk_read'), sourceBytes);
            assert.equal(bytes('diagnostic_source_chunk_update'), mode === 'cli' ? sourceBytes : 0);
            assert.equal(bytes('diagnostic_source_ciphertext_read'), sourceBytes + 28);
            assert.equal(entry.phases.some(sample => sample.phase === 'diagnostic_source_authenticated'), mode === 'cli');
            assert.equal(entry.phases.some(sample => sample.phase === 'diagnostic_default_first_hit'), mode === 'cli');
            assert(!entry.phases.some(sample => sample.phase === 'ledger_cache_decoded'), 'Only the sealed source should be read');
            assert(entry.phases.every(sample => ['rss', 'heapUsed', 'external', 'arrayBuffers', 'maxRssBytes']
                .every(field => Number.isSafeInteger(sample[field]) && sample[field] >= 0)));
        }
    }
    evidence.checks.identicalDefaultPageAtAllSourceSizes = true;
    evidence.checks.controlReadsCiphertextWithoutBusinessOutput = true;
    evidence.checks.strictCommandAuthenticatesOriginalAndHitsDefaultCache = true;
} finally {
    try { writeFileSync(report, JSON.stringify(evidence)); }
    finally {
        try { await new Promise(resolve => server.close(resolve)); }
        finally { rmSync(root, { recursive: true, force: true }); }
    }
}
