import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { execFile, execFileSync, spawn } from 'node:child_process';
import { createServer, request } from 'node:http';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { DatabaseSync } from 'node:sqlite';
import { gunzipSync, gzipSync } from 'node:zlib';

import { ordinaryLedgerCsv } from '../cli-fixture.mjs';
import { nodeChildOf } from './snapshot-probe-node-pid.mjs';
import { measureSnapshotAction, snapshotStorage, snapshotStorageCsv } from './postgres-snapshot-cost.mjs';

const installed = resolve(process.argv[2]);
const output = resolve(process.argv[3]);
const root = mkdtempSync(join(tmpdir(), 'ft-generation-probe-'));
const cli = join(installed, 'node_modules/.bin/ft');
const { openStore } = await import(pathToFileURL(join(installed, 'node_modules/finance-tracker-cli/lib/host.mjs')));
const executable = resolve('compose/backend/build/install/backend/bin/backend');
const baseUrl = new URL(process.env.FT_TEST_POSTGRES_URL);
assert.equal(baseUrl.hostname, '127.0.0.1');
assert.equal(baseUrl.pathname, '/ft_snapshot_baseline_test');
const key = randomBytes(32).toString('base64');
const syntheticPassword = randomBytes(24).toString('base64');
const backendChildren = [];
const proxies = [];
const sha = text => createHash('sha256').update(text).digest('hex');
const routes = new Map([
    ['/api/v1/auth/session','session'], ['/api/v1/ledger/version','version'],
    ['/api/v1/ledger/changes','changes'], ['/api/v1/ledger/snapshot/pages','snapshotPage'],
    ['/api/v1/ledger/snapshot','snapshot'], ['/api/v1/ledger/snapshot/generation-probe','probe'],
]);
const data = { node: process.version, rows: 512, cases: [], storage: [] };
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
        const sqlError=String(failure.stderr ?? '').split('\n').find(line=>line.includes('ERROR:'));
        if (sqlError) console.error(sqlError.replace(/postgres(?:ql)?:\/\/[^@\s]+@/g,'postgresql://[redacted]@'));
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
    const barrier = join(work,'group-barrier');
    mkdirSync(barrier,{mode:0o700});
    const backend = spawn(executable,[],{env:{...process.env,FT_DATABASE_URL:url.href,PORT:String(number),
        FT_HOST:'127.0.0.1',FT_WEB_ORIGIN:'http://127.0.0.1:5173',
        FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1',
        FT_DIAGNOSTIC_SNAPSHOT_GENERATION:label==='candidate' ? '1' : '',FT_DIAGNOSTIC_SNAPSHOT_BARRIER_DIR:barrier},stdio:['ignore','pipe','pipe']});
    let startupLog = '';
    const log = chunk => { startupLog = (startupLog + chunk.toString('utf8')).slice(-6000); };
    backend.stdout.on('data',log);
    backend.stderr.on('data',log);
    backendChildren.push(backend);
    let healthy = false;
    for (let i=0; i<120; i++) {
        healthy = (await fetch(origin+'/health',{signal:AbortSignal.timeout(1000)}).catch(()=>null))?.ok;
        if (healthy||backend.exitCode!==null) break;
        await sleep(125);
    }
    if (!healthy) {
        const sanitized = startupLog.replace(/postgres(?:ql)?:\/\/[^@\s]+@/g,'postgresql://[redacted]@');
        console.error(sanitized);
        throw new Error(label+':backend_health:'+(backend.exitCode ?? 'running'));
    }
    const context = { label, url: url.href, state:join(work,'client'), work, barrier, origin, backend, network:{observations:[],offline:false} };
    const proxy = createServer((incoming, outgoing) => {
        if (context.network.offline) { incoming.socket.destroy(); return; }
        const actual = new URL(incoming.url,origin);
        const route = routes.get(actual.pathname) ?? 'other';
        const probeBody = route === 'probe' && actual.searchParams.has('generation');
        const started = performance.now();
        const headers = {...incoming.headers};
        const held = probeBody && context.network.hold;
        if (held) {
            held.authorization=headers.authorization;
            headers[held.groups===1?'X-FT-Probe-Hold-First-Group':'X-FT-Probe-Hold-After-Two-Groups']='1';
        }
        const forward = paused => request(new URL(incoming.url,origin),{method:incoming.method,headers}, response=>{
            if (context.network.fault==='typed' && route==='probe') {
                const parts = [];
                response.on('data', chunk=>parts.push(chunk));
                response.on('end', ()=>{
                    const payload = Buffer.concat(parts);
                    const raw = Buffer.from('[{}]');
                    const digest = createHash('sha256').update(raw).digest();
                    let modified;
                    if (probeBody) {
                        // This control is outside resource windows. Retain every other original frame.
                        const frames = [];
                        for (let offset=0; offset<payload.length;) {
                            const section = payload.readInt32BE(offset);
                            if (section===-1) { frames.push(payload.subarray(offset)); break; }
                            const end = offset+48+payload.readInt32BE(offset+12);
                            if (section===1) {
                                const compressed = gzipSync(raw);
                                const head = Buffer.alloc(48);
                                head.writeInt32BE(section,0);
                                head.writeInt32BE(0,4);
                                head.writeInt32BE(raw.length,8);
                                head.writeInt32BE(compressed.length,12);
                                digest.copy(head,16);
                                frames.push(head,compressed);
                            } else frames.push(payload.subarray(offset,end));
                            offset=end;
                        }
                        modified=Buffer.concat(frames);
                        context.network.fault=null;
                    } else {
                        const text=response.headers['content-encoding']==='gzip'?gunzipSync(payload):payload;
                        const manifest=JSON.parse(text);
                        assert.equal(manifest.sections[1].name,'account_aliases');
                        assert.equal(manifest.sections[1].rows,0);
                        Object.assign(manifest.sections[1],{rows:1,bytes:raw.length,sha256:digest.toString('hex')});
                        modified=Buffer.from(JSON.stringify(manifest));
                    }
                    const headers={...response.headers,'content-length':modified.length};
                    delete headers['content-encoding'];
                    delete headers['transfer-encoding'];
                    outgoing.writeHead(response.statusCode,headers);
                    outgoing.end(modified);
                });
                return;
            }
            outgoing.writeHead(response.statusCode,response.headers);
            let bytes=0;
            const manifestParts=[];
            response.on('data',chunk=>{
                bytes+=chunk.length;
                if (route==='probe' && !probeBody && bytes<=16384) manifestParts.push(chunk);
                if (held) {
                    held.delivered=bytes;
                    if (!held.completeHeldGroups) {
                        held.prefix.push(chunk);
                        const prefix=Buffer.concat(held.prefix);
                        let offset=0;
                        for (let count=0; count<held.groups*8 && prefix.length-offset>=48; count++) {
                            offset+=48+prefix.readInt32BE(offset+12);
                            if (count===held.groups*8-1 && offset<=prefix.length) held.completeHeldGroups=true;
                        }
                    }
                }
            });
            if (held) {
                response.on('aborted',()=>{ held.upstreamAborted=true; outgoing.destroy(); });
                response.on('end',()=>{ held.upstreamEnded=true; });
            }
            response.on('end',()=>{
                let manifest;
                if (manifestParts.length && response.statusCode===200) {
                    const wire=Buffer.concat(manifestParts);
                    const text=response.headers['content-encoding']==='gzip'?gunzipSync(wire):wire;
                    const decoded=JSON.parse(text);
                    manifest=decoded.sections.map(({name,rows,bytes,blocks})=>({name,rows,bytes,blocks}));
                }
                context.network.observations.push({route,probeBody,status:response.statusCode,wireBytes:bytes,readThroughMs:performance.now()-started,
                    ...(route==='probe' ? {ready: response.headers['x-ft-probe-ready'] ?? null, reuse: actual.searchParams.get('reuse'), manifest} : {})});
                paused?.finish(response.statusCode);
            });
            if (probeBody && context.network.fault) {
                const fault = context.network.fault;
                context.network.fault = null;
                let edited = false;
                response.on('data',chunk=>{
                    if (!edited && chunk.length) {
                        edited = true;
                        if (fault === 'drop') { outgoing.destroy(); response.destroy(); return; }
                        chunk[0] ^= 0x80;
                    }
                    outgoing.write(chunk);
                });
                response.once('end',()=>outgoing.end());
            } else response.pipe(outgoing);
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
    const env = {...process.env,FT_CLI_SERVER:ctx.server,FT_CLI_STATE_DIR:ctx.state,FT_CLI_STORAGE_KEY:key,FT_DIAGNOSTIC_SNAPSHOT_GENERATION:ctx.mode ?? ctx.label};
    if (trace !== null) env.FT_DIAGNOSTIC_CASH_PHASES = trace;
    let sqlitePeakBytes = 0;
    const sampleSqlite = () => {
        const main = join(ctx.state,'client.sqlite');
        const allocated = ['', '-wal', '-shm', '-journal'].reduce((sum,suffix) => {
            try { return sum+statSync(main+suffix).size; }
            catch (error) { if (error.code==='ENOENT') return sum; throw error; }
        },0);
        sqlitePeakBytes=Math.max(sqlitePeakBytes,allocated);
    };
    sampleSqlite();
    const sampler=setInterval(sampleSqlite,20);
    const killed = ctx.network.hold?.mode==='kill';
    const result = await new Promise((resolve,reject)=>{
        const child=execFile('/usr/bin/time',['-f','%M','-o',measurementFile,ctx.cli ?? cli,...args,'--json'],
            {env,timeout:90000,maxBuffer:2*1024*1024},(error,stdout)=>{
                if (killed && (error?.signal==='SIGKILL' || error?.code===137)) { resolve({interrupted:true}); return; }
                let value;
                try { value=JSON.parse(stdout); } catch { reject(new Error(label+':nonjson_output')); return; }
                const code=value.error?.code;
                if (error && !(allowed?.(value))) { reject(new Error(label+':'+(code??'process_failure'))); return; }
                resolve(value);
            });
        if (killed) ctx.network.hold.child=child.pid;
        child.stdin.end(input);
    }).finally(()=>clearInterval(sampler));
    const ended=performance.now();
    sampleSqlite();
    const ms=ended-started;
    if (result.interrupted) return {result,sample:{label,arm:ctx.label,ms,started,ended,sqlitePeakBytes}};
    const rssKiB=Number(readFileSync(measurementFile,'utf8').trim().split('\n').at(-1));
    fail(Number.isFinite(rssKiB)&&rssKiB>0,label+':rss');
    return {result,sample:{label,arm:ctx.label,ms,started,ended,sqlitePeakBytes,rssBytes:rssKiB*1024,requests:ctx.network.observations.slice()}};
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
        return { format:manifest.format,seq:manifest.ledgerSeq,canonicalSnapshot:sha(snapshotText),
            cashTransactions:doc.ledger.snapshot.facts.cash_transactions.length,
            bindings:doc.ledger.snapshot.facts.cash_source_bindings.length,
            digestCount:manifest.sections?.filter(row=>row.name!=='binding_index').length??null,
            sqliteBytes:statSync(dbPath).size,walBytes:existsSync(dbPath+'-wal')?statSync(dbPath+'-wal').size:0,
            allocatedRows:sizes.rows,logicalCiphertextBytes:sizes.bytes,
        };
    });
}
async function ordinaryWrite(ctx,step) {
    async function measuredWrite(args, label) {
        const before = sql(ctx, ['-c', 'SELECT pg_current_wal_insert_lsn()::text']);
        const {sample} = await run(ctx,args,label);
        ctx.lastWriteMs = sample.ms;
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

const defaultArgs = ['cash','list','--limit','20'];
const workArgs = ctx => ['--workspace',ctx.workspace];

function copyReader(ctx,label) {
    const home = mkdtempSync(join(ctx.work, label+'-'));
    for (const suffix of ['-wal','-journal'])
        assert.equal(existsSync(join(ctx.state,'client.sqlite'+suffix)), false, 'A closed authentication cache is required');
    copyFileSync(join(ctx.state,'client.sqlite'),join(home,'client.sqlite'));
    return {...ctx,state:home};
}

async function checkpoint(ctx,label) {
    data.storage.push({arm:ctx.label, checkpoint:label, storage:await snapshotStorage(ctx.url,ctx.workspace)});
    save();
}

async function prepareImport(ctx) {
    const email = 'snapshot-'+ctx.label+'@example.invalid';
    await run(ctx,['auth','register','--email',email,'--password-stdin'],'registration',syntheticPassword);
    ctx.workspace = (await run(ctx,['workspace','create','--name','Synthetic ledger generation'],'workspace')).result.active_workspace_id;
    const path = join(ctx.work,'ordinary.csv');
    const [,csv] = ordinaryLedgerCsv();
    writeFileSync(path,csv.replace('共3000笔记录',`共${data.rows}笔记录`).split(/\r?\n/).slice(0,data.rows+7).join('\n')+'\n');
    const batch = (await run(ctx,['import','prepare',path,...workArgs(ctx)],'actual-prepare')).result;
    assert.equal(batch.files[0].status,'parsed');
    const {result: created} = await run(ctx,['import','account','create',batch.batch_id,'--revision',String(batch.revision),
        '--name','Synthetic control settlement','--type','cash','--currency','CNY',...workArgs(ctx)],'actual-import-account');
    ctx.account = created.account.account_id;
    const choices = join(ctx.work,'choices.json');
    writeFileSync(choices,JSON.stringify({expected_session_revision:Number(batch.revision),previous_plan_id:null,
        account_selections:batch.source_accounts.map(group=>({source_account_ref:group.source_account_ref,
            account_id:ctx.account,expected_account_revision:Number(created.account.account_revision)})),
        row_choices:[], relation_choices:[], entry_choices:[]}));
    const review = (await run(ctx,['import','review',batch.batch_id,'--choices',choices,...workArgs(ctx)],'actual-review')).result;
    assert.equal(review.can_commit,true);
    const reader = {...ctx,mode:ctx.label,state:mkdtempSync(join(ctx.work,'reader-'))};
    await run(reader,['auth','login','--email',email,'--password-stdin'],'fresh-reader-login',syntheticPassword);
    await run(reader,['workspace','use',ctx.workspace],'select-reader-workspace');
    state(reader,(store,slot)=>assert.equal(store.readLedgerManifest(slot),null,'Cold reader already has a snapshot'));
    return {reader, confirm:['import','confirm',batch.batch_id,'--review',String(review.review_revision),...workArgs(ctx)]};
}

async function refresh(ctx,label,{ready=null,requireNetworkReuse=false}={}) {
    const traceFile = join(ctx.work,label+'.jsonl');
    const measured = await measureSnapshotAction(ctx.url,()=>run(ctx,defaultArgs,label,undefined,null,traceFile));
    const {result,sample} = measured.value;
    const facts = cacheMetrics(ctx);
    assert.equal(result.ledger_seq,facts.seq);
    assert.equal(facts.format,2);
    assert.equal(facts.digestCount,15);
    assert.equal(result.page.items.length,20);
    assert.ok(result.page.next_cursor && result.page.monthly_summaries.length);
    const probe = sample.requests.filter(item=>item.route==='probe');
    if (ctx.mode === 'candidate' || ctx.label==='candidate' && ctx.mode===undefined) {
        assert.ok(probe.length===2 && probe.every(item=>item.status===200),'Direct candidate protocol did not run');
        assert.equal(probe[0].ready,String(ready));
        if (requireNetworkReuse) assert.ok(probe[1].reuse,'No verified prior sections were reused');
    } else if (label==='edit_changed' && ctx.mode!=='full-oracle') {
        assert.ok(sample.requests.some(item=>item.route==='changes' && item.status===200) && !probe.length,'Normal note baseline did not negotiate changes');
    } else if (!label.endsWith('_changed')) {
        assert.ok(sample.requests.some(item=>item.route==='snapshotPage') && !probe.length,'Original full-page read did not run');
    }
    const evidence = {...sample, walBytes:measured.walBytes, snapshot:facts, pageDigest:sha(JSON.stringify(result.page)),
        phases:existsSync(traceFile)?readFileSync(traceFile,'utf8').trim().split('\n').map(line=>JSON.parse(line)):[]};
    data.cases.push(evidence);
    save();
    return {result,evidence};
}

async function offline(ctx,expected,label) {
    ctx.network.offline=true;
    try {
        const reopened = await run(ctx,defaultArgs,label);
        assert.equal(reopened.result.offline,true);
        assert.deepEqual(reopened.result.page,expected.page);
        const next = await run(ctx,['cash','list','--cursor',expected.page.next_cursor,'--limit','20'],label+'-cursor');
        assert.equal(next.result.offline,true);
        assert.equal(next.result.ledger_seq,expected.ledger_seq);
        assert.ok(next.result.page.items.length);
        data.cases.push({...reopened.sample, pageDigest:sha(JSON.stringify(reopened.result.page)),next:next.sample});
        save();
    } finally { ctx.network.offline=false; }
}

function stagedSize(ctx) {
    const db=new DatabaseSync(join(ctx.state,'client.sqlite'),{readOnly:true});
    try {
        return db.prepare("SELECT count(*) AS rows,coalesce(sum(length(wrapped_key)+length(payload)),0) AS bytes FROM client_state WHERE slot LIKE '%.snapshot.probe.%'").get();
    } finally { db.close(); }
}

async function waitFor(predicate,label) {
    for (let i=0; i<300; i++) {
        if (predicate()) return;
        await sleep(20);
    }
    throw new Error(label);
}

async function interruptedControls(ctx,reader,previous,groups=2) {
    const stageBefore=stagedSize(reader);
    for (const mode of ['kill','revoke']) {
        for (const file of ['arrived','release']) rmSync(join(ctx.barrier,file),{force:true});
        const hold={mode,groups,delivered:0,prefix:[]};
        ctx.network.hold=hold;
        const pending=run(reader,defaultArgs,'candidate-'+mode,undefined,
            value=>mode==='revoke' && ['authentication_required','workspace_forbidden'].includes(value.error?.code));
        // Install an immediate handler while the fixture waits at the server barrier.
        pending.catch(()=>{});
        try {
            await waitFor(()=>existsSync(join(ctx.barrier,'arrived')) && hold.completeHeldGroups,'Expected a complete committed body prefix before the test barrier');
            if (mode==='kill') {
                await waitFor(()=>stagedSize(reader).bytes>stageBefore.bytes,'No detached ciphertext staged before kill');
                const staging=stagedSize(reader);
                process.kill(nodeChildOf(hold.child),'SIGKILL');
                assert.equal((await pending).result.interrupted,true);
                assert.equal(cacheMetrics(reader).canonicalSnapshot,previous.canonicalSnapshot);
                const residual=stagedSize(reader);
                data.cases.push({label:'candidate-kill-before-publish',retainedPrevious:true,stageBefore,staging,residual});
            } else {
                const before=hold.delivered;
                const response=await fetch(ctx.origin+'/api/v1/auth/logout',{method:'POST',
                    headers:{Authorization:hold.authorization},signal:AbortSignal.timeout(4000)});
                assert.equal(response.status,200);
                await response.arrayBuffer();
                writeFileSync(join(ctx.barrier,'release'),'');
                const rejected=await pending;
                assert.ok(['authentication_required','workspace_forbidden'].includes(rejected.result.error?.code));
                assert.equal(hold.delivered,before,'Server sent more snapshot bytes after explicit revocation');
                assert.ok(hold.upstreamAborted || hold.upstreamEnded);
                data.cases.push({label:'candidate-lost-permission-between-groups',deliveredBeforeRevoke:before,
                    deliveredAfterRevoke:0,rejection:rejected.result.error.code,stagingAfterRevoke:stagedSize(reader)});
            }
            save();
        } finally {
            ctx.network.hold=null;
            writeFileSync(join(ctx.barrier,'release'),'');
            await pending.catch(()=>{});
        }
        await sleep(100);
    }
}

try {
    const interruptionOnly=process.env.SNAPSHOT_PROBE_INTERRUPTION_ONLY==='1';
    const arms = interruptionOnly || process.env.SNAPSHOT_PROBE_FAULTS_ONLY==='1' ? ['candidate'] : ['baseline','candidate'];
    for (const arm of arms) {
        const ctx = await start(arm,'ft_snapshot_'+arm+'_test');
        ctx.mode='baseline';
        if (arm==='candidate')
            sql(ctx,['-f','compose/client-operations/perf/diagnosis/snapshot-generation-probe.sql']);
        const {reader,confirm} = await prepareImport(ctx);
        if (interruptionOnly) {
            const imported=await run(ctx,confirm,'fault-fixture-confirm');
            assert.equal(imported.result.receipt?.summary?.created_posted,data.rows);
            // Construct the old authoritative cache through the original full protocol.
            // Its descriptors lack probe SHA metadata, so the next version downloads all sections.
            reader.mode='full-oracle';
            await run(reader,defaultArgs,'fault-fixture-old-authority');
            const previous=cacheMetrics(reader);
            assert.equal(previous.cashTransactions,data.rows);
            await ordinaryWrite(ctx,'add');
            reader.mode='candidate';
            await interruptedControls(ctx,reader,previous,1);
            break;
        }
        const readyReader=copyReader(reader,'ready');
        const control=copyReader(reader,'original');
        control.mode='full-oracle';
        await checkpoint(ctx,'before_import');
        const imported = await measureSnapshotAction(ctx.url,()=>run(ctx,confirm,'actual-confirm'));
        assert.equal(imported.value.result.receipt?.summary?.created_posted,data.rows);
        const cold = await refresh(reader,'cold',{ready:false});
        const rows = cold.evidence.snapshot;
        assert.equal(rows.cashTransactions,data.rows);
        assert.equal(rows.bindings,data.rows*3);
        data.cases.push({...imported.value.sample,walBytes:imported.walBytes,
            writeStartToCashFirstMs:cold.evidence.ended-imported.value.sample.started});
        await checkpoint(ctx,'after_cold');
        await offline(reader,cold.result,'cold-offline');
        if (arm==='candidate') {
            const ready = await refresh(readyReader,'already-ready',{ready:true});
            const old = await refresh(control,'same-workspace-original');
            assert.deepEqual(ready.result.page,cold.result.page);
            assert.deepEqual(old.result.page,cold.result.page);
            assert.equal(old.evidence.snapshot.canonicalSnapshot,cold.evidence.snapshot.canonicalSnapshot);
        }
        for (const operation of ['add','edit','delete']) {
            await ordinaryWrite(ctx,operation);
            await checkpoint(ctx,operation+'_after_write');
            const refreshed = await refresh(reader,operation+'_changed',{ready:false,requireNetworkReuse:arm==='candidate'});
            await checkpoint(ctx,operation+'_after_read');
            if (operation==='edit') {
                await offline(reader,refreshed.result,'note-offline');
                if (arm==='candidate') {
                    const old = await refresh(copyReader(control,'note-original'),'note-same-workspace-original');
                    assert.deepEqual(old.result.page,refreshed.result.page);
                    assert.equal(old.evidence.snapshot.canonicalSnapshot,refreshed.evidence.snapshot.canonicalSnapshot);
                }
            }
        }
        if (arm==='candidate') {
            const cleaned = await measureSnapshotAction(ctx.url,async()=>sql(ctx,['-c',`
                DELETE FROM ft_snapshot_probe.workspace_generations WHERE workspace_id = '${ctx.workspace}'
                    AND ledger_seq::bigint < (SELECT ledger_seq FROM public.workspaces WHERE id = '${ctx.workspace}');
                DELETE FROM ft_snapshot_probe.section_blocks b WHERE workspace_id = '${ctx.workspace}'
                    AND NOT EXISTS (SELECT 1 FROM ft_snapshot_probe.generation_sections r
                      WHERE r.workspace_id = b.workspace_id AND r.digest = b.digest);
            `]));
            data.cases.push({label:'candidate-remove-old-generations',walBytes:cleaned.walBytes,elapsedMs:cleaned.elapsedMs});
            await checkpoint(ctx,'after_cleanup');
            const previous = cacheMetrics(reader);
            await ordinaryWrite(ctx,'add');
            if (process.env.SNAPSHOT_PROBE_SKIP_WIRE_FAULTS!=='1') {
                for (const fault of ['drop','corrupt','typed']) {
                    ctx.network.fault=fault;
                    const rejected = await run(reader,defaultArgs,'candidate-'+fault,undefined,
                        value=>value.error?.code==='protocol_error');
                    assert.equal(rejected.result.error?.code,'protocol_error');
                    assert.equal(cacheMetrics(reader).canonicalSnapshot,previous.canonicalSnapshot);
                    data.cases.push({...rejected.sample, retainedPrevious:true});
                }
            }
            await interruptedControls(ctx,reader,previous);
        }
        save();
        const exit=once(ctx.backend,'exit');
        ctx.backend.kill();
        await exit;
    }
} finally {
    save();
    writeFileSync(output+'.csv',snapshotStorageCsv(data.storage));
    for (const proxy of proxies) { proxy.closeAllConnections(); await new Promise(resolve=>proxy.close(resolve)); }
    for (const backend of backendChildren) if (backend.exitCode===null && backend.signalCode===null) backend.kill();
}
