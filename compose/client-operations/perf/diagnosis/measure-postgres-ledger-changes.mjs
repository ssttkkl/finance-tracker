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
const permissionRecheck = process.argv[4] === '--permission-recheck';
const previousInstall = process.argv[4] && !permissionRecheck ? resolve(process.argv[4]) : null;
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
const data = { node: process.version, backend: 'Same Ktor installDist binary, PostgreSQL 55 and 56',
    sample: '512 synthetic posted transactions and 1536 source bindings per workspace; 1 run per command/backend', cases: [] };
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
    if (trace !== null) env.FT_DIAGNOSTIC_CASH_PHASES = trace;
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

function pauseRequest(ctx, route) {
    let arrive, finish, release;
    const arrived = new Promise(resolve => { arrive = resolve; });
    const finished = new Promise(resolve => { finish = resolve; });
    const resume = new Promise(resolve => { release = resolve; });
    ctx.network.paused = { route, arrive, finish, resume };
    return {arrived,finished,release, close() { ctx.network.paused=null; release(); }};
}

function timeout(ms, value) { return sleep(ms, value, {ref:false}); }

function heldStatus(pause) { return Promise.race([pause.finished, timeout(5000, null)]); }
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
        '-f','compose/client-operations/perf/diagnosis/postgres-ledger-change-seed.sql']);
}
const reportPage = value => ({items:value.page.items.length,months:value.page.monthly_summaries.length,
    cursorPresent:!!value.page.next_cursor,pageDigest:sha(JSON.stringify(value.page))});
