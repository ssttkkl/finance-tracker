import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { appendFile, cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { performance } from 'node:perf_hooks';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { ordinaryImportSources, ordinaryLedgerCsv, range } from './cli-fixture.mjs';

const exec = promisify(execFile);
const PASSWORD = 'synthetic-perf-only-password';
const EMAIL = 'performance@example.test';
const bindAddress = '127.0.0.1';
const root = resolve(import.meta.dirname, '../../..');
const events = process.env.FT_PERF_EVENTS;
const reviewEvidence = process.env.FT_PERF_REVIEW_EVIDENCE;
const postgres = process.env.FT_TEST_POSTGRES_URL;
if (postgres) {
    const target = new URL(postgres);
    assert.equal(target.protocol, 'postgresql:');
    assert.equal(target.hostname, bindAddress);
    assert.match(target.pathname, /^\/[a-zA-Z0-9_]+_test$/);
}
const installedFt = resolve(process.env.FT_PERF_FT ?? '.');
const backend = resolve(process.env.FT_PERF_BACKEND ?? join(root, 'compose/backend/build/install/backend/bin/backend'));
const hostEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) =>
    !key.startsWith('FT_') && key !== 'NODE_OPTIONS'));

assert.ok(events, 'FT_PERF_EVENTS is required');
assert.equal(basename(installedFt), 'ft', 'FT_PERF_FT must point to the installed ft entry');
assert.equal(basename(dirname(installedFt)), '.bin', 'Install the npm archive before benchmarking');
assert.ok(['linux', 'darwin'].includes(process.platform), 'GNU time (Linux) or BSD time (macOS) is required');

function sampleCount(name, fallback) {
    const number = process.env[name] === undefined ? fallback : Number(process.env[name]);
    assert.ok(Number.isInteger(number) && number >= 0 && number <= 1000, `invalid ${name}`);
    return number;
}

const warmups = sampleCount('FT_PERF_WARMUPS', 5);
const samples = sampleCount('FT_PERF_SAMPLES', 30);
assert.ok(samples > 0, 'at least one measured sample is required');

const ids = [
    'cli.help',
    'cli.cash-list',
    'cli.cash-summary',
    'cli.import-items',
    'cli.import-item',
    'cli.import-processing',
];
const selected = new Set(process.env.FT_PERF_ONLY?.split(',') ?? ids);
for (const id of selected) assert.ok(ids.includes(id), `unknown CLI benchmark ${id}`);
const needsImport = [...selected].some(id => id.startsWith('cli.import-'));
const needsLedger = needsImport || selected.has('cli.cash-list') || selected.has('cli.cash-summary');

const work = await mkdtemp(join(tmpdir(), 'ft-perf-cli-'));
const env = {
    ...hostEnv,
    FT_CLI_STATE_DIR: join(work, 'state'),
    FT_CLI_STORAGE_KEY: randomBytes(32).toString('base64'),
};
const log = [];
let offline = false;
let revoked = false;
let interruptedReviewVersion = false;

function listen(server) {
    server.listen(0, bindAddress);
    return once(server, 'listening').then(() => server.address().port);
}

function close(server) {
    return new Promise((done, fail) => server.close(error => error ? fail(error) : done()));
}

async function run(args, { measured = false, stdin, trace, expectedError, startedProcess, binary = installedFt, state = env.FT_CLI_STATE_DIR } = {}) {
    const command = measured ? '/usr/bin/time' : binary;
    const timeArgs = process.platform === 'linux' ? ['-f', 'ft_rss_kib %M'] : ['-l'];
    const argv = [...(measured ? [...timeArgs, binary] : []), ...args, '--json'];
    const started = performance.now();
    const child = exec(command, argv, {
        env: { ...env, FT_CLI_STATE_DIR: state, ...(trace ? { FT_DIAGNOSTIC_CASH_PHASES: trace } : {}) }, timeout: 120_000, maxBuffer: 16 * 1024 * 1024 });
    child.child.stdin.end(stdin);
    startedProcess?.(child.child);
    let output;
    try {
        output = await child;
    } catch (error) {
        if (expectedError) {
            assert.equal(JSON.parse(error.stdout).error.code, expectedError);
            return;
        }
        throw new Error(`ft ${args.slice(0, 2).join(' ')} stopped (${error.signal ?? error.code}): ${error.stderr?.slice(-1800) ?? error.message}\n${error.stdout?.slice(-700) ?? ''}`);
    }
    assert.equal(expectedError, undefined, 'expected the CLI to reject the operation');
    const ms = performance.now() - started;
    const value = JSON.parse(output.stdout);
    assert.ok(value && typeof value === 'object' && !value.error, `unexpected ft ${args[0]} result`);
    if (!measured) return value;
    const rssMatch = process.platform === 'linux'
        ? output.stderr.match(/^ft_rss_kib (\d+)$/m)
        : output.stderr.match(/^\s*(\d+)\s+maximum resident set size$/m);
    assert.ok(rssMatch, 'child peak RSS missing');
    const rssBytes = Number(rssMatch[1]) * (process.platform === 'linux' ? 1024 : 1);
    assert.ok(rssBytes > 0 && Number.isSafeInteger(rssBytes), 'invalid child peak RSS');
    return { value, ms, rssBytes };
}

