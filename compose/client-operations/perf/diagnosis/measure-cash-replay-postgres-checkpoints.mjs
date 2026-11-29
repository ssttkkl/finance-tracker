import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { createServer, request } from 'node:http';
import { createServer as tlsServer, request as tlsRequest } from 'node:https';
import { createInterface } from 'node:readline';
import { once } from 'node:events';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, statSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { DatabaseSync } from 'node:sqlite';
import { gunzipSync } from 'node:zlib';
import { createServiceMemory } from '../service-memory.mjs';
import { ledgerReplayCheckpoints,cleanupReplayDatabases } from '../ledger-replay-checkpoints.mjs';

const installed = resolve(process.argv[2]);
const output = resolve(process.argv[3]);
const root = mkdtempSync(join(tmpdir(), 'ft-verified-ledger-change-'));
const certPath=join(root,'local.crt');
const keyPath=join(root,'local.key');
execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-sha256','-days','1','-subj','/CN=127.0.0.1',
    '-addext','subjectAltName=IP:127.0.0.1','-keyout',keyPath,'-out',certPath],{stdio:'ignore'});
const certificate=readFileSync(certPath);
const privateKey=readFileSync(keyPath);
const cli = join(installed, 'node_modules/.bin/ft');
const { openStore } = await import(pathToFileURL(join(installed, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const executable = resolve('compose/backend/build/install/backend/bin/backend');
const baseUrl = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(baseUrl.hostname, '127.0.0.1');
assert.equal(baseUrl.pathname, '/ft_ledger_changes_test');
const key = randomBytes(32).toString('base64');
const syntheticPassword = randomBytes(24).toString('base64');
const backendChildren = [];
const exporters = [];
const databaseReplicas = [];
let ownedParking = false;
const groups = [];
const proxies = [];
const sha = text => createHash('sha256').update(text).digest('hex');
const routes = new Map([
    ['/api/v1/auth/session','session'], ['/api/v1/ledger/version','version'],
    ['/api/v1/ledger/changes','changes'], ['/api/v1/ledger/snapshot/pages','snapshotPage'],
    ['/api/v1/ledger/snapshot','snapshot'],
]);
const data = { node: process.version, backend: 'Same installed Ktor and PostgreSQL 18.6',
    sample: '320 synthetic posted rows, one confirmed payment mirror, wide entry notes to split entries', cases: [], switches: [], workerPolls: [] };
function save() { writeFileSync(output, JSON.stringify(data,(key,value)=>key==='epoch' && typeof value==='string' ? sha(value) : value,2)); }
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
            {encoding:'utf8',timeout:ctx.timeout??15000,stdio:['ignore','pipe','pipe']}).trim();
    } catch (failure) {
        throw new Error(ctx.label+':postgres_control:'+(failure.code ?? failure.status ?? 'failed'));
    }
}
async function start(label, database, servingReplay = false) {
    const work = join(root,label);
    mkdirSync(work,{mode:0o700});
    const url = new URL(baseUrl);
    url.pathname = '/'+database;
    const number = await port();
    const origin = 'http://127.0.0.1:'+number;
    const group = createServiceMemory(process.env.FT_PERF_CGROUP_PARENT, label);
    groups.push(group);
    const replayClasspath = servingReplay ? readFileSync('compose/backend/build/performance/replay-classpath','utf8').trim() : null;
    const [bin, argv] = servingReplay
        ? group.command('java',['-cp',replayClasspath,'com.finance.tracker.backend.PerformanceReplayServerKt'])
        : group.command(executable,[]);
    const backend = spawn(bin,argv,{env:{...process.env,FT_DATABASE_URL:url.href,PORT:String(number),
        FT_PERF_REPLAY:servingReplay ? '1' : '',FT_HOST:'127.0.0.1',FT_WEB_ORIGIN:'http://127.0.0.1:5173',
        FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},stdio:['ignore','ignore','ignore']});
    backendChildren.push(backend);
    let healthy = false;
    for (let i=0; i<120; i++) {
        healthy = (await fetch(origin+'/health',{signal:AbortSignal.timeout(1000)}).catch(()=>null))?.ok;
        if (healthy||backend.exitCode!==null) break;
        await sleep(125);
    }
    fail(healthy,label+':backend_health');
    const context = { label, url: url.href, state:join(work,'client'), work, network:{observations:[],offline:false,origin,group} };
    return withProxy({...context,backend});
}