const defaultArgs = ['cash','list','--limit','20'];
async function refresh(ctx,label,incremental) {
    const {result,sample}=await run(ctx,defaultArgs,label);
    const routeNames=sample.requests.map(item=>item.route);
    const cached=cacheMetrics(ctx);
    if (incremental) fail(routeNames.join(',')==='session,version,changes',label+':not_incremental:'+routeNames.join(','));
    if (!incremental) fail(routeNames.some(route=>route==='snapshotPage'||route==='snapshot'),label+':no_full_fallback');
    fail(cached.format===(ctx.label==='journal'?2:1),label+':cache_format');
    fail(result.ledger_seq===cached.seq,label+':displayed_version');
    const page=reportPage(result);
    fail(page.items===20&&page.months>0&&page.cursorPresent,label+':incomplete_page');
    data.cases.push({...sample,page,cached});
    save();
    return result;
}
async function verifyOffline(ctx,label,expected) {
    ctx.network.offline=true;
    try {
        const {result,sample}=await run(ctx,defaultArgs,label);
        fail(result.offline===true,label+':online');
        assert.deepEqual(reportPage(result),reportPage(expected),label+':different_page');
        const explicit=await run(ctx,['cash','list','--start-index','0','--limit','20'],label+'-full-cache');
        fail(explicit.result.offline===true&&explicit.result.ledger_seq===expected.ledger_seq,label+':full_cache_unreadable');
        data.cases.push({...sample,page:reportPage(result),offlineFull:explicit.sample});
        save();
    } finally { ctx.network.offline=false; }
}
async function verifyAgainstCompleteSnapshot(ctx, step, expected) {
    const candidate = cacheMetrics(ctx);
    const session = state(ctx, store => store.read('session'));
    const control = {...ctx, state:mkdtempSync(join(ctx.work, 'full-control-'))};
    process.env.FT_CLI_STATE_DIR = control.state;
    process.env.FT_CLI_STORAGE_KEY = key;
    const target = openStore(control.server, true);
    fail(!target.error, 'control_store');
    let copied = false;
    try {
        target.write('session', session);
        copied = true;
    } finally {
        target.close(copied);
    }
    const {result, sample} = await run(control, defaultArgs, 'full-control-after-' + step);
    const names = sample.requests.map(item => item.route);
    assert.ok(names.includes('snapshotPage') || names.includes('snapshot'));
    assert.ok(!names.includes('changes'));
    const complete = cacheMetrics(control);
    assert.equal(complete.seq, candidate.seq);
    assert.equal(complete.canonicalSnapshot, candidate.canonicalSnapshot);
    fail(JSON.stringify(result.page)===JSON.stringify(expected.page),'incremental_page_differs_from_full_snapshot');
    data.cases.push({...sample, control:true, canonicalSnapshot:complete.canonicalSnapshot,
        matchesIncrementalSnapshot:true, matchesIncrementalPage:true});
    save();
}
async function ordinaryWrite(ctx,step) {
    async function measuredWrite(args, label) {
        const before = sql(ctx, ['-c', 'SELECT pg_current_wal_insert_lsn()::text']);
        const {sample} = await run(ctx,args,label);
        assert.match(before,/^[0-9A-F]+\/[0-9A-F]+$/);
        const walBytes = Number(sql(ctx, ['-c', "SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(), '"+before+"'::pg_lsn)"]));
        fail(Number.isSafeInteger(walBytes)&&walBytes>=0,label+':wal');
        data.cases.push({...sample,serverWalBytes:walBytes});
    }
    if (step==='add') {
        await measuredWrite(['cash','add','--account',ctx.account,'--amount','35.10','--currency','CNY',
            '--occurred-at','2026-12-01T12:00:00Z','--type','income','--subtype','not_applicable','--note','Synthetic ordinary'],
        'cash.add');
        ctx.transaction=sql(ctx,['-c',"SELECT max(id) FROM cash_transactions WHERE workspace_id='"+ctx.workspace+"'"]);
        return;
    }
    const cash=(await run(ctx,['cash','record',ctx.transaction],'find-record')).result.record;
    if (step==='edit') {
        const path=join(ctx.work,'edit.json');
        writeFileSync(path,JSON.stringify({intent:'edit_entry',transaction_id:cash.transaction_id,expected_revision:Number(cash.row_revision),
            entry_id:cash.entry.entry_id,expected_entry_revision:Number(cash.entry.revision),patch:{note:'Synthetic changed note'}}));
        const preview=(await run(ctx,['cash','edit','--input',path],'edit-preview')).result;
        fail(preview.can_commit,'edit_can_commit');
        await measuredWrite(['cash','commit',preview.plan_id,'--review',String(preview.plan_revision)],'cash.edit-note');
    } else {
        const before=(await run(ctx,defaultArgs,'position-for-delete')).result;
        const item=before.page.items.find(row=>row.transaction_id===ctx.transaction);
        fail(item?.projection_id,'delete_projection');
        await measuredWrite(['cash','delete',item.projection_id,'--ledger-seq',before.ledger_seq,'--confirm'],'cash.delete');
    }
}
function usage(ctx) {
    if (ctx.label!=='journal') return null;
    return JSON.parse(sql(ctx,['-c',`SELECT json_object_agg(relname,json_build_object(
        'heap_bytes',pg_relation_size(relid),'index_bytes',pg_indexes_size(relid),'wal_total_position',pg_current_wal_insert_lsn()::text))
      FROM pg_stat_user_tables WHERE relname LIKE 'ledger_change_%'`]));
}

async function restoredVersionAndRevocation(ctx) {
    const old = cacheMetrics(ctx);
    const legacyHome=join(ctx.work,'legacy-restore');
    mkdirSync(legacyHome,{mode:0o700});
    copyFileSync(join(ctx.state,'client.sqlite'),join(legacyHome,'client.sqlite'));
    const legacy = {...ctx,state:legacyHome};
    state(legacy,(store,slot)=>{
        const manifest=store.readLedgerManifest(slot);
        const raw=store.readLedgerSnapshot(slot,manifest);
        store.removeByPrefix(slot+'.snapshot.');
        store.write(slot,raw);
        store.checkpoint();
    });
    const earlier = (BigInt(old.seq)-1n).toString();
    sql(ctx,['-c',"UPDATE workspaces SET ledger_seq="+earlier+" WHERE id='"+ctx.workspace+"'"]);
    for (const [name,scope] of [['sectioned',ctx],['legacy',legacy]]) {
        const received = await refresh(scope,'full-after-lower-restored-version-'+name,false);
        fail(received.ledger_seq===earlier,'discarded_restored_version');
        await verifyOffline(scope,'offline-after-lower-restored-version-'+name,received);
    }
    await run(legacy,['workspace','delete','--workspace',ctx.workspace,'--confirm-name','Synthetic ledger change'],'revoke-workspace');
    const revoked=await run(ctx,[...defaultArgs,'--workspace',ctx.workspace],'check-revoked',undefined,'workspace_forbidden');
    fail(revoked.result.error?.code==='workspace_forbidden','revocation_not_rechecked');
    state(ctx,(store,slot)=>fail(store.readLedgerManifest(slot)===null,'revocation_kept_authority'));
    data.cases.push({...revoked.sample,revocationClearedAuthority:true});
    save();
}

