import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { openSync, closeSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [baseline,candidate,privateState,fixture,memoryModule]=process.argv.slice(2);
const state=JSON.parse(readFileSync(privateState,'utf8'));
const memoryParent=process.env.FT_PERF_CGROUP_PARENT;
assert.ok(memoryParent);
const {createServiceMemory}=await import(pathToFileURL(resolve(memoryModule)));
const credential='Bearer '+state.token;
const manifest=JSON.parse(readFileSync(join(fixture,'manifest.json'),'utf8'));
const documents=manifest.files.filter(r=>r.file.endsWith('.pdf')).sort((a,b)=>Number(a.password_required)-Number(b.password_required));
assert.equal(documents.length,5);
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const cases=documents.map(r=>({name:r.file,bytes:readFileSync(join(fixture,r.file)),password:r.password_required?'synthetic-fixture-only-613':undefined}));
const secured=cases.find(r=>r.password);
const faults=[
    {name:'absent-password.pdf',bytes:secured.bytes,expected:422,code:'password_required'},
    {name:'wrong-password.pdf',bytes:secured.bytes,password:'synthetic-incorrect',expected:422,code:'password_incorrect'},
    {name:'unauthorized.pdf',bytes:secured.bytes,denied:true,expected:401},
];

function readCounters(group) {
    const path=join(memoryParent,group);
    const memory=readFileSync(join(path,'memory.stat'),'utf8');
    const cpu=readFileSync(join(path,'cpu.stat'),'utf8');
    const bytes=key=>Number(memory.match(new RegExp('^'+key+' (\\d+)$','m'))[1]);
    return {current:Number(readFileSync(join(path,'memory.current'),'utf8').trim()),
        anon:bytes('anon'),file:bytes('file'),cpuUsec:Number(cpu.match(/^usage_usec (\d+)$/m)[1])};
}

async function parse(origin,doc) {
    const id='synthetic';
    const body=new FormData();
    body.append('metadata',JSON.stringify({files:[{client_file_ref:id,password:doc.password}]}));
    body.append('file:'+id,new Blob([doc.bytes]),doc.name);
    const response=await fetch(origin+'/api/v1/cash-import/pdf/parse',{
        method:'POST',headers:{Authorization:doc.denied?'Bearer invalid':credential},body,
    });
    const bytes=Buffer.from(await response.arrayBuffer());
    const result=JSON.parse(bytes.toString());
    assert.equal(response.status,doc.expected??200,JSON.stringify({name:doc.name,status:response.status,error:result.error}));
    if (doc.code) assert.equal(result.error?.code,doc.code);
    if (response.ok) assert.ok(result.document?.rows?.length>0);
    return {status:response.status,sha:digest(bytes),bytes:bytes.length,code:result.error?.code};
}
const result=[];
let reference;
for (const [index,variant] of ['a','b','b','a'].entries()) {
    const label='pdf-'+variant+String(index+1);
    const reservation=createServer().listen(0,'127.0.0.1');
    await once(reservation,'listening');
    const port=reservation.address().port;
    await new Promise(done=>reservation.close(done));
    const origin='http://127.0.0.1:'+port;
    const group=createServiceMemory(memoryParent,label);
    const [binary,args]=group.command(variant==='a'?baseline:candidate,[]);
    const log=openSync(label+'.log','w');
    const child=spawn(binary,args,{env:{...process.env,FT_DATABASE_URL:state.postgres,FT_HOST:'127.0.0.1',PORT:String(port),
        FT_WEB_ORIGIN:'http://127.0.0.1:5173',FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},stdio:['ignore',log,log]});
    closeSync(log);
    const closed=once(child,'exit');
    const samples=[];
    try {
        for (let tries=0;;tries++) {
            try {
                const response=await fetch(origin+'/api/v1/auth/session',{headers:{Authorization:credential}});
                if (response.ok) {
                    assert.equal((await response.json()).active_workspace_id,state.workspace);
                    break;
                }
            } catch {
                if (child.exitCode!==null) throw new Error('Ktor startup failed');
            }
            if (tries>=120) throw new Error('Ktor never ready');
            await delay(100);
        }
        for (let warmup=0;warmup<5;warmup++) {
            const response=await fetch(origin+'/api/v1/ledger/version',{headers:{Authorization:credential}});
            assert.equal(response.status,200);
            await response.arrayBuffer();
        }
        const warmed=readCounters(label);
        for (const doc of cases) {
            const window=group.start();
            const before=readCounters(label);
            const start=performance.now();
            let payload,peak;
            try { payload=await parse(origin,doc); }
            finally { peak=window.finish(); }
            const ms=performance.now()-start;
            const after=readCounters(label);
            samples.push({name:doc.name,inputSha:digest(doc.bytes),inputBytes:doc.bytes.length,...payload,
                ms,cpuMillis:(after.cpuUsec-before.cpuUsec)/1000,before,after,baseline:window.baselineBytes,peak,
                increase:peak-window.baselineBytes});
        }
        const controls=[];
        for (const control of faults) controls.push({name:control.name,...await parse(origin,control)});
        const signature={responses:samples.map(({name,sha,status,bytes})=>({name,sha,status,bytes})),controls};
        if (reference) assert.deepEqual(signature,reference);
        else reference=signature;
        const membership=readFileSync(join(memoryParent,label,'cgroup.procs'),'utf8').trim().split('\n');
        assert.deepEqual(membership,[String(child.pid)]);
        result.push({label,warmed,samples,controls});
        writeFileSync('pdf-cgroup-comparison.json',JSON.stringify(result,null,2)+'\n');
        console.log(label,samples.map(({name,baseline,peak,increase})=>({name,baseline,peak,increase})));
    } finally {
        child.kill('SIGTERM');
        await closed;
        group.remove();
    }
}
