import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { cashListScaleFixture } from './cash-list-scale-fixture.mjs';

const [installed, output] = process.argv.slice(2);
assert(installed && output);
const root = mkdtempSync(join(tmpdir(), 'private-cash-query-'));
const count = { transactions: 384, entries: 320, bindings: 1152, relations: 64, transfers: 1 };
const result = { node: process.version, fixture: count, sampledProcesses: 0 };
try {
    const socket = createServer((connection) => connection.destroy());
    socket.listen(0, '127.0.0.1');
    await once(socket, 'listening');
    const origin = 'http://127.0.0.1:' + socket.address().port;
    await new Promise((done, reject) => socket.close((error) => error ? reject(error) : done()));

    const snapshot = cashListScaleFixture(count, null);
    const email = 'cash-query-retention@example.invalid';
    const token = 'synthetic-retention-session';
    const session = {
        user: { email }, active_workspace_id: snapshot.workspace_id,
        workspaces: [{ id: snapshot.workspace_id, name: 'Synthetic query test', role: 'editor' }],
    };
    const ledger = JSON.stringify({ generation: 'fixture', ledger: {
        snapshot, synced_at: snapshot.facts.cash_transactions[0].created_at,
    } });
    const state = join(root, 'state');
    const key = Buffer.alloc(32, 138).toString('base64');
    const installedHost = pathToFileURL(resolve(installed, 'node_modules/finance-tracker-cli/lib/host.mjs'));
    const { openStore } = await import(installedHost);
    process.env.FT_CLI_STATE_DIR = state;
    process.env.FT_CLI_STORAGE_KEY = key;
    const cache = openStore(origin, true);
    assert.ok(!cache.error);
    let saved = false;
    try {
        cache.write('session', JSON.stringify({ token, session }));
        cache.write(cache.workspaceSlot(token, email, snapshot.workspace_id), ledger);
        saved = true;
    } finally {
        cache.close(saved);
    }

    const trace = join(root, 'phases.jsonl');
    const allocation = join(root, 'allocation.json');
    const env = { ...process.env, FT_CLI_SERVER: origin, FT_CLI_STATE_DIR: state, FT_CLI_STORAGE_KEY: key,
        FT_DIAGNOSTIC_CASH_PHASES: trace, FT_DIAGNOSTIC_QUERY_ALLOCATION: allocation };
    delete env.NODE_OPTIONS;
    delete env.FT_DIAGNOSTIC_COLUMN_HEAP_DIR;
    delete env.FT_DIAGNOSTIC_QUERY_HEAP;
    delete env.FT_DIAGNOSTIC_CASH_LIST;
    const bin = resolve(installed, 'node_modules/.bin/ft');
    const child = spawn(bin, ['cash', 'list', '--limit', '20', '--start-index', '0', '--json'],
        { env, stdio: ['ignore', 'pipe', 'ignore'] });
    const chunks = [];
    child.stdout.on('data', (bytes) => chunks.push(bytes));
    const [exit] = await once(child, 'close');
    let value;
    try {
        value = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
        throw new Error('Installed ft did not return a valid JSON response');
    }
    assert.equal(exit, 0, `Installed ft failed with ${value.error?.code ?? 'unknown'}`);

    const phases = readFileSync(trace, 'utf8').trim().split('\n').map(JSON.parse);
    result.phases = phases;
    result.cachePlainBytes = Buffer.byteLength(ledger);
    const phase = (name) => phases.find(({ phase }) => phase === name);
    assert.equal(value.page.items.length, 20);
    // The command defaults to hiding zero net amounts, including the test transfer.
    assert.equal(value.page.total_count, count.entries - count.transfers);
    result.visibleEntries = value.page.total_count;
    assert.equal(value.offline, true);
    assert.equal(phase('ledger_projection_facts')?.count, count.transactions);
    assert.equal(phase('ledger_entries')?.count, count.entries);
    assert.equal(phase('ledger_option_transfer_views')?.count, count.transfers);
    assert.ok(phase('ledger_graph_start').timeMs < phase('ledger_query_constructed').timeMs);
    assert.ok(phase('ledger_query_constructed').timeMs < phase('ledger_items_ready').timeMs);
    result.allocation = JSON.parse(readFileSync(allocation, 'utf8'));
    assert.ok(result.allocation.businessSamples > 0 && result.allocation.businessBytes > 0);
    assert.ok(result.allocation.exportForcesGc &&
        result.allocation.settings.includeObjectsCollectedByMajorGC &&
        result.allocation.settings.includeObjectsCollectedByMinorGC);
    result.sampledProcesses = 1;
    result.valid = true;
} finally {
    try { writeFileSync(output, JSON.stringify(result, null, 2) + '\n'); }
    finally { rmSync(root, { recursive: true, force: true }); }
}