async function concurrentRefresh(ctx, expectBlocked) {
    const label = expectBlocked ? 'previous-network-lock' : 'released-network-lock';
    const old = cacheMetrics(ctx);
    const pause = pauseRequest(ctx,'changes');
    let peer;
    const first = run(ctx, defaultArgs, label+'-delayed', undefined, 'read_snapshot_changed');
    const started = performance.now();
    try {
        const atPatch = await Promise.race([pause.arrived.then(()=>true), first.then(()=>false), timeout(5000,false)]);
        fail(atPatch,label+':did_not_reach_changes');
        const pausedUntil = performance.now();
        peer = run(ctx, defaultArgs, label+'-peer');
        const completed = await Promise.race([peer, timeout(6000,null)]);
        const peerWaitMs = performance.now()-pausedUntil;
        fail((completed===null)===expectBlocked,label+':unexpected_peer_lock_result');
        if (completed) fail(BigInt(completed.result.ledger_seq)>BigInt(old.seq),label+':peer_did_not_advance');
        pause.release();
        const delayed = await first;
        const winner = await peer;
        if (!expectBlocked) fail(delayed.result.error?.code==='read_snapshot_changed',label+':stale_writer_not_rejected');
        else fail(delayed.result.ledger_seq===winner.result.ledger_seq,label+':prior_version_not_published');
        const authority = cacheMetrics(ctx);
        fail(authority.seq===winner.result.ledger_seq,label+':authority_mismatch');
        await verifyOffline(ctx,label+'-offline',winner.result);
        data.cases.push({label,peerWaitMs,ms:performance.now()-started,peerCompletedDuringWait:completed!==null,
            delayedError:delayed.result.error?.code??null,authority:authority.canonicalSnapshot});
        save();
        return {page:winner.result.page,authority:authority.canonicalSnapshot};
    } finally {
        pause.close();
        await first.catch(()=>{});
        await peer?.catch(()=>{});
    }
}

async function delayAuthorization(ctx, route, label, allowed, beforeResponse) {
    const pause = pauseRequest(ctx,route);
    const trace = join(ctx.work,label+'.phases');
    const pending = run(ctx, defaultArgs, label, undefined, allowed, trace);
    try {
        const arrived = await Promise.race([pause.arrived.then(()=>true), pending.then(()=>false), timeout(5000,false)]);
        fail(arrived,label+':missing_held_request');
        const details = await beforeResponse(pause, trace);
        const {result,sample} = await pending;
        fail(result.error?.code===allowed,label+':wrong_failure');
        return {...sample,...details,retryCodes:observedLockRetries(trace),errorCode:result.error.code};
    } finally {
        pause.close();
        await pending.catch(()=>{});
    }
}

function observedLockRetries(trace) {
    if (!existsSync(trace)) return [];
    return readFileSync(trace,'utf8').split('\n').filter(line=>line.endsWith('}'))
        .map(line=>JSON.parse(line)).filter(row=>row.phase==='ledger_denial_lock_busy').map(row=>row.count);
}