async function startBackend() {
    const reservation = createServer();
    const port = await listen(reservation);
    await close(reservation);
    let output = '';
    const child = spawn(backend, [], {
        env: {
            ...hostEnv,
            PORT: String(port),
            FT_HOST: bindAddress,
            FT_WEB_ORIGIN: 'http://127.0.0.1:5173',
            FT_DATABASE_URL: postgres ?? `sqlite+pysqlite:///${join(work, 'ledger_test.db')}`,
            FT_IMPORT_STAGING_BACKEND: 'memory',
            FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
        },
        stdio: ['ignore', 'pipe', 'pipe'],
    });
    for (const stream of [child.stdout, child.stderr]) {
        stream.on('data', chunk => { output = (output + chunk).slice(-8192); });
    }
    const stopped = once(child, 'exit');
    // Observe spawn errors even if health polling is in progress.
    stopped.catch(() => {});
    const proxy = createServer((incoming, outgoing) => {
        if (offline) {
            incoming.destroy();
            return;
        }
        const { method, url, headers } = incoming;
        const path = new URL(url, 'http://127.0.0.1').pathname;
        log.push({ method, path });
        if (revoked && path === '/api/v1/auth/session') {
            outgoing.writeHead(200, { 'Content-Type': 'application/json' });
            outgoing.end(JSON.stringify({ user: { email: EMAIL }, active_workspace_id: null, workspaces: [] }));
            return;
        }
        if (interruptedReviewVersion && path === '/api/v1/ledger/version') {
            outgoing.writeHead(200, { 'Content-Type': 'application/json' });
            outgoing.end(JSON.stringify({ ledger_seq: '999999999' }));
            return;
        }
        if (interruptedReviewVersion && path.startsWith('/api/v1/ledger/snapshot')) {
            incoming.destroy();
            return;
        }
        const forward = request({ hostname: bindAddress, port, method, path: url, headers }, response => {
            outgoing.writeHead(response.statusCode, response.headers);
            response.pipe(outgoing);
        });
        forward.on('error', error => outgoing.destroy(error));
        incoming.pipe(forward);
    });
    const health = new AbortController();
    try {
        const address = `http://${bindAddress}:${port}`;
        await Promise.race([
            stopped.then(([code, signal]) => { throw new Error(`backend exited (${signal ?? code})\n${output}`); }),
            (async () => {
                for (let attempt = 0; attempt < 160; attempt++) {
                    const signal = AbortSignal.any([health.signal, AbortSignal.timeout(1000)]);
                    const ready = await fetch(address + '/health', { signal })
                        .then(response => response.ok, () => false);
                    if (ready) return;
                    await delay(250, undefined, { signal: health.signal });
                }
                throw new Error(`backend health deadline\n${output}`);
            })(),
        ]);
        env.FT_CLI_SERVER = `http://${bindAddress}:${await listen(proxy)}`;
    } catch (error) {
        child.kill();
        throw error;
    } finally {
        health.abort();
    }
    return async () => {
        await close(proxy);
        child.kill();
        await stopped;
    };
}