async function withProxy(context, port=0) {
    const proxy = tlsServer({cert:certificate,key:privateKey},(incoming, outgoing) => {
        if (context.network.switching) { context.network.fencedAttempts++; incoming.socket.destroy(); return; }
        if (context.network.offline) { context.network.offlineAttempts++; incoming.socket.destroy(); return; }
        const target = new URL(incoming.url, context.network.origin);
        const route = routes.get(target.pathname) ?? 'other';
        const started = performance.now();
        context.network.inFlight = (context.network.inFlight ?? 0) + 1;
        outgoing.once('close',()=>context.network.inFlight--);
        const window = context.network.measure ? context.network.group.start() : null;
        const forward = request(target,{method:incoming.method,headers:incoming.headers}, response=>{
            outgoing.writeHead(response.statusCode,response.headers);
            const chunks = [];
            response.on('data',chunk=>chunks.push(chunk));
            response.on('end',()=>{
                const wire = Buffer.concat(chunks);
                const decoded = response.headers['content-encoding'] === 'gzip' ? gunzipSync(wire) : wire;
                const peak = window?.finish();
                const metric = {route,method:incoming.method,status:response.statusCode,wireBytes:wire.length,
                    decodedBytes:decoded.length, readThroughMs:performance.now()-started,
                    baselineBytes:window?.baselineBytes,peakBytes:peak};
                if (response.statusCode === 200 && (route === 'snapshotPage' || route === 'version')) {
                    const page = JSON.parse(decoded);
                    metric.sha256 = sha(decoded);
                    if (route === 'snapshotPage') {
                        const chunks = [page.chunk,...(page.more_chunks ?? [])];
                        metric.next = chunks.at(-1).next;
                        metric.positions = chunks.map(section=>({position:section.position,total:section.total,rows:section.items.length}));
                        metric.entryRows = chunks.filter(section=>section.position.section === 'cash_entries')
                            .reduce((total,section)=>total + section.items.length,0);
                    } else metric.version = page;
                }
                context.network.observations.push(metric);
            });
            response.pipe(outgoing);
        });
        forward.on('error',()=>{ window?.finish(); outgoing.destroy(); });
        incoming.pipe(forward);
    });
    proxy.listen({port,host:'127.0.0.1',exclusive:true});
    await once(proxy,'listening');
    proxies.push(proxy);
    context.server='https://127.0.0.1:'+proxy.address().port;
    context.proxy=proxy;
    return context;
}
let sampleNumber=0;
async function run(ctx,args,label,input) {
    ctx.network.observations.length=0;
    const measurementFile = join(ctx.work,'time-'+sampleNumber++);
    const started = performance.now();
    const env = {...process.env,FT_CLI_SERVER:ctx.server,FT_CLI_STATE_DIR:ctx.state,FT_CLI_STORAGE_KEY:key,NODE_EXTRA_CA_CERTS:certPath};
    delete env.FT_DIAGNOSTIC_CASH_PHASES;
    const result = await new Promise((resolve,reject)=>{
        const child=execFile('/usr/bin/time',['-f','%M','-o',measurementFile,cli,...args,'--json'],
            {env,timeout:20000,maxBuffer:2*1024*1024},(error,stdout)=>{
                let value;
                try { value=JSON.parse(stdout); } catch { reject(new Error(label+':nonjson_output')); return; }
                const code=value.error?.code;
                if (error) { reject(new Error(label+':'+(code??'process_failure'))); return; }
                resolve(value);
            });
        child.stdin.end(input);
    });
    const ms=performance.now()-started;
    const rssKiB=Number(readFileSync(measurementFile,'utf8').trim().split('\n').at(-1));
    fail(Number.isFinite(rssKiB)&&rssKiB>0,label+':rss');
    return {result,sample:{label,arm:label,ms,rssBytes:rssKiB*1024,requests:ctx.network.observations.slice()}};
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
        return { format:manifest.format,seq:manifest.ledgerSeq,epoch:manifest.epoch,canonicalSnapshot:sha(snapshotText),
            cashTransactions:doc.ledger.snapshot.facts.cash_transactions.length,
            bindings:doc.ledger.snapshot.facts.cash_source_bindings.length,
            confirmedRelations:doc.ledger.snapshot.facts.transaction_relations.length,
            digestCount:manifest.sections?.filter(row=>row.name!=='binding_index').length??null,
            sqliteBytes:statSync(dbPath).size,walBytes:existsSync(dbPath+'-wal')?statSync(dbPath+'-wal').size:0,
            allocatedRows:sizes.rows,logicalCiphertextBytes:sizes.bytes,
        };
    });
}

