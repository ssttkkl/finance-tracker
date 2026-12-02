import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { appendFile, mkdtemp, readFile, realpath, rm, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { performance } from 'node:perf_hooks';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { buildDailyConfirmations, dailyConfirmationIds } from './daily-cli-confirmation.mjs';
import { buildDailyMembershipScenarios, dailyMembershipIds } from './daily-cli-membership.mjs';
import { buildDailyBasicWrites, dailyBasicWriteIds } from './daily-cli-basic-writes.mjs';
import { buildDailyCategoryScenarios, dailyCategoryIds } from './daily-cli-category.mjs';
import { adjustedReviewId, buildDailyAdjustedReview, dailySourceFiles } from './daily-cli-choices.mjs';
import { buildDailyCommits, dailyCommitIds } from './daily-cli-commit.mjs';
import { buildDailyRecoveryScenarios, dailyRecoveryIds } from './daily-cli-recovery.mjs';
import { buildDailyCashMaintenance, dailyMaintenanceIds } from './daily-cli-maintenance.mjs';
import { buildDailyImportAccounts, dailyImportAccountIds } from './daily-cli-import-accounts.mjs';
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
const dailyWorkspaceIds = ['workspace.use', 'workspace.create', 'workspace.rename', 'workspace.delete'];
const dailyAuthIds = ['auth.register', 'auth.login', 'auth.logout'];
const dailyReadIds = ['cash.list.filtered', 'cash.list.cursor', 'auth.status', 'workspace.list',
    'workspace.current', 'account.list', 'account.show', 'category.list',
    'cash.show', 'cash.record', 'cash.list.position', 'cash.list.first', 'cash.list.online', 'cash.list.offline', 'import.batches'];
const dailyEditIds = ['import.file.add', 'import.file.replace', 'import.file.remove'];
const dailyBatchIds = ['import.map', 'import.cancel', ...dailyConfirmationIds];
const dailyImportIds = ['import.prepare.single', 'import.prepare.multi', 'import.review.single', 'import.review.multi', ...dailyEditIds, ...dailyBatchIds];
const selected = new Set(process.env.FT_PERF_ONLY?.split(',') ?? ids);
for (const id of selected) assert.ok(ids.includes(id) || dailyReadIds.includes(id) || dailyWorkspaceIds.includes(id) || dailyMembershipIds.includes(id) || dailyBasicWriteIds.includes(id) || dailyCategoryIds.includes(id) || dailyAuthIds.includes(id) || dailyImportIds.includes(id) || dailyCommitIds.includes(id) || dailyRecoveryIds.includes(id) || dailyMaintenanceIds.includes(id) || dailyImportAccountIds.includes(id) || id === adjustedReviewId || id === 'version', `unknown CLI benchmark ${id}`);
const needsImport = [...selected].some(id => id.startsWith('cli.import-'));
const dailyImportFixture = process.env.FT_PERF_DAILY_IMPORT_FIXTURE;
const needsLedger = dailyImportFixture || needsImport || selected.has('cli.cash-list') || selected.has('cli.cash-summary') || [...dailyReadIds, ...dailyWorkspaceIds, ...dailyMembershipIds, ...dailyImportIds, ...dailyBasicWriteIds, ...dailyCategoryIds, ...dailyCommitIds, ...dailyRecoveryIds, ...dailyMaintenanceIds, ...dailyImportAccountIds, adjustedReviewId].some(id => selected.has(id));

const work = await mkdtemp(join(tmpdir(), 'ft-perf-cli-'));
const env = {
    ...hostEnv,
    FT_CLI_STATE_DIR: join(work, 'state'),
    FT_CLI_STORAGE_KEY: randomBytes(32).toString('base64'),
};
const log = [];
let offline = false;
let dropManualWrite = false;
let committedWithoutResponse = 0;
let droppingImport = false;
let importsBlocked = 0;
const importKeys = [];
let revoked = false;
let interruptedReviewVersion = false;

function listen(server) {
    server.listen(0, bindAddress);
    return once(server, 'listening').then(() => server.address().port);
}

function close(server) {
    return new Promise((done, fail) => server.close(error => error ? fail(error) : done()));
}

async function run(args, { measured = false, stdin, trace, expectedError, startedProcess, state } = {}) {
    const command = measured ? '/usr/bin/time' : installedFt;
    const timeArgs = process.platform === 'linux' ? ['-f', 'ft_rss_kib %M'] : ['-l'];
    const argv = [...(measured ? [...timeArgs, installedFt] : []), ...args, '--json'];
    const started = performance.now();
    const childEnv = { ...env, ...(state && { FT_CLI_STATE_DIR: state }),
        ...(trace && { FT_DIAGNOSTIC_CASH_PHASES: trace }) };
    const child = exec(command, argv, { env: childEnv, timeout: 120_000, maxBuffer: 16 * 1024 * 1024 });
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
        if (method === 'POST' && path === '/api/v1/cash-import/write-set') {
            if (droppingImport) {
                importsBlocked++;
                incoming.destroy();
                return;
            }
            if (selected.has('import.confirm.rebase')) importKeys.push(headers['idempotency-key']);
        }
        const forward = request({ hostname: bindAddress, port, method, path: url, headers }, response => {
            if (dropManualWrite && method === 'POST' && path === '/api/v1/cash-records/commands') {
                response.on('end', () => {
                    if (response.statusCode >= 200 && response.statusCode < 300) committedWithoutResponse++;
                    outgoing.destroy();
                });
                response.resume();
                return;
            }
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
    async function prepare(files, measured = false, sourceAccounts = 1) {
        const paths = [];
        for (const [name, content] of files) {
            const path = join(work, name);
            await writeFile(path, content, { flag: 'wx' });
            fixtureHash.update(name).update('\0').update(content);
            paths.push(path);
        }
        const command = await run(['import', 'prepare', ...paths, ...scope], { measured });
        const result = measured ? command.value : command;
        if (measured && reviewEvidence) await writeFile(join(reviewEvidence, 'prepare.json'), JSON.stringify({ ms: command.ms, rssBytes: command.rssBytes }));
        assert.equal(result.files.length, files.length);
        assert.ok(result.files.every(file => file.status === 'parsed'), JSON.stringify(result.files));
        if (sourceAccounts !== null) assert.equal(result.source_accounts.length, sourceAccounts);
        return result;
    }
    async function reviewArgs(batch, activeScope = scope, settlement = account) {
        const choices = join(work, `choices-${batch.batch_id}.json`);
        await writeFile(choices, JSON.stringify({
            expected_session_revision: Number(batch.revision),
            previous_plan_id: null,
            account_selections: batch.source_accounts.map(group => ({
                source_account_ref: group.source_account_ref,
                account_id: settlement.account_id,
                expected_account_revision: Number(settlement.account_revision),
            })),
            row_choices: [], relation_choices: [], entry_choices: [],
        }));
        return ['import', 'review', batch.batch_id, '--choices', choices, ...activeScope];
    }
    async function review(batch, measured = false) {
        const result = await run(await reviewArgs(batch), { measured });
        const value = measured ? result.value : result;
        if (measured && reviewEvidence) await writeFile(join(reviewEvidence, 'setup.json'), JSON.stringify({ ms: result.ms, rssBytes: result.rssBytes }));
        assert.equal(value.workspace_id, workspace);
        assert.equal(value.session_id, batch.batch_id);
        assert.equal(value.can_commit, true);
        return value;
    }

    const { account } = await run(['account', 'create', '--name', 'Synthetic settlement', '--type', 'cash',
        '--currency', 'CNY', ...scope]);
    assert.ok(account.account_id);
    const extraWorkspace = ['workspace.list', 'workspace.current'].some(id => selected.has(id))
        ? (await run(['workspace', 'create', '--name', 'Synthetic household'])).active_workspace_id : null;
    if (extraWorkspace) await run(['workspace', 'use', workspace]);
    const knownAccounts = [{ id: account.account_id, name: 'Synthetic settlement', currencies: ['CNY'] }];
    if (selected.has('account.list') || selected.has('account.show')) {
        for (const index of range(1, 6)) {
            const name = `Synthetic account ${index}`;
            const currencies = index === 5 ? ['CNY', 'USD'] : ['CNY'];
            const added = await run(['account', 'create', '--name', name, '--type', 'cash', '--currency', currencies.join(','), ...scope]);
            knownAccounts.push({ id: added.account.account_id, name, currencies });
        }
    }
    let categoryReference;
    if (selected.has('category.list')) {
        for (const index of range(0, 20)) {
            const categories = await run(['category', 'list', ...scope]);
            await run(['category', 'create', '--name', `Synthetic category ${index}`,
                '--revision', String(categories.revision), ...scope]);
        }
        categoryReference = await run(['category', 'list', ...scope]);
        assert.equal(categoryReference.items.filter(item => item.name.startsWith('Synthetic category ')).length, 20);
    }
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
    async function freshLedger() {
        const name = 'Synthetic write sample ' + randomBytes(8).toString('hex');
        const id = (await run(['workspace', 'create', '--name', name])).active_workspace_id;
        const scope = ['--workspace', id];
        const { account } = await run(['account', 'create', '--name', 'Synthetic write cash', '--type', 'cash',
            '--currency', 'CNY', ...scope]);
        const [seedName] = ordinaryLedgerCsv();
        const prepared = await run(['import', 'prepare', join(work, seedName), ...scope]);
        const review = await run(await reviewArgs(prepared, scope, account));
        const committed = await run(['import', 'confirm', prepared.batch_id, '--review', review.review_revision, ...scope]);
        assert.equal(committed.receipt.summary.created_posted, 3000);
        assert.ok(committed.items_complete);
        return { name, id, scope, account, baseline: committed.receipt };
    }
    async function discardLedger(ledger) {
        const value = await run(['workspace', 'delete', '--workspace', ledger.id, '--confirm-name', ledger.name]);
        assert.ok(value.workspaces.every(item => item.id !== ledger.id));
        await run(['workspace', 'use', workspace]);
    }
    if (dailyBasicWriteIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyBasicWrites({
        run, freshLedger, discardLedger, fixture: ledgerFixture,
    }));
    async function dropCashResponse(block) {
        assert.equal(dropManualWrite, false);
        dropManualWrite = true;
        committedWithoutResponse = 0;
        try {
            await block();
            assert.equal(committedWithoutResponse, 1);
        } finally {
            dropManualWrite = false;
        }
    }
    if (dailyRecoveryIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyRecoveryScenarios({
        run, work, freshLedger, discardLedger, fixture: ledgerFixture, dropCashResponse, password: PASSWORD, email: EMAIL,
    }));
    async function skipImportPost(block) {
        assert.equal(droppingImport, false);
        droppingImport = true;
        importsBlocked = 0;
        try {
            await block();
            assert.equal(importsBlocked, 1);
        } finally {
            droppingImport = false;
        }
    }
    if (dailyCommitIds.some(id => selected.has(id))) {
        const [name, content] = ordinaryImportSources()[0];
        const single = join(work, 'committed-' + name);
        await writeFile(single, content, { flag: 'wx' });
        const multi = selected.has('import.confirm.multi') ? await dailySourceFiles(dailyImportFixture) : undefined;
        Object.assign(scenarios, await buildDailyCommits({
            run, freshLedger, discardLedger, reviewArgs, sourceFiles: { single: [single], multi }, fixture: ledgerFixture, skipImportPost, importKeys,
        }));
    }
    if (dailyMaintenanceIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyCashMaintenance({
        run, work, freshLedger, discardLedger, fixture: ledgerFixture,
    }));
    if (dailyImportAccountIds.some(id => selected.has(id))) {
        const [name, source] = ordinaryImportSources()[0];
        const single = join(work, 'account-setup-' + name);
        await writeFile(single, source, { flag: 'wx' });
        Object.assign(scenarios, buildDailyImportAccounts({ run, freshLedger, discardLedger, single, fixture: ledgerFixture }));
    }
    if (dailyCategoryIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyCategoryScenarios({
        run, freshLedger, discardLedger, fixture: ledgerFixture,
    }));
    if (dailyMembershipIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyMembershipScenarios({
        work, run, workspace, fixture: ledgerFixture, password: PASSWORD, ownerEmail: EMAIL,
    }));
    if (dailyWorkspaceIds.some(id => selected.has(id))) {
        async function removeWorkspace(id, name) {
            const removed = await run(['workspace', 'delete', '--workspace', id, '--confirm-name', name]);
            assert.ok(removed.workspaces.every(item => item.id !== id));
        }
        for (const action of ['use', 'create', 'rename', 'delete']) {
            const id = `workspace.${action}`;
            if (!selected.has(id)) continue;
            let target;
            let nameBefore;
            let nameAfter;
            scenarios[id] = {
                fixture: ledgerFixture,
                async setup() {
                    nameBefore = `Synthetic temporary ${randomBytes(6).toString('hex')}`;
                    nameAfter = nameBefore + ' renamed';
                    if (action === 'create') return ['workspace', 'create', '--name', nameBefore];
                    const created = await run(['workspace', 'create', '--name', nameBefore]);
                    target = created.active_workspace_id;
                    assert.ok(target && target !== workspace);
                    if (action === 'use') {
                        await run(['workspace', 'use', workspace]);
                        return ['workspace', 'use', target];
                    }
                    if (action === 'rename') return ['workspace', 'rename', '--workspace', target, '--name', nameAfter];
                    await run(['workspace', 'delete', '--workspace', target, '--confirm-name', nameAfter],
                        { expectedError: 'workspace_name_mismatch' });
                    return ['workspace', 'delete', '--workspace', target, '--confirm-name', nameBefore];
                },
                verify(value) {
                    assert.equal(value.user.email, EMAIL);
                    assert.ok(value.workspaces.some(item => item.id === workspace));
                    if (action === 'create') {
                        target = value.active_workspace_id;
                        assert.ok(target && target !== workspace);
                    }
                    const changed = value.workspaces.find(item => item.id === target);
                    if (action === 'delete') assert.equal(changed, undefined);
                    else {
                        assert.equal(changed?.name, action === 'rename' ? nameAfter : nameBefore);
                        assert.equal(changed.role, 'admin');
                    }
                    if (action === 'use') assert.equal(value.active_workspace_id, target);
                },
                async finish() {
                    const current = await run(['auth', 'status']);
                    if (action === 'delete') assert.ok(current.workspaces.every(item => item.id !== target));
                    else {
                        if (action === 'use') assert.equal(current.active_workspace_id, target);
                        assert.ok(current.workspaces.some(item => item.id === target && item.name === (action === 'rename' ? nameAfter : nameBefore)));
                        await removeWorkspace(target, action === 'rename' ? nameAfter : nameBefore);
                    }
                    await run(['workspace', 'use', workspace]);
                },
                writes: () => [action === 'use'
                    ? { method: 'POST', path: '/api/v1/auth/workspaces/' + encodeURIComponent(target) + '/select' }
                    : action === 'create' ? { method: 'POST', path: '/api/v1/auth/workspaces' }
                        : { method: action === 'rename' ? 'PUT' : 'DELETE', path: '/api/v1/auth/workspace' }],
            };
        }
    }
    if (selected.has('auth.status') || selected.has('workspace.list')) {
        for (const [id, args] of [['auth.status', ['auth', 'status']], ['workspace.list', ['workspace', 'list']]]) {
            scenarios[id] = { fixture: ledgerFixture, args, verify(value) {
                assert.equal(value.user.email, EMAIL);
                assert.equal(value.active_workspace_id, workspace);
                assert.ok(value.workspaces.some(item => item.id === workspace && item.name === name && item.role === 'admin'));
                if (extraWorkspace) assert.ok(value.workspaces.some(item => item.id === extraWorkspace && item.name === 'Synthetic household'));
            } };
        }
    }
    scenarios['workspace.current'] = { fixture: ledgerFixture, args: ['workspace', 'current'], verify(value) {
        assert.equal(value.id, workspace);
        assert.equal(value.name, name);
        assert.equal(value.role, 'admin');
    } };
    scenarios['account.list'] = { fixture: ledgerFixture, args: ['account', 'list', ...scope], verify(value) {
        const ids = value.accounts.map(item => item.id);
        assert.equal(ids.length, new Set(ids).size);
        for (const expected of knownAccounts) {
            const actual = value.accounts.find(item => item.id === expected.id);
            assert.equal(actual?.name, expected.name);
            assert.deepEqual([...actual.currencies].sort(), expected.currencies);
        }
    } };
    scenarios['account.show'] = { fixture: ledgerFixture, args: ['account', 'show', account.account_id, ...scope], verify(value) {
        assert.equal(value.account.account_id, account.account_id);
        assert.equal(value.account.name, 'Synthetic settlement');
        assert.deepEqual(value.balances.map(item => item.currency), ['CNY']);
        assert.match(value.balances[0].balance, /^-37200(?:\.0+)?$/);
    } };
    scenarios['category.list'] = { fixture: ledgerFixture, args: ['category', 'list', ...scope], verify(value) {
        assert.deepEqual(value, categoryReference);
    } };
    if (['cash.list.first', 'cash.list.online', 'cash.list.offline'].some(id => selected.has(id))) {
        const args = ['cash', 'list', '--limit', '20', ...scope];
        const reference = await run(args);
        verifyCash(reference);
        assert.equal(reference.page.items.length, 20);
        for (const mode of ['first', 'online', 'offline']) {
            let state;
            scenarios[`cash.list.${mode}`] = {
                fixture: ledgerFixture,
                async setup() {
                    if (mode === 'first') {
                        state = join(work, 'cash-first-' + randomBytes(8).toString('hex'));
                        await run(['auth', 'login', '--email', EMAIL, '--password-stdin'], { stdin: PASSWORD, state });
                        const loggedIn = await run(['workspace', 'use', workspace], { state });
                        assert.equal(loggedIn.active_workspace_id, workspace);
                    }
                    if (mode === 'offline') offline = true;
                    return args;
                },
                options: () => ({ state }),
                verify(value) {
                    assert.equal(value.ledger_seq, reference.ledger_seq);
                    assert.equal(value.workspace_id, workspace);
                    assert.equal(value.offline, mode === 'offline');
                    assert.deepEqual(value.page, reference.page);
                },
                verifyRequests(requests) {
                    const snapshots = requests.filter(request => request.path.startsWith('/api/v1/ledger/snapshot'));
                    if (mode === 'first') assert.ok(snapshots.length > 0, 'cold authenticated process must download the snapshot');
                    else assert.equal(snapshots.length, 0, 'current cache must be reused');
                },
                localOnly: mode === 'offline',
                finish() { offline = false; },
            };
        }
    }
    if (selected.has('cash.show') || selected.has('cash.record')) {
        const precedent = await run(['cash', 'list', '--limit', '1', ...scope]);
        verifyCash(precedent);
        const item = precedent.page.items[0];
        const show = ['cash', 'show', item.projection_id, ...scope];
        const record = ['cash', 'record', item.transaction_id, ...scope];
        const evidence = await run(show);
        const original = await run(record);
        assert.equal(evidence.evidence.projection.projection_id, item.projection_id);
        assert.equal(original.record.transaction_id, item.transaction_id);
        assert.equal(original.record.fields.currency, 'CNY');
        assert.match(original.record.fields.amount, /^-12\.4(?:0+)?$/);
        scenarios['cash.show'] = { fixture: ledgerFixture, args: show, verify(value) {
            assert.deepEqual(value, evidence);
        } };
        scenarios['cash.record'] = { fixture: ledgerFixture, args: record, verify(value) {
            assert.deepEqual(value, original);
        } };
    }
    if (['cash.list.filtered', 'cash.list.cursor', 'cash.list.position'].some(id => selected.has(id))) {
        const args = ['cash', 'list', '--date-from', '2026-06-01', '--date-to', '2026-06-30',
            '--timezone', 'Asia/Shanghai', '--currency', 'CNY', '--limit', '20', ...scope];
        const first = await run(args);
        verifyCash(first);
        assert.equal(first.page.items.length, 20);
        assert.ok(first.page.next_cursor);
        const position = await run([...args, '--start-index', '20', '--ledger-seq', first.ledger_seq]);
        const ids = page => page.items.map(item => item.projection_id);
        assert.equal(position.page.items.length, 20);
        assert.equal(new Set([...ids(first.page), ...ids(position.page)]).size, 40);
        assert.ok([...first.page.items, ...position.page.items].every(item =>
            item.currency === 'CNY' && item.occurred_at.startsWith('2026-06-')));
        scenarios['cash.list.filtered'] = {
            fixture: ledgerFixture, args,
            verify(value) {
                verifyCash(value);
                assert.deepEqual(value.page, first.page);
            },
        };
        scenarios['cash.list.position'] = {
            fixture: ledgerFixture, args: [...args, '--start-index', '20', '--ledger-seq', first.ledger_seq],
            verify(value) {
                verifyCash(value);
                assert.deepEqual(value.page, position.page);
            },
        };
        scenarios['cash.list.cursor'] = {
            fixture: ledgerFixture, args: [...args, '--cursor', first.page.next_cursor],
            verify(value) {
                verifyCash(value);
                assert.deepEqual(value.page.items, position.page.items);
                assert.deepEqual(value.page.monthly_summaries, first.page.monthly_summaries);
            },
        };
    }
    if (selected.has(adjustedReviewId)) scenarios[adjustedReviewId] = await buildDailyAdjustedReview({
        run, work, scope, account, review, fixture: ledgerFixture, directory: process.env.FT_PERF_DAILY_AMBIGUOUS_FIXTURE,
    });
    if (dailyImportIds.some(id => selected.has(id))) {
        for (const variant of ['single', 'multi']) {
            const prepareId = `import.prepare.${variant}`;
            const reviewId = `import.review.${variant}`;
            const auxiliaryIds = variant === 'single' ? dailyBatchIds : dailyEditIds;
            if (!selected.has(prepareId) && !selected.has(reviewId) && !auxiliaryIds.some(id => selected.has(id))) continue;
            const single = variant === 'single';
            const rowCounts = single ? [300] : [450, 450, 100];
            const sources = single ? ['alipay'] : ['alipay', 'wechat', 'ccb_debit'];
            let files;
            if (single) {
                const [filename, content] = ordinaryImportSources()[0];
                const path = join(work, 'daily-' + filename);
                await writeFile(path, content, { flag: 'wx' });
                files = [path];
            } else files = await dailySourceFiles(dailyImportFixture);
            const fixture = createHash('sha256').update(ledgerFixture);
            for (const path of files) fixture.update(await readFile(path));
            const digest = fixture.digest('hex');
            const args = ['import', 'prepare', ...files, ...scope];
            const verifyPreparation = value => {
                assert.ok(value.batch_id);
                assert.equal(value.files.length, files.length);
                assert.ok(value.files.every(file => file.status === 'parsed'));
                const rowsBySource = new Map();
                for (const group of value.source_accounts) {
                    rowsBySource.set(group.source_type, (rowsBySource.get(group.source_type) ?? 0) + group.row_count);
                    assert.deepEqual(group.currencies, ['CNY']);
                }
                assert.equal(rowsBySource.size, sources.length);
                assert.deepEqual(sources.map(source => rowsBySource.get(source)), rowCounts);
            };
            const cancel = async batch => {
                const cancelled = await run(['import', 'cancel', batch.batch_id, '--revision', String(batch.revision), ...scope]);
                assert.equal(cancelled.batch_id, batch.batch_id);
                assert.equal(cancelled.cancelled, true);
            };
            scenarios[prepareId] = { fixture: digest, args, verify: verifyPreparation, finish: cancel, expectedParseCalls: single ? 0 : 1 };
            scenarios[reviewId] = {
                fixture: digest,
                async setup() {
                    const batch = await run(args);
                    verifyPreparation(batch);
                    return reviewArgs(batch);
                },
                verify(value) {
                    assert.equal(value.workspace_id, workspace);
                    assert.ok(value.can_commit);
                    assert.deepEqual(value.file_results.map(file => file.recognized_row_count), rowCounts);
                    assert.equal(value.summary.create_posted, single ? 300 : 1000);
                    assert.equal(value.summary.relations_accepted, single ? 0 : 2);
                    assert.equal(value.item_counts.confirmed, single ? 300 : 998);
                },
                finish: value => cancel({ batch_id: value.session_id, revision: value.session_revision }),
            };
            if (single && dailyBatchIds.some(id => selected.has(id))) {
                let initial;
                async function draft() {
                    initial = await run(args);
                    verifyPreparation(initial);
                    return initial;
                }
                if (dailyConfirmationIds.some(id => selected.has(id))) Object.assign(scenarios, buildDailyConfirmations({
                    digest, draft, review, run, scope, postgres, email: EMAIL, ledgerSeq: committed.receipt.ledger_seq,
                }));
                scenarios['import.map'] = {
                    fixture: digest,
                    async setup() {
                        const batch = await draft();
                        return ['import', 'map', batch.batch_id, '--revision', batch.revision,
                            '--source-account', batch.source_accounts[0].source_account_ref, '--account', account.account_id,
                            '--account-revision', String(account.account_revision), ...scope];
                    },
                    verify(value) {
                        assert.equal(value.session_id, initial.batch_id);
                        assert.notEqual(value.review_revision, initial.revision);
                        assert.ok(value.can_commit);
                        assert.equal(value.summary.create_posted, 300);
                    },
                    finish: value => cancel({ batch_id: value.session_id, revision: value.session_revision }),
                };
                scenarios['import.cancel'] = {
                    fixture: digest,
                    async setup() {
                        const batch = await draft();
                        return ['import', 'cancel', batch.batch_id, '--revision', batch.revision, ...scope];
                    },
                    verify(value) {
                        assert.equal(value.batch_id, initial.batch_id);
                        assert.equal(value.cancelled, true);
                        assert.deepEqual(value.account_changes, []);
                    },
                    async finish() {
                        const current = await run(['import', 'batches', ...scope]);
                        assert.ok(current.batches.every(batch => batch.batch_id !== initial.batch_id));
                    },
                };
            }
            if (!single && dailyEditIds.some(id => selected.has(id))) {
                const [filename, content] = ordinaryImportSources()[0];
                const corrected = join(work, 'corrected-' + filename);
                await writeFile(corrected, content.replaceAll('2026-06-', '2026-02-'), { flag: 'wx' });
                for (const [action, expectedRows] of [['add', [450, 450, 100]], ['replace', [300, 450]], ['remove', [450]]]) {
                    let baseline;
                    const scopeFromBatch = () => ['--revision', baseline.revision, ...scope];
                    scenarios[`import.file.${action}`] = {
                        fixture: digest,
                        async setup() {
                            baseline = await run(['import', 'prepare', ...files.slice(0, 2), ...scope]);
                            assert.equal(baseline.files.length, 2);
                            assert.ok(baseline.files.every(file => file.status === 'parsed'));
                            const command = ['import', 'file', action, baseline.batch_id];
                            if (action === 'replace') command.push(baseline.files[0].ref, corrected);
                            if (action === 'remove') command.push(baseline.files[1].ref);
                            if (action === 'add') command.push(files[2]);
                            return [...command, ...scopeFromBatch()];
                        },
                        verify(value) {
                            assert.equal(value.batch_id, baseline.batch_id);
                            assert.notEqual(value.revision, baseline.revision);
                            assert.ok(value.files.every(file => file.status === 'parsed'));
                            assert.equal(value.files.length, expectedRows.length);
                            assert.deepEqual(value.source_accounts.map(group => group.row_count).sort((a, b) => a - b),
                                expectedRows.toSorted((a, b) => a - b));
                            assert.ok(value.files.some(file => file.ref === baseline.files[0].ref));
                            assert.equal(value.files.some(file => file.ref === baseline.files[1].ref), action !== 'remove');
                            if (action === 'replace') assert.ok(value.files.some(file => file.name === basename(corrected)));
                        },
                        finish: cancel,
                        expectedParseCalls: action === 'add' ? 1 : 0,
                    };
                }
            }
        }
    }
    if (dailyImportFixture && ![...dailyImportIds, ...dailyCommitIds].some(id => selected.has(id))) {
        const manifest = JSON.parse(await readFile(join(dailyImportFixture, 'manifest.json'), 'utf8'));
        assert.deepEqual(manifest.files.map(file => file.source), ['alipay', 'wechat', 'ccb_debit']);
        const files = await Promise.all(manifest.files.map(async ({ file }) => [file, await readFile(join(dailyImportFixture, file))]));
        const beforeReview = log.length;
        const batch = await prepare(files, false, null);
        const plan = await review(batch);
        assert.deepEqual(plan.file_results.map(file => file.recognized_row_count), [450, 450, 100]);
        if (process.env.FT_PERF_DAILY_AMBIGUITY === '1') {
            const pending = await run(['import', 'items', batch.batch_id, '--status', 'pending', '--limit', '20', ...scope]);
            const details = await Promise.all(pending.items.map(item => run(
                ['import', 'item', batch.batch_id, '--id', item.preview_item_id, ...scope])));
            const choice = details.flatMap(detail => detail.relation_choices).find(choice => choice.candidates.length >= 2);
            assert.ok(choice, 'expected an actual ambiguous mirror with at least two exposed choices');
            const choicePath = join(work, 'daily-ambiguity-choices.json');
            await writeFile(choicePath, JSON.stringify({
                expected_session_revision: Number(plan.session_revision),
                previous_plan_id: plan.plan_id,
                account_selections: batch.source_accounts.map(group => ({
                    source_account_ref: group.source_account_ref, account_id: account.account_id,
                    expected_account_revision: Number(account.account_revision),
                })),
                row_choices: [],
                relation_choices: [{ suggestion_id: choice.suggestion_id, action: 'accept',
                    candidate_id: choice.candidates[0].candidate_id }],
                entry_choices: [],
            }));
            const after = await run(['import', 'review', batch.batch_id, '--choices', choicePath, ...scope], { measured: true });
            assert.equal(after.value.ledger_seq, plan.ledger_seq);
            assert.notEqual(after.value.review_revision, plan.review_revision);
            assert.ok(after.value.summary.relations_accepted > plan.summary.relations_accepted);
            assert.ok(log.slice(beforeReview).every(request => !request.path.includes('write-set')));
            await appendFile(events, JSON.stringify({
                id: 'diagnostic.import.review-adjusted', asserted: true, before: plan.summary,
                after: after.value.summary, ms: after.ms, rssBytes: after.rssBytes, candidates: choice.candidates.length,
            }) + '\n');
            return { scenarios, verifyReviewedDisplay };
        }
        assert.equal(plan.summary.create_posted, 1000);
        assert.equal(plan.summary.relations_accepted, 2);
        assert.equal(plan.item_counts.confirmed, 998);
        assert.ok(log.slice(beforeReview).every(request => !request.path.includes('write-set')));
        const finished = await run(['import', 'confirm', batch.batch_id, '--review', plan.review_revision, ...scope]);
        assert.ok(finished.items_complete && finished.receipt.committed);
        assert.equal(finished.receipt.summary.created_posted, 1000);
        const mirror = await run(['cash', 'list', '--composition', 'payment_mirror', ...scope]);
        assert.equal(mirror.page.items.length, 2);
        assert.deepEqual(mirror.page.items.map(item => item.currency), ['CNY', 'CNY']);
        assert.deepEqual(mirror.page.items.map(item => item.amount.replace(/(\.\d{2})0+$/, '$1')).sort(), ['-4.05', '-4.06']);
        const reopened = await run(['import', 'result', batch.batch_id, ...scope]);
        assert.deepEqual(reopened.receipt, finished.receipt);
        await appendFile(events, JSON.stringify({
            id: 'diagnostic.import.multi-fixture', asserted: true,
            sources: manifest.files.map(file => file.source), summary: plan.summary, itemCounts: plan.item_counts,
            mirrors: mirror.page.items.length, originalReceipt: true,
        }) + '\n');
    }
    if (needsImport) {
        const batch = await prepare(ordinaryImportSources(), Boolean(reviewEvidence));
        const fixture = fixtureHash.copy().digest('hex');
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
    if (selected.has('import.batches')) {
        const primary = await prepare(ordinaryImportSources().map(([filename, content]) => [`draft-${filename}`, content]));
        const draftFile = ['saved-draft.csv', ordinaryImportSources()[0][1]];
        const other = await prepare([draftFile]);
        const args = ['import', 'batches', ...scope];
        const reference = await run(args);
        for (const batch of [primary, other]) {
            const entry = reference.batches.find(item => item.batch_id === batch.batch_id);
            assert.equal(String(entry?.revision), batch.revision);
            assert.equal(entry?.file_count, batch.files.length);
        }
        scenarios['import.batches'] = { fixture: ledgerFixture, args, verify(value) { assert.deepEqual(value, reference); } };
    }
    return { scenarios, verifyReviewedDisplay };
}

let stop;
try {
    if (needsLedger || dailyAuthIds.some(id => selected.has(id))) stop = await startBackend();
    const { scenarios, verifyReviewedDisplay } = needsLedger ? await runFixture() : { scenarios: {} };
    if (!needsLedger && (selected.has('auth.login') || selected.has('auth.logout'))) {
        const session = await run(['auth', 'register', '--email', EMAIL, '--password-stdin'], { stdin: PASSWORD });
        assert.equal(session.user.email, EMAIL);
    }
    scenarios['cli.help'] = {
        args: ['--help'],
        verify: value => assert.match(value.help, /^Usage: ft /),
    };
    if (selected.has('version')) {
        const packagePath = resolve(dirname(await realpath(installedFt)), '../package.json');
        const { version } = JSON.parse(await readFile(packagePath, 'utf8'));
        scenarios.version = { args: ['--version'], verify: value => assert.equal(value.version, version) };
    }
    for (const action of ['register', 'login', 'logout']) {
        const id = `auth.${action}`;
        if (!selected.has(id)) continue;
        let email;
        let state;
        scenarios[id] = {
            async setup() {
                const unique = randomBytes(8).toString('hex');
                email = action === 'register' ? `daily-${unique}@example.test` : EMAIL;
                state = join(work, `auth-${unique}`);
                const flags = ['--email', email, '--password-stdin'];
                if (action !== 'logout') return ['auth', action, ...flags];
                const prepared = await run(['auth', 'login', ...flags], { state, stdin: PASSWORD });
                assert.equal(prepared.user.email, email);
                return ['auth', 'logout'];
            },
            options: () => ({ state, stdin: action === 'logout' ? undefined : PASSWORD }),
            verify(value) {
                if (action === 'logout') assert.equal(value.ok, true);
                else assert.equal(value.user.email, email);
            },
            async finish() {
                if (action === 'logout') {
                    offline = true;
                    try { await run(['auth', 'status'], { state, expectedError: 'authentication_required' }); }
                    finally { offline = false; }
                } else {
                    const saved = await run(['auth', 'status'], { state });
                    assert.equal(saved.user.email, email);
                }
            },
            writes: () => [{ method: 'POST', path: `/api/v1/auth/${action}` }],
        };
    }
    for (const id of selected) {
        const { args, verify, setup, finish, options, writes, verifyRequests, localOnly, allowNoRequests, cleanup, expectedParseCalls = 0, fixture = null } = scenarios[id];
        for (let sample = 0; sample < warmups + samples; sample++) {
            let event;
            try {
                const command = setup ? await setup() : args;
                const start = log.length;
                const { value, ms, rssBytes } = await run(command, { measured: true, ...options?.() });
                verify(value);
                const requests = log.slice(start);
                const isXlsParse = entry => entry.method === 'POST' && entry.path === '/api/v1/cash-import/xls/parse';
                assert.equal(requests.filter(isXlsParse).length, expectedParseCalls);
                assert.deepEqual(requests.filter(entry => entry.method !== 'GET' && entry.method !== 'HEAD' && !isXlsParse(entry)),
                    writes?.() ?? []);
                verifyRequests?.(requests);
                if (id === 'cli.help' || id === 'version' || localOnly) assert.equal(requests.length, 0);
                else if (!allowNoRequests) assert.ok(requests.length > 0, 'expected a real loopback request');
                if (finish) await finish(value);
                event = sample < warmups ? { id, warmup: true, asserted: true }
                    : { id, ms, rssBytes, asserted: true, fixture };
            } finally {
                await cleanup?.();
            }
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
    await verifyReviewedDisplay?.();
} finally {
    try {
        await stop?.();
    } finally {
        await rm(work, { recursive: true, force: true });
    }
}
