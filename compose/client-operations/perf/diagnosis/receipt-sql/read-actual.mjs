import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { openSync, closeSync, readFileSync, readSync, writeFileSync, writeSync } from 'node:fs';
import { request } from 'node:http';
import { createServer } from 'node:net';
import { pathToFileURL } from 'node:url';
import { resolve, join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { gunzipSync } from 'node:zlib';

const [backend, secretState, runtimeModule, pgGroup] = process.argv.slice(2);
const {createServiceMemory}=await import(pathToFileURL(resolve(runtimeModule)));
const cgroupParent=process.env.FT_PERF_CGROUP_PARENT;
assert.ok(cgroupParent && backend && pgGroup);
const auth = JSON.parse(readFileSync(secretState, 'utf8'));
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const dataSource = auth.postgres;
const location = (path, params = {}) => path + '?' + new URLSearchParams({ workspace_id: auth.workspace, ...params });
const receipt = '/api/v1/cash-import/write-set/receipt/pages';
const pages = [
    { name: 'receipt-first', path: location(receipt), size: 409510 },
    { name: 'receipt-next', path: location(receipt, { receipt_id: auth.receipt, section: 'source_bindings', offset: 8192 }), size: 391776 },
];

function stat(group) {
    const cpu = readFileSync(join(group,'cpu.stat'),'utf8');
    const memory = readFileSync(join(group,'memory.stat'),'utf8');
    const bytes = name => Number(memory.match(new RegExp('^'+name+' (\\d+)$','m'))?.[1] ?? 0);
    return {
        current: Number(readFileSync(join(group,'memory.current'),'utf8').trim()),
        cpuUsec: Number(cpu.match(/^usage_usec (\d+)$/m)?.[1]),
        anon: bytes('anon'),
        file: bytes('file'),
    };
}

function postgresPeak() {
    const fd = openSync(join(pgGroup,'memory.peak'),'r+');
    try { writeSync(fd,'reset'); }
    catch (error) { closeSync(fd); throw error; }
    return () => {
        try {
            const value=Buffer.alloc(64);
            const length=readSync(fd,value,0,value.length,0);
            return Number(value.subarray(0,length).toString().trim());
        } finally { closeSync(fd); }
    };
}

function read(port, path, authHeader, encoding = 'gzip, identity;q=0.5') {
    return new Promise((resolve, reject) => {
        const input = request({ host: '127.0.0.1', port, path, headers: {
            Authorization: authHeader,
            'Idempotency-Key': auth.key,
            'Accept-Encoding': encoding,
            'X-FT-Read-Page-Bundle': '1',
        }}, response => {
            const chunks = [];
            response.on('error', reject);
            response.on('data', chunk => chunks.push(chunk));
            response.on('end', () => resolve({ status: response.statusCode, headers: response.headers, body: Buffer.concat(chunks) }));
        });
        input.on('error', reject);
        input.end();
    });
}

{
    const reserve = createServer();
    reserve.listen(0, '127.0.0.1');
    await once(reserve, 'listening');
    const port = reserve.address().port;
    await new Promise(resolve => reserve.close(resolve));
    const runName = 'receipt-baseline';
    const output = openSync(runName + '.log', 'w');
    const serviceGroup=createServiceMemory(cgroupParent, runName);
    const group = join(cgroupParent,runName);
    const [command, args] = serviceGroup.command(backend, []);
    const child = spawn(command, args, { env: {...process.env,
        PORT: String(port), FT_HOST: '127.0.0.1', FT_DATABASE_URL: dataSource,
        FT_IMPORT_STAGING_BACKEND: 'memory', FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
        FT_WEB_ORIGIN: 'http://127.0.0.1:5173',
    }, stdio: ['ignore', output, output] });
    closeSync(output);
    const waiting = once(child, 'exit');
    const credentials = 'Bearer ' + auth.token;
    const prepared = [];
    const faults = [];
    try {
        for (let tries = 0; ; tries++) {
            try {
                if ((await read(port, '/api/v1/ledger/version', credentials)).status === 200) break;
            } catch {
                if (tries >= 100 || child.exitCode !== null) throw new Error('Backend did not start: ' + runName);
            }
            if (tries >= 100) throw new Error('Version did not authorize');
            await delay(100);
        }
        const startup = stat(group);
        for (let warm = 0; warm < 5; warm++) {
            assert.equal((await read(port,'/api/v1/auth/session',credentials)).status,200);
            assert.equal((await read(port,location('/api/v1/ledger/version'),credentials)).status,200);
        }
        const prewarmed = stat(group);
        for (const page of pages) {
            const serviceWindow=serviceGroup.start();
            const before=stat(group);
            const pgBefore=stat(pgGroup);
            const finishPg=postgresPeak();
            let result, peak, pgPeak;
            const started = performance.now();
            try {
                result = await read(port, page.path, credentials);
            } finally {
                peak=serviceWindow.finish();
                pgPeak=finishPg();
            }
            const elapsed = performance.now() - started;
            const after=stat(group);
            const pgAfter=stat(pgGroup);
            const { status, body, headers } = result;
            assert.equal(status, 200, JSON.stringify({page:page.name,status,body:body.toString()}));
            const encoding = headers['content-encoding'];
            if (page.size) assert.equal(encoding, 'gzip');
            if (page.size) assert.equal(Number(headers['content-length']), body.length);
            const raw = encoding === 'gzip' ? gunzipSync(body) : body;
            const value = JSON.parse(raw.toString());
            const chunks = [value.chunk, ...(value.more_chunks ?? [])];
            assert.equal(value.receipt_id, auth.receipt);
            assert.equal(value.workspace_id, auth.workspace);
            if (page.size) {
                assert.equal(raw.length,page.size);
                assert.ok(value.chunk);
                if (page.name === 'receipt-first') {
                    const next = value.more_chunks.at(-1).next;
                    assert.deepEqual(next,{ section:'source_bindings', offset:8192, fragment_offset:0 });
                }
            }
            prepared.push({page:page.name,ms:elapsed,
                baseline:serviceWindow.baselineBytes, peakRss:peak, increaseRss:peak-serviceWindow.baselineBytes,
                serviceBefore:before, serviceAfter:after, cpuMs:(after.cpuUsec-before.cpuUsec)/1000,
                pgBefore, pgAfter, pgPeak, pgIncrease:Math.max(0,pgPeak-pgBefore.current),
                compressed:body.length, uncompressed:raw.length, rawSha:digest(raw), gzipSha:digest(body),
                cursor:chunks.at(-1).next, positions:headers['x-ft-read-page-chunks'],
                chunks:chunks.map(({position,total,items,fragment}) => ({section:position.section,offset:position.offset,
                    fragmentOffset:position.fragment_offset, total, rows:items.length, hasFragment:fragment !== null})) });
        }
        for (const page of pages) {
            const result = await read(port, page.path, credentials, 'identity');
            const compare = prepared.find(row => row.page === page.name);
            assert.equal(result.status, 200);
            assert.equal(result.headers['content-encoding'], undefined);
            assert.equal(digest(result.body), compare.rawSha);
        }
        faults.push((await read(port, location(receipt,{receipt_id:'other-receipt',section:'transactions',offset:0}), credentials)).status);
        faults.push((await read(port, pages[0].path, 'Bearer invalid')).status);
        faults.push((await read(port, pages[0].path, credentials, 'gzip;q=0, identity;q=0')).status);
        assert.deepEqual(faults, [409,401,406]);
        assert.deepEqual(prepared[0].chunks.map(({section, rows}) => [section, rows]), [
            ['header',1], ['transactions',3000], ['source_bindings',8192],
        ]);
        assert.equal(prepared[1].chunks[0].section, 'source_bindings');
        assert.equal(prepared[1].chunks[0].offset, 8192);
        assert.equal(prepared[1].chunks[0].rows, 808);
        assert.ok(prepared.every(page => page.chunks.every(chunk => !chunk.hasFragment)));
        writeFileSync('receipt-http.json', JSON.stringify({startup, prewarmed, prepared, faults}, null, 2) + '\n');
    } finally {
        child.kill('SIGTERM');
        await waiting;
        serviceGroup.remove();
    }
}