async function verifyAuthorizationRecheck() {
    const ctx=await start('journal','ft_ledger_gateway_test');
    await prepare(ctx);
    await refresh(ctx,'initial',false);
    await run(ctx,['workspace','create','--name','Synthetic replacement workspace'],'create-replacement-workspace');
    await run(ctx,['workspace','use',ctx.workspace],'select-original-workspace');
    await ordinaryWrite(ctx,'add');
    const revoke=copyCache(ctx,'recheck-revoker');
    const report=await delayAuthorization(ctx,'changes','permission-recheck-while-busy','workspace_forbidden',async (primary,trace)=>{
        await run(revoke,['workspace','delete','--workspace',ctx.workspace,'--confirm-name','Synthetic ledger change'],'revoke-original-workspace');
        const recheck=pauseRequest(ctx,'session');
        try {
            primary.release();
            fail(await heldStatus(primary)===403,'permission-recheck:missing_403');
            fail(await Promise.race([recheck.arrived.then(()=>true),timeout(5000,false)]),'permission-recheck:missing_session_recheck');
            const holder=new DatabaseSync(join(ctx.state,'client.sqlite'));
            try {
                holder.exec('BEGIN IMMEDIATE');
                recheck.release();
                fail(await heldStatus(recheck)===200,'permission-recheck:missing_200');
                const locked=performance.now();
                while (observedLockRetries(trace).length===0 && performance.now()-locked<13500) await sleep(25);
                fail(observedLockRetries(trace).some(code=>code===5||code===6),'permission-recheck:missing_sqlite_busy');
                return {initialStatus:403,recheckStatus:200,heldAfterRecheckMs:performance.now()-locked};
            } finally { holder.close(); }
        } finally { recheck.close(); }
    });
    state(ctx,(store,slot)=>fail(store.readLedgerManifest(slot)===null,'permission-recheck:kept_revoked_ledger'));
    ctx.network.offline=true;
    try {
        const offline=await run(ctx,[...defaultArgs,'--workspace',ctx.workspace],'offline-after-recheck',undefined,'workspace_conflict');
        fail(offline.result.error?.code==='workspace_conflict','permission-recheck:exposed_revoked_ledger');
    } finally { ctx.network.offline=false; }
    data.cases.push({...report,revokedAuthorityCleared:true,offlineDenied:true});
    save();
}

async function verifyAuthorizationDuringRefresh(ctx) {
    const workspace = await run(ctx,['workspace','create','--name','Synthetic second workspace'],'create-second-workspace');
    const second = workspace.result.active_workspace_id;
    await run(ctx,['workspace','use',ctx.workspace],'select-first-workspace');
    const original = cacheMetrics(ctx);
    state(ctx,(store,slot)=>{
        store.write(slot+'.import.pending-probe','synthetic pending import');
        store.checkpoint();
    });
    await ordinaryWrite(ctx,'add');
    const switched = await delayAuthorization(ctx,'changes','late-workspace-forbidden','session_changed',async pause=>{
        const {result} = await run(ctx,['workspace','use',second],'concurrent-switch-workspace');
        fail(result.active_workspace_id===second,'switch_did_not_commit');
        pause.release();
        fail(await heldStatus(pause)===403,'workspace_switch_was_not_real_403');
        return {httpStatus:403};
    });
    fail(cacheMetrics(ctx).canonicalSnapshot===original.canonicalSnapshot,'workspace_switch_dropped_old_ledger');
    state(ctx,(store,slot)=>fail(store.read(slot+'.import.pending-probe')==='synthetic pending import','workspace_switch_dropped_pending_import'));
    data.cases.push({...switched,previousWorkspacePreserved:true,pendingImportPreserved:true});
    save();
    await run(ctx,['workspace','use',ctx.workspace],'return-to-first-workspace');

    const fresh = copyCache(ctx,'relogin');
    await run(fresh,['auth','login','--email','synthetic-journal@example.invalid','--password-stdin'],'second-session',syntheticPassword);
    await run(fresh,['workspace','use',ctx.workspace],'select-for-late-401');
    const signedOut = copyCache(fresh,'logout');
    const newEmail = 'synthetic-isolated@example.invalid';
    const unauthorized = await delayAuthorization(fresh,'version','late-authentication-required','authentication_required',async pause=>{
        await run(fresh,['auth','register','--email',newEmail,'--password-stdin'],'concurrent-new-identity',syntheticPassword);
        await run(signedOut,['auth','logout'],'invalidate-previous-session');
        pause.release();
        fail(await heldStatus(pause)===401,'logout_was_not_real_401');
        return {httpStatus:401};
    });
    const signedIn = await run(fresh,['auth','status'],'verify-replacement-identity');
    fail(signedIn.result.user.email===newEmail,'late_401_cleared_new_identity');
    data.cases.push({...unauthorized,replacementIdentityPreserved:true});
    save();

    const revoke = copyCache(ctx,'revoker');
    const revoked = await delayAuthorization(ctx,'changes','revocation-after-sqlite-timeout','workspace_forbidden',async pause=>{
        await run(revoke,['workspace','delete','--workspace',ctx.workspace,'--confirm-name','Synthetic ledger change'],'revoke-original-workspace');
        const holder = new DatabaseSync(join(ctx.state,'client.sqlite'));
        try {
            holder.exec('BEGIN IMMEDIATE');
            pause.release();
            fail(await heldStatus(pause)===403,'revocation_was_not_real_403');
            const locked = performance.now();
            await sleep(10500);
            return {httpStatus:403,heldAfterResponseMs:performance.now()-locked};
        } finally { holder.close(); }
    });
    fail(revoked.retryCodes.some(code=>code===5||code===6),'revocation_never_hit_sqlite_timeout');
    state(ctx,(store,slot)=>{
        fail(store.readLedgerManifest(slot)===null,'busy_retry_kept_revoked_ledger');
        fail(store.read(slot+'.import.pending-probe')===null,'busy_retry_kept_revoked_pending_import');
    });
    ctx.network.offline=true;
    try {
        const offline=await run(ctx,[...defaultArgs,'--workspace',ctx.workspace],'offline-after-busy-revocation',undefined,'workspace_conflict');
        fail(offline.result.error?.code==='workspace_conflict','revoked_ledger_exposed_offline');
        data.cases.push({...revoked,revokedAuthorityCleared:true,offlineDenied:true});
        save();
    } finally { ctx.network.offline=false; }
}

