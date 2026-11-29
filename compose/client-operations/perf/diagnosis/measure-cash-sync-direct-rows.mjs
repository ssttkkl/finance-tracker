import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { createServer, request } from 'node:http';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { DatabaseSync } from 'node:sqlite';

const installed = resolve(process.argv[2]);
const output = resolve(process.argv[3]);
const root = mkdtempSync(join(tmpdir(), 'ft-verified-ledger-change-'));
const cli = join(installed, 'node_modules/.bin/ft');
const { openStore } = await import(pathToFileURL(join(installed, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const executable = resolve('compose/backend/build/install/backend/bin/backend');
const baseUrl = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(baseUrl.hostname, '127.0.0.1');
assert.equal(baseUrl.pathname, '/ft_ledger_changes_test');
const key = randomBytes(32).toString('base64');
const syntheticPassword = randomBytes(24).toString('base64');
const backendChildren = [];
const proxies = [];
const sha = text => createHash('sha256').update(text).digest('hex');
const routes = new Map([
    ['/api/v1/auth/session','session'], ['/api/v1/ledger/version','version'],
    ['/api/v1/ledger/changes','changes'], ['/api/v1/ledger/snapshot/pages','snapshotPage'],
    ['/api/v1/ledger/snapshot','snapshot'],
]);
const data = { node: process.version, backend: 'Same installed Ktor and PostgreSQL 18.6',
    sample: '2304 posted, 6912 bindings, 48 confirmed refunds; same installed package, ABBA normal and staged cold commands', cases: [] };
function save() { writeFileSync(output, JSON.stringify(data,null,2)); }
function fail(check, label) { if (!check) throw new Error(label); }
async function port() {
    const socket = createServer().listen(0,'127.0.0.1');
    await once(socket,'listening');
    const result = socket.address().port;
    await new Promise(resolve => socket.close(resolve));
    return result;
}
function sql(ctx, args) {
    try {
        return execFileSync('psql',['-XqAt','-v','ON_ERROR_STOP=1',ctx.url,...args],
            {encoding:'utf8',timeout:15000,stdio:['ignore','pipe','pipe']}).trim();
    } catch (failure) {
        throw new Error(ctx.label+':postgres_control:'+(failure.code ?? failure.status ?? 'failed'));
    }
}
async function start(label, database) {
    const work = join(root,label);
    mkdirSync(work,{mode:0o700});
    const url = new URL(baseUrl);
    url.pathname = '/'+database;
    const number = await port();
    const origin = 'http://127.0.0.1:'+number;
    const backend = spawn(executable,[],{env:{...process.env,FT_DATABASE_URL:url.href,PORT:String(number),
        FT_HOST:'127.0.0.1',FT_WEB_ORIGIN:'http://127.0.0.1:5173',
        FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},stdio:['ignore','ignore','ignore']});
    backendChildren.push(backend);
    let healthy = false;
    for (let i=0; i<120; i++) {
        healthy = (await fetch(origin+'/health',{signal:AbortSignal.timeout(1000)}).catch(()=>null))?.ok;
        if (healthy||backend.exitCode!==null) break;
        await sleep(125);
    }
    fail(healthy,label+':backend_health');
    const context = { label, url: url.href, state:join(work,'client'), work, network:{observations:[],offline:false} };
    const proxy = createServer((incoming, outgoing) => {
        if (context.network.offline) { incoming.socket.destroy(); return; }
        const route = routes.get(new URL(incoming.url,origin).pathname) ?? 'other';
        const injected = context.network.beforePage;
        if (route === 'snapshotPage' && injected && ++injected.pages === 3) {
            context.network.beforePage = null;
            if (injected.handle(incoming, outgoing)) return;
        }
        const started = performance.now();
        const forward = paused => request(new URL(incoming.url,origin),{method:incoming.method,headers:incoming.headers}, response=>{
            outgoing.writeHead(response.statusCode,response.headers);
            let bytes=0;
            response.on('data',chunk=>{ bytes+=chunk.length; });
            response.on('end',()=>{
                context.network.observations.push({route,status:response.statusCode,wireBytes:bytes,readThroughMs:performance.now()-started});
                paused?.finish(response.statusCode);
            });
            response.pipe(outgoing);
        });
        const pipe = paused => {
            const forwarded = forward(paused);
            forwarded.on('error',()=>outgoing.destroy());
            incoming.pipe(forwarded);
        };
        const paused = context.network.paused;
        if (paused?.route === route) {
            context.network.paused = null;
            paused.arrive();
            void paused.resume.then(() => pipe(paused));
        } else pipe();
    });
    proxy.listen(0,'127.0.0.1');
    await once(proxy,'listening');
    proxies.push(proxy);
    context.server='http://127.0.0.1:'+proxy.address().port;
    return context;
}
let sampleNumber=0;
async function run(ctx,args,label,input,allowed=null,trace=null) {
    ctx.network.observations.length=0;
    const measurementFile = join(ctx.work,'time-'+sampleNumber++);
    const started = performance.now();
    const env = {...process.env,FT_CLI_SERVER:ctx.server,FT_CLI_STATE_DIR:ctx.state,FT_CLI_STORAGE_KEY:key};
    delete env.FT_DIAGNOSTIC_CASH_PHASES;
    if (trace !== null) env.FT_DIAGNOSTIC_CASH_PHASES = trace;
    env.FT_DIAGNOSTIC_FORCE_LEGACY_CASH_ROWS = '0';
    env.FT_DIAGNOSTIC_STAGE_CASH_BINDINGS = ['staged','eligibility'].includes(ctx.mode) ? '1' : '0';
    const result = await new Promise((resolve,reject)=>{
        const child=execFile('/usr/bin/time',['-f','%M','-o',measurementFile,ctx.cli ?? cli,...args,'--json'],
            {env,timeout:20000,maxBuffer:2*1024*1024},(error,stdout)=>{
                let value;
                try { value=JSON.parse(stdout); } catch { reject(new Error(label+':nonjson_output')); return; }
                const code=value.error?.code;
                if (error && code!==allowed) { reject(new Error(label+':'+(code??'process_failure'))); return; }
                resolve(value);
            });
        child.stdin.end(input);
    });
    const ms=performance.now()-started;
    const rssKiB=Number(readFileSync(measurementFile,'utf8').trim().split('\n').at(-1));
    fail(Number.isFinite(rssKiB)&&rssKiB>0,label+':rss');
    return {result,sample:{label,arm:ctx.label,ms,rssBytes:rssKiB*1024,requests:ctx.network.observations.slice()}};
}
function state(ctx,reader) {
    process.env.FT_CLI_STATE_DIR=ctx.state;
    process.env.FT_CLI_STORAGE_KEY=key;
    const store=openStore(ctx.server,false);
    fail(!store.error,'open_cache');
    try {
        const binding=JSON.parse(store.read('session'));
        const slot=store.workspaceSlot(binding.token,binding.session.user.email,ctx.workspace);
        return reader(store,slot);
    } finally { store.close(false); }
}

function copyCache(ctx, label) {
    const home = mkdtempSync(join(ctx.work,label+'-'));
    copyFileSync(join(ctx.state,'client.sqlite'),join(home,'client.sqlite'));
    return {...ctx,state:home};
}

function cacheMetrics(ctx) {
    return state(ctx,(store,slot)=>{
        const manifest=store.readLedgerManifest(slot);
        fail(manifest,'missing_authoritative_cache');
        const text = store.readLedgerSnapshot(slot,manifest);
        const doc = JSON.parse(text);
        // Kotlin's canonical envelope places the snapshot between these two properties.
        // Hash its original bytes so that large numeric IDs, -0 and exponents survive comparison.
        const prefix = '"ledger":{"snapshot":';
        const start = text.indexOf(prefix);
        const end = text.lastIndexOf(',"synced_at":');
        assert.ok(start >= 0 && end > start);
        const snapshotText = text.slice(start + prefix.length, end);
        fail(JSON.stringify(JSON.parse(snapshotText))===JSON.stringify(doc.ledger.snapshot),'invalid_snapshot_envelope');
        const dbPath=join(ctx.state,'client.sqlite');
        const db=new DatabaseSync(dbPath,{readOnly:true});
        let sizes;
        try { sizes=db.prepare('SELECT count(*) rows,coalesce(sum(length(wrapped_key)+length(payload)),0) bytes FROM client_state').get(); }
        finally { db.close(); }
        return { format:manifest.format,seq:manifest.ledgerSeq,canonicalSnapshot:sha(snapshotText),
            cashTransactions:doc.ledger.snapshot.facts.cash_transactions.length,
            bindings:doc.ledger.snapshot.facts.cash_source_bindings.length,
            confirmedRelations:doc.ledger.snapshot.facts.transaction_relations.length,
            digestCount:manifest.sections?.filter(row=>row.name!=='binding_index').length??null,
            sqliteBytes:statSync(dbPath).size,walBytes:existsSync(dbPath+'-wal')?statSync(dbPath+'-wal').size:0,
            allocatedRows:sizes.rows,logicalCiphertextBytes:sizes.bytes,
        };
    });
}
async function prepare(ctx) {
    await run(ctx,['auth','register','--email','synthetic-'+ctx.label+'@example.invalid','--password-stdin'],'registration',syntheticPassword);
    const created=await run(ctx,['workspace','create','--name','Synthetic ledger change'],'workspace');
    ctx.workspace=created.result.active_workspace_id;
    const account=await run(ctx,['account','create','--name','Synthetic wallet','--type','cash','--currency','CNY',
        '--workspace',ctx.workspace],'account');
    ctx.account=account.result.account.account_id;
    assert.match(ctx.workspace,/^[A-Za-z0-9-]+$/);
    assert.match(ctx.account,/^[0-9]+$/);
    sql(ctx,['-v','workspace_id='+ctx.workspace,'-v','account_id='+ctx.account,
        '-f','compose/client-operations/perf/diagnosis/cash-sync-direct-rows-seed.sql']);
}
const reportPage = value => ({items:value.page.items.length,months:value.page.monthly_summaries.length,
    cursorPresent:!!value.page.next_cursor,pageDigest:sha(JSON.stringify(value.page))});
const defaultArgs = ['cash','list','--limit','20'];

async function observe(initial, stage, mode, traced) {
    const ctx = { ...copyCache(initial, stage + '-' + mode), mode };
    const traceFile = traced ? join(ctx.state, 'snapshot-phase.jsonl') : null;
    const { result, sample } = await run(ctx, defaultArgs, stage, undefined, null, traceFile);
    const kinds = sample.requests.map(item => item.route);
    assert.equal(kinds[0], 'session');
    assert.equal(kinds[1], 'version');
    assert.equal(kinds.at(-1), 'version');
    assert.ok(kinds.filter(x => x === 'snapshotPage').length >= 2);
    assert.ok(!kinds.includes('changes') && !kinds.includes('snapshot'));
    const cached = cacheMetrics(ctx);
    assert.equal(cached.format, 2);
    assert.equal(cached.digestCount, 15);
    assert.equal(cached.cashTransactions, 2304);
    assert.equal(cached.bindings, 6912);
    assert.equal(cached.confirmedRelations, 48);
    assert.equal(cached.seq, result.ledger_seq);
    const phases = traced ? readFileSync(traceFile, 'utf8').trim().split('\n').map(line => JSON.parse(line)) : [];
    data.cases.push({ ...sample, mode, traced, phases, page: reportPage(result), cached });
    save();
    if (traced) {
        const phase = 'snapshot_direct_rows';
        assert.equal(phases.filter(entry => entry.phase === phase).length, kinds.filter(x => x === 'snapshotPage').length);
        assert.ok(phases.every(entry => entry.phase !== 'snapshot_direct_fallback'));
        assert.equal(phases.filter(entry => entry.phase === 'snapshot_format2_publish_end').length, 1);
        const writes = phases.filter(entry => entry.phase === 'snapshot_binding_temp_bytes' || entry.phase === 'snapshot_binding_final_bytes');
        if (mode === 'staged') {
            assert.equal(writes.length, 2);
            assert.equal(writes[0].count, writes[1].count);
            assert.equal(phases.filter(entry => entry.phase === 'snapshot_binding_rows_staged').at(-1).count, 6912);
        } else if (mode === 'direct') assert.equal(writes.length, 0);
    }
    assert.equal(result.offline, false);
    assert.equal(result.page.items.length, 20);
    return { ctx, result, cached };
}

async function repeat(initial, stage, oldEpoch = null) {
    let first, staged;
    for (const [mode, traced] of [['direct', false], ['staged', false], ['staged', false], ['direct', false],
        ['direct', true], ['staged', true]]) {
        const value = await observe(initial, stage, mode, traced);
        first ??= value;
        if (mode === 'staged') staged ??= value;
        assert.deepEqual(value.result.page, first.result.page);
        assert.equal(value.cached.canonicalSnapshot, first.cached.canonicalSnapshot);
        assert.equal(value.result.ledger_seq, first.result.ledger_seq);
    }
    const epoch = state(first.ctx, (store, slot) => store.readLedgerManifest(slot).epoch);
    assert.ok(typeof epoch === 'string' && epoch.length > 0);
    if (oldEpoch !== null) assert.notEqual(epoch, oldEpoch);
    return { ...staged, epoch };
}

function noMainWriteLock(ctx) {
    const check = new DatabaseSync(join(ctx.state, 'client.sqlite'));
    try { check.exec('PRAGMA busy_timeout=0; BEGIN IMMEDIATE; ROLLBACK'); }
    finally { check.close(); }
}

async function failureCases(clean, published) {
    const damaged = { ...copyCache(clean, 'bad-last-page'), mode: 'staged' };
    damaged.network.beforePage = { pages: 0, handle(_incoming, outgoing) {
        noMainWriteLock(damaged);
        outgoing.writeHead(200, {'content-type':'application/json'});
        outgoing.end('{');
        return true;
    } };
    const bad = await run(damaged, defaultArgs, 'bad-last-page', undefined, 'protocol_error');
    assert.equal(bad.result.error.code, 'protocol_error');
    assert.equal(state(damaged, (store, slot) => store.readLedgerManifest(slot)), null);
    data.badLastPage = { code: bad.result.error.code, noMainWriteLock: true, cacheManifest: false };
    save();

    const interrupted = { ...copyCache(clean, 'interrupt-last-page'), mode: 'staged' };
    let child;
    const finished = new Promise((resolve,reject) => {
        const env = {...process.env,FT_CLI_SERVER:interrupted.server,FT_CLI_STATE_DIR:interrupted.state,
            FT_CLI_STORAGE_KEY:key,FT_DIAGNOSTIC_STAGE_CASH_BINDINGS:'1',FT_DIAGNOSTIC_FORCE_LEGACY_CASH_ROWS:'0'};
        child=spawn(interrupted.cli ?? cli,[...defaultArgs,'--json'],{env,stdio:'ignore'});
        child.once('error',reject);
        child.once('exit',(_code,signal)=>resolve(signal));
    });
    interrupted.network.beforePage = { pages: 0, handle(incoming) {
        noMainWriteLock(interrupted);
        child.kill('SIGTERM');
        incoming.socket.destroy();
        return true;
    } };
    assert.equal(await finished, 'SIGTERM');
    assert.equal(state(interrupted, (store, slot) => store.readLedgerManifest(slot)), null);
    data.interrupted = { signal:'SIGTERM', noMainWriteLock:true, cacheManifest:false };
    save();

    const revoked = { ...copyCache(published, 'revoke-last-page'), mode: 'staged' };
    revoked.network.beforePage = { pages: 0, handle() {
        noMainWriteLock(revoked);
        sql(revoked, ['-c', "DELETE FROM workspace_memberships WHERE workspace_id='" + revoked.workspace + "'"]);
        return false;
    } };
    const denial = await run(revoked, defaultArgs, 'revoked-last-page', undefined, 'workspace_forbidden');
    assert.equal(denial.result.error.code, 'workspace_forbidden');
    assert.equal(state(revoked, (store, slot) => store.readLedgerManifest(slot)), null);
    data.revoked = { code:denial.result.error.code, noMainWriteLock:true, cacheManifest:false };
    save();
}

try {
    const ctx = await start('journal', 'ft_ledger_changes_test');
    await prepare(ctx);
    await observe(ctx, 'account-setup-state-eligibility', 'eligibility', true);
    const firstInput = {...ctx, state:mkdtempSync(join(ctx.work, 'fresh-login-'))};
    const signedIn = await run(firstInput,['auth','login','--email','synthetic-'+ctx.label+'@example.invalid',
        '--password-stdin'],'cold-login',syntheticPassword);
    if (signedIn.result.active_workspace_id !== ctx.workspace) {
        const selected = await run(firstInput,['workspace','use',ctx.workspace],'cold-scope');
        assert.equal(selected.result.active_workspace_id, ctx.workspace);
    }
    assert.equal(state(firstInput,(store,slot) => store.readLedgerManifest(slot)), null);
    const ready = await observe(firstInput, 'independent-login-eligibility', 'staged', true);
    assert.equal(ready.cached.seq, '2');
    const first = await repeat(firstInput, 'first');
    const marker = await run(ctx, ['account', 'create', '--name', 'Synthetic refresh marker', '--type', 'cash',
        '--currency', 'CNY', '--workspace', ctx.workspace], 'create-refresh-marker');
    assert.ok(marker.result.receipt.committed);
    const next = await repeat(first.ctx, 'refresh', first.epoch);
    assert.equal(BigInt(next.result.ledger_seq), BigInt(first.result.ledger_seq) + 1n);
    const accountList = await run(next.ctx, ['account', 'list'], 'account-listed');
    assert.equal(accountList.result.accounts.find(row => row.id === marker.result.account.account_id)?.name,
        'Synthetic refresh marker');
    next.ctx.network.offline = true;
    const offline = await run(next.ctx, defaultArgs, 'offline-reopen');
    assert.equal(offline.result.offline, true);
    assert.deepEqual(offline.result.page, next.result.page);
    data.offline = offline.sample;
    next.ctx.network.offline = false;
    await failureCases(firstInput, first.ctx);
    data.complete = true;
    save();
} finally {
    for (const proxy of proxies) { proxy.closeAllConnections(); proxy.close(); }
    for (const backend of backendChildren) if (backend.exitCode === null && backend.signalCode === null) {
        const exited = once(backend, 'exit');
        backend.kill('SIGTERM');
        await exited;
    }
}
