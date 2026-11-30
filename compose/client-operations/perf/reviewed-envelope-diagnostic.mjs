import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { cp, mkdir, mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import { request } from 'node:http';
import { createServer } from 'node:https';
import { createServer as reserve } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { performance } from 'node:perf_hooks';
import { DatabaseSync } from 'node:sqlite';
import { setTimeout as pause } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { ordinaryLedgerCsv } from './cli-fixture.mjs';
import { measureCommand } from './large-measure.mjs';
import { sampleConfirmDatabase } from './large-support.mjs';
import { forwardedLoopbackHeaders } from './loopback-headers.mjs';

const args = process.argv.slice(2);
const [baseline, candidate, backend, output] = args;
assert.equal(args.length, 4);
const originalUrl = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(originalUrl.protocol, 'postgresql:');
assert.equal(originalUrl.hostname, '127.0.0.1');
assert.match(originalUrl.pathname, /^\/[a-z0-9_]+_test$/);
const originalDb = originalUrl.pathname.slice(1);
const psql = (url, ...query) => execFileSync('psql', ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '--dbname', url, ...query],
    { encoding: 'utf8', timeout: 30_000 });
const hash = (...parts) => {
    const digest = createHash('sha256');
    for (const part of parts) digest.update(part);
    return digest.digest('hex');
};
assert.equal(psql(originalUrl.href, '-c', "select count(*) from pg_tables where schemaname = 'public'").trim(), '0');
const root = await mkdtemp(join(tmpdir(), 'ft-reviewed-envelope-'));
await mkdir(output, { recursive: true });
const measurements = { head: execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim(),
    node: process.version, postgres: psql(originalUrl.href, '-c', 'show server_version').trim(), review: [], confirm: [] };
const save = () => writeFile(join(output, 'summary.json'), JSON.stringify(measurements, null, 2));
const backendLog = await open(join(output, 'backend.log'), 'w');
const urls = [];
let server;
let proxy;
let traceState;
let currentPosts = [];
let loseNextPost = false;
let disconnected = false;
let parentSlot;

function readPhysicalState(state, recoverInterruptedWrite = false) {
    const db = new DatabaseSync(join(state, 'client.sqlite'), { readOnly: !recoverInterruptedWrite });
    try {
        const sql = db.prepare('select slot, wrapped_key as wrapped, payload from client_state where slot in (?, ?, ?, ?)');
        return Object.fromEntries(sql.all(parentSlot, parentSlot + '.file.reviewed',
            parentSlot + '.file.confirmation', parentSlot + '.file.committed-receipt')
            .map(row => [row.slot.slice(parentSlot.length) || 'parent',
                { bytes: row.payload.length, sha256: hash(row.wrapped, row.payload) }]));
    } finally {
        db.close();
    }
}

async function closeBackend() {
    if (!server) return;
    if (server.exitCode === null && server.signalCode === null) {
        const exited = once(server, 'exit');
        process.kill(-server.pid, 'SIGTERM');
        await exited;
    }
    server = undefined;
}

async function portFor(target) {
    target.listen(0, '127.0.0.1');
    await once(target, 'listening');
    return target.address().port;
}

