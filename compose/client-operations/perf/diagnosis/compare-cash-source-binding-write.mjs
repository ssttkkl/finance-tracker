import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { cp, mkdir, mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as pause } from 'node:timers/promises';
import { isDeepStrictEqual } from 'node:util';
import { ordinaryLedgerCsv } from '../cli-fixture.mjs';
import { readEvents } from '../gate.mjs';
import { measureCommand } from '../large-measure.mjs';
import { openProxy } from '../large-support.mjs';
import { collectRunnerFacts } from '../large-telemetry.mjs';
import { joinClientRequestClocks } from '../request-observation.mjs';
import { createServiceMemory } from '../service-memory.mjs';

const [baseline, candidate, ft, destination] = process.argv.slice(2).map(value => resolve(value));
const sourcesOnly = process.env.FT_PERF_TRACE_CASH_SOURCES === '1';
const traceEntries = process.env.FT_PERF_TRACE_CASH_ENTRIES === '1';
const entriesOnly = traceEntries && !process.env.FT_PERF_CONFIRM_COMPARE;
const admin = new URL(process.env.FT_PERF_PG_ADMIN_URL);
assert.equal(admin.hostname, '127.0.0.1');
assert.equal(admin.pathname, '/postgres');
assert.equal(process.platform, 'linux');
const work = await mkdtemp(join(tmpdir(), 'ft-binding-write-'));
const results = { runner: collectRunnerFacts(), source: process.env.GITHUB_SHA, node: process.version,
    rows: 3000, warmups: 3, samples: [], comparison: entriesOnly ? 'One instrumented confirmation for entry-stage attribution' :
        sourcesOnly ? 'One instrumented confirmation for source-stage attribution' :
        process.env.FT_PERF_CONFIRM_COMPARE ?? 'Source binding insert comparison' };
const postgres = name => new URL('/' + name, admin).href;
const sql = (database, query) => execFileSync('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', postgres(database), '-c', query],
    { encoding: 'utf8', timeout: 30_000, stdio: ['ignore', 'pipe', 'pipe'] }).trim();
const dbName = suffix => `ft_binding_${process.pid}_${suffix}_test`;
const key = join(work, 'key.pem');
const cert = join(work, 'cert.pem');
let proxy;
let backend;
let logPath;
let group;
let requestFlow;
const observed = [];

async function stopBackend() {
    if (backend && backend.exitCode === null && backend.signalCode === null) {
        const stopped = once(backend, 'exit');
        backend.kill('SIGTERM');
        await stopped;
    }
    backend = null;
    group?.remove();
    group = null;
}
async function listen(server) {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return server.address().port;
}
async function startBackend(executable, database, port, label) {
    logPath = join(work, label + '-backend.log');
    group = createServiceMemory(process.env.FT_PERF_CGROUP_PARENT, `binding-${process.pid}-${label}`);
    const [command, args] = group.command(executable, []);
    const log = await open(logPath, 'wx', 0o600);
    try {
        backend = spawn(command, args, { stdio: ['ignore', log.fd, log.fd], env: {
            ...process.env, FT_DATABASE_URL: postgres(database), PORT: String(port),
            FT_HOST: '127.0.0.1', FT_WEB_ORIGIN: 'https://127.0.0.1:5173', FT_SENTRY_DSN: '',
            FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
        } });
    } finally {
        await log.close();
    }
    for (let i = 0; i < 120 && backend.exitCode === null; i++) {
        const healthy = await fetch(`http://127.0.0.1:${port}/health`, { signal: AbortSignal.timeout(1000) })
            .then(response => response.ok, () => false);
        if (healthy) return;
        await pause(200);
    }
    throw new Error(`${label} backend did not become healthy`);
}

let sequence = 0;
async function cli(args, { input, state = join(work, 'seed'), confirm = false } = {}) {
    const label = `${++sequence}-${args[0]}-${args[1]}`;
    const path = join(work, label + '-http.jsonl');
    const env = { ...cliEnv, FT_CLI_STATE_DIR: state };
    if (confirm) {
        requestFlow = { id: 'confirm', concurrent: true, started: 0, pending: [], errors: [], digests: [] };
        await writeFile(path, '');
        env.NODE_OPTIONS = `--import=${new URL('../client-request-clock.mjs', import.meta.url).href}`;
        env.FT_PERF_CLIENT_REQUEST_CLOCK = path;
    }
    try {
        const measured = await measureCommand(ft, [...args, '--json'], { env, input, label, outputDir: work, timeoutMs: 120_000 });
        if (!confirm) return measured.value;
        const requests = (await Promise.all(requestFlow.pending)).filter(Boolean);
        assert.equal(requests.length, requestFlow.started);
        assert.deepEqual(requestFlow.errors, []);
        return { value: measured.value, ms: measured.ms, clientPeakBytes: measured.rssBytes,
            requests: joinClientRequestClocks(requests, readEvents(path)), digests: requestFlow.digests };
    } finally {
        requestFlow = undefined;
        observed.length = 0;
    }
}

