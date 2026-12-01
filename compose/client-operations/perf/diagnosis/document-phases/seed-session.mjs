import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';

const [backend, postgres, state] = process.argv.slice(2);
assert.match(new URL(postgres).pathname, /_test$/);
const reserve=createServer();
reserve.listen(0,'127.0.0.1');
await once(reserve,'listening');
const port=reserve.address().port;
await new Promise(done=>reserve.close(done));
const origin='http://127.0.0.1:'+port;
const child=spawn(backend,[],{env:{...process.env,PORT:String(port),FT_HOST:'127.0.0.1',FT_DATABASE_URL:postgres,
    FT_WEB_ORIGIN:'http://127.0.0.1:5173',FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},
    stdio:['ignore','inherit','inherit']});
const closed=once(child,'exit');
async function post(path, input, token) {
    const headers={'Content-Type':'application/json'};
    if (token!==undefined) headers.Authorization='Bearer '+token;
    const response=await fetch(origin+path,{method:'POST',headers,body:JSON.stringify(input)});
    assert.ok(response.ok,path+' status '+response.status);
    return response.json();
}
try {
    for (let tries=0;;tries++) {
        try { if ((await fetch(origin+'/health')).ok) break; }
        catch { if (child.exitCode!==null) throw new Error('Ktor stopped before seed'); }
        if (tries>120) throw new Error('Ktor failed readiness');
        await delay(100);
    }
    const email='synthetic-xls-'+randomUUID()+'@example.test';
    const {access_token:token}=await post('/api/v1/auth/register',{email,password:'Strong-only-for-xls-bench-2026!'});
    assert.equal(typeof token,'string');
    const session=await post('/api/v1/auth/workspaces',{name:'Synthetic XLS worker control'},token);
    const workspace=session.active_workspace_id;
    assert.match(workspace,/^[0-9a-f-]{36}$/);
    await writeFile(state,JSON.stringify({workspace,token,postgres}),{mode:0o600});
} finally {
    child.kill('SIGTERM');
    await closed;
}