async function checkpoint(ctx) {
    const child = spawn('psql',['-XqAt','-v','ON_ERROR_STOP=1',ctx.url],{stdio:['pipe','pipe','ignore']});
    exporters.push(child);
    const lines = createInterface({input:child.stdout});
    const reader = lines[Symbol.asyncIterator]();
    child.stdin.write("SET idle_in_transaction_session_timeout='5min'; BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SELECT pg_export_snapshot();\n");
    const result = await Promise.race([
        reader.next(),
        sleep(10000,{}, {ref:false}),
    ]);
    const id = result?.value;
    fail(id && /^[0-9a-f-]+$/i.test(id),'missing_read_only_snapshot');
    return {child, id};
}

function command(bin,args) {
    try { execFileSync(bin,args,{stdio:'ignore',timeout:45000}); }
    catch (error) { throw new Error(bin+':'+ (error.code ?? error.status ?? 'failed')); }
}

function restore(source,checkpoint,label,readOnly=true,closeExporter=true) {
    const database = 'ft_cash_checkpoint_'+label+'_test';
    const dump = join(root,label+'.dump');
    const admin = new URL(source.url);
    admin.pathname = '/postgres';
    const target = new URL(source.url);
    target.pathname = '/'+database;
    command('createdb',['--maintenance-db='+admin.href,database]);
    databaseReplicas.push(database);
    command('pg_dump',['--no-owner','--no-acl','--format=custom','--snapshot='+checkpoint.id,'--file='+dump,source.url]);
    if (closeExporter) checkpoint.child.stdin.end('ROLLBACK;\n\\q\n');
    command('pg_restore',['--no-owner','--no-acl','--exit-on-error','--single-transaction','--dbname='+target.href,dump]);
    if (readOnly) sql({url:admin.href,label:database},['-c','ALTER DATABASE '+database+' SET default_transaction_read_only=on']);
    assert.equal(sql({url:target.href,label:database},['-c','SHOW transaction_read_only']),readOnly?'on':'off');
    assert.equal(sql({url:target.href,label:database},['-c',
        "SELECT count(*) FROM cash_import_confirmations WHERE state IN ('accepted','running','cancel_requested')"]),'0');
    return database;
}

const password = syntheticPassword;
const email = 'cash-replay@example.invalid';
async function logIn(ctx) {
    const login = await run(ctx,['auth','login','--email',email,'--password-stdin'],'login',password);
    assert.equal(login.result.active_workspace_id,ctx.workspace);
    return state(ctx,(store,slot)=>{
        assert.equal(store.readLedgerManifest(slot),null);
        assert.equal(store.read(slot),null);
        return JSON.parse(store.read('session')).token;
    });
}