const cliEnv = { ...process.env, NODE_EXTRA_CA_CERTS: cert, FT_CLI_STORAGE_KEY: randomBytes(32).toString('base64') };
delete cliEnv.NODE_OPTIONS;
delete cliEnv.NODE_TLS_REJECT_UNAUTHORIZED;

try {
    assert.equal(sql('postgres', 'show server_version_num'), process.env.FT_PERF_CONFIRM_PG_VERSION ?? '180006');
    results.postgres = sql('postgres', 'show server_version');
    const reservation = createServer();
    const backendPort = await listen(reservation);
    await new Promise(resolve => reservation.close(resolve));
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-sha256', '-days', '1',
        '-subj', '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', key, '-out', cert],
    { stdio: 'ignore' });
    proxy = openProxy(await readFile(cert), await readFile(key), backendPort, observed, () => requestFlow);
    proxy.prependListener('request', request => {
        const flow = requestFlow;
        if (!flow || request.method !== 'POST' || !request.url.startsWith('/api/v1/cash-import/write-set?')) return;
        const digest = createHash('sha256');
        request.on('data', part => digest.update(part));
        request.once('end', () => flow.digests.push(digest.digest('hex')));
    });
    cliEnv.FT_CLI_SERVER = `https://127.0.0.1:${await listen(proxy)}`;
    const seed = dbName('seed');
    sql('postgres', `CREATE DATABASE ${seed}`);
    await startBackend(candidate, seed, backendPort, 'seed');
    await cli(['auth', 'register', '--email', 'perf-binding-write@example.test', '--password-stdin'],
        { input: randomBytes(24).toString('base64') });
    const { active_workspace_id: workspace } = await cli(['workspace', 'create', '--name', 'Synthetic binding write']);
    const scope = ['--workspace', workspace];
    const [filename, contents] = ordinaryLedgerCsv();
    const source = join(work, filename);
    await writeFile(source, contents);
    const batch = await cli(['import', 'prepare', source, ...scope]);
    assert.equal(batch.files[0].status, 'parsed');
    assert.match(batch.batch_id, /^[a-f0-9-]{36}$/);
    const { account } = await cli(['import', 'account', 'create', batch.batch_id, '--revision', batch.revision,
        '--name', 'Synthetic binding settlement', '--type', 'cash', '--currency', 'CNY', ...scope]);
    const choices = join(work, 'choices.json');
    await writeFile(choices, JSON.stringify({ expected_session_revision: Number(batch.revision), previous_plan_id: null,
        account_selections: batch.source_accounts.map(group => ({ source_account_ref: group.source_account_ref,
            account_id: account.account_id, expected_account_revision: Number(account.account_revision) })),
        row_choices: [], relation_choices: [], entry_choices: [] }));
    const review = await cli(['import', 'review', batch.batch_id, '--choices', choices, ...scope]);
    assert.equal(review.can_commit, true);
    assert.equal(sql(seed, 'SELECT count(*) FROM cash_transactions'), '0');
    await stopBackend();

    const variants = (sourcesOnly || entriesOnly) ? [['candidate', candidate]] : [
        ['baseline', baseline], ['candidate', candidate], ['candidate', candidate], ['baseline', baseline],
    ];
    for (const [index, [arm, executable]] of variants.entries()) {
        const label = `${arm}-${index}`;
        const database = dbName(String(index));
        sql('postgres', `CREATE DATABASE ${database} TEMPLATE ${seed}`);
        const state = join(work, label);
        await cp(join(work, 'seed'), state, { recursive: true });
        await startBackend(executable, database, backendPort, label);
        for (let warmup = 0; warmup < results.warmups; warmup++) await cli(['account', 'list', ...scope], { state });
        const memory = group.start();
        const sample = { arm, verified: false, serviceBaselineBytes: memory.baselineBytes };
        results.samples.push(sample);
        let confirmation;
        try {
            confirmation = await cli(['import', 'confirm', batch.batch_id, '--review', review.review_revision, ...scope],
                { state, confirm: true });
        } catch (failure) {
            sample.clientPeakBytes = failure.measurement?.rssBytes;
            sample.ms = failure.measurement?.ms;
            throw failure;
        } finally {
            sample.concurrentServicePeakBytes = memory.finish();
        }
        const { value, ms, clientPeakBytes, digests, requests } = confirmation;
        Object.assign(sample, { ms, clientPeakBytes, requestCount: requests.length, requests });
        const { receipt } = value;
        const submit = requests.filter(request => request.route === 'submit');
        assert.equal(submit.length, 1);
        assert.equal(submit[0].status, 202);
        assert.equal(digests.length, 1);
        assert.equal(receipt.summary.created_posted, 3000);
        assert.equal(receipt.ledger_seq, '2');
        assert.equal(receipt.committed, true);
        assert.equal(value.items_complete, true);
        const counts = JSON.parse(sql(database, `SELECT json_build_object(
          'transactions', (SELECT count(*) FROM cash_transactions),
          'posted', (SELECT count(*) FROM cash_transactions WHERE state='posted' AND amount=-12.40 AND currency='CNY'),
          'componentsTotal', (SELECT count(*) FROM cash_transaction_components),
          'components', (SELECT count(*) FROM cash_transaction_components WHERE amount=-12.40 AND currency='CNY'),
          'bindings', (SELECT count(*) FROM cash_source_bindings),
          'entries', (SELECT count(*) FROM cash_entries),
          'members', (SELECT count(*) FROM cash_entry_members),
          'correctMembers', (SELECT count(*) FROM cash_entry_members AS member
              JOIN cash_entries AS entry ON entry.workspace_id=member.workspace_id AND entry.id=member.entry_id
              WHERE entry.root_transaction_id=member.transaction_id AND entry.identity_transaction_id=member.transaction_id),
          'receipt', (SELECT count(*) FROM cash_mutation_receipts WHERE operation_kind='cash_write_set' AND idempotency_key='${batch.batch_id}'),
          'identityHash', (SELECT md5(json_agg(ARRAY[source_type,source_scope_kind,source_scope_key,identity_kind,identity_key,
            transaction_id::text,revision::text,coverage::text] ORDER BY id)::text) FROM cash_source_bindings))`));
        assert.equal(counts.transactions, 3000);
        assert.equal(counts.posted, 3000);
        assert.equal(counts.componentsTotal, 3000);
        assert.equal(counts.components, 3000);
        assert.equal(counts.receipt, 1);
        assert.equal(counts.entries, 3000);
        assert.equal(counts.members, 3000);
        assert.equal(counts.correctMembers, 3000);
        assert.equal(counts.bindings, receipt.write_set_result.source_bindings.length);
        assert.equal(receipt.write_set_result.transactions.length, 3000);
        assert.ok(isDeepStrictEqual((await cli(['import', 'result', batch.batch_id, ...scope], { state })).receipt, receipt),
            'The archived receipt differs from the original result');
        await stopBackend();
        const log = await readFile(logPath, 'utf8');
        const timings = [...log.matchAll(/cash_import_execution duration_ms=(\d+) stages_ms=\{([^}]*)\}/g)];
        assert.equal(timings.length, 1);
        const stages = Object.fromEntries(timings[0][2].split(', ').map(pair => {
            const [name, elapsed] = pair.split('=');
            return [name, Number(elapsed)];
        }));
        assert.ok(stages.source_bindings >= 0);
        if (sourcesOnly) {
            assert.ok(stages.sources_base_facts >= 0);
            assert.ok(stages.sources_identities >= stages.sources_base_facts);
            assert.ok(stages.sources_parent_writer >= 0);
            assert.ok(stages.sources_component_writer >= 0);
        }
        if (traceEntries) {
            const inserted = [...log.matchAll(/cash_import_entry_inserts parents=(\d+) members=(\d+)(?: parent_statements=(\d+) member_statements=(\d+))?/g)];
            assert.equal(inserted.length, 1);
            assert.equal(Number(inserted[0][1]), counts.entries);
            assert.equal(Number(inserted[0][2]), counts.members);
            const parentStatements = Number(inserted[0][3] ?? inserted[0][1]);
            const memberStatements = Number(inserted[0][4] ?? inserted[0][2]);
            if (!entriesOnly) {
                const expectedStatements = arm === 'candidate' ? Math.ceil(counts.entries / 64) : counts.entries;
                assert.equal(parentStatements, expectedStatements);
                assert.equal(memberStatements, expectedStatements);
            }
            sample.freshInsertStatements = { parents: parentStatements, members: memberStatements };
            for (const stage of ['entry_projection_closure', 'entry_fresh_parents', 'entry_fresh_members',
                'entry_reconcile', 'entry_final_facts', 'entry_final_binding_facts', 'entry_result_validation']) {
                assert.ok(Number.isSafeInteger(stages[stage]) && stages[stage] >= 0, `Missing entry stage ${stage}`);
            }
            assert.ok(stages.entry_reconcile >= stages.entry_fresh_parents + stages.entry_fresh_members);
            assert.ok(stages.entry_final_facts >= stages.entry_final_binding_facts);
            assert.ok(stages.entries >= stages.entry_reconcile + stages.entry_final_facts +
                stages.entry_projection_closure + stages.entry_result_validation);
        }
        Object.assign(sample, { backgroundMs: Number(timings[0][1]), stages, counts,
            requestSha256: digests[0], submit: submit[0] });
        assert.ok(results.samples.every(row => row.requestSha256 === sample.requestSha256));
        assert.ok(results.samples.every(row => JSON.stringify(row.counts) === JSON.stringify(counts)));
        sample.verified = true;
        await writeFile(destination, JSON.stringify(results, null, 2) + '\n');
    }
    results.completed = true;
} finally {
    await writeFile(destination, JSON.stringify(results, null, 2) + '\n');
    if (proxy?.listening) {
        proxy.closeAllConnections();
        await new Promise(resolve => proxy.close(resolve));
    }
    try { await stopBackend(); } finally { await rm(work, { recursive: true, force: true }); }
}
