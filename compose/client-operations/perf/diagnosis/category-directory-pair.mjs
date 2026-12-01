import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { appendFile, cp, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import { basename, join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { promisify } from 'node:util';
import { ordinaryLedgerCsv, range } from '../cli-fixture.mjs';
import { dailyScenarios } from '../daily-cli-gate.mjs';
import { evaluate } from '../gate.mjs';

const exec = promisify(execFile);
const [base, candidate, backend, output] = process.argv.slice(2).map(path => resolve(path));
assert.equal(basename(base), 'ft');
assert.equal(basename(candidate), 'ft');
assert.equal(process.platform, 'linux');
assert.equal(process.version, 'v26.13.1');
const pg = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(pg.hostname, '127.0.0.1');
assert.match(pg.pathname, /^\/[a-zA-Z0-9_]+_test$/);
await mkdir(output, { recursive: true });
const work = await mkdtemp(join(tmpdir(), 'ft-category-review-'));
const parentEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) =>
    !key.startsWith('FT_') && key !== 'NODE_OPTIONS'));
const email = 'performance@example.test';
const password = 'synthetic-perf-only-password';
const storageKey = randomBytes(32).toString('base64');
const requests = [];
const boundary = dailyScenarios({ requireBudgets: true }).find(value => value.id === 'category.list');
const lanes = { base, candidate };

async function listen(server) {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return server.address().port;
}
const portReservation = createServer();
const port = await listen(portReservation);
await new Promise((done, fail) => portReservation.close(error => error ? fail(error) : done()));
const backendProcess = spawn(backend, [], { env: {
    ...parentEnv, PORT: String(port), FT_HOST: '127.0.0.1', FT_WEB_ORIGIN: 'http://127.0.0.1:5173',
    FT_DATABASE_URL: pg.href, FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
}, stdio: ['ignore', 'pipe', 'pipe'] });
let backendLog = '';
for (const stream of [backendProcess.stdout, backendProcess.stderr])
    stream.on('data', chunk => { backendLog = (backendLog + chunk).slice(-8192); });
