import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { mkdtemp } from 'node:fs/promises';
import { createServer } from 'node:net';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as pause } from 'node:timers/promises';
import { ledgerReplayCheckpoints } from '../ledger-replay-checkpoints.mjs';

const [replayClassPath, production, statePath, output] = process.argv.slice(2);
const {workspace, token, postgres:alias} = JSON.parse(readFileSync(statePath,'utf8'));
assert.match(workspace,/^[a-f0-9-]{36}$/);
const admin=process.env.FT_PERF_PG_ADMIN_URL;
const names=['ft_fence_source_test','ft_fence_alias_test','ft_fence_alias_v2_test','ft_fence_alias_v3_test'];
assert.equal(new URL(alias).pathname,'/'+names[1]);
const urlFor=name=>Object.assign(new URL(admin),{pathname:'/'+name}).href;
const sql=(query,database=admin)=>execFileSync('psql',['-XqAt','-v','ON_ERROR_STOP=1','--dbname',database],
    {input:query,encoding:'utf8',timeout:4000}).trim();
const manifest=await mkdtemp(join(process.env.RUNNER_TEMP,'fence-handoff-'));
const oid=name=>sql(`SELECT oid FROM pg_database WHERE datname='${name}'`);
const epoch={};
for (const [index,version] of ['v2','v3'].entries()) {
    const clone=names[index+2];
    sql(`CREATE DATABASE ${clone} TEMPLATE ${names[1]}`);
    sql(`UPDATE workspaces SET ledger_seq=${index+2} WHERE id='${workspace}'`,urlFor(clone));
    sql(`ALTER DATABASE ${clone} SET default_transaction_read_only=on`);
    epoch[version]={oid:oid(clone),seq:String(index+2),epochHash:version};
}
const originalOid=oid(names[1]);
async function port() {
    const listener=createServer().listen(0,'127.0.0.1');
    await once(listener,'listening');
    const result=listener.address().port;
    await new Promise(done=>listener.close(done));
    return result;
}
const replayPort=await port();
const workerPort=await port();
const processes=[];
function start(file,args,port,isReplay) {
    const process=spawn(file,args,{env:{...globalThis.process.env,FT_DATABASE_URL:alias,PORT:String(port),FT_HOST:'127.0.0.1',
        FT_WEB_ORIGIN:'http://127.0.0.1:5173',FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1',
        ...(isReplay?{FT_PERF_REPLAY:'1'}:{})},stdio:['ignore','inherit','inherit']});
    processes.push({process,ended:once(process,'exit')});
    return process;
}
const server=start('java',['-cp',readFileSync(replayClassPath,'utf8').trim(),'com.finance.tracker.backend.PerformanceReplayServerKt'],replayPort,true);
for (let n=0;;n++) {
    if (await fetch('http://127.0.0.1:'+replayPort+'/health').then(r=>r.ok,()=>false)) break;
    assert.ok(n<120 && server.exitCode===null); await pause(100);
}
const worker=start(production,[],workerPort,false);
for (let n=0;;n++) {
    if (await fetch('http://127.0.0.1:'+workerPort+'/health').then(r=>r.ok,()=>false)) break;
    assert.ok(n<120 && worker.exitCode===null); await pause(100);
}
const marker={workspace,port:replayPort,originalOid,serverIdentity:sql('SELECT extract(epoch FROM pg_postmaster_start_time())::text'),...epoch};
writeFileSync(join(manifest,'checkpoint.json'),JSON.stringify(marker),{mode:0o600});
const checkpoints=ledgerReplayCheckpoints({directory:manifest,adminUrl:admin,sourceUrl:urlFor(names[0]),replayUrl:alias,isolated:true});
const proxy=createServer();
const record=(event,data={})=>appendFileSync(output,JSON.stringify({event,...data})+'\n');
let parent=originalOid;
async function switchTo(next) {
    try {
        await checkpoints.switchDatabase(next,worker,server,proxy,replayPort);
        parent=next?epoch[next].oid:originalOid;
        assert.equal(oid(names[1]),parent);
        record('switch_pass',{target:next??'original'});
        return true;
    } catch (error) {
        record('switch_failure',{target:next??'original',kind:error.code==='ERR_ASSERTION'?'assertion':'command_error',message:error.message});
        assert.equal(oid(names[1]),parent,'Failure moved the alias');
        return false;
    }
}
async function checkVersion(expected) {
    const response=await fetch('http://127.0.0.1:'+replayPort+'/api/v1/ledger/version',{headers:{Authorization:'Bearer '+token}});
    assert.equal(response.status,200);
    assert.equal(String((await response.json()).ledger_seq),expected);
    record('version',{value:expected});
}
try {
    for (let round=0;round<12;round++) {
        record('natural_round',{round});
        if (!await switchTo('v2')) break;
        await checkVersion('2');
        const before=checkpoints.startPollCount();
        await checkpoints.recordPolls('v2',before,worker);
        if (!await switchTo()) break;
        if (!await switchTo('v3')) break;
        await checkVersion('3');
        if (!await switchTo()) break;
    }
    if (parent===originalOid) {
        assert.ok(await switchTo('v2'));
        const hold=spawn('psql',['-XqAt','-v','ON_ERROR_STOP=1','--dbname',alias],{
            env:{...process.env,PGAPPNAME:'ft-fence-control'},stdio:['pipe','pipe','ignore'],
        });
        const heldExit=once(hold,'exit');
        const firstLine=once(createInterface({input:hold.stdout}),'line');
        hold.stdin.write("SELECT 'connection-ready';\n");
        assert.equal((await firstLine)[0],'connection-ready');
        try {
            await checkVersion('2');
            assert.equal(await switchTo(),false);
            await checkVersion('2');
        } finally {
            hold.stdin.end('\\q\n');
            assert.equal((await heldExit)[0],0);
        }
        assert.ok(await switchTo());
        assert.ok(await switchTo('v3'));
        await checkVersion('3');
        assert.ok(await switchTo());
        record('controlled_released_naturally');
    }
    record('report',checkpoints.report());
} finally {
    for (const {process,ended} of processes) {
        process.kill('SIGCONT');
        process.kill('SIGTERM');
        await ended;
    }
}
