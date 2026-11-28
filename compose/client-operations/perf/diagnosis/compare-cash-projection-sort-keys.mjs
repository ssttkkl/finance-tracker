import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { cashListScaleFixture } from './cash-list-scale-fixture.mjs';

const [base, candidate, output] = process.argv.slice(2);
assert(base && candidate && output);
const temp = mkdtempSync(join(tmpdir(), 'verify-cash-sort-keys-'));
const fixture = { transactions: 384, entries: 320, bindings: 1152, relations: 64, transfers: 1 };
const result = { node: process.version, fixture, samples: [] };
try {
    const socket = createServer((connection) => connection.destroy());
    socket.listen(0, '127.0.0.1');
    await once(socket, 'listening');
    const origin = 'http://127.0.0.1:' + socket.address().port;
    await new Promise((done, reject) => socket.close((error) => error ? reject(error) : done()));

    const snapshot = cashListScaleFixture(fixture, null);
    const email = 'cash-query-retention@example.invalid';
    const token = 'synthetic-retention-session';
    const session = {
        user: { email }, active_workspace_id: snapshot.workspace_id,
        workspaces: [{ id: snapshot.workspace_id, name: 'Synthetic query test', role: 'editor' }],
    };
    const initial = join(temp, 'seed');
    const key = Buffer.alloc(32, 138).toString('base64');
    const { openStore } = await import(pathToFileURL(resolve(base, 'node_modules/finance-tracker-cli/lib/host.mjs')));
    process.env.FT_CLI_STATE_DIR = initial;
    process.env.FT_CLI_STORAGE_KEY = key;
    const cache = openStore(origin, true);
    assert.ok(!cache.error);
    let saved = false;
    try {
        cache.write('session', JSON.stringify({ token, session }));
        cache.write(cache.workspaceSlot(token, email, snapshot.workspace_id), JSON.stringify({
            generation: 'fixture', ledger: { snapshot, synced_at: snapshot.facts.cash_transactions[0].created_at },
        }));
        saved = true;
    } finally {
        cache.close(saved);
    }

    async function observe(label, variant) {
        const state = join(temp, label);
        cpSync(initial, state, { recursive: true, preserveTimestamps: true });
        const bin = resolve(variant, 'node_modules/.bin/ft');
        const rssPath = join(temp, label + '.rss');
        const env = { ...process.env, FT_CLI_SERVER: origin, FT_CLI_STATE_DIR: state, FT_CLI_STORAGE_KEY: key };
        for (const name of Object.keys(env)) if (name.startsWith('FT_DIAGNOSTIC_') || name === 'NODE_OPTIONS') delete env[name];
        const start = performance.now();
        const child = spawn('/usr/bin/time', ['-f', '%M', '-o', rssPath, bin,
            'cash', 'list', '--limit', '20', '--start-index', '0', '--json'],
        { env, stdio: ['ignore', 'pipe', 'ignore'] });
        const blocks = [];
        child.stdout.on('data', (bytes) => blocks.push(bytes));
        const [exit] = await once(child, 'close');
        const ms = performance.now() - start;
        const stdout = Buffer.concat(blocks);
        let response;
        try { response = JSON.parse(stdout.toString('utf8')); }
        catch { throw new Error('Installed ft did not return valid diagnostic JSON'); }
        assert.equal(exit, 0, `Installed ft failed with ${response.error?.code ?? 'unknown'}`);
        assert.equal(response.offline, true);
        assert.equal(response.page.items.length, 20);
        assert.equal(response.page.total_count, fixture.entries - fixture.transfers);
        assert.ok(response.page.monthly_summaries.length > 0);
        const rssBytes = Number(readFileSync(rssPath, 'utf8').trim()) * 1024;
        assert.ok(Number.isSafeInteger(rssBytes) && rssBytes > 0);
        return { label, ms, rssBytes, digest: createHash('sha256').update(stdout).digest('hex'), bytes: stdout.length };
    }
    for (const [name, variant] of [['base-1', base], ['candidate-1', candidate], ['candidate-2', candidate], ['base-2', base]]) {
        result.samples.push(await observe(name, variant));
    }
    assert.equal(new Set(result.samples.map(({ digest }) => digest)).size, 1);
    result.valid = true;
} finally {
    try { writeFileSync(output, JSON.stringify(result, null, 2) + '\n'); }
    finally { rmSync(temp, { recursive: true, force: true }); }
}
