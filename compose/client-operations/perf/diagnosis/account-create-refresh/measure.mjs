import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { createServer, request } from 'node:http';
import { createServer as createTlsServer } from 'node:https';
import { DatabaseSync } from 'node:sqlite';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';

const [baseServer, candidateServer, basePath, candidatePath, tracedBasePath, tracedCandidatePath, seed] = process.argv.slice(2);
const installations = [basePath, candidatePath, tracedBasePath, tracedCandidatePath].map(resolvePath => ({
    cli: join(resolve(resolvePath), 'node_modules/.bin/ft'),
    module: pathToFileURL(join(resolve(resolvePath), 'node_modules/finance-tracker-cli/lib/host.mjs')),
}));
const {openStore} = await import(installations[1].module);
const work = mkdtempSync(join(tmpdir(), 'ft-account-refresh-'));
const template = 'ft_ledger_gateway_test';
const admin = new URL(process.env.FT_PERF_PG_ADMIN_URL);
assert.equal(admin.hostname, '127.0.0.1');
assert.equal(admin.pathname, '/postgres');
const reuse = process.env.FT_ACCOUNT_REUSE === '1';
const denialOnly = process.env.FT_ACCOUNT_DENIAL_ONLY === '1';
const missingId = '9007199254740003';
const handoffDir = process.env.FT_ACCOUNT_REFRESH_HANDOFF;
const handoff = handoffDir ? JSON.parse(readFileSync(join(handoffDir,'seed.json'),'utf8')) : null;
const key = (handoff ? Buffer.alloc(32, 23) : randomBytes(32)).toString('base64');
const hash = value => createHash('sha256').update(value).digest('hex');
const password = randomBytes(21).toString('base64');
const defaultArgs = ['cash', 'list', '--limit', '20'];
const marker = 'Synthetic refresh marker';
const evidence = { node: process.version, cases: [] };
const observed = [];
let authority, disabled = false, offline = false, revokeAccess, counter = 0;

function save() {
    writeFileSync('account-refresh.json', JSON.stringify(evidence, null, 2) + '\n');
}
function url(database) {
    assert.match(database, /^[a-z0-9_]+_test$/);
    const uri = new URL(admin);
    uri.pathname = '/' + database;
    return uri.href;
}
function sql(database, ...args) {
    return execFileSync('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', database === 'postgres' ? admin.href : url(database), ...args],
        {encoding:'utf8', stdio:['ignore','pipe','pipe']}).trim();
}
async function listening(server, port = 0) {
    server.listen(port, '127.0.0.1');
    await once(server, 'listening');
    return server.address().port;
}
const forwardHttp = (incoming, outgoing) => {
    if (offline || authority == null) {
        incoming.socket.destroy();
        return;
    }
    const target = new URL(incoming.url, authority);
    const route = target.pathname;
    if (revokeAccess && route === '/api/v1/ledger/changes') {
        revokeAccess();
        revokeAccess = null;
    }
    if (disabled && route === '/api/v1/ledger/version') target.searchParams.delete('changes');
    const start = performance.now();
    const forward = request(target, {method: incoming.method, headers: incoming.headers, agent:false}, response => {
        outgoing.writeHead(response.statusCode, response.headers);
        let bytes = 0;
        response.on('data', chunk => { bytes += chunk.length; });
        response.on('end', () => observed.push({method:incoming.method, route, status:response.statusCode,
            bytes, ms:performance.now()-start}));
        response.pipe(outgoing);
    });
    forward.on('error', () => outgoing.destroy());
    incoming.pipe(forward);
};
const proxy = handoff ? createTlsServer({key:readFileSync(join(handoffDir,'loopback-key.pem')),
    cert:readFileSync(join(handoffDir,'loopback-cert.pem'))},forwardHttp) : createServer(forwardHttp);
const origin = (handoff ? 'https' : 'http') + '://127.0.0.1:' + await listening(proxy, handoff?.port);