async function runFixture() {
    const session = await run(['auth', 'register', '--email', EMAIL, '--password-stdin'], { stdin: PASSWORD });
    assert.equal(session.user.email, EMAIL);
    const name = 'Synthetic CLI performance';
    const created = await run(['workspace', 'create', '--name', name]);
    const workspace = created.active_workspace_id;
    assert.ok(workspace && created.workspaces.some(value => value.id === workspace && value.name === name));
    const scope = ['--workspace', workspace];
    const fixtureHash = createHash('sha256');
    async function prepare(files, measured = false) {
        const paths = [];
        for (const [name, content] of files) {
            const path = join(work, name);
            await writeFile(path, content, { flag: 'wx' });
            fixtureHash.update(name).update('\0').update(content);
            paths.push(path);
        }
        const command = await run(['import', 'prepare', ...paths, ...scope], { measured });
        const result = measured ? command.value : command;
        if (measured) await writeFile(join(reviewEvidence, 'prepare.json'), JSON.stringify({ ms: command.ms, rssBytes: command.rssBytes }));
        assert.equal(result.files.length, files.length);
        assert.ok(result.files.every(file => file.status === 'parsed'), JSON.stringify(result.files));
        assert.equal(result.source_accounts.length, 1);
        return result;
    }
    async function review(batch, measured = false) {
        const choices = join(work, `choices-${batch.batch_id}.json`);
        await writeFile(choices, JSON.stringify({
            expected_session_revision: Number(batch.revision),
            previous_plan_id: null,
            account_selections: batch.source_accounts.map(group => ({
                source_account_ref: group.source_account_ref,
                account_id: account.account_id,
                expected_account_revision: Number(account.account_revision),
            })),
            row_choices: [], relation_choices: [], entry_choices: [],
        }));
        const result = await run(['import', 'review', batch.batch_id, '--choices', choices, ...scope], { measured });
        const value = measured ? result.value : result;
        if (measured) await writeFile(join(reviewEvidence, 'setup.json'), JSON.stringify({ ms: result.ms, rssBytes: result.rssBytes }));
        assert.equal(value.workspace_id, workspace);
        assert.equal(value.session_id, batch.batch_id);
        assert.equal(value.can_commit, true);
        return value;
    }

    const { account } = await run(['account', 'create', '--name', 'Synthetic settlement', '--type', 'cash',
        '--currency', 'CNY', ...scope]);
    assert.ok(account.account_id);
    const baseline = await prepare([ordinaryLedgerCsv()]);
    const ledgerFixture = fixtureHash.copy().digest('hex');
    const baselineReview = await review(baseline);
    assert.equal(baselineReview.summary.create_posted, 3000);
    const committed = await run(['import', 'confirm', baseline.batch_id, '--review', baselineReview.review_revision, ...scope]);
    assert.ok(committed.items_complete && committed.receipt.committed);
    assert.equal(committed.receipt.summary.created_posted, 3000);
    const verifyCash = value => {
        assert.equal(value.ledger_seq, committed.receipt.ledger_seq);
        assert.equal(value.workspace_id, workspace);
        assert.equal(value.offline, false);
    };

    let verifyReviewedDisplay;
    const scenarios = {
        'cli.cash-list': {
            fixture: ledgerFixture,
            args: ['cash', 'list', '--start-index', '0', '--limit', '20', ...scope],
            verify(value) {
                verifyCash(value);
                assert.equal(value.page.total_count, 3000);
                assert.equal(value.page.items.length, 20);
                assert.equal(new Set(value.page.items.map(item => item.projection_id)).size, 20);
                assert.equal(value.page.items_after, 2980);
                assert.ok(value.page.items.every(item => item.currency === 'CNY' && /^-?12\.4(?:0+)?$/.test(item.amount)));
            },
        },
        'cli.cash-summary': {
            fixture: ledgerFixture,
            args: ['cash', 'summary', ...scope],
            verify(value) {
                verifyCash(value);
                assert.equal(value.pending_item_count, 0);
                assert.deepEqual(value.months.map(month => month.month).sort(),
                    range(1, 13).map(month => `2026-${String(month).padStart(2, '0')}`));
                for (const month of value.months) {
                    assert.equal(month.currencies.length, 1);
                    const { currency, income, expense } = month.currencies[0];
                    assert.equal(currency, 'CNY');
                    assert.match(income, /^0(?:\.0+)?$/);
                    assert.match(expense, /^-3100(?:\.0+)?$/);
                }
            },
        },
    };
    if (needsImport) {
        const batch = await prepare(ordinaryImportSources(), Boolean(reviewEvidence));
        const fixture = fixtureHash.digest('hex');
        const plan = await review(batch, Boolean(reviewEvidence));
        assert.deepEqual(plan.file_results.map(file => file.recognized_row_count), [300, 350, 350]);
        assert.equal(plan.summary.create_posted, 985);
        assert.equal(plan.summary.duplicate, 10);
        assert.equal(plan.summary.skip, 5);
        assert.equal(plan.item_counts.confirmed, 985);
        const first = plan.items[0];
        assert.ok(first?.detail_available && first.member_refs[0]?.row_ref);
        if (reviewEvidence) verifyReviewedDisplay = async () => {
            const evidenceFile = join(reviewEvidence, 'cache-contract.json');
            const list = ['import', 'items', batch.batch_id, '--limit', '20', ...scope];
            const readStart = log.length;
            const firstPage = await run(list);
            const nextPage = await run([...list, '--cursor', firstPage.next_cursor]);
            assert.deepEqual(nextPage.items, plan.items.slice(20, 40));

            const db = new DatabaseSync(join(env.FT_CLI_STATE_DIR, 'client.sqlite'));
            try {
                const parent = db.prepare('SELECT slot FROM client_state WHERE slot LIKE ?').get(`%.import.${batch.batch_id}`).slot;
                const authority = db.prepare('SELECT payload FROM client_state WHERE slot = ?');
                const replace = db.prepare('UPDATE client_state SET payload = ? WHERE slot = ?');
                const manifest = `${parent}.file.display-v1`;
                const blocks = db.prepare('SELECT slot FROM client_state WHERE slot LIKE ? ORDER BY slot').all(`${manifest}.block.%`);
                const files = db.prepare('SELECT slot FROM client_state WHERE slot LIKE ?').all(`${parent}.file.%`)
                    .filter(({ slot }) => /^[0-9a-f-]{36}$/.test(slot.slice(parent.length + '.file.'.length)));
                assert.equal(files.length, 3);
                const [file] = files;
                assert.ok(blocks.length > 2);
                for (const slot of [blocks.at(-1).slot, file.slot]) {
                    const original = authority.get(slot).payload;
                    const corrupt = Buffer.from(original);
                    corrupt[corrupt.length - 1] ^= 1;
                    replace.run(corrupt, slot);
                    try {
                        await run(list, { expectedError: 'local_state_unreadable' });
                    } finally {
                        replace.run(original, slot);
                    }
                }

                const frozen = `${parent}.file.reviewed`;
                const before = authority.get(frozen).payload;
                db.prepare('DELETE FROM client_state WHERE slot = ?').run(manifest);
                assert.deepEqual(await run(list), firstPage);
                assert.deepEqual(authority.get(frozen).payload, before);
                assert.deepEqual(await run(list), firstPage);
                assert.ok(log.slice(readStart).every(entry => entry.method === 'GET'));

                await run(['account', 'create', '--name', 'Synthetic new version', '--type', 'cash', '--currency', 'CNY', ...scope]);
                const after = await run(list);
                assert.deepEqual(after.items, firstPage.items);
                assert.notEqual(after.next_cursor, firstPage.next_cursor);
                await run([...list, '--cursor', firstPage.next_cursor], { expectedError: 'plan_cursor_invalid' });
                db.prepare('DELETE FROM client_state WHERE slot = ?').run(manifest);
                const sourceBefore = authority.get(parent).payload;
                const commandBefore = authority.get(frozen).payload;
                const trace = join(reviewEvidence, 'publication-race.jsonl');
                let worker;
                const publication = run(['import', 'review', batch.batch_id, ...scope], {
                    expectedError: 'plan_changed', trace, startedProcess: child => { worker = child; },
                });
                // Hold the first independent process just after it releases SQLite. The second process only observes
                // a newer version and loses the network, so the floor is the only publication fence that changes.
                try {
                    const released = async () => {
                        for (let attempt = 0; attempt < 250; attempt++) {
                            const events = await readFile(trace, 'utf8').catch(error => {
                                if (error.code !== 'ENOENT') throw error;
                                return '';
                            });
                            if (events.includes('"phase":"review_workspace_open"')) return true;
                            await delay(20);
                        }
                        throw new Error('review did not release its SQLite transaction');
                    };
                    assert.equal(await Promise.race([released(), publication.then(() => false)]), true);
                    assert.ok(worker?.kill('SIGSTOP'));
                    interruptedReviewVersion = true;
                    await run(list, { expectedError: 'offline_sync_required' });
                } finally {
                    interruptedReviewVersion = false;
                    worker?.kill('SIGCONT');
                    await publication;
                }
                assert.equal(authority.get(manifest), undefined);
                assert.deepEqual(authority.get(parent).payload, sourceBefore);
                assert.deepEqual(authority.get(frozen).payload, commandBefore);
                offline = true;
                try {
                    await run(list, { expectedError: 'offline_sync_required' });
                } finally {
                    offline = false;
                }
                revoked = true;
                try {
                    await run(list, { expectedError: 'workspace_forbidden' });
                    assert.equal(authority.get(parent), undefined);
                    assert.equal(authority.get(manifest), undefined);
                    assert.equal(authority.get(parent.substring(0, parent.indexOf('.import.')) + '.snapshot.review-floor'), undefined);
                } finally {
                    revoked = false;
                }
                await writeFile(evidenceFile, JSON.stringify({ nextPage: true, tamperedFileRejected: true,
                    tamperedPageOutsideRangeRejected: true, legacyReopened: true, originalFrozenCiphertextUnchanged: true,
                    newVersionStaleCursorRejected: true, knownVersionFenceSurvivedReopen: true, concurrentHigherVersionBlocksPublication: true, syntheticRevocationRemovesWorkspace: true }));
            } finally {
                db.close();
            }
        };
        scenarios['cli.import-items'] = {
            fixture,
            args: ['import', 'items', batch.batch_id, '--limit', '20', ...scope],
            verify(value) {
                assert.equal(value.items.length, 20);
                assert.deepEqual(value.items, plan.items.slice(0, 20));
                assert.deepEqual(value.items[0], first);
                assert.equal(new Set(value.items.map(item => item.preview_item_id)).size, 20);
                assert.ok(value.next_cursor);
            },
        };
        scenarios['cli.import-item'] = {
            fixture,
            args: ['import', 'item', batch.batch_id, '--id', first.preview_item_id, ...scope],
            verify(value) {
                assert.equal(value.preview_item_id, first.preview_item_id);
                assert.equal(value.members.length, 1);
                assert.equal(value.members[0].row_ref, first.member_refs[0].row_ref);
                assert.equal(value.members[0].planned_action, 'create_posted');
            },
        };
        scenarios['cli.import-processing'] = {
            fixture,
            args: ['import', 'processing', batch.batch_id, '--limit', '20', ...scope],
            verify(value) {
                assert.equal(value.items.length, 15);
                assert.equal(value.next_cursor, null);
                assert.equal(value.items.filter(row => row.planned_action === 'duplicate_in_batch').length, 10);
                assert.equal(value.items.filter(row => row.planned_action === 'skip' && row.code === 'unpaid_closed').length, 5);
                const refs = value.items.map(row => row.row_ref);
                assert.ok(refs.every(Boolean) && new Set(refs).size === 15);
            },
        };
    }
    return { scenarios, verifyReviewedDisplay };
}