async function readCash(ctx,label) {
    ctx.network.measure = true;
    try {
        const {result,sample} = await run(ctx,['cash','list','--limit','20','--workspace',ctx.workspace],label);
        const kinds = sample.requests.map(row=>row.route);
        assert.equal(kinds[0],'session');
        assert.equal(kinds[1],'version');
        assert.equal(kinds.at(-1),'version');
        assert.ok(sample.requests.every(row=>row.method==='GET' && row.status===200 && row.baselineBytes>0 && row.peakBytes>=row.baselineBytes));
        assert.ok(!kinds.includes('changes') && !kinds.includes('snapshot'));
        const pages = sample.requests.filter(row=>row.route==='snapshotPage');
        assert.ok(pages.filter(row=>row.entryRows>0).length>=2,'missing_entry_page_boundary');
        assert.equal(pages.reduce((sum,row)=>sum+row.entryRows,0),319);
        for (let i=0; i<pages.length-1; i++) assert.deepEqual(pages[i].next,pages[i+1].positions[0].position);
        assert.equal(pages.at(-1).next,null);
        assert.deepEqual(sample.requests[1].version,sample.requests.at(-1).version);
        const cache = cacheMetrics(ctx);
        assert.equal(cache.format,2);
        assert.equal(cache.cashTransactions,320);
        assert.equal(cache.confirmedRelations,1);
        assert.equal(cache.digestCount,15);
        assert.equal(cache.seq,result.ledger_seq);
        assert.equal(cache.epoch,sample.requests[1].version.epoch);
        assert.equal(result.offline,false);
        const evidence = {...sample, cache, pageDigest:sha(JSON.stringify(result.page))};
        data.cases.push(evidence);
        save();
        return evidence;
    } finally { ctx.network.measure = false; }
}

function assertPair(real,replay) {
    for (const key of ['canonicalSnapshot','seq','epoch']) assert.equal(real.cache[key],replay.cache[key]);
    assert.equal(real.pageDigest,replay.pageDigest);
    const shape = ({route,method,status,decodedBytes,sha256,entryRows,next,positions}) =>
        ({route,method,status,decodedBytes,sha256,entryRows,next,positions});
    assert.deepEqual(real.requests.filter(r=>r.route!=='session').map(shape),
        replay.requests.filter(r=>r.route!=='session').map(shape));
}

function trustedGet(url, options) {
    return new Promise((resolve,reject)=>{
        const req=tlsRequest(url,{headers:options.headers,ca:certificate},res=>{
            res.resume();
            res.once('end',()=>resolve({status:res.statusCode,arrayBuffer:async()=>null}));
        });
        req.once('error',reject).end();
    });
}
async function warm(ctx,token) {
    for (let index = 0; index < 5; index++) {
        const response = await trustedGet(ctx.server+'/api/v1/accounts?workspace_id='+ctx.workspace,
            {headers:{authorization:'Bearer '+token,'X-Workspace-Id':ctx.workspace},signal:AbortSignal.timeout(5000)});
        assert.equal(response.status,200);
        await response.arrayBuffer();
    }
}

function adminContext() {
    const url = new URL(baseUrl);
    url.pathname = '/postgres';
    return {url:url.href,label:'checkpoint-maintenance',timeout:2000};
}

function dbContext(name) {
    assert.ok(/^ft_cash_checkpoint_[a-z0-9]+_test$/.test(name));
    assert.ok(databaseReplicas.includes(name));
    const url = new URL(baseUrl);
    url.pathname = '/' + name;
    return {url:url.href,label:name};
}

function databaseId(name) {
    dbContext(name);
    const result = sql(adminContext(),['-c','SELECT oid FROM pg_database WHERE datname='+quote(name)+' AND datdba=(SELECT oid FROM pg_roles WHERE rolname=current_user)']);
    assert.match(result,/^[0-9]+$/);
    return result;
}