async function usingServer(executable, database, label, action) {
    const reservation = createServer();
    const port = await listening(reservation);
    await new Promise(done => reservation.close(done));
    authority = 'http://127.0.0.1:' + port;
    const logfile = join(process.cwd(), label + '-backend.log');
    const {openSync, closeSync} = await import('node:fs');
    const log = openSync(logfile, 'w');
    const child = spawn(executable, [], {env:{...process.env, FT_DATABASE_URL:url(database), FT_HOST:'127.0.0.1',
        FT_WEB_ORIGIN:'http://127.0.0.1:5173', PORT:String(port), FT_IMPORT_STAGING_BACKEND:'memory',
        FT_IMPORT_STAGING_ALLOW_MEMORY:'1', FT_SENTRY_DSN:''}, stdio:['ignore',log,log]});
    closeSync(log);
    const stopped = once(child, 'exit');
    try {
        for (let tries=0; ; tries++) {
            const response = await fetch(authority+'/health',{signal:AbortSignal.timeout(1000)}).catch(()=>null);
            if (response?.ok) break;
            assert.equal(child.exitCode, null, label + ': startup');
            assert.ok(tries < 120, label + ': health');
            await delay(100);
        }
        return await action();
    } finally {
        authority = null;
        child.kill('SIGTERM');
        await stopped;
    }
}
async function ft(installation, state, args, input, trace = undefined, expectedFailure = undefined) {
    observed.length = 0;
    const time = join(work, 'time-' + (++counter));
    const env = {...process.env, FT_CLI_SERVER:origin, FT_CLI_STATE_DIR:state, FT_CLI_STORAGE_KEY:key};
    delete env.FT_DIAGNOSTIC_CASH_PHASES;
    if (handoff) env.NODE_EXTRA_CA_CERTS = join(handoffDir,'loopback-cert.pem');
    if (trace) env.FT_DIAGNOSTIC_CASH_PHASES=trace;
    const began = performance.now();
    const child = spawn('/usr/bin/time', ['-f','%M','-o',time,installation.cli,...args,'--json'],
        {env,stdio:['pipe','pipe','inherit']});
    const done = once(child, 'close');
    child.stdin.end(input);
    const bytes = Buffer.concat(await Array.fromAsync(child.stdout));
    const exitCode = (await done)[0];
    const command = args.slice(0,2).join(' ');
    let value;
    try { value=JSON.parse(bytes); }
    catch { throw new Error(command + ': no JSON output (exit ' + exitCode + ')'); }
    if (expectedFailure) {
        assert.notEqual(exitCode, 0, command);
        assert.equal(value.error?.code, expectedFailure, command);
    } else assert.equal(exitCode,0,command+': '+(value.error?.code??'unexpected exit'));
    return {value, ms:performance.now()-began,
        rssBytes:1024*Number(readFileSync(time,'utf8').trim()), requests:observed.slice()};
}
function cache(state, workspace, includeSections = true) {
    process.env.FT_CLI_STATE_DIR = state;
    process.env.FT_CLI_STORAGE_KEY = key;
    const store = openStore(origin, false);
    assert.ok(!store.error);
    try {
        const binding = JSON.parse(store.read('session'));
        const slot = store.workspaceSlot(binding.token,binding.session.user.email,workspace);
        const manifest = store.readLedgerManifest(slot);
        assert.ok(manifest);
        store.verifyLedgerSnapshot(slot,manifest);
        const text = store.readLedgerSnapshot(slot,manifest);
        const env = JSON.parse(text);
        const marker = '"ledger":{"snapshot":';
        const snapshot = text.slice(text.indexOf(marker)+marker.length,text.lastIndexOf(',"synced_at":'));
        assert.deepEqual(JSON.parse(snapshot),env.ledger.snapshot);
        return {seq:manifest.ledgerSeq,format:manifest.format,epoch:manifest.epoch,
            fullSha:hash(snapshot), sqliteBytes:statSync(join(state,'client.sqlite')).size,
            sections:includeSections ? manifest.sections?.map(s=>({name:s.name,bytes:s.bytes,
                sha:hash(store.readLedgerSection(slot,manifest,s.name)),generation:s.generation})) : undefined};
    } finally { store.close(false); }
}
function journalSizes(database) {
    return JSON.parse(sql(database,'-c',`
        SELECT json_object_agg(name,json_build_object('heap',pg_relation_size(name::regclass),
            'index',pg_indexes_size(name::regclass),'total',pg_total_relation_size(name::regclass)))
        FROM unnest(ARRAY['ledger_change_heads','ledger_change_versions','ledger_change_keys']) name
    `));
}
const initial = join(work,'initial');
mkdirSync(initial,{mode:0o700});
let workspace;
try {
    if (handoff) {
        workspace = handoff.workspace;
        copyFileSync(join(handoffDir,'client.sqlite'),join(initial,'client.sqlite'));
        const existing = cache(initial,workspace);
        assert.equal(existing.format,2);
        assert.equal(existing.seq,'2');
        assert.equal(existing.sections.length,16);
        evidence.seed={authority:existing, kind:'committed-original-19-files'};
    } else {
        sql('postgres','-c','CREATE DATABASE ' + template);
        await usingServer(candidateServer,template,'seed',async()=>{
            await ft(installations[1],initial,['auth','register','--email','account-refresh@example.invalid','--password-stdin'],password+'\n');
            workspace = (await ft(installations[1],initial,['workspace','create','--name','Synthetic Ledger'])).value.active_workspace_id;
            const account = await ft(installations[1],initial,['account','create','--name','Synthetic wallet',
                '--type','cash','--currency','CNY','--workspace',workspace]);
            sql(template,'-v','workspace_id='+workspace,'-v','account_id='+account.value.account.account_id,'-f',resolve(seed));
            if (reuse) sql(template,'-v','workspace_id='+workspace,'-v','missing_id='+missingId,
                '-f',new URL('./reuse-funding.sql',import.meta.url).pathname);
            if (reuse && !denialOnly) {
                evidence.coldProof = [];
                for (const [name,index] of [['base1',0],['candidate1',1],['candidate2',1],['base2',0]]) {
                    const state=join(work,'proof-'+name);
                    mkdirSync(state,{mode:0o700});
                    copyFileSync(join(initial,'client.sqlite'),join(state,'client.sqlite'));
                    const cold=await ft(installations[index],state,[...defaultArgs,'--workspace',workspace]);
                    evidence.coldProof.push({name,ms:cold.ms,rssBytes:cold.rssBytes,page:hash(JSON.stringify(cold.value.page))});
                }
                assert.equal(new Set(evidence.coldProof.map(sample=>sample.page)).size,1);
                save();
            }
            const first = await ft(installations[1],initial,[...defaultArgs,'--workspace',workspace],undefined,
                reuse ? join(process.cwd(),'candidate-seed-phases.jsonl') : undefined);
            assert.ok(first.requests.some(item => item.route.endsWith('/snapshot/pages')));
            assert.equal(first.value.ledger_seq,'2');
            assert.equal(first.value.page.items.length,20);
            evidence.seed = { first:{ms:first.ms,rssBytes:first.rssBytes,requests:first.requests}, authority:cache(initial,workspace) };
            assert.equal(evidence.seed.authority.format,2);
            assert.equal(evidence.seed.authority.sections.length,16);
        });
    }
    let reference;
    const uninstrumented = [['base1',0],['candidate1',1],['candidate2',1],['base2',0]];
    const arms = denialOnly ? [] : handoff && !reuse ? uninstrumented :
        uninstrumented.concat([['base-phases',2],['candidate-phases',3]],
            handoff ? [] : [['unnegotiated',1]]);
    for (const arm of arms) {
        const [name,index] = arm;
        const isCandidate = index%2===1;
        const database = 'ft_acct_' + name.replaceAll('-','_') + '_test';
        sql('postgres','-c',`CREATE DATABASE ${database} TEMPLATE ${template}`);
        const state=join(work,name);
        mkdirSync(state,{mode:0o700});
        copyFileSync(join(initial,'client.sqlite'),join(state,'client.sqlite'));
        await usingServer(isCandidate?candidateServer:baseServer,database,name,async()=>{
            const old=cache(state,workspace);
            assert.equal(old.fullSha,evidence.seed.authority.fullSha);
            const startSizes=journalSizes(database);
            const start=sql(database,'-c','SELECT pg_current_wal_insert_lsn()');
            assert.match(start,/^[0-9A-F]+\/[0-9A-F]+$/);
            const changed=await ft(installations[index],state,['account','create','--name',marker,'--type','cash','--currency','CNY','--workspace',workspace]);
            const wal=Number(sql(database,'-c',`SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'${start}'::pg_lsn)`));
            assert.equal(changed.value.receipt.committed,true);
            assert.equal(changed.value.account.name,marker);
            assert.equal(changed.requests.filter(item=>item.method==='POST').length,1);
            const endSizes=journalSizes(database);
            const trace=name.endsWith('-phases') ? join(process.cwd(),name+'.jsonl') : undefined;
            disabled=name==='unnegotiated';
            const refresh=await ft(installations[index],state,[...defaultArgs,'--workspace',workspace],undefined,trace);
            disabled=false;
            const routes=refresh.requests.map(item=>item.route);
            const incremental=(isCandidate || reuse) && name!=='unnegotiated';
            if(incremental) assert.deepEqual(routes,['/api/v1/auth/session','/api/v1/ledger/version','/api/v1/ledger/changes']);
            else {
                assert.ok(routes.some(route=>route.endsWith('/snapshot/pages')));
                assert.ok(!routes.some(route=>route.endsWith('/ledger/changes')));
            }
            if (reuse && trace && isCandidate) {
                const phases = readFileSync(trace,'utf8');
                assert.match(phases, /ledger_first_account_reused/);
                assert.doesNotMatch(phases, /ledger_first_from_sections_start/);
            }
            assert.equal(refresh.value.ledger_seq,'3');
            assert.equal(refresh.value.offline,false);
            const current=cache(state,workspace);
            assert.equal(current.seq,'3');
            if(incremental) {
                assert.equal(current.epoch,old.epoch);
                for(const section of current.sections) {
                    const previous=old.sections.find(item=>item.name===section.name);
                    if(section.name==='accounts') assert.notEqual(section.generation,previous.generation);
                    else assert.deepEqual(section,previous);
                }
            }
            const page=hash(JSON.stringify(refresh.value.page));
            const sectionBytes=current.sections?.map(({name,bytes,sha})=>({name,bytes,sha}));
            const signature={page,fullSha:current.fullSha,sections:sectionBytes};
            if(reference && sectionBytes) assert.deepEqual(signature,reference);
            else if(sectionBytes) reference=signature;
            if(reference) {
                assert.equal(page,reference.page);
                assert.equal(current.fullSha,reference.fullSha);
            }
            offline=true;
            const reopened=await ft(installations[index],state,[...defaultArgs,'--workspace',workspace]);
            const fullReopen=await ft(installations[index],state,['cash','list','--start-index','0','--limit','20','--workspace',workspace]);
            offline=false;
            assert.equal(reopened.value.offline,true);
            assert.equal(fullReopen.value.offline,true);
            assert.equal(fullReopen.value.ledger_seq,'3');
            assert.equal(hash(JSON.stringify(reopened.value.page)),page);
            assert.deepEqual(reopened.requests,[]);
            assert.deepEqual(fullReopen.requests,[]);
            evidence.cases.push({ name, write:{ms:changed.ms,rssBytes:changed.rssBytes,wal,startSizes,endSizes,requests:changed.requests},
                refresh:{ms:refresh.ms,rssBytes:refresh.rssBytes,requests:refresh.requests}, signature,
                offline:{ms:reopened.ms,rssBytes:reopened.rssBytes}, cache:current, incremental });
            save();
        });
    }
    if (reuse && !handoff) {
        async function checkCase(label, action) {
            const database = 'ft_acct_' + label.replaceAll('-','_') + '_test';
            sql('postgres','-c',`CREATE DATABASE ${database} TEMPLATE ${template}`);
            const state=join(work,label);
            mkdirSync(state,{mode:0o700});
            copyFileSync(join(initial,'client.sqlite'),join(state,'client.sqlite'));
            await usingServer(candidateServer,database,label,async()=>{
                const cli=installations[1];
                const create = name => ft(cli,state,['account','create','--name',name,'--type','cash','--currency','CNY','--workspace',workspace]);
                const refresh = (step,error) => {
                    const trace = join(process.cwd(), label+'-'+step+'.jsonl');
                    return ft(cli,state,[...defaultArgs,'--workspace',workspace],undefined,trace,error)
                        .then(result => ({result, phases:error==='workspace_forbidden' && !existsSync(trace) ? '' : readFileSync(trace,'utf8')}));
                };
                const erase = slot => {
                    const db = new DatabaseSync(join(state,'client.sqlite'));
                    try { assert.ok(db.prepare("DELETE FROM client_state WHERE slot LIKE ?").run(slot).changes > 0); }
                    finally { db.close(); }
                };
                await action({cli,state,create,refresh,erase,database});
            });
        }
        if (!denialOnly) {
        await checkCase('negative-reference',async ({cli,state,create,refresh})=>{
            const funding = async () => {
                const result = await ft(cli,state,['cash','list','--hide-zero-amount','false','--business-label','bank_security_transfer','--workspace',workspace]);
                assert.equal(result.value.page.items.length,1);
                return result.value.page.items[0].transfer;
            };
            assert.equal(await funding() ?? null,null);
            for (const ordinal of [1,2]) {
                const created = await create('Unrelated account '+ordinal);
                assert.notEqual(created.value.account.account_id,missingId);
                assert.match((await refresh(ordinal)).phases,/ledger_first_account_reused/);
            }
            const created = await create('Previously missing investment display');
            assert.equal(created.value.account.account_id,missingId);
            const recomputed = await refresh(3);
            assert.match(recomputed.phases,/ledger_first_from_sections_start/);
            assert.doesNotMatch(recomputed.phases,/ledger_first_account_reused/);
            assert.equal(String((await funding()).to_account.id),missingId);
        });
        await checkCase('damaged-index',async ({create,refresh,erase})=>{
            erase('%.snapshot.binding_index.snapshot.blocks.%');
            await create('Index fallback');
            const recomputed = await refresh(1);
            assert.match(recomputed.phases,/ledger_first_from_sections_start/);
            assert.doesNotMatch(recomputed.phases,/ledger_first_account_reused/);
        });
        await checkCase('damaged-authority',async ({create,refresh,erase})=>{
            await create('Authority failure');
            erase('%.snapshot.sections.cash_transactions.snapshot.blocks.%');
            const rejected = await refresh(1,'local_state_unreadable');
            assert.doesNotMatch(rejected.phases,/ledger_first_account_reused/);
        });
        }
        await checkCase('lost-access',async ({cli,state,create,refresh,database})=>{
            await create('Forbidden refresh');
            const count = () => {
                const db = new DatabaseSync(join(state,'client.sqlite'),{readOnly:true});
                try { return db.prepare("SELECT count(*) AS count FROM client_state WHERE slot LIKE '%.snapshot.%'").get().count; }
                finally { db.close(); }
            };
            const before = count();
            assert.ok(before > 0);
            revokeAccess=()=>{
                assert.equal(sql(database,'-v','workspace_id='+workspace,'-f',new URL('./revoke-test-membership.sql',import.meta.url).pathname),'1');
            };
            const rejected = await refresh(1,'workspace_forbidden');
            assert.equal(revokeAccess,null);
            assert.ok(!Object.hasOwn(rejected.result.value,'page') && !rejected.result.value.data?.page);
            assert.ok(rejected.result.requests.some(item=>item.route==='/api/v1/ledger/changes' && item.status===403));
            assert.doesNotMatch(rejected.phases,/ledger_first_account_reused|ledger_first_from_sections_start/);
            assert.equal(count(),0);
            offline=true;
            try {
                const reopened = await ft(cli,state,defaultArgs,undefined,undefined,'offline_sync_required');
                assert.ok(!Object.hasOwn(reopened.value,'page') && !reopened.value.data?.page);
                assert.deepEqual(reopened.requests,[]);
                evidence.denial={before,after:count(),requests:rejected.result.requests,
                    error:rejected.result.value.error.code,offlineError:reopened.value.error.code};
            } finally { offline=false; }
        });
        if (!denialOnly) evidence.boundaries = ['two unrelated account creations, then previously missing transfer account',
            'damaged derived index falls back', 'authority corruption reports local_state_unreadable'];
        save();
    }
} finally {
    proxy.closeAllConnections();
    await new Promise(done=>proxy.close(done));
}
