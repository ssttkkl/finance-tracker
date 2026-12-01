import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { openSync, closeSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [baseline, marked, secretFile, fixture, memoryModule] = process.argv.slice(2);
const state = JSON.parse(readFileSync(secretFile, 'utf8'));
const parent = process.env.FT_PERF_CGROUP_PARENT;
assert.ok(parent);
const { createServiceMemory } = await import(pathToFileURL(resolve(memoryModule)));
const manifest = JSON.parse(readFileSync(join(fixture, 'manifest.json'), 'utf8'));
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const docs = manifest.files.filter(row => /\.(xls|pdf)$/.test(row.file)).map(row => {
    const bytes = readFileSync(join(fixture, row.file));
    assert.equal(digest(bytes), row.sha256, row.file);
    return { name: row.file, bytes, pdf: row.file.endsWith('.pdf'), password: row.password_required ? 'synthetic-fixture-only-613' : undefined };
}).sort((a, b) => Number(a.pdf) - Number(b.pdf) || Number(!!a.password) - Number(!!b.password));
assert.equal(docs.filter(x => !x.pdf).length, 2);
assert.equal(docs.filter(x => x.pdf).length, 5);
const secured = docs.find(row => row.password);
docs.push(
    { ...secured, label: 'missing-password', password: undefined, status: 422, code: 'password_required' },
    { ...secured, label: 'wrong-password', password: 'synthetic-invalid', status: 422, code: 'password_incorrect' },
    { ...secured, label: 'unauthorized', denied: true, status: 401, code: 'authentication_required' },
);
const tick = () => Number(process.hrtime.bigint());
const cgroupFiles = group => name => readFileSync(join(parent, group, name), 'utf8');
const rss = pid => Number(readFileSync('/proc/' + pid + '/status', 'utf8').match(/^VmRSS:\s+(\d+)/m)?.[1]) * 1024;
const rows = [];
let expected;
for (const [label, classpath] of [['unmarked', baseline], ['marked', marked]]) {
    const trace = resolve(label + '-phases.jsonl');
    writeFileSync(trace, '', { mode: 0o600 });
    const reservation = createServer().listen(0, '127.0.0.1');
    await once(reservation, 'listening');
    const port = reservation.address().port;
    await new Promise(done => reservation.close(done));
    const origin = 'http://127.0.0.1:' + port;
    const group = createServiceMemory(parent, label);
    const readGroup = cgroupFiles(label);
    const arguments_ = [...(label === 'marked' ? ['-Dft.diagnostic.statement.phase-log=' + trace] : []),
        '-cp', readFileSync(classpath, 'utf8').trim(), 'com.finance.tracker.backend.PerformanceReplayServerKt'];
    const [file, args] = group.command(join(process.env.JAVA_HOME, 'bin', 'java'), arguments_);
    const log = openSync(label + '-backend.log', 'w');
    const child = spawn(file, args, { env: {
        ...process.env, FT_PERF_REPLAY: '1', FT_HOST: '127.0.0.1', FT_WEB_ORIGIN: 'https://127.0.0.1:5173',
        FT_DATABASE_URL: state.postgres, PORT: String(port), FT_SENTRY_DSN: '',
        FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
    }, stdio: ['ignore', log, log] });
    closeSync(log);
    const exited = once(child, 'exit');
    const samples = [];
    const authorization = 'Bearer ' + state.token;
    try {
        for (let attempt = 0;; attempt++) {
            const response = await fetch(origin + '/api/v1/auth/session', { headers: { Authorization: authorization } }).catch(() => null);
            if (response?.ok) {
                assert.equal((await response.json()).active_workspace_id, state.workspace);
                break;
            }
            assert.equal(child.exitCode, null);
            assert.ok(attempt < 120, 'Replay server did not start');
            await delay(100);
        }
        for (let warmup = 0; warmup < 5; warmup++) {
            const response = await fetch(origin + '/api/v1/ledger/version', { headers: { Authorization: authorization } });
            assert.equal(response.status, 200);
            await response.arrayBuffer();
        }
        let priorMarks = 0;
        for (const doc of docs) {
            const meta = { client_file_ref: 'synthetic', ...(doc.password === undefined ? {} : { password: doc.password }) };
            const body = new FormData();
            body.append('metadata', JSON.stringify({ files: [meta] }));
            body.append('file:synthetic', new Blob([doc.bytes]), doc.name);
            const window = group.start();
            const before = { current: Number(readGroup('memory.current')), parentRss: rss(child.pid) };
            const points = [];
            const takePoint = () => points.push({ tick: tick(), current: Number(readGroup('memory.current')), peak: window.peakSoFar() });
            const timer = label === 'marked' ? setInterval(takePoint, 3) : null;
            if (timer) takePoint();
            const began = performance.now();
            let response, bytes, peak;
            try {
                response = await fetch(origin + '/api/v1/cash-import/' + (doc.pdf ? 'pdf' : 'xls') + '/parse', {
                    method: 'POST', body, headers: { Authorization: doc.denied ? 'Bearer invalid' : authorization },
                    signal: AbortSignal.timeout(20_000),
                });
                bytes = Buffer.from(await response.arrayBuffer());
            } finally {
                if (timer) clearInterval(timer);
                if (timer) takePoint();
                peak = window.finish();
            }
            const ms = performance.now() - began;
            assert.equal(response.status, doc.status ?? 200, doc.label ?? doc.name);
            const data = JSON.parse(bytes);
            if (doc.code) assert.equal(data.error?.code, doc.code);
            if (response.ok) assert.ok(data.document?.rows?.length > 0, doc.name);
            const all = readFileSync(trace, 'utf8').trim().split('\n').filter(Boolean).map(line => JSON.parse(line));
            const measured = all.slice(priorMarks);
            priorMarks = all.length;
            const stages = measured.map(mark => ({
                ...mark,
                previousPeak: points.findLast(p => p.tick <= mark.tick)?.peak ?? window.baselineBytes,
                followingPeak: points.find(p => p.tick >= mark.tick)?.peak ?? peak,
            }));
            if (label === 'marked' && !doc.denied) {
                assert.equal(stages[0]?.stage, doc.pdf ? 'launch_icbc' : 'launch_xls');
                assert.ok(stages.some(x => x.stage === 'worker_entry' && x.workerRss !== null));
                assert.ok(stages.some(x => x.stage === 'child_exited'));
                assert.ok(stages.every(x => x.parent === child.pid && Number.isSafeInteger(x.current)));
                assert.equal(new Set(stages.map(x => x.worker).filter(x => x !== null)).size, 1);
            } else assert.equal(stages.length, 0);
            const members = readGroup('cgroup.procs').trim().split('\n');
            assert.deepEqual(members, [String(child.pid)], 'Document child survived response');
            samples.push({ name: doc.label ?? doc.name, status: response.status, inputSha: digest(doc.bytes),
                responseSha: digest(bytes), responseBytes: bytes.length, before, ms, baseline: window.baselineBytes, peak,
                increase: peak - window.baselineBytes, after: { current: Number(readGroup('memory.current')), parentRss: rss(child.pid) }, stages, points });
        }
        const signature = samples.map(({name, status, inputSha, responseSha, responseBytes}) => ({name, status, inputSha, responseSha, responseBytes}));
        if (expected) assert.deepEqual(signature, expected);
        else expected = signature;
        rows.push({ label, samples });
        writeFileSync('document-phases-report.json', JSON.stringify(rows, null, 2));
    } finally {
        child.kill('SIGTERM');
        await exited;
        group.remove();
    }
}