const quote = name => "'" + name + "'";
function originalParkingName() {
    const name = 'ft_cash_checkpoint_parked_test';
    const absent = sql(adminContext(),['-c','SELECT count(*) FROM pg_database WHERE datname='+quote(name)]);
    assert.equal(absent,'0');
    ownedParking = true;
    return name;
}

function processState(child) {
    assert.equal(child.exitCode,null);
    assert.equal(child.signalCode,null);
    return readFileSync('/proc/'+child.pid+'/status','utf8').match(/^State:\s+(\w)/m)?.[1];
}

function processIsStopped(child) {
    if (!['T','t'].includes(processState(child))) return false;
    const threadPath = '/proc/'+child.pid+'/task';
    return readdirSync(threadPath).every(id=>
        /^State:\s+[TtZ]/m.test(readFileSync(join(threadPath,id,'status'),'utf8')));
}

function assertQueueEmpty(ctx) {
    assert.equal(sql(ctx,['-c',"SELECT count(*) FROM cash_import_confirmations WHERE state IN ('accepted','running','cancel_requested')"]),'0');
}

function queuePollCount(ctx) {
    return Number(sql(ctx,['-c',"SELECT coalesce(seq_scan,0)+coalesce(idx_scan,0) FROM pg_stat_user_tables WHERE relname='cash_import_confirmations'"]));
}

async function observeWorker(replay,worker,label,operation) {
    const ctx = dbContext('ft_cash_checkpoint_original_test');
    const before = queuePollCount(ctx);
    const stateBefore = processState(worker.backend);
    assert.ok(stateBefore && !['T','t','Z'].includes(stateBefore));
    const sample = await operation();
    const stateAfter = processState(worker.backend);
    assert.ok(stateAfter && !['T','t','Z'].includes(stateAfter));
    const difference = queuePollCount(ctx) - before;
    assert.ok(difference>0,label+':worker_poll_evidence');
    data.workerPolls.push({label,difference,workerPid:worker.backend.pid,ktorPid:replay.measured.pid});
    save();
    return sample;
}

async function switchDatabases(replay,worker,oldName,newName,incoming,oids,inject=false) {
    const alias = 'ft_cash_checkpoint_original_test';
    assert.ok(databaseReplicas.includes(incoming) || (ownedParking && incoming==='ft_cash_checkpoint_parked_test'));
    assert.ok([oldName,newName].every(name=>/^ft_cash_checkpoint_[a-z0-9]+_test$/.test(name)));
    const expected = databaseId(alias);
    const target = sql(adminContext(),['-c','SELECT oid FROM pg_database WHERE datname='+quote(incoming)+' AND datdba=(SELECT oid FROM pg_roles WHERE rolname=current_user)']);
    assert.match(target,/^[0-9]+$/);
    assert.ok([expected,target].every(id=>oids.has(id)));
    assert.notEqual(expected,target);
    const emptyName = sql(adminContext(),['-c','SELECT count(*) FROM pg_database WHERE datname='+quote(newName)]);
    assert.equal(emptyName,'0');
    assert.ok(!replay.network.measure && !replay.network.inFlight);
    replay.network.switching = true;
    replay.network.fencedAttempts = 0;
    const child = worker.backend;
    const began = performance.now();
    let attempts = 0;
    try {
        while (true) {
            attempts++;
            assert.ok(child.kill('SIGSTOP'));
            const limit = performance.now()+75;
            while (!processIsStopped(child) && performance.now()<limit) await sleep(2);
            assert.ok(processIsStopped(child));
            const active = sql(adminContext(),['-c',"SELECT count(*) FROM pg_stat_activity WHERE datid IN ("+expected+","+target+")"]);
            if (active==='0') break;
            assert.ok(child.kill('SIGCONT'));
            fail(attempts<8,'checkpoint_quiescence_timeout');
            await sleep(35);
        }
        const transaction = "BEGIN; SET LOCAL lock_timeout='250ms'; SET LOCAL statement_timeout='1s'; "
            +'ALTER DATABASE '+oldName+' RENAME TO '+newName+'; '
            +(inject?'SELECT 1/0; ':'')+'ALTER DATABASE '+incoming+' RENAME TO '+alias+'; COMMIT;';
        if (inject) assert.throws(()=>sql(adminContext(),['-c',transaction]),/postgres_control/);
        else sql(adminContext(),['-c',transaction]);
        assert.equal(databaseId(alias),inject?expected:target);
        assert.equal(replay.network.fencedAttempts,0);
    } finally {
        child.kill('SIGCONT');
        const limit = performance.now()+100;
        while (['T','t'].includes(processState(child)) && performance.now()<limit) await sleep(2);
        assert.ok(!['T','t','Z'].includes(processState(child)));
        replay.network.switching = false;
        data.switches.push({inject,attempts,ms:performance.now()-began,workerPid:child.pid,ktorPid:replay.measured.pid});
        save();
    }
}

