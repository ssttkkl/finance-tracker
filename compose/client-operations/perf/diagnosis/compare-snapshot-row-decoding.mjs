import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { closeSync, cpSync, createReadStream, createWriteStream, mkdtempSync, openSync,
    readFileSync, realpathSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { pipeline } from 'node:stream/promises';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { startRegularHost } from '../regular-host.mjs';

const [executable, output, diagnostic] = process.argv.slice(2);
assert(executable && output);
const saveControl = diagnostic === 'save';
const { openStore } = await import(pathToFileURL(join(dirname(realpathSync(executable)), '../lib/host.mjs')));
const temp = mkdtempSync(join(tmpdir(), 'direct-snapshot-rows-'));
const email = 'perf-owner@example.test';
const report = { node: process.version, samples: [], stages: [], offline: [] };
process.env.FT_PERF_KTOR = resolve('compose/backend/build/install/backend/bin/backend');
delete process.env.FT_PERF_ARTIFACTS;
delete process.env.FT_PERF_KEEP_TEST_DATA;

const sha256 = (text) => createHash('sha256').update(text).digest('hex');

async function run(host, args, options = {}) {
    const { input = '', state, direct, trace, rssPath, mode, snapshotStream, windowPath, terminate } = options;
    const env = { ...process.env };
    for (const name of ['NODE_OPTIONS', 'FT_DIAGNOSTIC_CASH_PHASES', 'FT_DIAGNOSTIC_COLUMN_HEAP_DIR',
        'FT_DIAGNOSTIC_DIRECT_SNAPSHOT_ROWS', 'FT_DIAGNOSTIC_SNAPSHOT_SAVE', 'FT_DIAGNOSTIC_SNAPSHOT_STREAM',
        'FT_DIAGNOSTIC_SNAPSHOT_SAVE_WINDOW']) delete env[name];
    if (state) env.FT_CLI_STATE_DIR = state;
    if (direct) env.FT_DIAGNOSTIC_DIRECT_SNAPSHOT_ROWS = '1';
    if (trace) env.FT_DIAGNOSTIC_CASH_PHASES = trace;
    if (mode) env.FT_DIAGNOSTIC_SNAPSHOT_SAVE = mode;
    if (snapshotStream) env.FT_DIAGNOSTIC_SNAPSHOT_STREAM = snapshotStream;
    if (windowPath) env.FT_DIAGNOSTIC_SNAPSHOT_SAVE_WINDOW = windowPath;
    const command = ['--json', ...args, '--server', host.origin];
    const start = performance.now();
    const [program, ...argv] = rssPath ? ['/usr/bin/time', '-f', '%M', '-o', rssPath, executable, ...command] : [executable, ...command];
    const child = spawn(program, argv, { env, stdio: ['pipe', 'pipe', 'ignore'], detached: Boolean(terminate) });
    const stop = () => {
        try { process.kill(-child.pid, 'SIGKILL'); }
        catch (error) { if (error.code !== 'ESRCH') throw error; }
    };
    if (terminate) terminate.addEventListener('abort', stop, { once: true });
    const chunks = [];
    child.stdout.on('data', (bytes) => chunks.push(bytes));
    child.stdin.end(input);
    let code;
    try {
        [code] = await once(child, 'close');
    } finally {
        if (terminate) terminate.removeEventListener('abort', stop);
    }
    if (terminate?.aborted) throw new Error('Diagnostic FIFO target stopped', { cause: terminate.reason });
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
        let binding;
        try { binding = JSON.parse(store.read('session')); }
        catch { throw new Error('Cannot read the authenticated diagnostic session'); }
        const slot = store.workspaceSlot(binding.token, binding.session.user.email, workspace);
        const manifest = store.readLedgerManifest(slot);
        assert.ok(manifest?.workspace === workspace);
        const plaintext = store.readLedgerSnapshot(slot, manifest);
        // Select the exact emitted value between the cache envelope's snapshot and last synced_at.
        const start = plaintext.indexOf('"ledger":{"snapshot":') + '"ledger":{"snapshot":'.length;
        const end = plaintext.lastIndexOf(',"synced_at":');
        assert.ok(start > '"ledger":{"snapshot":'.length && end > start && plaintext[start] === '{');
        const exactSnapshot = plaintext.slice(start, end);
        const proof = { bytes: Buffer.byteLength(exactSnapshot), digest: sha256(exactSnapshot), ledgerSeq: manifest.ledgerSeq };
        if (saveControl) {
            proof.cache = { bytes: Buffer.byteLength(plaintext), digest: sha256(plaintext),
                generation: manifest.generation, blocks: manifest.blocks };
            assert.equal(manifest.bytes, proof.cache.bytes);
            assert.equal(manifest.blocks, Math.ceil(manifest.bytes / 131072));
        }
        return proof;
    } finally {
        try { store.close(false); } finally {
            process.env.FT_CLI_STATE_DIR = initial;
            process.env.FT_CLI_STORAGE_KEY = master;
        }
    }
}

