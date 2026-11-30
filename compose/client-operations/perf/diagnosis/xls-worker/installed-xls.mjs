import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { openSync, closeSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';
import { basename, dirname, resolve, join } from 'node:path';
import { pathToFileURL } from 'node:url';

const [base, candidate, secretState, fixture, golden, cgroupModule] = process.argv.slice(2);
const state = JSON.parse(readFileSync(secretState, 'utf8'));
const database = state.postgres ?? 'postgresql://127.0.0.1:55429/' + state.database;
const credentials = 'Bearer ' + state.token;
const expectedWorkspace=jsonWorkspace(state);
const parent = process.env.FT_PERF_CGROUP_PARENT;
const memory = parent ? (await import(pathToFileURL(resolve(cgroupModule)))).createServiceMemory : null;
const originalClasspath=readFileSync(base,'utf8').match(/^CLASSPATH=(.+)$/m)[1];
assert.equal(readFileSync(candidate,'utf8').match(/^CLASSPATH=(.+)$/m)[1],originalClasspath);
const originalEntries=originalClasspath.split(':').length;
const parentJar=join(dirname(dirname(candidate)),'lib','backend.jar');
const expectedXlsEntries=execFileSync('unzip',['-p',parentJar,'META-INF/ft-xls-worker-runtime.txt'],{encoding:'utf8'})
    .trim().split('\n').length+1;
assert.ok(expectedXlsEntries<originalEntries);
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
const history=JSON.parse(readFileSync(golden,'utf8'))
    .filter(row => Buffer.from(row.content,'base64').subarray(0,8).equals(Buffer.from('d0cf11e0a1b11ae1','hex')));
assert.equal(history.length,6);
function jsonWorkspace(value) {
    assert.match(value.workspace,/^[0-9a-f-]{36}$/);
    return value.workspace;
}

function stat(path) {
    if (!path) return undefined;
    const data=readFileSync(join(path,'memory.stat'),'utf8');
    const number=key=>Number(data.match(new RegExp('^'+key+' (\\d+)$','m'))[1]);
    return {current:Number(readFileSync(join(path,'memory.current'),'utf8').trim()),anon:number('anon'),file:number('file')};
}

function processObservation(pid) {
    const out=execFileSync('ps',['-ww','-axo','pid=,ppid=,rss=,command='],{encoding:'utf8'});
    const result={main:0,children:[]};
    for (const line of out.split('\n')) {
        const match=line.trim().match(/^(\d+)\s+(\d+)\s+(\d+)\s+(.*)$/);
        if (!match) continue;
        const [,rpid,ppid,rss,command]=match;
        if (Number(rpid)===pid) result.main=Number(rss)*1024;
        if (Number(ppid)===pid && command.endsWith('com.finance.tracker.backend.PdfWorker')) {
            const classpath=command.match(/ -cp (.*) com.finance.tracker.backend.PdfWorker$/)?.[1] ?? '';
            let cgroup;
            if (process.platform==='linux') {
                try { cgroup=readFileSync('/proc/'+rpid+'/cgroup','utf8').trim().split(':').at(-1); }
                catch (error) { if (error.code!=='ENOENT') throw error; }
            }
            result.children.push({pid:Number(rpid),rss:Number(rss)*1024,entries:classpath.split(':').length,cgroup});
        }
    }
    return result;
}

const manifest=JSON.parse(readFileSync(join(fixture,'manifest.json'),'utf8'));
const xls=manifest.files.filter(row=>row.file.endsWith('.xls'));
assert.equal(xls.length,2);
const measured=xls.map(({file,sha256})=>{
    const bytes=readFileSync(join(fixture,file));
    if (sha256) assert.equal(digest(bytes),sha256);
    return {name:file,bytes,expectedStatus:200};
});
const controls=history.map((row,index)=>({name:'original-ole-'+index+'.xls', bytes:Buffer.from(row.content,'base64'),
    expectedStatus:row.ok ? 200 : 422, code:row.error}));
controls.push({name:'wrong-mime.xls',bytes:Buffer.from('invalid document'),expectedStatus:422});
controls.push({name:'declared-password.xls',bytes:measured[0].bytes,password:'synthetic-password',expectedStatus:422,code:'import_payload_invalid'});
controls.push({name:'unknown-token.xls',bytes:measured[0].bytes,denied:true,expectedStatus:401});
const locked=manifest.files.find(row=>row.file.endsWith('.pdf')&&row.password_required);
for (const [label,password,expectedStatus,code] of [
    ['pdf-correct','synthetic-fixture-only-613',200,null],['pdf-absent',undefined,422,'password_required'],
    ['pdf-incorrect','synthetic-wrong',422,'password_incorrect'],
]) controls.push({name:label+'.pdf',bytes:readFileSync(join(fixture,locked.file)),password,pdf:true,expectedStatus,code});

async function parse(origin,doc) {
    const id='synthetic';
    const metadata={client_file_ref:id};
    if (doc.password!==undefined) metadata.password=doc.password;
    const body=new FormData();
    body.append('metadata',JSON.stringify({files:[metadata]}));
    body.append('file:'+id,new Blob([doc.bytes]),basename(doc.name));
    const response=await fetch(origin+'/api/v1/cash-import/'+(doc.pdf?'pdf':'xls')+'/parse',{
        method:'POST',headers:{Authorization:doc.denied?'Bearer invalid':credentials},body,
    });
    const bytes=Buffer.from(await response.arrayBuffer());
    const obj=JSON.parse(bytes.toString());
    assert.equal(response.status,doc.expectedStatus,JSON.stringify({name:doc.name,status:response.status,error:obj.error}));
    if (doc.code) assert.equal(obj.error?.code,doc.code);
    if (response.ok) assert.ok(Array.isArray(obj.document?.rows));
    return {status:response.status,sha:digest(bytes),decodedBytes:bytes.length,wireBytes:Number(response.headers.get('content-length')),
        cacheControl:response.headers.get('cache-control'),code:obj.error?.code};
}

const result=[];
let signatures;
for (const [i,flavor] of ['base','candidate','candidate','base'].entries()) {
    const label=flavor+(i+1);
    const reserve=createServer();
    reserve.listen(0,'127.0.0.1');
    await once(reserve,'listening');
    const port=reserve.address().port;
    await new Promise(done=>reserve.close(done));
    const origin='http://127.0.0.1:'+port;
    const group=memory?.(parent,label);
    const groupPath=group?join(parent,label):null;
    const [file,args]=group?group.command(flavor==='base'?base:candidate,[]):[flavor==='base'?base:candidate,[]];
    const logfile=openSync(label+'.log','w');
    const child=spawn(file,args,{env:{...process.env,FT_DATABASE_URL:database,FT_HOST:'127.0.0.1',PORT:String(port),FT_WEB_ORIGIN:'http://127.0.0.1:5173',
        FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},stdio:['ignore',logfile,logfile]});
    closeSync(logfile);
    const closed=once(child,'exit');
    const samples=[];
    try {
        for (let n=0;;n++) {
            try {
                const pre=await fetch(origin+'/api/v1/auth/session',{headers:{Authorization:credentials}});
                if (pre.ok) {
                    assert.equal((await pre.json()).active_workspace_id,expectedWorkspace);
                    break;
                }
            } catch {
                if (child.exitCode!==null) throw new Error(label+' service stopped');
            }
            if (n>120) throw new Error(label+' service failed readiness');
            await delay(100);
        }
        for (let n=0;n<5;n++) {
            const response=await fetch(origin+'/api/v1/ledger/version',{headers:{Authorization:credentials}});
            assert.equal(response.status,200);
            await response.arrayBuffer();
        }
        const prewarm=stat(groupPath);
        for (const [round,docs] of [[0,measured],[1,measured],[2,controls]]) {
            for (const doc of docs) {
                const observe = !memory || round===2;
                const baseline = observe ? processObservation(child.pid) : null;
                const observations=[];
                const ticker=observe?setInterval(()=>observations.push(processObservation(child.pid)),25):null;
                const window = round!==2?group?.start():null;
                const before=stat(groupPath);
                const start=performance.now();
                let body,peak;
                try { body=await parse(origin,doc); }
                finally {
                    if (ticker) clearInterval(ticker);
                    if (window) peak=window.finish();
                }
                const ms=performance.now()-start;
                const after=stat(groupPath);
                samples.push({name:doc.name,round,ms,...body,baseline,before,after,peak,
                    increase:window?peak-window.baselineBytes:null,windowBaseline:window?.baselineBytes,
                    children:observations.flatMap(row=>row.children)});
            }
        }
        const signature=samples.map(({name,round,status,sha,decodedBytes,code})=>({name,round,status,sha,decodedBytes,code}));
        if (signatures) assert.deepEqual(signature,signatures);
        else signatures=signature;
        const observedXls=samples.filter(x=>x.name.endsWith('.xls') && x.children.length>0).flatMap(x=>x.children);
        assert.ok(observedXls.length>0);
        assert.ok(observedXls.every(x=>flavor==='candidate'?x.entries===expectedXlsEntries:x.entries===originalEntries));
        if (groupPath) {
            const expected=groupPath.slice('/sys/fs/cgroup'.length);
            assert.ok(observedXls.some(row=>row.cgroup===expected));
            assert.ok(observedXls.every(row=>row.cgroup===undefined || row.cgroup===expected));
        }
        const pdf=samples.find(s=>s.name==='pdf-correct.pdf');
        assert.ok(pdf.children.length>0 && pdf.children.every(x=>x.entries===originalEntries), 'PDF must run with original classpath');
        assert.equal(processObservation(child.pid).children.length,0);
        result.push({label,prewarm,samples});
        writeFileSync('installed-xls-summary.json',JSON.stringify(result,null,2)+'\n');
        console.log(label,samples.length,samples.slice(0,4).map(r=>r.peak ?? Math.max(...r.children.map(c=>c.rss))));
    } finally {
        child.kill('SIGTERM');
        await closed;
        group?.remove();
    }
}
