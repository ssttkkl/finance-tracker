import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { createReadStream, readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { appendFile, cp, mkdir, mkdtemp, open, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer as reserveServer } from 'node:net';
import { availableParallelism, release, tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { setTimeout as pause } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { measureCommand } from './large-measure.mjs';
import { trackDisk } from './workspace-diagnostic/disk.mjs';
import {
    collectConfirmObservations, inspectLostConfirmation, observedTime, openProxy, sampleConfirmDatabase, verifyPreparedFiles,
} from './large-support.mjs';
import { holdCashWriteLock, waitForCashWriter } from './postgres-lock.mjs';
import { createServiceMemory } from './service-memory.mjs';
import { observeServiceResidency } from './service-residency.mjs';
import { ordinaryLedgerCsv } from './cli-fixture.mjs';
import { readEvents } from './gate.mjs';
import { joinClientRequestClocks, openSerialRssWindows } from './request-observation.mjs';
import { collectRunnerFacts } from './large-telemetry.mjs';
import { ledgerReplayCheckpoints, markerReceiptStatement } from './ledger-replay-checkpoints.mjs';

const perfDirectory = dirname(fileURLToPath(import.meta.url));
const checkout = resolve(perfDirectory, '../../..');
const testPassword = 'synthetic benchmark has no private credentials 683';
const pdfPassword = 'synthetic-fixture-only-613';
const expected = { rows: 14424, posted: 12724, duplicates: 1700, relations: 2995, missingIds: 6 };

function checkpointWatermark(pid) {
    if (!Number.isSafeInteger(pid)) return null;
    try {
        const status = readFileSync(join('/proc', String(pid), 'status'), 'utf8');
        const bytes = key => Number(new RegExp(`^${key}:[ \\t]+(\\d+) kB$`, 'm').exec(status)?.[1]) * 1024;
        const rssBytes = bytes('VmRSS');
        const peakRssBytes = bytes('VmHWM');
        return Number.isSafeInteger(rssBytes) && Number.isSafeInteger(peakRssBytes)
            ? { rssBytes, peakRssBytes } : null;
    } catch {
        return null;
    }
}

function validateTestDatabase(value) {
    assert.ok(value, 'Set FT_TEST_POSTGRES_URL to an empty loopback PostgreSQL test database');
    const uri = new URL(value);
    assert.ok(['postgresql:', 'postgres:'].includes(uri.protocol) &&
        ['127.0.0.1', 'localhost', '[::1]'].includes(uri.hostname) &&
        /^\/[a-z0-9_]+_test$/.test(uri.pathname) &&
        uri.search === '' && uri.hash === '', 'A loopback database with a _test suffix is required');
    return uri.href;
}

function tool(bin, args, options = {}) {
    return execFileSync(bin, args, { timeout: 90_000, encoding: 'utf8', ...options });
}

async function localPort() {
    const reservation = reserveServer().listen(0, '127.0.0.1');
    await once(reservation, 'listening');
    const port = reservation.address().port;
    await new Promise((resolve, reject) => reservation.close(error => error ? reject(error) : resolve()));
    return port;
}

async function sha256(path) {
    const hash = createHash('sha256');
    for await (const block of createReadStream(path)) hash.update(block);
    return hash.digest('hex');
}

async function listen(server, port = 0) {
    server.listen({port, host:'127.0.0.1', exclusive:true});
    await once(server, 'listening');
    return server.address().port;
}

async function closeServer(server) {
    if (server?.listening)
        await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
}

function archiveAssertions(value, batch) {
    assert.equal(value.batch_id, batch);
    assert.equal(value.items_complete, true);
    const receipt = value.receipt;
    assert.equal(receipt.operation_kind, 'cash_write_set');
    assert.equal(receipt.committed, true);
    assert.equal(receipt.status, 'completed');
    assert.equal(receipt.ledger_seq, '2');
    assert.equal(receipt.summary.created_posted, expected.posted);
    assert.equal(receipt.summary.duplicate, expected.duplicates);
    assert.equal(receipt.summary.relations_confirmed, expected.relations);
    assert.equal(receipt.summary.relations_deferred, 0);
    assert.equal(receipt.summary.saved_draft, 0);
    assert.equal(receipt.commit_outcome.has_new_failures, false);
    assert.match(receipt.receipt_id, /^[a-f0-9-]{36}$/);
    assert.equal(receipt.write_set_result.transactions.length, expected.posted);
    assert.equal(value.page.items.length, 50);
    for (const item of value.page.items) {
        assert.equal(item.result_kind, 'row');
        assert.equal(item.outcome, 'created');
    }
    return receipt;
}

function readCashList(value, workspace, ledgerSeq, offline) {
    assert.equal(value.workspace_id, workspace);
    assert.equal(value.ledger_seq, ledgerSeq);
    assert.equal(value.page.projection_version, ledgerSeq);
    assert.equal(value.offline, offline);
    assert.ok(Number.isFinite(Date.parse(value.synced_at)));
    assert.deepEqual(value.page.filter_options.currencies, ['CNY', 'USD']);
    assert.equal(value.page.items.length, 20);
    assert.equal(value.page.items[0].counterparty, '合成商户9913');
    assert.equal(value.page.items[0].amount, '-103.13');
    assert.equal(value.page.items[0].currency, 'CNY');
    assert.equal(value.page.pending_item_count, 0);
    return value.page.items.map(item => [item.transaction_id, item.projection_id, item.currency, item.amount]);
}

async function main() {
    const dbUrl = validateTestDatabase(process.env.FT_TEST_POSTGRES_URL);
    assert.ok(process.env.FT_PERF_EVENTS, 'FT_PERF_EVENTS is required');
    const eventPath = resolve(process.env.FT_PERF_EVENTS);
    const evidenceDir = resolve(process.env.FT_PERF_ARTIFACTS ?? dirname(eventPath));
    await mkdir(dirname(eventPath), { recursive: true });
    await mkdir(evidenceDir, { recursive: true });
    const work = await mkdtemp(join(tmpdir(), 'ft-perf-large-'));
    const diagnosticInstall = process.env.FT_PERF_WORKSPACE_DIAGNOSTIC_INSTALL;
    const install = diagnosticInstall || join(work, 'installed');
    const outputDir = join(work, 'command-logs');
    const fixture = join(work, 'fixture');
    if (!diagnosticInstall) await mkdir(install);
    await mkdir(outputDir);
    const backend = resolve(process.env.FT_PERF_BACKEND_INSTALL ?? join(checkout, 'compose/backend/build/install/backend'));
    const psqlArgs = ['-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '--dbname', dbUrl];
    const psql = (args) => {
        try {
            return tool('psql', [...psqlArgs, ...args]).trim();
        } catch (error) {
            throw new Error(`Synthetic PostgreSQL benchmark command failed (${error.status ?? error.code ?? error.name})`);
        }
    };
    const logs = await open(join(evidenceDir, 'large-backend.log'), 'w');
    let serviceMemory;
    let server;
    let worker;
    let beginRequestRss;
    let proxy;
    let checkpoints;
    const frozenBlocks = process.env.FT_PERF_FROZEN_BLOCKS_CONTROL;
    assert.ok(!frozenBlocks || ['baseline', 'candidate'].includes(frozenBlocks));
    const checkpointControl = frozenBlocks ? 'candidate' : process.env.FT_PERF_RECEIPT_CHECKPOINT_CONTROL;
    assert.ok(!checkpointControl || ['baseline', 'candidate'].includes(checkpointControl));
    const expectedCheckpointReads = Number(process.env.FT_PERF_RECEIPT_CHECKPOINT_READS ?? 0);
    const checkpointFailures = checkpointControl === 'candidate' && process.env.FT_PERF_RECEIPT_CHECKPOINT_FAILURES === '1';
    const isolated = process.env.FT_PERF_ISOLATED_BACKEND === '1';
    const legacyComparison = process.env.FT_PERF_LEGACY_COMPARISON === '1';
    assert.ok(!isolated || !legacyComparison);
    if (isolated) assert.ok(process.env.FT_PERF_CGROUP_PARENT, 'isolated replay requires a delegated memory cgroup');
    const observed = [];
    let requestFlow;
    const requestReports = [];
    const serviceResidency = isolated && process.env.FT_PERF_SERVICE_RESIDENCY === '1' ? [] : null;
    const nodePhaseMemory = isolated && process.env.FT_PERF_NODE_PHASE_MEMORY === '1' ? [] : null;
    const payloadShapes = process.env.FT_PERF_PAYLOAD_PROFILE === '1' ? [] : undefined;
    const raw = [];
    const processes = [];
    const checks = {};
    const evidencePath = join(evidenceDir, 'large-details.json');
    const evidence = {
        environment: {
            os: process.platform, arch: process.arch, osRelease: release(), parallelism: availableParallelism(),
            node: process.version,
            imageOs: process.env.ImageOS ?? null, imageVersion: process.env.ImageVersion ?? null,
            runner: process.env.RUNNER_NAME ?? null, runId: process.env.GITHUB_RUN_ID ?? null,
            git: tool('git', ['-C', checkout, 'rev-parse', 'HEAD']).trim(),
            dirty: tool('git', ['-C', checkout, 'status', '--porcelain']).trim() !== '',
        },
        runnerFacts: collectRunnerFacts(), measurements: raw, processes, checks, requestReports,
        ...(payloadShapes ? { payloadProfile: { diagnosticOnly: true, payloadShapes } } : {}),
    };
    const record = async (id, measured, facts) => {
        const sample = { id, ms: measured.ms, rssBytes: measured.rssBytes, asserted: true };
        raw.push({ ...sample, checks: facts });
        await appendFile(eventPath, JSON.stringify(sample) + '\n');
        console.log(`${id}: ${sample.ms.toFixed(1)} ms, peak RSS ${sample.rssBytes} bytes`);
    };

    try {
        assert.equal(psql(['-c', "select count(*) from pg_tables where schemaname = 'public'"]), '0',
            'The performance database must have an empty public schema');
        checkpoints = ledgerReplayCheckpoints({directory:process.env.FT_PERF_REPLAY_HANDOFF,
            adminUrl:process.env.FT_PERF_PG_ADMIN_URL,sourceUrl:process.env.FT_PERF_REPLAY_SOURCE_DATABASE,
            replayUrl:process.env.FT_PERF_REPLAY_ALIAS_DATABASE,isolated});
        evidence.environment.postgres = psql(['-c', 'show server_version']);
        const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/java') : 'java';
        evidence.environment.java = tool(java, ['--version']).trim();
        if (!checkpointControl) evidence.environment.qpdf = tool('qpdf', ['--version']).split('\n')[0];

        let packagePath = process.env.FT_PERF_CLI_PACKAGE;
        if (!packagePath) {
            const [archive] = JSON.parse(tool('npm', [
                'pack', '--json', '--pack-destination', work, join(checkout, 'compose/cli/build/npm'),
            ]));
            assert.equal(archive.name, 'finance-tracker-cli');
            packagePath = join(work, archive.filename);
        }
        packagePath = resolve(packagePath);
        evidence.packageSha256 = await sha256(packagePath);
        if (!diagnosticInstall) tool('npm', ['install', '--engine-strict', '--ignore-scripts', '--no-audit', '--no-fund', packagePath],
            { cwd: install });
        const ft = join(install, 'node_modules/.bin/ft');
        evidence.cliVersion = tool(ft, ['--version']).trim();
        const installedHost = join(install, 'node_modules/finance-tracker-cli/lib/host.mjs');
        const installedHostBytes = await readFile(installedHost);
        const installedSource = installedHostBytes.toString('utf8');
        const bulkTest = /\bconst\s+bulk\s*=([\s\S]*?);/.exec(installedSource)?.[1];
        const timeout = /AbortSignal\.timeout\(\s*bulk\s*\?\s*(\d[\d_]*)\s*:\s*(\d[\d_]*)\s*\)/.exec(installedSource);
        evidence.installedTransport = {
            sha256: createHash('sha256').update(installedHostBytes).digest('hex'),
            cashImportWriteSetInBulk: bulkTest ? /['"]\/api\/v1\/cash-import\/write-set['"]/.test(bulkTest) : null,
            timeoutExpression: timeout?.[0] ?? null,
            bulkTimeoutMs: timeout ? Number(timeout[1].replaceAll('_', '')) : null,
            regularTimeoutMs: timeout ? Number(timeout[2].replaceAll('_', '')) : null,
        };

        let manifest;
        if (!checkpointControl) {
            const diagnosticFixture = process.env.FT_PERF_WORKSPACE_DIAGNOSTIC_FIXTURE;
            if (diagnosticFixture) await cp(diagnosticFixture, fixture, { recursive: true });
            else tool('python3', [join(perfDirectory, 'fixtures/large-cash.py'), '--output', fixture, '--backend-install', backend]);
            manifest = JSON.parse(await readFile(join(fixture, 'manifest.json'), 'utf8'));
            assert.equal(manifest.rows, expected.rows);
            assert.deepEqual(manifest.formats, { csv: 6, pdf: 5, xls: 2, xlsx: 6 });
            assert.equal(manifest.files.length, 19);
            assert.equal(manifest.files.filter(file => file.password_required).length, 3);
            for (const file of manifest.files) assert.equal(await sha256(join(fixture, file.file)), file.sha256);
            evidence.fixture = manifest;
        }

        const keyPath = join(work, 'loopback-key.pem');
        const certPath = join(work, 'loopback-cert.pem');
        tool('openssl', [
            'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-sha256', '-days', '1', '-subj', '/CN=127.0.0.1',
            '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', keyPath, '-out', certPath,
        ], { stdio: 'ignore' });
        const startBackend = async (bin, args, port, log, extraEnv = {}) => {
            const service = spawn(bin, args, {
                env: {
                    ...process.env, PORT: String(port), FT_HOST: '127.0.0.1',
                    FT_WEB_ORIGIN: 'https://127.0.0.1:5173', FT_DATABASE_URL: dbUrl, FT_SENTRY_DSN: '',
                    FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
                    ...extraEnv,
                },
                stdio: ['ignore', log.fd, log.fd], detached: true,
            });
            let spawnError;
            service.once('error', error => { spawnError = error; });
            const health = `http://127.0.0.1:${port}/health`;
            const deadline = performance.now() + 60_000;
            while (!(await fetch(health, { signal: AbortSignal.timeout(1_500) }).then(response => response.ok, () => false))) {
                if (spawnError) throw spawnError;
                if (service.exitCode !== null || performance.now() >= deadline) {
                    if (service.exitCode === null) process.kill(-service.pid, 'SIGTERM');
                    throw new Error('Loopback Ktor backend did not become healthy; see large-backend.log');
                }
                await pause(200);
            }
            return service;
        };
        const backendPort = await localPort();
        if (!legacyComparison && process.env.FT_PERF_CGROUP_PARENT) {
            serviceMemory = createServiceMemory(process.env.FT_PERF_CGROUP_PARENT, `ktor-${process.pid}`);
        }
        const startMeasured = (bin, args, extraEnv) =>
            startBackend(...(serviceMemory ? serviceMemory.command(bin, args) : [bin, args]), backendPort, logs, extraEnv);
        const productionEntry = join(backend, 'bin/backend');
        if (isolated) {
            const classpath = (await readFile(join(checkout, 'compose/backend/build/performance/replay-classpath'), 'utf8')).trim();
            server = await startMeasured(java, ['-cp', classpath, 'com.finance.tracker.backend.PerformanceReplayServerKt'],
                { FT_PERF_REPLAY: '1' });
            worker = await startBackend(productionEntry, [], await localPort(), logs);
        } else {
            server = await startMeasured(productionEntry, []);
        }
        proxy = openProxy(await readFile(certPath), await readFile(keyPath), backendPort, observed, () => requestFlow,
            payloadShapes && (shape => payloadShapes.push(shape)));
        const proxyPort = await listen(proxy, isolated && checkpoints ? checkpoints.checkpoint.port : 0);
        const primaryState = join(work, 'state-primary');
        const coldState = join(work, 'state-cold');
        const liveMemoryFlows = new Set((process.env.FT_PERF_LIVE_MEMORY_FLOWS ?? '').split(',').filter(Boolean));
        const cliEnv = {
            ...process.env, NODE_EXTRA_CA_CERTS: certPath,
            FT_CLI_SERVER: `https://127.0.0.1:${proxyPort}`,
            FT_CLI_STORAGE_KEY: Buffer.alloc(32, 23).toString('base64'),
        };
        delete cliEnv.NODE_OPTIONS;
        delete cliEnv.NODE_TLS_REJECT_UNAUTHORIZED;
        if (!legacyComparison || diagnosticInstall) {
            evidence.workspaceMedium = legacyComparison ? 'memory' : 'file';
            evidence.workspaceDisk = [];
        }
        const openStore = checkpoints || checkpointControl ? (await import(pathToFileURL(installedHost))).openStore : null;
        const cacheValues = (state, workspace) => ({state,workspace,openStore,
            origin:cliEnv.FT_CLI_SERVER,storageKey:cliEnv.FT_CLI_STORAGE_KEY,port:proxyPort});
        const switchReplayDatabase = async version => {
            assert.equal(requestFlow,undefined);
            await closeServer(proxy);
            await checkpoints.switchDatabase(version,worker,server,proxy,proxyPort);
            assert.equal(await listen(proxy,proxyPort),proxyPort);
        };
        const proveMarker = marker => assert.equal(psql(['-c',markerReceiptStatement(marker)]),'1');
        let sequence = 0;
        const run = async (args, { input, state = primaryState, flow = args[0] === 'import' ? args[1] : undefined,
            concurrent = false, interruptReceiptDetails, observeReceiptDetail, observeCheckpointPhase,
            observeSubmitDigest, dropSubmission = false, observeCheckpointReads = false } = {}) => {
            const label = `${++sequence}-${args[0]}-${args[1]}`;
            const clocksPath = join(work, `${label}-http.jsonl`);
            if (flow) {
                assert.equal(requestFlow, undefined);
                requestFlow = { id: flow, concurrent, beginRss: beginRequestRss, started: 0, pending: [], errors: [],
                    checkpointPage: checkpoints !== null && ['cold-snapshot','refreshed-snapshot'].includes(flow),
                    observeResidency: serviceResidency && beginRequestRss
                        ? observeServiceResidency(label, flow, () => serviceMemory.sampleResidency(), serviceResidency) : undefined,
                };
                requestFlow.interruptReceiptDetails = interruptReceiptDetails;
                requestFlow.observeReceiptDetail = observeReceiptDetail;
                requestFlow.observeSubmitDigest = observeSubmitDigest;
                requestFlow.dropSubmission = dropSubmission;
                await writeFile(clocksPath, '');
            }
            const measuringReview = args[0] === 'import' && args[1] === 'review' && process.env.FT_PERF_REVIEW_PEAK_MODE;
            const reviewTrace = measuringReview === 'phase' ? join(work, label + '-review-peak.jsonl') : null;
            const observeDisk = (!legacyComparison && flow === 'review') ||
                (diagnosticInstall && ['prepare', 'review', 'confirm', 'result'].includes(flow));
            const disk = observeDisk ? trackDisk(state) : null;
            try {
                if (reviewTrace) await writeFile(reviewTrace, '');
                const measured = await measureCommand(ft, [...args, '--json'], {
                    outputDir, label, timeoutMs: 300_000, input,
                    collectLiveMemory: liveMemoryFlows.has(flow),
                    observeNodePhase: observeCheckpointPhase || (nodePhaseMemory && ['confirm', 'resume'].includes(flow)
                        ? phase => nodePhaseMemory.push({ label, flow, ...phase }) : undefined),
                    collectGc: !frozenBlocks && !diagnosticInstall && args[0] === 'import' && args[1] === 'review',
                    env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow || reviewTrace ? {
                        NODE_OPTIONS: [
                            ...(flow && !measuringReview ? [`--import=${new URL('./client-request-clock.mjs', import.meta.url).href}`] : []),
                            ...(reviewTrace ? [`--import=${new URL('./review-peak-observer.mjs', import.meta.url).href}`] : []),
                            ...(observeCheckpointReads ? [
                                `--import=${new URL('./checkpoint-read-observer.mjs', import.meta.url).href}`,
                            ] : []),
                        ].join(' '),
                        FT_PERF_CLIENT_REQUEST_CLOCK: clocksPath,
                        ...(reviewTrace ? { FT_PERF_REVIEW_PEAK_TRACE: reviewTrace } : {}),
                    } : {}) },
                });
                const reviewPeak = reviewTrace ? readEvents(reviewTrace) : undefined;
                if (reviewTrace) {
                    for (const phase of ['typed', 'encoded', 'before_save', 'after_commit', 'process_exit']) {
                        assert.ok(reviewPeak.some(sample => sample.phase === phase), phase);
                    }
                }
                processes.push({ label, ...measured.process, reviewPeak });
                return measured;
            } catch (error) {
                processes.push({ label, error: error.message, ...error.measurement });
                throw error;
            } finally {
                if (disk) evidence.workspaceDisk.push({ label, flow, ...disk() });
                if (flow) {
                    const { started, pending, errors } = requestFlow;
                    requestFlow = undefined;
                    const observedRequests = (await Promise.all(pending)).filter(Boolean);
                    const clocks = readEvents(clocksPath);
                    if (observedRequests.length !== started) errors.push('missing a complete proxy request observation');
                    const requestReport = { label, flow, started, requests: observedRequests, errors };
                    requestReports.push(requestReport);
                    try {
                        if (!measuringReview) requestReport.requests = joinClientRequestClocks(observedRequests, clocks);
                    } catch (error) {
                        errors.push(error.message);
                    }
                }
            }
        };

        const email = `synthetic-${randomUUID()}@example.test`;
        const name = 'Synthetic large cash import';
        await run(['auth', 'register', '--email', email, '--password-stdin'], { input: testPassword });
        await run(['auth', 'logout']);
        await run(['auth', 'login', '--email', email, '--password-stdin'], { input: testPassword });
        const original = (await run(['workspace', 'create', '--name', name])).value.active_workspace_id;
        await run(['workspace', 'delete', '--workspace', original, '--confirm-name', name]);
        const workspace = (await run(['workspace', 'create', '--name', name])).value.active_workspace_id;
        assert.notEqual(workspace, original);
        const selected = await run(['workspace', 'use', workspace]);
        assert.equal(selected.value.active_workspace_id, workspace);
        const scope = ['--workspace', workspace];
        if (isolated) {
            const prewarmState = join(work, 'state-prewarm');
            const prewarm = { state: prewarmState };
            const session = await run(['auth', 'login', '--email', email, '--password-stdin'],
                { ...prewarm, input: testPassword });
            assert.equal(session.value.active_workspace_id, workspace);
            for (let i = 0; i < 5; i++) await run(['account', 'list', ...scope], prewarm);
            beginRequestRss = openSerialRssWindows(() => serviceMemory.start());
        }
        const legacySnapshot = legacyComparison || payloadShapes && process.env.FT_PERF_PAYLOAD_PROFILE_LEGACY === '1';
        const snapshotPath = legacySnapshot ? '/api/v1/ledger/snapshot' : '/api/v1/ledger/snapshot/pages';
        const snapshots = after => observed.slice(after)
            .filter(item => item.path === snapshotPath && item.method === 'GET' && item.status === 200 &&
                (legacySnapshot || item.page?.section === null)).length;
        const writeRequests = (key) => observed
            .filter(item => item.path === '/api/v1/cash-import/write-set' && item.method === 'POST' && item.key === key);
        const mutatingRequests = after => observed.slice(after)
            .filter(item => ['POST', 'PUT', 'PATCH', 'DELETE'].includes(item.method));

        if (!legacyComparison) {
            const [, controlCsv] = ordinaryLedgerCsv();
            const controlFile = join(work, 'confirmation-control.csv');
            await writeFile(controlFile, controlCsv);
            async function prepareControl(label) {
                const controlWorkspace = (await run(['workspace', 'create', '--name', 'Synthetic ' + label])).value.active_workspace_id;
                const controlScope = ['--workspace', controlWorkspace];
                const controlBatch = (await run(['import', 'prepare', controlFile, ...controlScope], { flow: null })).value;
                assert.equal(controlBatch.files[0].status, 'parsed');
                const controlAccount = (await run([
                    'import', 'account', 'create', controlBatch.batch_id, '--revision', controlBatch.revision,
                    '--name', 'Synthetic control settlement', '--type', 'cash', '--currency', 'CNY', ...controlScope,
                ], { flow: null })).value.account;
                const choicePath = join(work, `control-${label}.json`);
                await writeFile(choicePath, JSON.stringify({
                    expected_session_revision: Number(controlBatch.revision), previous_plan_id: null,
                    account_selections: controlBatch.source_accounts.map(group => ({
                        source_account_ref: group.source_account_ref, account_id: controlAccount.account_id,
                        expected_account_revision: Number(controlAccount.account_revision),
                    })),
                    row_choices: [], relation_choices: [], entry_choices: [],
                }));
                const disk = frozenBlocks ? trackDisk(primaryState) : null;
                let footprint;
                let review;
                try {
                    review = await run(['import', 'review', controlBatch.batch_id, '--choices', choicePath, ...controlScope],
                        { flow: null });
                } finally {
                    if (disk) footprint = disk();
                }
                const reviewed = review.value;
                assert.equal(reviewed.can_commit, true);
                if (frozenBlocks) await record('large.review-control-' + label, review, { footprint });
                const key = controlBatch.batch_id;
                const args = ['import', 'confirm', key, '--review', reviewed.review_revision, '--no-wait', ...controlScope];
                return { controlWorkspace, controlScope, key, args };
            }

            if (!checkpointControl) {
                const cancellable = await prepareControl('cancel');
                const exclusive = await holdCashWriteLock(psqlArgs);
                const memory = !isolated ? serviceMemory?.start() : undefined;
                let cancelledId;
                let cancelStart;
                let cancelPeak;
                try {
                    const accepted = await run(cancellable.args, { flow: 'confirm-no-wait' });
                    assert.ok(['accepted', 'running'].includes(accepted.value.status));
                    assert.equal(accepted.value.operation_id, cancellable.key);
                    assert.equal(accepted.value.receipt_id, null);
                    await record('large.confirm-no-wait', accepted, { status: accepted.value.status, sameOperation: true });
                    await waitForCashWriter(psql, exclusive.pid);
                    const current = await run(['import', 'status', cancellable.key, ...cancellable.controlScope],
                        { flow: 'status', concurrent: true });
                    assert.equal(current.value.status, 'running');
                    assert.equal(current.value.operation_id, cancellable.key);
                    await record('large.confirmation-status', current, { status: current.value.status, writerBlocked: true });
                    cancelStart = performance.now();
                    const cancel = await run(['import', 'cancel-confirmation', cancellable.key, ...cancellable.controlScope],
                        { flow: 'cancel', concurrent: true });
                    assert.equal(cancel.value.status, 'cancel_requested');
                    assert.equal(cancel.value.operation_id, cancellable.key);
                    cancelledId = cancel.value.operation_id;
                    cancelPeak = cancel.rssBytes;
                    checks.controls = { accepted: true, active: true, cancellationRecorded: true };
                } finally {
                    await exclusive.release();
                }
                // The short cancel response and eventual transaction rollback have separate clocks.
                const deadlineForCancellation = performance.now() + 120_000;
                let terminal;
                do {
                    const read = await run(['import', 'status', cancellable.key, ...cancellable.controlScope], { flow: 'status' });
                    assert.equal(read.value.operation_id, cancelledId);
                    terminal = read.value.status;
                    cancelPeak = Math.max(cancelPeak, read.rssBytes);
                    if (terminal === 'cancelled') break;
                    assert.equal(terminal, 'cancel_requested');
                    await pause(300);
                } while (performance.now() < deadlineForCancellation);
                if (memory) {
                    evidence.concurrentServicePeakBytes = memory.finish();
                    evidence.concurrentSamplingMethod = memory.method;
                }
                assert.equal(terminal, 'cancelled');
                const cancelled = await sampleConfirmDatabase(psqlArgs, cancellable.controlWorkspace, email, cancellable.key);
                assert.equal(cancelled.ledgerSeq, '1');
                assert.equal(cancelled.originalReceipt, null);
                assert.equal(writeRequests(cancellable.key).length, 1);
                checks.controls.cancelled = true;
                await record('large.cancel-confirmation', { ms: performance.now() - cancelStart, rssBytes: cancelPeak },
                    { status: terminal, sameOperation: true, receiptAbsent: true, unchangedLedger: true });
            }
            const recoverable = await prepareControl('resume');
            let firstUnsent;
            let actualSubmit;
            const observedSubmit = [];
            const scopeSlot = (store, control = recoverable) => {
                const binding = JSON.parse(store.read('session'));
                return `${store.workspaceSlot(binding.token, binding.session.user.email, control.controlWorkspace)}.import.${control.key}`;
            };
            const frozenState = (state, edit, control = recoverable) => {
                const previous = [process.env.FT_CLI_STATE_DIR, process.env.FT_CLI_STORAGE_KEY];
                process.env.FT_CLI_STATE_DIR = state;
                process.env.FT_CLI_STORAGE_KEY = cliEnv.FT_CLI_STORAGE_KEY;
                try {
                    const store = openStore(cliEnv.FT_CLI_SERVER, false);
                    assert.ok(!store.error);
                    try {
                        const parent = scopeSlot(store, control);
                        const reviewedText = store.read(parent + '.file.reviewed');
                        const review = JSON.parse(reviewedText ?? 'null');
                        const parentText = store.read(parent);
                        const submitted = JSON.parse(parentText).submission;
                        const command = submitted ?? review?.command;
                        const reference = command?.requestReference;
                        const prefix = parent + '.file.frozen-request.';
                        const slots = store.slots(prefix);
                        if (reference) {
                            assert.equal(command.request, null);
                            assert.equal(slots.length, reference.blocks);
                        } else assert.deepEqual(slots, []);
                        const blocksDigest = slots.length ? createHash('sha256')
                            .update(slots.map(slot => store.stateFingerprint(slot)).join('')).digest('hex') : null;
                        if (edit) edit(store, parent, slots);
                        return { reference, slots, blocksDigest, previousReviewed: !!review,
                            parentBytes: Buffer.byteLength(parentText), reviewedBytes: reviewedText === null ? 0 : Buffer.byteLength(reviewedText) };
                    } finally { store.close(!!edit); }
                } finally {
                    for (const [ordinal, name] of ['FT_CLI_STATE_DIR', 'FT_CLI_STORAGE_KEY'].entries()) {
                        if (previous[ordinal] === undefined) delete process.env[name];
                        else process.env[name] = previous[ordinal];
                    }
                }
            };
            const reviewedState = frozenBlocks ? frozenState(primaryState) : null;
            if (frozenBlocks) {
                assert.equal(!!reviewedState.reference, frozenBlocks === 'candidate');
                if (frozenBlocks === 'candidate' && checkpointFailures) {
                    const damagedState = join(work, 'broken-review-last-block');
                    await cp(primaryState, damagedState, { recursive: true });
                    frozenState(damagedState, (store, _parent, slots) => store.remove(slots.find(slot => slot.endsWith("." + (slots.length - 1)))));
                    await assert.rejects(run(recoverable.args, { state: damagedState, flow: 'confirm-no-wait' }), /local_state_unreadable/);
                    assert.equal(writeRequests(recoverable.key).length, 0);
                    const db = new DatabaseSync(join(damagedState, 'client.sqlite'), { readOnly: true });
                    try {
                        const remaining = db.prepare("SELECT slot FROM client_state WHERE slot LIKE ? OR slot LIKE ?")
                            .all(`%.import.${recoverable.key}.file.reviewed`, `%.import.${recoverable.key}.file.confirmation`);
                        assert.deepEqual(remaining.map(row => row.slot.split('.').at(-1)), ['reviewed']);
                    } finally { db.close(); }
                }
            }
            if (checkpointControl && !frozenBlocks) {
                await assert.rejects(run(recoverable.args, { flow: 'confirm-no-wait', dropSubmission: true,
                    observeSubmitDigest: (sha256, key) => { firstUnsent = { sha256, key }; },
                }), /result_unknown/);
                assert.equal(firstUnsent?.key, recoverable.key);
                assert.equal(writeRequests(recoverable.key).length, 0);
            }
            const accepted = await run(recoverable.args, { flow: 'confirm-no-wait',
                observeSubmitDigest: checkpointControl ? (sha256, key) => { actualSubmit = { sha256, key }; } : undefined,
                observeCheckpointPhase: frozenBlocks ? phase => {
                    if (phase.phase === 'submit_write_set') observedSubmit.push(phase);
                } : undefined,
            });
            if (checkpointControl && !frozenBlocks) assert.deepEqual(actualSubmit, firstUnsent);
            if (frozenBlocks) {
                await record('large.confirm-no-wait-control', accepted, { originalKey: actualSubmit?.key === recoverable.key });
                assert.equal(observedSubmit.length, 1);
                const after = frozenState(primaryState);
                assert.equal(after.previousReviewed, false);
                assert.deepEqual(after.reference, reviewedState.reference);
                assert.deepEqual(after.slots, reviewedState.slots);
                assert.equal(after.blocksDigest, reviewedState.blocksDigest);
                if (after.reference) assert.equal(actualSubmit.sha256, after.reference.sha256);
                evidence.frozenBlocks = {
                    arm: frozenBlocks, reference: after.reference, atSubmit: observedSubmit[0],
                    beforeParent: reviewedState.parentBytes, afterParent: after.parentBytes,
                    reviewedBytes: reviewedState.reviewedBytes, frozenBlocksDigest: after.blocksDigest,
                };
            }
            assert.ok(['accepted', 'running'].includes(accepted.value.status));
            assert.equal(accepted.value.operation_id, recoverable.key);
            if (checkpointControl) {
                const serverKey = createHash('sha256').update(cliEnv.FT_CLI_SERVER).digest('hex');
                const cache = (state = primaryState, edit) => {
                    const oldDir = process.env.FT_CLI_STATE_DIR;
                    const oldKey = process.env.FT_CLI_STORAGE_KEY;
                    process.env.FT_CLI_STATE_DIR = state;
                    process.env.FT_CLI_STORAGE_KEY = cliEnv.FT_CLI_STORAGE_KEY;
                    try {
                        const store = openStore(cliEnv.FT_CLI_SERVER, false);
                        assert.ok(!store.error);
                        try {
                            const binding = JSON.parse(store.read('session'));
                            const slot = store.workspaceSlot(binding.token, binding.session.user.email, recoverable.controlWorkspace);
                            const parent = `${slot}.import.${recoverable.key}`;
                            const receiptSlot = `${parent}.file.committed-receipt`;
                            const row = store.read(receiptSlot);
                            if (edit) edit(store, parent, receiptSlot, row);
                            return {
                                parent, receiptSlot, parentStamp: store.stateStamp(parent),
                                parentDigest: store.stateFingerprint(parent),
                                checkpointBytes: row === null ? null : Buffer.byteLength(row),
                            };
                        } finally {
                            store.close(!!edit);
                        }
                    } finally {
                        if (oldDir === undefined) delete process.env.FT_CLI_STATE_DIR;
                        else process.env.FT_CLI_STATE_DIR = oldDir;
                        if (oldKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
                        else process.env.FT_CLI_STORAGE_KEY = oldKey;
                    }
                };
                const before = cache();
                const beforeFirst = await sampleConfirmDatabase(psqlArgs, recoverable.controlWorkspace, email, recoverable.key);
                assert.equal(beforeFirst.originalReceipt, null, 'First recovery must start before PostgreSQL stores the receipt');
                assert.equal(before.checkpointBytes, null);
                const frozen = join(work, 'frozen-cash-import');
                await cp(primaryState, frozen, { recursive: true });
                const frozenUnknown = join(work, 'crash-input');
                if (checkpointFailures) await cp(primaryState, frozenUnknown, { recursive: true });
                const samples = {};
                const commands = ['import', 'resume', recoverable.key, ...recoverable.controlScope];
                function observePhase(label) {
                    return phase => {
                        const sample = samples[label] ??= {};
                        if (phase.phase === 'check_receipt' && sample.firstReceiptCheck === undefined)
                            sample.firstReceiptCheck = { node: phase.node, elapsedMs: phase.elapsedMs };
                        if (phase.phase === 'read_result') {
                            sample.before = phase.node;
                            sample.elapsedMs = phase.elapsedMs;
                            sample.observedAtMs = performance.now();
                        }
                    };
                }
                function observeDetails(label) {
                    return () => {
                        const sample = samples[label];
                        if (sample && sample.after === undefined) {
                            sample.after = checkpointWatermark(sample.before?.pid);
                            sample.detailRequestAfterPhaseMs = performance.now() - sample.observedAtMs;
                        }
                    };
                }
                let interrupted = 0;
                const detailStart = observed.length;
                const checkpoint = await run(commands, {
                    flow: 'resume', interruptReceiptDetails: () => { interrupted++; },
                    observeCheckpointPhase: observePhase('first'), observeReceiptDetail: observeDetails('first'),
                });
                assert.equal(interrupted, 1);
                const firstRequests = requestReports.find(({ label }) => label === checkpoint.label).requests;
                const firstStatusPolls = firstRequests.filter(request => request.route === 'status' && request.status === 200).length;
                assert.ok(firstStatusPolls > 1, 'First recovery must poll the real backend before commitment');
                assert.equal(checkpoint.value.items_complete, false);
                assert.equal(checkpoint.value.receipt.committed, true);
                assert.deepEqual(mutatingRequests(detailStart), []);
                const after = cache();
                const parentUnchanged = after.parentStamp === before.parentStamp && after.parentDigest === before.parentDigest;
                evidence.receiptCheckpoint = { parentUnchanged, checkpointBytes: after.checkpointBytes, samples, firstStatusPolls };
                await record('large.resume-checkpoint', checkpoint, { provisional: true, parentUnchanged });
                if (checkpointControl === 'baseline') {
                    assert.equal(parentUnchanged, false, 'Red control must show that the baseline rewrites the frozen request');
                    assert.equal(after.checkpointBytes, null);
                } else {
                    assert.ok(parentUnchanged, 'Committed receipt must preserve the frozen parent bytes');
                    assert.ok(after.checkpointBytes > 0);
                }
                const saved = join(work, 'saved-receipt');
                await cp(primaryState, saved, { recursive: true });
                async function localCopy(label, from = saved) {
                    const state = join(work, label);
                    await cp(from, state, { recursive: true });
                    return state;
                }
                const readResult = ['import', 'result', recoverable.key, ...recoverable.controlScope];
                await closeServer(proxy);
                try {
                    const offline = await run(readResult, { flow: null });
                    assert.equal(offline.value.items_complete, false);
                    assert.equal(offline.value.receipt.receipt_id, checkpoint.value.receipt.receipt_id);
                    assert.equal(offline.value.receipt.committed, true);
                    const offlineResume = await run(commands, { flow: null });
                    assert.equal(offlineResume.value.items_complete, false);
                    assert.equal(offlineResume.value.receipt.receipt_id, checkpoint.value.receipt.receipt_id);
                    const listing = await run(['import', 'batches', ...recoverable.controlScope], { flow: null });
                    assert.equal(listing.value.batches.find(batch => batch.batch_id === recoverable.key)?.status,
                        'committed_details_pending');
                    if (checkpointFailures) {
                        await assert.rejects(run(commands, { state: frozenUnknown, flow: null }), /result_unknown/);
                        for (const slot of [after.parent, after.receiptSlot]) {
                            const state = await localCopy(slot === after.parent ? 'corrupt-frozen' : 'corrupt-receipt');
                            const db = new DatabaseSync(join(state, 'client.sqlite'));
                            try {
                                const args = [serverKey, slot];
                                const payload = Buffer.from(db.prepare(
                                    'SELECT payload FROM client_state WHERE server = ? AND slot = ?').get(...args).payload);
                                payload[payload.length - 1] ^= 1;
                                assert.equal(db.prepare(
                                    'UPDATE client_state SET payload = ? WHERE server = ? AND slot = ?').run(payload, ...args).changes, 1);
                            } finally { db.close(); }
                            await assert.rejects(run(readResult, { state, flow: null }), /local_state_unreadable/);
                            await assert.rejects(run(commands, { state, flow: null }), /local_state_unreadable/);
                        }
                        for (const field of ['operationKey', 'parentStamp']) {
                            const state = await localCopy('wrong-' + field);
                            cache(state, (store, _parent, journal, row) => {
                                store.write(journal, JSON.stringify({ ...JSON.parse(row), [field]: 'wrong' }));
                            });
                            await assert.rejects(run(readResult, { state, flow: null }), /local_state_unreadable/);
                        }
                    }
                } finally {
                    assert.equal(await listen(proxy, proxyPort), proxyPort);
                }
                const recoveryStart = observed.length;
                const recovery = await run(commands, {
                    flow: 'resume', observeCheckpointPhase: observePhase('continued'), observeReceiptDetail: observeDetails('continued'),
                });
                const resumed = recovery.value;
                assert.equal(resumed.items_complete, true);
                assert.equal(resumed.receipt.receipt_id, checkpoint.value.receipt.receipt_id);
                assert.equal(resumed.receipt.summary.created_posted, 3000);
                assert.deepEqual(mutatingRequests(recoveryStart), []);
                const confirmed = await sampleConfirmDatabase(psqlArgs, recoverable.controlWorkspace, email, recoverable.key);
                assert.equal(confirmed.originalReceipt?.id, resumed.receipt.receipt_id);
                assert.equal(confirmed.ledgerSeq, '2');
                const [post] = writeRequests(recoverable.key);
                assert.equal(writeRequests(recoverable.key).length, 1);
                assert.equal(post.status, 202);
                assert.equal(post.bytes, 14_494_069);
                if (frozenBlocks) {
                    evidence.frozenBlocks.submitWire = post.events;
                    assert.ok(post.events.some(event => event.event === 'backend_headers' && event.status === 202));
                }
                assert.match(recoverable.controlWorkspace, /^[a-f0-9-]{36}$/);
                const fixtureWorkspace = `'${recoverable.controlWorkspace}'`;
                const verifiedSide = JSON.parse(psql(['-c', `
                    SELECT json_build_object(
                        'posted', (SELECT count(*) FROM cash_transactions WHERE workspace_id=${fixtureWorkspace} AND state='posted'),
                        'cny', (SELECT count(*) FROM cash_transactions WHERE workspace_id=${fixtureWorkspace} AND currency='CNY' AND amount=-12.40),
                        'amount', (SELECT sum(amount)::numeric(30,2)::text FROM cash_transactions WHERE workspace_id=${fixtureWorkspace}),
                        'bindings', (SELECT count(*) FROM cash_source_bindings WHERE workspace_id=${fixtureWorkspace}),
                        'entries', (SELECT count(*) FROM cash_entries WHERE workspace_id=${fixtureWorkspace}),
                        'members', (SELECT count(*) FROM cash_entry_members WHERE workspace_id=${fixtureWorkspace}),
                        'joinedMembers', (SELECT count(*) FROM cash_entry_members m
                            JOIN cash_entries e ON e.workspace_id = m.workspace_id AND e.id = m.entry_id
                            JOIN cash_transactions t ON t.workspace_id = m.workspace_id AND t.id = m.transaction_id
                            WHERE m.workspace_id=${fixtureWorkspace}),
                        'bindingsSha256', (SELECT encode(sha256(convert_to(string_agg(id::text || ':' || revision::text, ',' ORDER BY id), 'UTF8')), 'hex')
                            FROM cash_source_bindings WHERE workspace_id=${fixtureWorkspace}));
                `]));
                assert.deepEqual([verifiedSide.posted, verifiedSide.cny, verifiedSide.amount, verifiedSide.bindings], [3000, 3000, '-37200.00', 9000]);
                assert.equal(verifiedSide.members, verifiedSide.joinedMembers);
                assert.equal(verifiedSide.entries, resumed.receipt.write_set_result.entries.length);
                const bindings = resumed.receipt.write_set_result.source_bindings;
                const identities = bindings.toSorted((left, right) => left.id.length - right.id.length ||
                    (left.id < right.id ? -1 : left.id > right.id ? 1 : 0));
                assert.equal(verifiedSide.bindings, identities.length);
                assert.equal(verifiedSide.bindingsSha256, createHash('sha256')
                    .update(identities.map(binding => `${binding.id}:${binding.revision}`).join(',')).digest('hex'));
                evidence.receiptCheckpoint.proof = { ...verifiedSide, requestBytes: post.bytes, submitCount: 1, resumeSubmitCount: 0, requestSha256: actualSubmit.sha256 };
                if (expectedCheckpointReads) {
                    const probe = await run(commands, { state: await localCopy('count-checkpoint-reads'), flow: 'resume',
                        observeCheckpointReads: true });
                    assert.deepEqual(probe.value, resumed);
                    const reads = probe.process.checkpointReads ?? [];
                    evidence.receiptCheckpoint.coldReads = reads;
                    assert.equal(reads.filter(read => read.kind === 'parent').length, expectedCheckpointReads,
                        'Cold archive must authenticate the expected number of frozen parent payloads');
                    assert.equal(reads.filter(read => read.kind === 'journal').length,
                        checkpointControl === 'baseline' ? 0 : expectedCheckpointReads,
                        'Cold archive must authenticate the expected number of committed journals');
                }
                const backendLog = await readFile(join(evidenceDir, 'large-backend.log'), 'utf8');
                const worker = [...backendLog.matchAll(/cash_import_execution duration_ms=(\d+) stages_ms=\{([a-z0-9_, =]+)\}/g)];
                assert.equal(worker.length, 1);
                evidence.receiptCheckpoint.worker = { durationMs: Number(worker[0][1]), stagesMs: worker[0][2] };
                assert.equal(cache().checkpointBytes, null);
                await record('large.resume-archived-checkpoint', recovery, { complete: true });
                const completeStart = observed.length;
                const normal = await run(commands, { state: frozen, flow: 'resume',
                    observeCheckpointPhase: observePhase('complete'), observeReceiptDetail: observeDetails('complete') });
                assert.deepEqual(mutatingRequests(completeStart), []);
                assert.deepEqual(normal.value, resumed);
                await record('large.resume-complete', normal, { complete: true });
                for (const sample of Object.values(samples)) assert.ok(sample.before && sample.after);
                if (checkpointFailures) {
                    if (frozenBlocks === 'candidate') {
                        const damaged = await localCopy('broken-accepted-last-block');
                        frozenState(damaged, (store, _parent, slots) => store.remove(slots.find(slot => slot.endsWith("." + (slots.length - 1)))));
                        await assert.rejects(run(commands, { state: damaged, flow: 'resume' }), /local_state_unreadable/);
                        assert.equal(writeRequests(recoverable.key).length, 1);
                    }
                    // Interrupt after the durable commit, before the first body of details can arrive.
                    const crashState = await localCopy('crash-checkpoint', frozenUnknown);
                    let killed = false;
                    await assert.rejects(run(commands, { state: crashState, flow: 'resume',
                        observeCheckpointPhase: observePhase('crash'),
                        interruptReceiptDetails: () => {
                            assert.ok(samples.crash?.before?.pid);
                            if (!killed) process.kill(samples.crash.before.pid, 'SIGKILL');
                            killed = true;
                        },
                    }), / failed \(code=/);
                    assert.ok(killed);
                    assert.equal(cache(crashState).parentDigest, before.parentDigest);
                    assert.ok(cache(crashState).checkpointBytes > 0);
                    await closeServer(proxy);
                    try {
                        const offline = await run(readResult, { state: crashState, flow: null });
                        assert.equal(offline.value.items_complete, false);
                        assert.equal(offline.value.receipt.receipt_id, resumed.receipt.receipt_id);
                    } finally { assert.equal(await listen(proxy, proxyPort), proxyPort); }
                    delete samples.crash;
                    const raceStart = observed.length;
                    const race = await Promise.all([
                        run(commands, { state: crashState, flow: null }),
                        run(commands, { state: crashState, flow: null }),
                    ]);
                    for (const result of race) assert.deepEqual(result.value, resumed);
                    assert.deepEqual(mutatingRequests(raceStart), []);
                    assert.equal(cache(crashState).checkpointBytes, null);
                    if (frozenBlocks === 'candidate') assert.deepEqual(frozenState(crashState).slots, []);

                    const archiveFault = await localCopy('archive-failure');
                    const faultDb = new DatabaseSync(join(archiveFault, 'client.sqlite'));
                    try {
                        faultDb.exec(`CREATE TRIGGER block_archive_item BEFORE INSERT ON client_state
                            WHEN new.slot LIKE '%.file.archive-output-v1.%.row.0'
                            BEGIN SELECT RAISE(ABORT, 'synthetic archive item write failure'); END`);
                        let lockChecked = false;
                        await assert.rejects(run(commands, { state: archiveFault, flow: 'resume',
                            observeReceiptDetail: () => {
                                if (lockChecked) return;
                                const mutate = faultDb.prepare(
                                    'UPDATE client_state SET payload = zeroblob(length(payload)) WHERE server = ? AND slot = ?');
                                for (const slot of [after.parent, after.receiptSlot]) {
                                    assert.throws(() => mutate.run(serverKey, slot),
                                        { code: 'ERR_SQLITE_ERROR', errcode: 5 });
                                }
                                lockChecked = true;
                            },
                        }), / failed \(code=/);
                        assert.ok(lockChecked);
                        assert.deepEqual(cache(archiveFault), after);
                        if (frozenBlocks === 'candidate') assert.deepEqual(frozenState(archiveFault), frozenState(saved));
                        assert.equal(faultDb.prepare(`SELECT count(*) AS count FROM client_state
                            WHERE server = ? AND slot LIKE ?`).get(serverKey, after.parent + '.file.archive-%').count, 0);
                        faultDb.exec('DROP TRIGGER block_archive_item');
                    } finally { faultDb.close(); }
                    const afterFault = await run(commands, { state: archiveFault, flow: 'resume' });
                    assert.deepEqual(afterFault.value, resumed);
                    if (frozenBlocks === 'candidate') {
                        assert.deepEqual(frozenState(archiveFault).slots, []);
                        const retried = await prepareControl('retry-frozen-blocks');
                        const attempts = [];
                        const remember = (sha256, key) => attempts.push({ sha256, key });
                        await assert.rejects(run(retried.args, { flow: 'confirm-no-wait', dropSubmission: true,
                            observeSubmitDigest: remember }), /result_unknown/);
                        const pending = await sampleConfirmDatabase(psqlArgs, retried.controlWorkspace, email, retried.key);
                        assert.equal(pending.originalReceipt, null);
                        assert.equal(writeRequests(retried.key).length, 0);
                        const acceptedRetry = await run(retried.args, { flow: 'confirm-no-wait', observeSubmitDigest: remember });
                        assert.equal(acceptedRetry.value.operation_id, retried.key);
                        assert.deepEqual(attempts, [attempts[0], attempts[0]]);
                        assert.equal(attempts[0].key, retried.key);
                        const same = await run(['import', 'resume', retried.key, ...retried.controlScope], { flow: 'resume' });
                        assert.equal(same.value.receipt.summary.created_posted, 3000);
                        assert.equal(writeRequests(retried.key).length, 1);
                        evidence.frozenBlocks.resend = { ...attempts[0], incompletePosts: 0, acceptedPosts: 1 };
                    }

                    function storedReceiptRows(state) {
                        const db = new DatabaseSync(join(state, 'client.sqlite'), { readOnly: true });
                        try {
                            return db.prepare('SELECT count(*) AS count FROM client_state WHERE server = ? AND slot = ?')
                                .get(serverKey, after.receiptSlot).count;
                        } finally { db.close(); }
                    }
                    const switched = await localCopy('receipt-session-switch');
                    await run(['auth', 'login', '--email', email, '--password-stdin'], {
                        state: switched, input: testPassword, flow: null,
                    });
                    assert.equal(storedReceiptRows(switched), 0);

                    const expired = await localCopy('receipt-session-expired');
                    const revoked = await localCopy('receipt-workspace-revoked');
                    assert.match(recoverable.controlWorkspace, /^[a-f0-9-]{36}$/);
                    assert.match(email, /^synthetic-[a-f0-9-]{36}@example\.test$/);
                    const recipient = `(select id from users where email = '${email}')`;
                    const scope = `workspace_id = '${recoverable.controlWorkspace}' and user_id = ${recipient}`;
                    const role = psql(['-c', `delete from workspace_memberships where ${scope} returning role`]);
                    assert.equal(role, 'admin');
                    await assert.rejects(run(readResult, { state: revoked, flow: null }), /workspace_(?:forbidden|conflict)/);
                    assert.equal(storedReceiptRows(revoked), 0);
                    if (frozenBlocks === 'candidate') {
                        const db = new DatabaseSync(join(revoked, 'client.sqlite'), { readOnly: true });
                        try {
                            assert.equal(db.prepare("SELECT count(*) AS count FROM client_state WHERE slot LIKE ?")
                                .get(`%.import.${recoverable.key}.file.frozen-request.%`).count, 0);
                        } finally { db.close(); }
                    }
                    psql(['-c', `update user_sessions set expires_at = now() - interval '1 second' where user_id = ${recipient}`]);
                    await assert.rejects(run(readResult, { state: expired, flow: null }), /authentication_required/);
                    assert.equal(storedReceiptRows(expired), 0);
                    evidence.receiptCheckpoint.failures = {
                        unknownOffline: true, unknownResentOriginal: true, corruptedEnvelope: true, wrongParentOrKey: true, processKilled: true,
                        competingRecovery: true, lockedCiphertext: true, archiveRollback: true, switchedSession: true, revokedWorkspace: true, expiredSession: true,
                    };
                }
                checks.completed = true;
                return;
            }
            const recovery = await run(['import', 'resume', recoverable.key, ...recoverable.controlScope], { flow: 'resume' });
            const resumed = recovery.value;
            assert.equal(resumed.batch_id, recoverable.key);
            assert.equal(resumed.items_complete, true);
            assert.equal(resumed.receipt.committed, true);
            assert.equal(resumed.receipt.summary.created_posted, 3000);
            const recovered = await sampleConfirmDatabase(psqlArgs, recoverable.controlWorkspace, email, recoverable.key);
            assert.equal(recovered.originalReceipt?.id, resumed.receipt.receipt_id);
            assert.equal(recovered.ledgerSeq, '2');
            assert.equal(writeRequests(recoverable.key).length, 1);
            checks.controls.recovered = true;
            await record('large.resume', recovery, { receiptVerified: true, complete: true, created: resumed.receipt.summary.created_posted });
            await run(['workspace', 'use', workspace]);
        }

        const plainFiles = manifest.files.filter(file => !file.password_required).map(file => file.file);
        const encryptedFiles = manifest.files.filter(file => file.password_required).map(file => file.file);
        const expectedFiles = [...plainFiles];
        const preparationReport = [];
        checks.preparation = preparationReport;
        const startPrepare = performance.now();
        const preparations = [await run(['import', 'prepare', ...plainFiles.map(file => join(fixture, file)), ...scope])];
        let prepared = preparations[0].value;
        verifyPreparedFiles(prepared, expectedFiles, 'prepare', preparationReport);
        const batch = prepared.batch_id;
        for (const file of encryptedFiles) {
            const addition = await run(
                ['import', 'file', 'add', batch, join(fixture, file), ...scope, '--revision', prepared.revision, '--password-stdin'],
                { input: pdfPassword },
            );
            preparations.push(addition);
            prepared = addition.value;
            expectedFiles.push(file);
            verifyPreparedFiles(prepared, expectedFiles, `add ${file}`, preparationReport);
        }
        const prepareMs = performance.now() - startPrepare;
        assert.equal(prepared.batch_id, batch);
        assert.equal(prepared.files.length, 19);
        assert.equal(prepared.source_accounts.length, 8);
        await record('large.prepare', { ms: prepareMs, rssBytes: Math.max(...preparations.map(r => r.rssBytes)) }, {
            files: prepared.files.length, groups: prepared.source_accounts.length, encryptedPdfs: 3,
            subprocesses: preparations.map(({ label, ms, rssBytes }) => ({ label, ms, rssBytes })),
        });
        const account = (await run([
            'import', 'account', 'create', batch, '--revision', prepared.revision, '--name', 'Synthetic settlement',
            '--type', 'cash', '--currency', 'CNY,USD', ...scope,
        ])).value.account;
        assert.deepEqual(account.currencies, ['CNY', 'USD']);
        const choice = join(work, 'choices.json');
        await writeFile(choice, JSON.stringify({
            expected_session_revision: Number(prepared.revision), previous_plan_id: null,
            account_selections: prepared.source_accounts.map(group => ({
                source_account_ref: group.source_account_ref, account_id: account.account_id,
                expected_account_revision: Number(account.account_revision),
            })),
            row_choices: [], relation_choices: [], entry_choices: [],
        }));

        const reviewStart = observed.length;
        const review = await run(['import', 'review', batch, '--choices', choice, ...scope]);
        assert.equal(review.value.can_commit, true);
        assert.deepEqual(review.value.summary, {
            create_posted: expected.posted, duplicate: expected.duplicates, relations_accepted: expected.relations,
            relations_deferred: 0, relations_failed: 0, relations_ignored: 0, relations_removed: 0, skip: 0,
        });
        assert.deepEqual(review.value.item_counts, { confirmed: 9729, pending: 0 });
        assert.equal(mutatingRequests(reviewStart).length, 0);
        const reviewDisk = evidence.workspaceDisk?.at(-1);
        if (!legacyComparison) {
            assert.equal(reviewDisk?.flow, 'review', 'Missing cash review disk samples');
            assert.ok(reviewDisk.samples > 2 && reviewDisk.peak.scratch > 0, 'Missing temporary cash review peak');
            assert.equal(reviewDisk.after.scratch, 0, 'Cash review left temporary blocks');
            assert.equal(reviewDisk.after.scratchDirectories, 0, 'Cash review left a temporary directory');
            assert.ok(Number.isSafeInteger(reviewDisk.reusableBytes), 'Missing reusable SQLite space');
        }
        await record('large.review', review, {
            summary: review.value.summary, itemCounts: review.value.item_counts, reviewDisk,
            gcObserver: review.process.gc?.available ?? false,
        });

        const confirmation = {
            workspace, originalKey: batch, started: observedTime(), ended: null,
            posts: [], databaseDuring: [], databaseAfterFailure: [],
        };
        checks.confirm = confirmation;
        const sampleDatabase = () => sampleConfirmDatabase(psqlArgs, workspace, email, batch);
        const monitorController = new AbortController();
        const monitor = collectConfirmObservations(sampleDatabase, confirmation.databaseDuring, monitorController.signal);
        let confirm;
        try {
            confirm = await run(['import', 'confirm', batch, '--review', review.value.review_revision, ...scope]);
            confirmation.ended = observedTime();
            confirmation.process = confirm.process;
        } catch (error) {
            confirmation.ended = observedTime();
            confirmation.failure = error.message;
            confirmation.process = error.measurement ?? null;
            monitorController.abort();
            await monitor;
            const post = writeRequests(batch)[0];
            const bodyForwarded = post?.events.find(event => event.event === 'proxy_forwarded_body');
            const activeWindow = bodyForwarded
                ? confirmation.databaseDuring.filter(entry => entry.started?.monotonicMs >= bodyForwarded.monotonicMs)
                : [];
            try {
                confirmation.recovery = await inspectLostConfirmation(
                    sampleDatabase, confirmation.databaseAfterFailure, activeWindow, post ? {} : { waitMs: 0 },
                );
            } catch (recoveryError) {
                confirmation.recovery = { state: 'diagnostics_failed', error: recoveryError.message };
            }
            throw error;
        } finally {
            monitorController.abort();
            await monitor;
            confirmation.posts = writeRequests(batch);
        }
        const receipt = archiveAssertions(confirm.value, batch);
        const serverFacts = JSON.parse(psql([
            '-v', `workspace=${workspace}`, '-v', `receipt=${receipt.receipt_id}`,
            '-f', join(perfDirectory, 'large-receipt.sql'),
        ]));
        assert.equal(serverFacts.cny, 12719);
        assert.equal(serverFacts.usd, 5);
        assert.equal(serverFacts.posted, expected.posted);
        assert.equal(serverFacts.drafts, 0);
        assert.equal(serverFacts.missingNativeIds, expected.missingIds);
        assert.equal(serverFacts.relations, expected.relations);
        assert.equal(serverFacts.exactPairs, expected.relations);
        assert.deepEqual(serverFacts.pairIds, receipt.write_set_result.relations.map(relation => relation.id).sort());
        assert.deepEqual(serverFacts.receipts, [{ id: receipt.receipt_id, idempotency_key: batch }]);
        assert.deepEqual(serverFacts.rowOutcomes, { created: expected.posted });
        const writes = writeRequests(batch);
        assert.equal(writes.length, 1);
        assert.equal(writes[0].key, batch);
        assert.equal(writes[0].status, legacyComparison ? 200 : 202);
        assert.ok(writes[0].bytes > 0);
        const { pairIds, ...factsSummary } = serverFacts;
        await record('large.confirm', confirm, {
            ...factsSummary, exactRelationIdsSha256: createHash('sha256').update(pairIds.join('\n')).digest('hex'),
            receiptSummary: receipt.summary, itemsComplete: confirm.value.items_complete, submittedBytes: writes[0].bytes,
        });

        const resultStart = observed.length;
        const result = await run(['import', 'result', batch, ...scope]);
        assert.deepEqual(result.value, confirm.value);
        // The archive merges the verified 12,724 server writes with local duplicate outcomes.
        const tail = (await run([
            'import', 'result', batch, '--kind', 'row', '--offset', String(expected.rows - 1), '--limit', '2', ...scope,
        ])).value.page;
        assert.equal(tail.nextAfter, null);
        assert.equal(tail.items.length, 1);
        assert.equal(tail.items[0].result_kind, 'row');
        assert.equal(tail.items[0].outcome, 'duplicate');
        assert.equal(mutatingRequests(resultStart).length, 0);
        const batches = await run(['import', 'batches', ...scope]);
        assert.equal(batches.value.batches.find(entry => entry.batch_id === batch).status, 'committed');
        await record('large.result', result, {
            receipt: receipt.receipt_id, itemsComplete: result.value.items_complete,
            lastRowOffset: expected.rows - 1, lastRowOutcome: tail.items[0].outcome,
        });

        const firstStart = observed.length;
        const signedIn = await run(['auth', 'login', '--email', email, '--password-stdin'], { input: testPassword, state: coldState });
        assert.equal(signedIn.value.active_workspace_id, workspace);
        assert.equal(snapshots(firstStart), 0, 'Fresh login must not seed the cash cache');
        const useCheckpoint = isolated && checkpoints;
        const readWorkspace = useCheckpoint ? checkpoints.checkpoint.workspace : workspace;
        const readScope = ['--workspace',readWorkspace];
        const readState = useCheckpoint ? join(work,'state-checkpoint') : coldState;
        if (useCheckpoint) {
            await checkpoints.stageState(readState);
            checkpoints.cacheVersion(cacheValues(readState,readWorkspace));
            await switchReplayDatabase('v2');
        } else if (checkpoints) await checkpoints.capture('v2',cacheValues(readState,readWorkspace));

        const listArgs = ['cash', 'list', '--limit', '20', ...readScope];
        const beforeFirstPolls = useCheckpoint ? checkpoints.startPollCount() : null;
        const first = await run(listArgs, { state: readState, flow: 'cold-snapshot' });
        if (useCheckpoint) await checkpoints.recordPolls('v2',beforeFirstPolls,worker);
        const expectedPage = readCashList(first.value, readWorkspace, '2', false);
        const firstCache = checkpoints?.cacheVersion(cacheValues(readState,readWorkspace),useCheckpoint
            ? checkpoints.checkpoint.v2 : {seq:'2'});
        assert.equal(snapshots(firstStart), 1);
        await record('large.cash-first', first, { ledgerSeq: '2', snapshotDownloads: 1, rows: expectedPage.length });

        const onlineStart = observed.length;
        const online = await run(listArgs, { state: readState, flow: 'revalidated' });
        assert.deepEqual(readCashList(online.value, readWorkspace, '2', false), expectedPage);
        assert.equal(online.value.synced_at, first.value.synced_at);
        assert.equal(snapshots(onlineStart), 0);
        assert.ok(observed.slice(onlineStart).some(item => item.path === '/api/v1/ledger/version' && item.status === 200));
        await record('large.cash-online', online, { ledgerSeq: '2', snapshotDownloads: 0, rows: expectedPage.length });

        await closeServer(proxy);
        const offlineStart = observed.length;
        const offline = await run(listArgs, { state: readState });
        assert.deepEqual(readCashList(offline.value, readWorkspace, '2', true), expectedPage);
        assert.equal(offline.value.synced_at, first.value.synced_at);
        assert.equal(observed.length, offlineStart);
        await record('large.cash-offline', offline, { ledgerSeq: '2', snapshotDownloads: 0, rows: expectedPage.length });

        await listen(proxy, proxyPort);
        if (useCheckpoint) await switchReplayDatabase(undefined);
        const marker = 'Synthetic refresh marker';
        const change = await run(['account', 'create', '--name', marker, '--type', 'cash', '--currency', 'CNY', ...scope]);
        assert.equal(change.value.receipt.committed, true);
        assert.equal(change.value.account.name, marker);
        const originalMarker = {workspace, receiptId:change.value.receipt.receipt_id,accountId:change.value.account.account_id};
        if (checkpoints) proveMarker(originalMarker);
        const appMarker = useCheckpoint ? checkpoints.checkpoint.marker : originalMarker;
        if (useCheckpoint) {
            await switchReplayDatabase('v3');
            proveMarker(appMarker);
        } else if (checkpoints) await checkpoints.capture('v3');
        if (checkpoints) checkpoints.cacheVersion(cacheValues(readState,readWorkspace),firstCache);

        const refreshStart = observed.length;
        const beforeRefreshPolls = useCheckpoint ? checkpoints.startPollCount() : null;
        const refresh = await run(listArgs, { state: readState, flow: 'refreshed-snapshot' });
        if (useCheckpoint) await checkpoints.recordPolls('v3',beforeRefreshPolls,worker);
        assert.deepEqual(readCashList(refresh.value, readWorkspace, '3', false), expectedPage);
        assert.notEqual(refresh.value.synced_at, first.value.synced_at);
        const refreshCache = checkpoints?.cacheVersion(cacheValues(readState,readWorkspace),useCheckpoint
            ? checkpoints.checkpoint.v3 : {seq:'3'});
        const accountList = await run(['account', 'list', ...readScope], { state: readState });
        const refreshed = accountList.value.accounts.find(account => account.id === appMarker.accountId);
        assert.equal(refreshed?.name, marker);
        assert.deepEqual(refreshed.currencies, ['CNY']);
        assert.equal(snapshots(refreshStart), 1);
        assert.equal(writeRequests(batch).length, 1);
        await record('large.cash-refresh', refresh, {
            ledgerSeq: '3', snapshotDownloads: 1, rows: expectedPage.length, newAccount: refreshed.id,
        });
        if (useCheckpoint) await switchReplayDatabase(undefined);
        else if (checkpoints) checkpoints.materialize(firstCache,refreshCache,originalMarker);
        checks.completed = true;
    } catch (error) {
        checks.completed = false;
        const assertionSite = error.code === 'ERR_ASSERTION' &&
            error.stack.split('\n').find(line => /^\s+at .*large-bench\.mjs:\d+:\d+/.test(line));
        checks.failure = assertionSite ? `Synthetic benchmark assertion failed (${assertionSite.trim()})` : error.message;
        checks.transportErrors = observed.filter(item => item.transportError);
        throw new Error(checks.failure);
    } finally {
        try {
            evidence.runnerFactsAfter = collectRunnerFacts();
            if (checkpoints) evidence.ledgerReplay = checkpoints.report();
            for (const process of processes) if (process.liveMemoryFile) {
                try {
                    await cp(join(outputDir, process.liveMemoryFile), join(evidenceDir, process.liveMemoryFile));
                } catch (error) {
                    process.liveMemoryArtifactError = error.code ?? 'copy_failed';
                }
            }
            await writeFile(evidencePath, JSON.stringify(evidence, null, 2) + '\n');
            for (const [file, observations] of [['service-residency.json', serviceResidency], ['node-phase-memory.json', nodePhaseMemory]]) {
                if (!observations) continue;
                try {
                    await writeFile(join(evidenceDir, file), JSON.stringify(observations, null, 2) + '\n');
                } catch (error) {
                    console.error(`${file} unavailable:`, error.code ?? error.name);
                }
            }
        } finally {
            const cleanup = await Promise.allSettled([checkpoints?.close(),closeServer(proxy)]);
            for (const service of [worker, server]) {
                if (!service?.pid || service.exitCode !== null || service.signalCode !== null) continue;
                const finished = once(service, 'exit');
                process.kill(-service.pid, 'SIGTERM');
                await Promise.race([finished, pause(5_000, undefined, { ref: false })]);
                if (service.exitCode === null && service.signalCode === null) {
                    process.kill(-service.pid, 'SIGKILL');
                    await finished;
                }
            }
            serviceMemory?.remove();
            await logs.close();
            await rm(work, { recursive: true, force: true });
            if (cleanup.some(result=>result.status==='rejected')) throw new Error('Private replay could not close cleanly');
        }
    }
}

await main();
