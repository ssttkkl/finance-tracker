import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { openSync, closeSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [baseline, candidate, secretFile, fixture, memoryModule] = process.argv.slice(2);
const state = JSON.parse(readFileSync(secretFile, 'utf8'));
const parent = process.env.FT_PERF_CGROUP_PARENT;
assert.ok(parent);
const { createServiceMemory } = await import(pathToFileURL(resolve(memoryModule)));
const manifest = JSON.parse(readFileSync(join(fixture, 'manifest.json'), 'utf8'));
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const original = {
    'bank-0.xls': ['15f42f43e4b8ba96964eaa1b1e0b98c35ea915e9bd8c8c87ed6585de7f4474d9',
        'f227d1a32de8051f99276d53ce45792d172e3bbe2c84ca64e4d09e294219dd18', 484621],
    'bank-1.xls': ['428e794d3502276295185a6f070e756b7b9f8d36e2c02b4e44f1f5c6ebe9f7b4',
        '0b2f3333051ff35f9aeb323d12be38c4e63308f556b1ebf93c705ae719d850c1', 488533],
};
const docs = Object.entries(original).map(([name, [inputSha]]) => {
    const bytes = readFileSync(join(fixture, name));
    assert.equal(digest(bytes), inputSha, name);
    assert.equal(manifest.files.find(row => row.file === name)?.sha256, inputSha);
    return { name, bytes };
});
const invalid = {name: 'invalid.xls', bytes: Buffer.from('invalid ole2 document')};
const java = join(process.env.JAVA_HOME, 'bin', 'java');
const cgroupFiles = group => name => readFileSync(join(parent, group, name), 'utf8');
const rows = [];
let expected;
for (const [label, classpath] of [['base-1', baseline], ['candidate-1', candidate], ['candidate-2', candidate], ['base-2', baseline]]) {
    const cp = readFileSync(classpath, 'utf8').trim();
    const reservation = createServer().listen(0, '127.0.0.1');
    await once(reservation, 'listening');
    const port = reservation.address().port;
    await new Promise(done => reservation.close(done));
    const origin = 'http://127.0.0.1:' + port;
    const group = createServiceMemory(parent, label);
    const readGroup = cgroupFiles(label);
    const arguments_ = ['-cp', cp, 'com.finance.tracker.backend.PerformanceReplayServerKt'];
    const [file, args] = group.command(java, arguments_);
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
        for (const doc of [...docs, invalid, { ...invalid, denied: true }]) {
            const request = new FormData();
            request.append('metadata', JSON.stringify({ files: [{client_file_ref: 'synthetic'}] }));
            request.append('file:synthetic', new Blob([doc.bytes]), doc.name);
            const window = group.start();
            const began = performance.now();
            let response, bytes, peak, ms;
            try {
                response = await fetch(origin + '/api/v1/cash-import/xls/parse', {
                    method: 'POST', body: request, headers: { Authorization: doc.denied ? 'Bearer invalid' : authorization },
                    signal: AbortSignal.timeout(20_000),
                });
                bytes = Buffer.from(await response.arrayBuffer());
                ms = performance.now() - began;
            } finally {
                peak = window.finish();
            }
            const data = JSON.parse(bytes);
            const reference = original[doc.name];
            if (reference) {
                assert.equal(response.status, 200);
                assert.ok(data.document?.rows?.length > 0, doc.name);
                assert.equal(digest(bytes), reference[1]);
                assert.equal(bytes.length, reference[2]);
            } else {
                assert.equal(response.status, doc.denied ? 401 : 422);
                assert.equal(typeof data.error?.code, 'string');
            }
            assert.deepEqual(readGroup('cgroup.procs').trim().split('\n'), [String(child.pid)]);
            samples.push({ name: doc.denied ? 'unauthorized' : doc.name, status: response.status,
                inputSha: digest(doc.bytes), responseSha: digest(bytes), responseBytes: bytes.length, ms,
                baseline: window.baselineBytes, peak, increase: peak - window.baselineBytes });
        }
        const signature = samples.map(({name, status, inputSha, responseSha, responseBytes}) => ({name, status, inputSha, responseSha, responseBytes}));
        if (expected) assert.deepEqual(signature, expected);
        else expected = signature;
        rows.push({ label, samples });
        writeFileSync('xls-response-report.json', JSON.stringify(rows, null, 2));
    } finally {
        child.kill('SIGTERM');
        await exited;
        group.remove();
    }
}

function lengthPrefix(size) {
    const length = Buffer.alloc(4);
    length.writeInt32BE(size);
    return length;
}
const header = Buffer.from('{"operation":"xls"}');
const frames = [...docs, invalid].map(doc => {
    const variants = [baseline, candidate].map(classpath => {
        const cp = readFileSync(classpath, 'utf8').trim();
        const result = spawnSync(java, ['-Djava.awt.headless=true', '-Xmx384m', '-cp', cp, 'com.finance.tracker.backend.PdfWorker'], {
            input: Buffer.concat([lengthPrefix(header.length), header, lengthPrefix(doc.bytes.length), doc.bytes]),
            maxBuffer: 2 ** 24, timeout: 20_000,
        });
        assert.equal(result.status, 0, result.stderr?.toString());
        assert.equal(result.stdout.readInt32BE(0), result.stdout.length - 4);
        const response = JSON.parse(result.stdout.subarray(4));
        if (doc === invalid) assert.equal(response.error, 'statement_source_unsupported');
        else assert.ok(response.document.rows.length > 0);
        return {bytes: result.stdout.length, sha256: digest(result.stdout)};
    });
    assert.deepEqual(variants[0], variants[1], doc.name);
    return {name: doc.name, variants};
});
writeFileSync('xls-response-frames.json', JSON.stringify(frames, null, 2));