const backendExit = once(backendProcess, 'exit');
const proxy = createServer((incoming, outgoing) => {
    const { method, url, headers } = incoming;
    const path = new URL(url, 'http://127.0.0.1').pathname;
    requests.push({ method, path });
    const upstream = request({ hostname: '127.0.0.1', port, method, path: url, headers }, response => {
        outgoing.writeHead(response.statusCode, response.headers);
        response.pipe(outgoing);
    });
    upstream.on('error', error => outgoing.destroy(error));
    incoming.pipe(upstream);
});
try {
    const health = new AbortController();
    try {
        await Promise.race([
            backendExit.then(() => { throw new Error('synthetic backend stopped: ' + backendLog); }),
            (async () => {
                for (let attempt = 0; attempt < 160; attempt++) {
                    const ready = await fetch('http://127.0.0.1:' + port + '/health',
                        { signal: AbortSignal.any([health.signal, AbortSignal.timeout(1000)]) })
                        .then(response => response.ok, () => false);
                    if (ready) return;
                    await sleep(250, undefined, { signal: health.signal });
                }
                throw new Error('synthetic backend readiness timed out: ' + backendLog);
            })(),
        ]);
    } finally { health.abort(); }
    const proxyPort = await listen(proxy);
    const env = { ...parentEnv, FT_CLI_SERVER: 'http://127.0.0.1:' + proxyPort, FT_CLI_STORAGE_KEY: storageKey };
    const author = join(work, 'author');
    async function run(args, { binary = base, state = author, stdin, measured = false, trace } = {}) {
        const argv = [...(measured ? ['-f', 'ft_rss_kib %M', binary] : []), ...args, '--json'];
        const start = performance.now();
        const child = exec(measured ? '/usr/bin/time' : binary, argv, {
            env: { ...env, FT_CLI_STATE_DIR: state, ...(trace && { FT_DIAGNOSTIC_CASH_PHASES: trace }) }, timeout: 120_000, maxBuffer: 16 * 1024 * 1024,
        });
        child.child.stdin.end(stdin);
        const { stdout, stderr } = await child;
        const ms = performance.now() - start;
        const value = JSON.parse(stdout);
        if (!measured) return value;
        const rssBytes = Number(stderr.match(/^ft_rss_kib (\d+)$/m)?.[1]) * 1024;
        assert.ok(Number.isSafeInteger(rssBytes) && rssBytes > 0);
        return { value, ms, rssBytes };
    }
    const login = ['--email', email, '--password-stdin'];
    await run(['auth', 'register', ...login], { stdin: password });
    const created = await run(['workspace', 'create', '--name', 'Synthetic CLI performance']);
    const scope = ['--workspace', created.active_workspace_id];
    const { account } = await run(['account', 'create', '--name', 'Synthetic settlement', '--type', 'cash', '--currency', 'CNY', ...scope]);
    const categories = ['category', 'list', ...scope];
    for (const index of range(0, 20)) {
        const directory = await run(categories);
        await run(['category', 'create', '--name', 'Synthetic category ' + index, '--revision', String(directory.revision), ...scope]);
    }
    const [filename, csv] = ordinaryLedgerCsv();
    const seedFile = join(work, filename);
    await writeFile(seedFile, csv);
    const batch = await run(['import', 'prepare', seedFile, ...scope]);
    assert.equal(batch.files[0].status, 'parsed');
    const choiceFile = join(work, 'choices.json');
    await writeFile(choiceFile, JSON.stringify({
        expected_session_revision: Number(batch.revision),
        previous_plan_id: null,
        account_selections: batch.source_accounts.map(group => ({
            source_account_ref: group.source_account_ref, account_id: account.account_id,
            expected_account_revision: Number(account.account_revision),
        })),
        row_choices: [], relation_choices: [], entry_choices: [],
    }));
    const plan = await run(['import', 'review', batch.batch_id, '--choices', choiceFile, ...scope]);
    assert.equal(plan.summary.create_posted, 3000);
    const confirmed = await run(['import', 'confirm', batch.batch_id, '--review', plan.review_revision, ...scope]);
    assert.equal(confirmed.receipt.summary.created_posted, 3000);
    assert.ok(confirmed.receipt.committed && confirmed.items_complete);
    const wanted = await run(categories);
    assert.equal(wanted.items.filter(item => item.name.startsWith('Synthetic category ')).length, 20);
    const before = join(work, 'auth-only');
    await run(['auth', 'login', ...login], { state: before, stdin: password });
    await run(['workspace', 'use', scope[1]], { state: before });
    const states = {};
    const cold = [];
    for (const [arm, binary] of Object.entries(lanes)) {
        const state = join(work, arm);
        states[arm] = state;
        await cp(before, state, { recursive: true });
        const start = requests.length;
        const initial = await run(categories, { state, binary, measured: true });
        assert.deepEqual(initial.value, wanted);
        const pages = requests.slice(start).filter(entry => entry.path.startsWith('/api/v1/ledger/snapshot')).length;
        assert.ok(pages > 0);
        cold.push({ arm, ms: initial.ms, rssBytes: initial.rssBytes, snapshotRequests: pages });
    }
    const events = { base: [], candidate: [] };
    for (let ordinal = 0; ordinal < 35; ordinal++) {
        const order = ordinal % 2 === 0 ? ['base', 'candidate'] : ['candidate', 'base'];
        for (const arm of order) {
            const start = requests.length;
            const { value, ms, rssBytes } = await run(categories, { binary: lanes[arm], state: states[arm], measured: true });
            assert.deepEqual(value, wanted);
            const network = requests.slice(start);
            assert.ok(network.some(entry => entry.path === '/api/v1/ledger/version'));
            assert.ok(network.every(entry => entry.method === 'GET' && !entry.path.startsWith('/api/v1/ledger/snapshot')));
            const event = { id: boundary.id, asserted: true, ...(ordinal < 5 && { warmup: true }), ms, rssBytes };
            events[arm].push(event);
            await appendFile(join(output, arm + '.jsonl'), JSON.stringify(event) + '\n');
        }
    }
    const trace = join(work, 'category-read.jsonl');
    assert.deepEqual(await run(categories, { binary: candidate, state: states.candidate, trace }), wanted);
    const phases = (await readFile(trace, 'utf8')).trim().split('\n').map(line => JSON.parse(line).phase);
    assert.ok(phases.includes('category_authenticated_read'));
    assert.ok(!phases.includes('ledger_cache_decoded'));
    const result = { cold, observations: Object.fromEntries(Object.entries(events).map(([arm, entries]) => [arm, evaluate([boundary], entries)])) };
    await writeFile(join(output, 'pair-result.json'), JSON.stringify(result, null, 2) + '\n');
} finally {
    if (proxy.listening) await new Promise(done => proxy.close(done));
    backendProcess.kill();
    await backendExit;
    await rm(work, { recursive: true, force: true });
}
