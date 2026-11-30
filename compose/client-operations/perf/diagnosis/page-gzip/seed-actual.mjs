import assert from 'node:assert/strict';
import { promisify } from 'node:util';
import { execFile, spawn } from 'node:child_process';
import { randomBytes, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';

const [backend, npm, fixtures, postgres, result] = process.argv.slice(2);
assert.match(new URL(postgres).pathname, /_test$/);
const runFile = promisify(execFile);
const directory = await mkdtemp(join(process.env.RUNNER_TEMP ?? '/tmp', 'ft-page-seed-'));
const [, csv] = (await import(pathToFileURL(resolve(fixtures)))).ordinaryLedgerCsv();
const file = join(directory, 'confirmation-control.csv');
await writeFile(file, csv);
const reserve = createServer();
reserve.listen(0, '127.0.0.1');
await once(reserve, 'listening');
const port = reserve.address().port;
await new Promise(resolve => reserve.close(resolve));
const server = 'http://127.0.0.1:' + port;
const backendProcess = spawn(backend, [], {
    env: {...process.env, FT_DATABASE_URL:postgres,FT_HOST:'127.0.0.1',PORT:String(port),
        FT_WEB_ORIGIN:'http://127.0.0.1:5173',FT_IMPORT_STAGING_BACKEND:'memory',FT_IMPORT_STAGING_ALLOW_MEMORY:'1'},
    stdio: ['ignore','ignore','inherit'],
});
const done = once(backendProcess, 'exit');
const key = randomBytes(32).toString('base64');
const env = { ...process.env, FT_CLI_SERVER:server, FT_CLI_STATE_DIR:join(directory,'state'), FT_CLI_STORAGE_KEY:key };
const bin = join(resolve(npm),'bin','ft.cjs');
async function ft(args, input) {
    if (input !== undefined) {
        const child = spawn(bin, [...args,'--json'], {env,stdio:['pipe','pipe','inherit']});
        const exited = once(child,'close');
        child.stdin.end(input + '\n');
        const stdout = Buffer.concat(await Array.fromAsync(child.stdout)).toString();
        assert.equal((await exited)[0],0,'ft ' + args.slice(0,2).join(' '));
        return JSON.parse(stdout);
    }
    const {stdout} = await runFile(bin,[...args,'--json'],{env,maxBuffer:16*1024*1024,timeout:180_000});
    return JSON.parse(stdout);
}
try {
    for (let n=0; ; n++) {
        try { if ((await fetch(server + '/health')).ok) break; }
        catch { if (backendProcess.exitCode !== null) throw new Error('Ktor startup failed'); }
        if (n > 150) throw new Error('Ktor did not become healthy');
        await delay(100);
    }
    await ft(['auth','register','--email',`synthetic-${randomUUID()}@example.test`,'--password-stdin'],'Strong-only-for-bench-2026!');
    const ws = (await ft(['workspace','create','--name','Synthetic HTTP page control'])).active_workspace_id;
    await ft(['workspace','use',ws]);
    const scope = ['--workspace',ws];
    const prepared = await ft(['import','prepare',file,...scope]);
    assert.equal(prepared.files[0].status,'parsed');
    const account = (await ft(['import','account','create',prepared.batch_id,'--revision',String(prepared.revision),'--name',
        'Synthetic control settlement','--type','cash','--currency','CNY',...scope])).account;
    const choice = join(directory,'choices.json');
    await writeFile(choice,JSON.stringify({
        expected_session_revision:Number(prepared.revision), previous_plan_id:null,
        account_selections:prepared.source_accounts.map(group=>({source_account_ref:group.source_account_ref,
            account_id:account.account_id,expected_account_revision:Number(account.account_revision)})),
        row_choices:[],relation_choices:[],entry_choices:[],
    }));
    const reviewed = await ft(['import','review',prepared.batch_id,'--choices',choice,...scope]);
    assert.equal(reviewed.can_commit,true);
    const confirmKey=prepared.batch_id;
    const accepted = await ft(['import','confirm',confirmKey,'--review',String(reviewed.review_revision),'--no-wait',...scope]);
    assert.ok(['accepted','running'].includes(accepted.status));
    const recovered = await ft(['import','resume',confirmKey,...scope]);
    assert.equal(recovered.receipt.summary.created_posted,3000);
    const {openStore}=await import(pathToFileURL(join(resolve(npm),'lib','host.mjs')));
    process.env.FT_CLI_STATE_DIR=env.FT_CLI_STATE_DIR;
    process.env.FT_CLI_STORAGE_KEY=key;
    const store=openStore(server,false);
    let token;
    try {
        assert.ok(!store.error);
        const state=JSON.parse(store.read('session'));
        token=state.token;
    } finally {store.close(false);}
    assert.equal(typeof token,'string');
    const {stdout:version}=await runFile('psql',[postgres,'-XAt','-c',`select ledger_seq from workspaces where id='${ws}'`]);
    assert.equal(Number(version.trim()),2);
    await writeFile(result,JSON.stringify({workspace:ws,token,key:confirmKey,receipt:recovered.receipt.receipt_id,version:2,postgres}),{mode:0o600});
} finally {
    backendProcess.kill('SIGTERM');
    await done;
}