async function supplyFrames(spool, fifo, runTarget) {
    execFileSync('mkfifo', ['-m', '600', fifo]);
    const hold = openSync(fifo, 'r+');
    try {
        const writeFd = openSync(fifo, 'w');
        const start = performance.now();
        const abort = new AbortController();
        const deadline = setTimeout(() => abort.abort(new Error('Diagnostic FIFO deadline expired')), 30_000);
        const supplied = pipeline(createReadStream(spool, { highWaterMark: 16384 }),
            createWriteStream(fifo, { fd: writeFd, highWaterMark: 16384 }))
            .then(() => ({ feedMs: performance.now() - start }), (error) => {
                abort.abort(error);
                return { error };
            });
        let target;
        try {
            target = await runTarget(abort.signal);
        } finally {
            closeSync(hold);
            await supplied;
            clearTimeout(deadline);
        }
        const delivery = await supplied;
        if (delivery.error) throw delivery.error;
        return { ...target, ...delivery };
    } finally {
        rmSync(fifo, { force: true });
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
    const spool = join(temp, 'generated-synthetic-frames');
    const saved = [];
    async function observe(tag, direct, trace, mode) {
        const directory = join(temp, tag);
        cpSync(seed, directory, { recursive: true, preserveTimestamps: true });
        const tracePath = trace ? join(temp, tag + '.jsonl') : undefined;
        const rssPath = join(temp, tag + '.rss');
        const windowPath = mode ? join(temp, tag + '.window') : undefined;
        const mark = host.requestMark();
        const command = ['category', 'list', '--workspace', selectedWorkspace];
        const options = { state: directory, direct, trace: tracePath, rssPath, windowPath, mode };
        const result = mode === 'replay'
            ? await supplyFrames(spool, join(temp, tag + '.fifo'), (terminate) =>
                run(host, command, { ...options, terminate, snapshotStream: join(temp, tag + '.fifo') }))
            : await run(host, command, { ...options, snapshotStream: mode === 'capture' ? spool : undefined });
        assert.ok(Array.isArray(result.body.items) && result.body.revision !== undefined);
        const rssBytes = Number(readFileSync(rssPath, 'utf8').trim()) * 1024;
        assert.ok(Number.isSafeInteger(rssBytes) && rssBytes > 0);
        const requests = ['/api/v1/auth/session', '/api/v1/ledger/version', '/api/v1/ledger/snapshot/pages'];
        assert.equal(host.requestMark() - mark, 3);
        assert.ok(requests.every((path) => host.requestCount(mark, 'GET', path) === 1));
        if (saveControl) assert.deepEqual(host.boundaryTraffic().routes.slice(mark),
            requests.map((path) => ({ method: 'GET', path, status: 200 })));
        const proof = { snapshot: authenticatedSnapshotDigest(host, directory, seed, master, selectedWorkspace),
            output: sha256(JSON.stringify(result.body)) };
        if (expected === undefined) expected = proof;
        else assert.deepEqual(proof, expected);
        const record = { tag, direct, rssBytes, durationMs: result.durationMs, requests, proof };
        if (mode) {
            record.mode = mode;
            const window = JSON.parse(readFileSync(windowPath, 'utf8'));
            if (mode === 'capture') record.generation = window;
            else {
                assert.ok(window.ms > 0 && window.peakRssBytes >= Math.max(window.startRssBytes,
                    window.resetPeakBytes, window.zeroQueryRssBytes));
                record.window = window;
            }
            if (mode === 'replay') record.pipe = { bytes: statSync(spool).size, durationMs: result.feedMs };
            saved.push({ tag, directory, expectedOutput: proof.output });
        }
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

    if (saveControl) {
        report.seed = { transactions: fixture.rows.length, cashDigest: fixture.cashDigest, backend: 'loopback Ktor / SQLite' };
        report.preparation = await observe('prepare-frames', true, false, 'capture');
        report.preparation.framedBytes = statSync(spool).size;
        const { frames, payloadBytes, generateAndSpoolMs } = report.preparation.generation;
        assert.ok(frames > 0 && generateAndSpoolMs > 0);
        assert.equal(payloadBytes, expected.snapshot.cache.bytes);
        assert.equal(report.preparation.framedBytes, payloadBytes + (frames + 1) * 4);
        for (const [tag, mode] of [['encode-1', 'encode'], ['replay-1', 'replay'], ['replay-2', 'replay'], ['encode-2', 'encode']]) {
            report.samples.push(await observe(tag, true, false, mode));
        }
        await observe('encode-phases', true, true, 'encode');
        await observe('replay-phases', true, true, 'replay');
        const replay = report.stages.at(-1).window.input;
        assert.equal(replay.frames, frames);
        assert.equal(replay.payloadBytes, payloadBytes);
        assert.ok(replay.readAndDecodeMs > 0 && replay.readAndDecodeMs <= report.stages.at(-1).window.ms);
        for (const { tag, directory, expectedOutput } of saved) {
            const mark = host.requestMark();
            host.dropReply('GET', '/api/v1/auth/session');
            const reopened = await run(host, ['category', 'list', '--workspace', selectedWorkspace], { state: directory });
            assert.equal(host.requestMark() - mark, 1);
            assert.equal(host.requestCount(mark, 'GET', '/api/v1/auth/session'), 1);
            const outputDigest = sha256(JSON.stringify(reopened.body));
            assert.equal(outputDigest, expectedOutput);
            report.offline.push({ tag, outputDigest });
        }
    } else {
        report.warmup = await observe('warmup', false, false);
        for (const [tag, direct] of [['legacy-1', false], ['direct-1', true], ['direct-2', true], ['legacy-2', false]]) {
            report.samples.push(await observe(tag, direct, false));
        }
        await observe('legacy-phases', false, true);
        await observe('direct-phases', true, true);
    }
    report.valid = true;
} finally {
    try { await host.close(); }
    finally {
        writeFileSync(output, JSON.stringify(report, null, 2) + '\n');
        rmSync(temp, { recursive: true, force: true });
    }
}