async function swapBack(replay,worker,clone,parking,oids) {
    return switchDatabases(replay,worker,'ft_cash_checkpoint_original_test',clone,parking,oids);
}

async function proveMarker(ctx,label) {
    const scope = ['--workspace',ctx.workspace];
    const changed = await run(ctx,['account','create','--name','Synthetic refresh marker','--type','cash',
        '--currency','CNY',...scope],label);
    assert.equal(changed.result.receipt.committed,true);
    const receipt = changed.result.receipt.receipt_id;
    assert.match(receipt,/^[a-zA-Z0-9-]+$/);
    const proof = sql(ctx,['-c',"SELECT count(*) FROM cash_mutation_receipts WHERE operation_kind='account_create' AND id="+quote(receipt)]);
    assert.equal(proof,'1');
}

const parentDb = {url:baseUrl.href,label:'source'};
const bridgeDir=join(root,'original-bridge');
mkdirSync(bridgeDir,{mode:0o700});
const replayUrl=new URL(baseUrl);
replayUrl.pathname='/ft_cash_checkpoint_original_test';
const config={directory:bridgeDir,adminUrl:adminContext().url,sourceUrl:baseUrl.href,replayUrl:replayUrl.href};
let originalBridge;
try {
    assert.equal(sql(parentDb,['-c',"select count(*) from pg_tables where schemaname='public'"]),'0');
    const serving = await start('real','ft_ledger_changes_test');
    await run(serving,['auth','register','--email',email,'--password-stdin'],'registration',password);
    const created = await run(serving,['workspace','create','--name','Synthetic cash replay'],'workspace');
    const workspace = created.result.active_workspace_id;
    const scope = ['--workspace',workspace];
    const account = await run(serving,['account','create','--name','Synthetic wallet','--type','cash','--currency','CNY',...scope],'account');
    const accountId = account.result.account.account_id;
    assert.match(workspace,/^[a-zA-Z0-9-]+$/);
    assert.match(accountId,/^[0-9]+$/);
    sql(serving,['-v','workspace_id='+workspace,'-v','account_id='+accountId,
        '-f','compose/client-operations/perf/diagnosis/cash-replay-postgres-checkpoints-seed.sql']);
    const real = {...serving,workspace,state:join(serving.work,'actual')};
    const realToken = await logIn(real);
    const originDb=restore(real,await checkpoint(real),'original',false);
    const values = ctx => ({state:ctx.state,workspace,openStore,origin:ctx.server,storageKey:key,port:Number(new URL(ctx.server).port)});
    originalBridge=ledgerReplayCheckpoints({...config,isolated:false});
    await originalBridge.capture('v2',values(real));
    const originalBefore=await readCash(real,'real-v2');
    const firstCache=originalBridge.cacheVersion(values(real),{seq:'2'});
    await proveMarker(real,'real-refresh-marker');
    await originalBridge.capture('v3');
    originalBridge.cacheVersion(values(real),firstCache);
    const originalAfter=await readCash(real,'real-v3');
    const secondCache=originalBridge.cacheVersion(values(real),{seq:'3'});
    originalBridge.materialize(firstCache,secondCache,{syntheticFixture:true});
    await originalBridge.close();
    await new Promise(resolve=>real.proxy.close(resolve));
    const first = await start('isolated-replay',originDb,true);
    const worker = await start('isolated-worker',originDb);
    const replay = await withProxy({...first,workspace,state:join(first.work,'same-authenticated-state'),
        network:{...first.network,observations:[]}}, values(real).port);
    const replayBridge=ledgerReplayCheckpoints({...config,isolated:true});
    await replayBridge.stageState(replay.state);
    replayBridge.cacheVersion(values(replay));
    await warm(replay,realToken);
    const switchDatabase = async version => {
        await new Promise(resolve=>replay.proxy.close(resolve));
        await replayBridge.switchDatabase(version,worker.backend,first.backend,replay.proxy,values(real).port);
        replay.proxy.listen({port:values(real).port,host:'127.0.0.1',exclusive:true});
        await once(replay.proxy,'listening');
        assert.equal(values(replay).origin,values(real).origin);
    };
    await switchDatabase('v2');
    const v2Polls=replayBridge.startPollCount();
    const replayBefore=await readCash(replay,'replay-v2');
    replayBridge.recordPolls('v2',v2Polls);
    assertPair(originalBefore,replayBefore);
    replayBridge.cacheVersion(values(replay),firstCache);
    const hit=await run(replay,['cash','list','--limit','20',...scope],'replay-hit');
    assert.deepEqual(hit.sample.requests.map(row=>row.route),['session','version']);
    await switchDatabase(undefined);
    await proveMarker({...replay,url:replayUrl.href},'isolated-refresh-marker');
    await switchDatabase('v3');
    replayBridge.cacheVersion(values(replay),firstCache);
    const v3Polls=replayBridge.startPollCount();
    const replayAfter=await readCash(replay,'replay-v3');
    replayBridge.recordPolls('v3',v3Polls);
    assertPair(originalAfter,replayAfter);
    replayBridge.cacheVersion(values(replay),secondCache);
    await switchDatabase(undefined);
    assert.deepEqual(originalBridge.report().identity,replayBridge.report().identity);
    data.bridge=replayBridge.report();
    data.complete=true;
} catch (error) {
    data.failure = error.code ?? (error.message.match(/^[a-z0-9_:-]+$/i)?.[0] ?? 'diagnostic_contract_failed');
    data.location = error.stack?.split('\n').find(line=>line.includes('measure-cash-replay-postgres-checkpoints.mjs'))?.trim();
    process.exitCode = 1;
} finally {
    save();
    for (const proxy of proxies) { proxy.closeAllConnections(); proxy.close(); }
    for (const child of [...backendChildren,...exporters]) {
        if (child.exitCode!==null || child.signalCode!==null) continue;
        const exited = once(child,'exit');
        child.kill('SIGTERM');
        await Promise.race([exited,sleep(5000)]);
        if (child.exitCode===null && child.signalCode===null) { child.kill('SIGKILL'); await exited; }
    }
    for (const group of groups) group.remove();
    cleanupReplayDatabases(bridgeDir,config.adminUrl,replayUrl.href);
    const admin = new URL(baseUrl);
    admin.pathname = '/postgres';
    const adminDb = {url:admin.href,label:'cleanup'};
    if (ownedParking) {
        const parked = sql(adminDb,['-c',"SELECT count(*) FROM pg_database WHERE datname='ft_cash_checkpoint_parked_test'"]);
        if (parked==='1') databaseReplicas.push('ft_cash_checkpoint_parked_test');
    }
    for (const name of databaseReplicas) command('dropdb',['--if-exists','--maintenance-db='+admin.href,name]);
    rmSync(root,{recursive:true,force:true});
}