try {
    const reservation = reserve();
    const port = await portFor(reservation);
    await new Promise(resolve => reservation.close(resolve));
    const startBackend = async url => {
        server = spawn(join(backend, 'bin/backend'), [], {
            env: { ...process.env, PORT: String(port), FT_HOST: '127.0.0.1', FT_WEB_ORIGIN: 'https://127.0.0.1:5173',
                FT_DATABASE_URL: url, FT_SENTRY_DSN: '', FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1' },
            detached: true, stdio: ['ignore', backendLog.fd, backendLog.fd],
        });
        let error;
        server.once('error', value => { error = value; });
        const deadline = performance.now() + 60_000;
        while (!(await fetch(`http://127.0.0.1:${port}/health`, { signal: AbortSignal.timeout(1200) }).then(r => r.ok, () => false))) {
            if (error) throw error;
            assert.equal(server.exitCode, null);
            assert.ok(performance.now() < deadline, 'backend did not start');
            await pause(200);
        }
    };
    const cert = join(root, 'cert.pem');
    const key = join(root, 'key.pem');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-sha256', '-days', '1', '-subj',
        '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', key, '-out', cert], { stdio: 'ignore' });
    proxy = createServer({ cert: await readFile(cert), key: await readFile(key) }, (input, output) => {
        if (disconnected) return output.destroy();
        const path = new URL(input.url, 'https://127.0.0.1').pathname;
        const post = path === '/api/v1/cash-import/write-set' && input.method === 'POST';
        const row = post ? { key: input.headers['idempotency-key'], bytes: 0, status: null } : null;
        if (row) {
            currentPosts.push(row);
            if (traceState) row.durable = readPhysicalState(traceState);
            const digest = createHash('sha256');
            input.on('data', chunk => {
                row.bytes += chunk.length;
                digest.update(chunk);
            });
            input.on('end', () => { row.sha256 = digest.digest('hex'); });
            if (loseNextPost) {
                loseNextPost = false;
                input.on('end', () => output.destroy());
                input.resume();
                return;
            }
        }
        const upstream = request({ hostname: '127.0.0.1', port, path: input.url, method: input.method,
            headers: { ...forwardedLoopbackHeaders(input.headers), host: '127.0.0.1' }, agent: false }, response => {
            if (row) row.status = response.statusCode;
            output.writeHead(response.statusCode, forwardedLoopbackHeaders(response.headers));
            response.pipe(output);
        });
        upstream.on('error', () => output.destroy());
        input.on('aborted', () => upstream.destroy());
        input.pipe(upstream);
    });
    proxy.keepAliveTimeout = 120_000;
    const proxyPort = await portFor(proxy);
    const env = { ...process.env, NODE_EXTRA_CA_CERTS: cert, FT_CLI_SERVER: `https://127.0.0.1:${proxyPort}`,
        FT_CLI_STORAGE_KEY: Buffer.alloc(32, 23).toString('base64') };
    const install = async (name, archive) => {
        const dir = join(root, name);
        await mkdir(dir);
        execFileSync('npm', ['install', '--engine-strict', '--ignore-scripts', '--no-audit', '--no-fund', archive], { cwd: dir });
        measurements[name] = hash(await readFile(archive));
        return join(dir, 'node_modules/.bin/ft');
    };
    const old = await install('baseline', baseline);
    const next = await install('candidate', candidate);
    const primary = join(root, 'primary');
    const command = (ft, state, label, cliArgs, input, extraEnv) =>
        measureCommand(ft, [...cliArgs, '--json'], { outputDir: output, label, timeoutMs: 300_000, input,
            env: { ...env, FT_CLI_STATE_DIR: state, ...extraEnv } });
    const concise = ({ ms, rssBytes, process }) => ({ ms, rssBytes, process });
    await startBackend(originalUrl.href);
    const email = `synthetic-envelope-${randomUUID()}@example.test`;
    const password = 'synthetic benchmark has no private credentials 683';
    await command(old, primary, 'register', ['auth', 'register', '--email', email, '--password-stdin'], password);
    const workspace = (await command(old, primary, 'workspace', ['workspace', 'create', '--name', 'Synthetic envelope'])).value.active_workspace_id;
    const scope = ['--workspace', workspace];
    const controlFile = join(root, 'confirmation-control.csv');
    await writeFile(controlFile, ordinaryLedgerCsv()[1]);
    const batch = (await command(old, primary, 'prepare', ['import', 'prepare', controlFile, ...scope])).value;
    assert.equal(batch.files[0].status, 'parsed');
    const batchId = batch.batch_id;
    const account = (await command(old, primary, 'account', [
        'import', 'account', 'create', batchId, '--revision', batch.revision, '--name', 'Synthetic control settlement',
        '--type', 'cash', '--currency', 'CNY', ...scope,
    ])).value.account;
    const choice = join(root, 'choices.json');
    await writeFile(choice, JSON.stringify({
        expected_session_revision: Number(batch.revision), previous_plan_id: null,
        account_selections: batch.source_accounts.map(group => ({
            source_account_ref: group.source_account_ref, account_id: account.account_id,
            expected_account_revision: Number(account.account_revision),
        })), row_choices: [], relation_choices: [], entry_choices: [],
    }));
    const db = new DatabaseSync(join(primary, 'client.sqlite'), { readOnly: true });
    try {
        parentSlot = db.prepare('select slot from client_state where slot like ?').get(`%.import.${batchId}`).slot;
    } finally { db.close(); }
    let reviewedState;
    let revision;
    const arms = [['a1', old], ['b1', next], ['b2', next], ['a2', old]];
    const probeOnly = process.env.FT_ENVELOPE_PROBE_ONLY === '1';
    for (const [name, ft] of (probeOnly ? arms.slice(0, 1) : arms)) {
        const state = join(root, `review-${name}`);
        await cp(primary, state, { recursive: true });
        const result = await command(ft, state, `review-${name}`, ['import', 'review', batchId, '--choices', choice, ...scope]);
        assert.equal(result.value.can_commit, true);
        const physical = readPhysicalState(state);
        assert.ok(physical['.file.reviewed'].bytes > 1_000_000);
        assert.deepEqual(Object.keys(physical).sort(), ['.file.reviewed', 'parent'].sort());
        const row = { name, ...concise(result), envelopeBytes: physical['.file.reviewed'].bytes };
        measurements.review.push(row);
        if (!reviewedState) {
            reviewedState = state;
            revision = result.value.review_revision;
        } else {
            assert.equal(result.value.review_revision, revision);
            assert.equal(row.envelopeBytes, measurements.review[0].envelopeBytes);
        }
        await save();
    }
    await closeBackend();

    const runs = [...(probeOnly ? [] : arms), ['a-probe', old], ['b-probe', next]];
    for (const [name] of runs) {
        const cloned = `ft_envelope_${name.replace('-', '_')}_${process.pid}_test`;
        psql(originalUrl.href, '-c', `CREATE DATABASE ${cloned} TEMPLATE ${originalDb}`);
        const envUrl = new URL(originalUrl);
        envUrl.pathname = '/' + cloned;
        urls.push(envUrl);
    }
    const watcher = join(root, 'resume-envelope-observer.mjs');
    await writeFile(watcher, String.raw`
        import { appendFileSync } from 'node:fs';
        import { StatementSync } from 'node:sqlite';
        const get = StatementSync.prototype.get;
        const observed = new Set(['', '.file.reviewed', '.file.committed-receipt']);
        StatementSync.prototype.get = function (...args) {
            const row = get.apply(this, args);
            const slot = args[1];
            if (typeof slot !== 'string' || !slot.startsWith(process.env.FT_ENVELOPE_PARENT_SLOT) ||
                !/^SELECT wrapped_key, payload FROM client_state/.test(this.sourceSQL)) return row;
            const kind = slot.slice(process.env.FT_ENVELOPE_PARENT_SLOT.length);
            if (row && observed.has(kind)) {
                appendFileSync(process.env.FT_ENVELOPE_COLD_READS_FILE, JSON.stringify({
                    kind: kind || 'parent', bytes: row.payload.byteLength, ...process.memoryUsage(),
                }) + '\n');
            }
            return row;
        };
    `);
    execFileSync(process.execPath, ['--check', watcher]);
    const confirmArgs = ['import', 'confirm', batchId, '--review', revision, '--no-wait', ...scope];
    const resumeArgs = ['import', 'resume', batchId, ...scope];
    let baselinePost;
    for (const [index, [name, ft]] of runs.entries()) {
        const probing = name.endsWith('-probe');
        const isCandidate = name.startsWith('b');
        const url = urls[index];
        await startBackend(url.href);
        const state = join(root, `confirm-${name}`);
        await cp(reviewedState, state, { recursive: true });
        const before = readPhysicalState(state);
        traceState = probing ? state : undefined;
        currentPosts = [];
        const diagPath = join(output, `digest-${name}.jsonl`);
        if (isCandidate && probing) {
            loseNextPost = true;
            await assert.rejects(command(ft, state, 'lost-first-post', confirmArgs, undefined,
                { FT_DIAGNOSTIC_CASH_PHASES: join(output, 'digest-lost-first-post.jsonl') }), /result_unknown/);
            const cold = readPhysicalState(state);
            assert.deepEqual(cold['.file.reviewed'], before['.file.reviewed']);
            assert.ok(cold['.file.confirmation']);
            const pending = await command(ft, state, 'pending-reference-list', ['import', 'batches', ...scope]);
            assert.equal(pending.value.batches.find(row => row.batch_id === batchId)?.status, 'result_pending');
            await assert.rejects(command(old, state, 'old-package-pending-reference', resumeArgs), /local_state_unreadable/);
            const damaged = join(root, 'damaged');
            await cp(state, damaged, { recursive: true });
            const bad = new DatabaseSync(join(damaged, 'client.sqlite'));
            try {
                const slot = parentSlot + '.file.reviewed';
                const payload = bad.prepare('select payload from client_state where slot = ?').get(slot).payload;
                payload[payload.length - 1] ^= 1;
                bad.prepare('update client_state set payload = ? where slot = ?').run(payload, slot);
            } finally { bad.close(); }
            await assert.rejects(command(ft, damaged, 'same-key-damaged', resumeArgs), /local_state_unreadable/);
            await assert.rejects(command(ft, damaged, 'same-key-damaged-list', ['import', 'batches', ...scope]), /local_state_unreadable/);
            await assert.rejects(command(ft, damaged, 'same-key-damaged-preview', ['import', 'items', batchId, ...scope]), /local_state_unreadable/);
            const replaced = join(root, 'authenticated-replacement');
            await cp(state, replaced, { recursive: true });
            execFileSync(process.execPath, ['--input-type=module', '-e', `
                import { openStore } from ${JSON.stringify(pathToFileURL(join(root, 'candidate/node_modules/finance-tracker-cli/lib/host.mjs')).href)};
                const store = openStore(process.env.FT_CLI_SERVER, false);
                const slot = ${JSON.stringify(parentSlot + '.file.reviewed')};
                store.write(slot, store.read(slot));
                store.close(true);
            `], { env: { ...env, FT_CLI_STATE_DIR: replaced } });
            await assert.rejects(command(ft, replaced, 'authenticated-replacement', resumeArgs), /local_state_unreadable/);
            assert.equal(currentPosts.length, 1);
        }
        const accepted = await command(ft, state, `accept-${name}`, confirmArgs, undefined,
            probing ? { FT_DIAGNOSTIC_CASH_PHASES: diagPath } : {});
        assert.ok(['accepted', 'running'].includes(accepted.value.status));
        assert.equal(accepted.value.operation_id, batchId);
        const acceptance = performance.now();
        const after = readPhysicalState(state);
        assert.ok(after['.file.confirmation']);
        if (isCandidate) {
            assert.deepEqual(after['.file.reviewed'], before['.file.reviewed']);
            assert.ok(after.parent.bytes < 1_000_000);
        } else {
            assert.equal(after['.file.reviewed'], undefined);
            assert.ok(after.parent.bytes > 1_000_000);
        }
        if (probing) assert.deepEqual(currentPosts.at(-1).durable, after);
        assert.equal(currentPosts.length, isCandidate && probing ? 2 : 1);
        for (const post of currentPosts) {
            assert.equal(post.key, batchId);
            const summary = { bytes: post.bytes, sha256: post.sha256 };
            if (!baselinePost) baselinePost = summary;
            else assert.deepEqual(summary, baselinePost);
        }
        assert.equal(currentPosts.at(-1).status, 202);
        const terminal = async () => sampleConfirmDatabase(['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '--dbname', url.href],
            workspace, email, batchId);
        let receipt;
        for (const deadline = performance.now() + 100_000; performance.now() < deadline;) {
            const facts = await terminal();
            if (facts.originalReceipt) {
                assert.equal(facts.ledgerSeq, '2');
                receipt = facts.originalReceipt;
                break;
            }
            await pause(150);
        }
        assert.ok(receipt, 'worker must persist the original receipt');
        const waitedMs = performance.now() - acceptance;
        if (probing) {
            const interrupted = join(root, 'interrupted-archive.mjs');
            await writeFile(interrupted, `
                import { StatementSync } from 'node:sqlite';
                const run = StatementSync.prototype.run;
                StatementSync.prototype.run = function (...args) {
                    const result = run.apply(this, args);
                    if (String(args[1]).includes('.file.archive-output-v1.') && String(args[1]).endsWith('.receipt.0'))
                        process.kill(process.pid, 'SIGKILL');
                    return result;
                };
            `);
            const initialColdReads = join(output, `cold-${name}.initial.jsonl`);
            await assert.rejects(command(ft, state, `interrupted-archive-${name}`, resumeArgs, undefined, {
                NODE_OPTIONS: `--import=${pathToFileURL(watcher).href} --import=${pathToFileURL(interrupted).href}`,
                FT_ENVELOPE_PARENT_SLOT: parentSlot, FT_ENVELOPE_COLD_READS_FILE: initialColdReads,
            }));
            const initialReads = (await readFile(initialColdReads, 'utf8')).trim().split('\n').map(JSON.parse);
            assert.equal(initialReads.filter(read => read.kind === 'parent').length, 1);
            assert.equal(initialReads.filter(read => read.kind === '.file.reviewed').length, isCandidate ? 1 : 0);
            // SQLite needs a write-capable connection to roll back a hot journal after SIGKILL.
            const restored = readPhysicalState(state, true);
            assert.deepEqual(restored.parent, after.parent);
            assert.deepEqual(restored['.file.reviewed'], after['.file.reviewed']);
            assert.ok(restored['.file.committed-receipt']);
            const rollback = new DatabaseSync(join(state, 'client.sqlite'), { readOnly: true });
            try {
                assert.equal(rollback.prepare('select count(*) as count from client_state where slot like ?')
                    .get(parentSlot + '.file.archive-output-v1%').count, 0);
            } finally { rollback.close(); }
            disconnected = true;
            try {
                const provisional = await command(ft, state, `offline-receipt-resume-${name}`, resumeArgs);
                assert.equal(provisional.value.items_complete, false);
                assert.equal(provisional.value.receipt.receipt_id, receipt.id);
            } finally { disconnected = false; }
        }
        const observedColdReads = join(output, `cold-${name}.reads.jsonl`);
        const archive = await command(ft, state, `resume-${name}`, resumeArgs, undefined, probing ? {
            NODE_OPTIONS: `--import=${pathToFileURL(watcher).href}`, FT_ENVELOPE_PARENT_SLOT: parentSlot,
            FT_ENVELOPE_COLD_READS_FILE: observedColdReads,
            FT_DIAGNOSTIC_CASH_PHASES: join(output, `cold-${name}.phases.jsonl`),
        } : {});
        const coldReads = probing ? (await readFile(observedColdReads, 'utf8')).trim().split('\n').map(JSON.parse) : null;
        if (coldReads) {
            assert.equal(coldReads.filter(read => read.kind === 'parent').length, 1);
            assert.equal(coldReads.filter(read => read.kind === '.file.reviewed').length, isCandidate ? 1 : 0);
        }
        assert.equal(archive.value.items_complete, true);
        assert.equal(archive.value.receipt.receipt_id, receipt.id);
        assert.equal(archive.value.receipt.summary.created_posted, 3000);
        assert.match(workspace, /^[a-f0-9-]{36}$/);
        const scoped = `'${workspace}'`;
        const databaseFacts = JSON.parse(psql(url.href, '-c', `
            SELECT json_build_object(
                'posted', (SELECT count(*) FROM cash_transactions WHERE workspace_id=${scoped} AND state='posted'),
                'cny', (SELECT count(*) FROM cash_transactions WHERE workspace_id=${scoped} AND currency='CNY' AND amount=-12.40),
                'amount', (SELECT sum(amount)::numeric(30,2)::text FROM cash_transactions WHERE workspace_id=${scoped}),
                'bindings', (SELECT count(*) FROM cash_source_bindings WHERE workspace_id=${scoped}),
                'entries', (SELECT count(*) FROM cash_entries WHERE workspace_id=${scoped}),
                'members', (SELECT count(*) FROM cash_entry_members m
                    JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
                    JOIN cash_transactions t ON t.workspace_id=m.workspace_id AND t.id=m.transaction_id
                    WHERE m.workspace_id=${scoped}),
                'bindingsSha256', (SELECT encode(sha256(convert_to(string_agg(id::text || ':' || revision::text, ',' ORDER BY id), 'UTF8')), 'hex')
                    FROM cash_source_bindings WHERE workspace_id=${scoped}));
        `));
        assert.deepEqual([databaseFacts.posted, databaseFacts.cny, databaseFacts.amount, databaseFacts.bindings,
            databaseFacts.entries, databaseFacts.members], [3000, 3000, '-37200.00', 9000, 3000, 3000]);
        const bindings = archive.value.receipt.write_set_result.source_bindings.toSorted((left, right) =>
            left.id.length - right.id.length || (left.id < right.id ? -1 : left.id > right.id ? 1 : 0));
        assert.equal(bindings.length, databaseFacts.bindings);
        assert.equal(databaseFacts.bindingsSha256, hash(bindings.map(row => `${row.id}:${row.revision}`).join(',')));
        assert.equal(readPhysicalState(state)['.file.reviewed'], undefined);
        assert.equal(readPhysicalState(state)['.file.confirmation'], undefined);
        assert.equal(readPhysicalState(state)['.file.committed-receipt'], undefined);
        measurements.confirm.push({ name, probing, noWait: concise(accepted), workerAfterCliExitMs: waitedMs, resume: concise(archive),
            before, after, posts: currentPosts, databaseFacts, coldReads });
        await save();
        await closeBackend();
    }
} catch (error) {
    measurements.error = { message: error.message, stack: error.stack };
    await save();
    throw error;
} finally {
    await closeBackend();
    if (proxy) {
        proxy.closeAllConnections();
        await new Promise(resolve => proxy.close(resolve));
    }
    await backendLog.close();
    for (const url of urls) psql(originalUrl.href, '-c', `DROP DATABASE ${url.pathname.slice(1)}`);
    await rm(root, { recursive: true, force: true });
}