let stop;
try {
    if (needsLedger) stop = await startBackend();
    const { scenarios, verifyReviewedDisplay } = needsLedger ? await runFixture() : { scenarios: {} };
    scenarios['cli.help'] = {
        args: ['--help'],
        verify: value => assert.match(value.help, /^Usage: ft /),
    };
    for (const id of selected) {
        const { args, verify, fixture = null } = scenarios[id];
        for (let sample = 0; sample < warmups + samples; sample++) {
            const start = log.length;
            const { value, ms, rssBytes } = await run(args, { measured: true });
            verify(value);
            const requests = log.slice(start);
            assert.ok(requests.every(entry => entry.method === 'GET' || entry.method === 'HEAD'),
                `read-only cold command attempted a write: ${JSON.stringify(requests)}`);
            if (id === 'cli.help') assert.equal(requests.length, 0);
            else assert.ok(requests.length > 0, 'expected a real loopback request');
            const event = sample < warmups ? { id, warmup: true, asserted: true }
                : { id, ms, rssBytes, asserted: true, fixture };
            await appendFile(events, JSON.stringify(event) + '\n');
        }
        if (reviewEvidence && id.startsWith('cli.import-')) {
            const trace = join(reviewEvidence, `${id}.jsonl`);
            const start = log.length;
            const online = await run(args, { trace });
            verify(online);
            const phrases = (await readFile(trace, 'utf8')).trim().split('\n').map(line => JSON.parse(line).phase);
            assert.equal(phrases.filter(phase => phase === 'review_display_hit').length, 1);
            assert.ok(!phrases.includes('ledger_cache_decoded'));
            assert.ok(log.slice(start).every(entry => entry.method === 'GET' &&
                !entry.path.startsWith('/api/v1/ledger/snapshot')));
            offline = true;
            try {
                assert.deepEqual(await run(args), online);
            } finally {
                offline = false;
            }
        }
    }
    if (process.env.FT_PERF_BASELINE_FT) {
        const controls = [];
        const initial = env.FT_CLI_STATE_DIR;
        const clone = async (name) => {
            const dest = join(work, name);
            await cp(initial, dest, { recursive: true });
            return dest;
        };
        const candidate = await clone('candidate');
        const previous = await clone('previous');
        const baseline = process.env.FT_PERF_BASELINE_FT;
        const list = scenarios['cli.cash-list'].args;
        const summary = scenarios['cli.cash-summary'].args;
        for (const [name, args, expectHit] of [
            ['position-limit-20', list, true],
            ['position-limit-1', list.map(arg => arg === '20' ? '1' : arg), true],
            ['position-limit-50', list.map(arg => arg === '20' ? '50' : arg), false],
            ['summary', summary, true],
            ['summary-explicit-utc', [...summary, '--timezone', 'UTC'], true],
            ['filtered-position', [...list, '--currency', 'CNY'], false],
            ['filtered-summary', [...summary, '--currency', 'CNY'], false],
        ]) {
            const trace = join(work, name + '.jsonl');
            const after = await run(args, { state: candidate, trace });
            const before = await run(args, { state: previous, binary: baseline });
            assert.deepEqual(after, before, name);
            const phases = (await readFile(trace, 'utf8')).trim().split('\n').map(line => JSON.parse(line).phase);
            assert.equal(phases.includes('ledger_snapshot_first_hit'), expectHit, name);
            if (expectHit) assert.ok(!phases.includes('ledger_cache_decoded'), name);
            controls.push({ name, digest: createHash('sha256').update(JSON.stringify(after)).digest('hex'), hit: expectHit });
        }
        const defaultPage = list.filter((_, index) => index !== 2 && index !== 3);
        const interleaved = await clone('interleaved');
        await run(defaultPage, { state: interleaved });
        const interleavedBefore = join(work, 'interleaved-baseline');
        await cp(interleaved, interleavedBefore, { recursive: true });
        for (const [name, args, hit] of [
            ['initial-summary-after-default', summary, false],
            ['default-after-summary', defaultPage, true],
            ['summary-after-default', summary, true],
        ]) {
            const trace = join(work, name + '.jsonl');
            const after = await run(args, { state: interleaved, trace });
            const before = await run(args, { state: interleavedBefore, binary: baseline });
            assert.deepEqual(after, before, name);
            const phases = (await readFile(trace, 'utf8')).trim().split('\n').map(line => JSON.parse(line).phase);
            assert.equal(phases.includes('ledger_snapshot_first_hit'), hit, name);
            controls.push({ name, digest: createHash('sha256').update(JSON.stringify(after)).digest('hex'), hit });
        }
        offline = true;
        try {
            for (const [name, args] of [['offline-position', list], ['offline-summary', summary]]) {
                const after = await run(args, { state: candidate });
                const before = await run(args, { state: previous, binary: baseline });
                assert.deepEqual(after, before, name);
                assert.equal(after.offline, true);
                controls.push({ name, digest: createHash('sha256').update(JSON.stringify(after)).digest('hex') });
            }
        } finally { offline = false; }
        const broken = await clone('broken');
        const corrupt = new DatabaseSync(join(broken, 'client.sqlite'));
        try {
            const deleted = corrupt.prepare("DELETE FROM client_state WHERE slot GLOB '*.snapshot.*blocks.*'").run();
            assert.ok(deleted.changes > 0, 'expected authority blocks to corrupt');
        } finally { corrupt.close(); }
        const start = log.length;
        await run(list, { state: broken, expectedError: 'local_state_unreadable' });
        assert.deepEqual(log.slice(start).map(row => row.path), ['/api/v1/auth/session']);
        controls.push({ name: 'damaged-authority-before-version', code: 'local_state_unreadable' });
        revoked = true;
        try {
            await run(list, { state: candidate, expectedError: 'workspace_forbidden' });
            await run(list, { state: previous, binary: baseline, expectedError: 'workspace_forbidden' });
            controls.push({ name: 'revoked', code: 'workspace_forbidden' });
        } finally { revoked = false; }
        await writeFile(process.env.FT_PERF_COMPARE_OUT, JSON.stringify(controls, null, 2));
    }
    await verifyReviewedDisplay?.();
} finally {
    try {
        await stop?.();
    } finally {
        await rm(work, { recursive: true, force: true });
    }
}