async function verifyConcurrentRefresh() {
    const journal=await start('journal','ft_ledger_gateway_test');
    await prepare(journal);
    await refresh(journal,'initial',false);
    const previous = {...copyCache(journal,'previous'),cli:join(previousInstall,'node_modules/.bin/ft')};
    await ordinaryWrite(journal,'add');
    const old = await concurrentRefresh(previous,true);
    const current = await concurrentRefresh(journal,false);
    fail(old.authority===current.authority && JSON.stringify(old.page)===JSON.stringify(current.page),'concurrent_oracle_mismatch');
    await verifyAuthorizationDuringRefresh(journal);
}

async function verifyWriteRefreshes() {
    const base=await start('base','ft_ledger_gateway_base_test');
    const journal=await start('journal','ft_ledger_gateway_test');
    for (const ctx of [base,journal]) { await prepare(ctx); await refresh(ctx,'initial',false); }
    for (const [i,step] of ['add','edit','delete'].entries()) {
        for (const ctx of (i===1?[journal,base]:[base,journal])) {
            await ordinaryWrite(ctx,step);
            const result=await refresh(ctx,'refresh-after-'+step,ctx===journal);
            await verifyOffline(ctx,'offline-after-'+step,result);
            if (ctx === journal) await verifyAgainstCompleteSnapshot(ctx,step,result);
        }
    }
    const beforeUnknown=usage(journal);
    await run(journal,['account','create','--name','Synthetic unknown write','--type','cash','--currency','CNY'],'unsupported-write');
    await refresh(journal,'full-after-unsupported-write',false);
    data.journalAllocated = {afterOrdinaryWrites:beforeUnknown,afterUnknown:usage(journal)};
    await restoredVersionAndRevocation(journal);
}

try {
    if (permissionRecheck) {
        data.backend = 'One sealed Ktor installDist and one PostgreSQL 56 workspace';
        data.sample = 'One installed ft, real 403 and delayed authentication recheck with observed SQLite contention';
        await verifyAuthorizationRecheck();
    } else if (previousInstall) {
        data.backend = 'One sealed Ktor installDist and one PostgreSQL 56 workspace';
        data.sample = 'One identical synthetic posted ledger; previous and current installed packages, delayed real GET and access races';
        await verifyConcurrentRefresh();
    } else {
        await verifyWriteRefreshes();
    }
    data.complete=true;
    save();
} catch (error) {
    data.error=error.message.slice(0,250);
    save();
    process.exitCode=1;
} finally {
    for (const proxy of proxies) proxy.close();
    for (const backend of backendChildren) if (backend.exitCode===null&&backend.signalCode===null) backend.kill('SIGTERM');
}
