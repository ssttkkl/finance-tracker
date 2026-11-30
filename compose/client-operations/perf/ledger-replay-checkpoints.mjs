import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { appendFileSync, existsSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { copyFile, mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as sleep } from 'node:timers/promises';

const dbNamePattern = /^[a-z0-9_]+_test$/;
const identifier = name => {
    assert.match(name, dbNamePattern);
    assert.ok(name.length <= 63);
    return '"' + name + '"';
};
const digest = value => createHash('sha256').update(value).digest('hex');
const queueQuery = "SELECT count(*) FROM cash_import_confirmations WHERE state IN ('accepted','running','cancel_requested')";
const queueScans = "SELECT coalesce(seq_scan,0)+coalesce(idx_scan,0) FROM pg_stat_user_tables WHERE relname='cash_import_confirmations'";

function command(bin, args, timeout, input) {
    try {
        return execFileSync(bin, args, { encoding: 'utf8', timeout, input, stdio: [input ? 'pipe' : 'ignore', 'pipe', 'pipe'] }).trim();
    } catch (error) {
        throw new Error(`Private replay PostgreSQL command failed: ${bin} (${error.status ?? error.code ?? 'unknown'})`);
    }
}

function postgres(url, statement, timeout = 3000) {
    return command('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', url], timeout, statement);
}

function observeFinalFenceCheck(admin, beforeOid, afterOid, workerPid, ktorPid) {
    const sample = JSON.parse(postgres(admin,`SELECT json_build_object('count',count(*),'connections',
        coalesce(json_agg(json_build_object('type',backend_type,
            'app',case application_name when 'PostgreSQL JDBC Driver' then 'jdbc' when 'psql' then 'psql'
                when '' then 'unset' else 'other' end,
            'state',state,'waitType',wait_event_type,'wait',wait_event,
            'transactionAgeMs',extract(epoch FROM clock_timestamp()-xact_start)*1000)), '[]'::json))
        FROM pg_stat_activity WHERE datid IN (${beforeOid},${afterOid})`));
    if (sample.count > 0) {
        try {
            const sockets = command('ss',['-Htnp'],500).split('\n').filter(line => line.split(/\s+/)[4]?.endsWith(':5432'));
            sample.javaSockets = {
                worker:sockets.filter(line=>line.includes(`pid=${workerPid},`)).length,
                replay:sockets.filter(line=>line.includes(`pid=${ktorPid},`)).length,
            };
        } catch {
            sample.javaSocketsUnavailable = true;
        }
    }
    return sample;
}

function checkedConnection(value, maintenance = false) {
    const url = new URL(value);
    assert.equal(url.protocol, 'postgresql:');
    assert.equal(url.hostname, '127.0.0.1');
    assert.equal(url.search + url.hash, '');
    if (maintenance) assert.equal(url.pathname, '/postgres');
    else identifier(url.pathname.slice(1));
    return url;
}

const tableLookup = 'FROM pg_database WHERE datdba = (SELECT oid FROM pg_roles WHERE rolname = current_user)';

async function exportSnapshot(source) {
    const child = spawn('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', source], {
        stdio: ['pipe', 'pipe', 'ignore'],
    });
    const stopped = once(child, 'close');
    stopped.catch(() => {});
    child.stdin.on('error', () => {});
    const output = createInterface({input:child.stdout});
    child.stdin.write("SET idle_in_transaction_session_timeout='8min'; BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SELECT pg_export_snapshot();\n");
    try {
        const iterator = output[Symbol.asyncIterator]();
        const result = await Promise.race([iterator.next(), sleep(5000, {}, {ref:false})]);
        const id = result?.value;
        assert.match(id ?? '', /^[a-f0-9-]+$/i, 'Missing exported PostgreSQL snapshot');
        return { id, async close() {
            if (child.exitCode === null && child.signalCode === null) child.stdin.end('ROLLBACK;\n\\q\n');
            const exited = await Promise.race([stopped, sleep(2000, null, {ref:false})]);
            if (exited === null) { child.kill('SIGKILL'); await stopped; }
        } };
    } catch (error) {
        child.kill('SIGKILL');
        await stopped.catch(() => {});
        throw error;
    }
}

async function copyClosedState(source, destination) {
    assert.ok(['-wal','-journal'].every(suffix=>!existsSync(join(source,'client.sqlite'+suffix))),
        'Expected a closed and checkpointed CLI cache');
    await mkdir(destination, {mode:0o700});
    await copyFile(join(source, 'client.sqlite'), join(destination, 'client.sqlite'));
}

function processState(pid, status = 'status') {
    const state = readFileSync(`/proc/${pid}/${status}`, 'utf8').match(/^State:\s+(\w)/m)?.[1];
    assert.ok(state, 'Missing process state');
    return state;
}

function stopped(pid) {
    return ['T', 't'].includes(processState(pid)) && readdirSync(`/proc/${pid}/task`)
        .every(thread => ['T', 't', 'Z'].includes(processState(pid, `task/${thread}/status`)));
}

function tokenScope(stateDir, origin, workspace, storageKey, openStore, verify) {
    const oldDir = process.env.FT_CLI_STATE_DIR;
    const oldKey = process.env.FT_CLI_STORAGE_KEY;
    process.env.FT_CLI_STATE_DIR = stateDir;
    process.env.FT_CLI_STORAGE_KEY = storageKey;
    try {
        const store = openStore(origin, false);
        assert.ok(!store.error, 'Replay cache unavailable');
        try {
            const session = JSON.parse(store.read('session'));
            assert.equal(session.session.active_workspace_id ?? session.session.activeWorkspaceId, workspace);
            const slot = store.workspaceSlot(session.token, session.session.user.email, workspace);
            const manifest = store.readLedgerManifest(slot);
            if (verify) {
                assert.equal(manifest?.format, 2);
                assert.equal(manifest.ledgerSeq, verify.seq);
                if (verify.epochHash) assert.equal(digest(manifest.epoch), verify.epochHash);
            } else {
                assert.equal(manifest, null);
                assert.equal(store.read(slot), null);
            }
            return manifest ? {seq:manifest.ledgerSeq, epochHash:digest(manifest.epoch)} : null;
        } finally { store.close(false); }
    } catch {
        throw new Error('Replay CLI scope, authority or epoch did not match');
    } finally {
        if (oldDir === undefined) delete process.env.FT_CLI_STATE_DIR;
        else process.env.FT_CLI_STATE_DIR = oldDir;
        if (oldKey === undefined) delete process.env.FT_CLI_STORAGE_KEY;
        else process.env.FT_CLI_STORAGE_KEY = oldKey;
    }
}

export function ledgerReplayCheckpoints({directory, adminUrl, sourceUrl, replayUrl, isolated}) {
    if (!directory) return null;
    assert.equal(statSync(directory).mode & 0o777, 0o700, 'Private replay handoff directory required');
    const admin = checkedConnection(adminUrl, true).href;
    const source = checkedConnection(sourceUrl);
    const replay = checkedConnection(replayUrl);
    const alias = replay.pathname.slice(1);
    assert.notEqual(source.pathname,replay.pathname);
    const maintenance = new URL(admin);
    assert.equal(source.host, maintenance.host);
    assert.equal(replay.host, maintenance.host);
    const manifestFile = join(directory, 'checkpoint.json');
    const registry = join(directory, 'owned-databases.jsonl');
    const stateSeed = join(directory, 'authenticated-cli');
    const snapshots = [];
    const fences = [];
    const polls = [];
    const fenceDiagnostics = [];
    const names = {v2:alias.replace(/_test$/, '_v2_test'), v3:alias.replace(/_test$/, '_v3_test'),
        parked:alias.replace(/_test$/, '_parked_test')};
    Object.values(names).forEach(identifier);
    const postmaster = url => postgres(url, "SELECT extract(epoch FROM pg_postmaster_start_time())::text");
    const serverIdentity = postmaster(admin);
    assert.equal(postmaster(source.href),serverIdentity);
    assert.equal(postmaster(replay.href),serverIdentity);
    const objects = Object.fromEntries(Object.entries(names).map(([key,name])=>[key,{name}]));
    const lookup = name => postgres(admin,`SELECT oid ${tableLookup} AND datname = '${name}'`);
    const originalOid = lookup(alias);
    assert.match(originalOid,/^[0-9]+$/);
    let evidence = isolated ? JSON.parse(readFileSync(manifestFile,'utf8')) : {};
    let mounted;
    if (isolated) {
        assert.ok(Number.isInteger(evidence.port) && evidence.port>1024 && evidence.port<65536);
        assert.match(evidence.workspace,/^[a-zA-Z0-9-]+$/);
        assert.equal(evidence.serverIdentity,serverIdentity);
        assert.equal(evidence.originalOid,originalOid);
        for (const version of ['v2','v3']) {
            const {name} = objects[version];
            objects[version].oid = evidence[version].oid;
            assert.match(objects[version].oid,/^[0-9]+$/);
            assert.equal(lookup(name),objects[version].oid);
            assert.equal(postgres(urlFor(name),'SHOW transaction_read_only'),'on');
            assert.equal(postgres(urlFor(name),queueQuery),'0');
        }
    }

    function urlFor(name) {
        identifier(name);
        const url = new URL(maintenance.href);
        url.pathname = '/' + name;
        return url.href;
    }

    async function capture(version, values) {
        assert.ok(!isolated);
        if (version === 'v2') {
            evidence = {workspace:values.workspace, port:values.port, serverIdentity, originalOid};
            tokenScope(values.state, values.origin, values.workspace, values.storageKey, values.openStore);
            await copyClosedState(values.state,stateSeed);
        }
        assert.equal(postgres(source.href,queueQuery),'0','Unfinished cash imports at checkpoint');
        snapshots.push({version, ...await exportSnapshot(source.href)});
    }

    function materialize(v2, v3, marker) {
        assert.ok(!isolated);
        assert.equal(snapshots.length,2);
        assert.notEqual(v2.epochHash,v3.epochHash);
        for (const [index, point] of snapshots.entries()) {
            const {name} = objects[point.version];
            const file = join(directory,point.version+'.dump');
            command('pg_dump',['--no-owner','--no-acl','--format=custom','--snapshot='+point.id,'--file='+file,source.href],90000);
            postgres(admin,`CREATE DATABASE ${identifier(name)}`);
            const oid = lookup(name);
            assert.match(oid,/^[0-9]+$/);
            appendFileSync(registry,JSON.stringify({name,oid})+'\n',{mode:0o600});
            command('pg_restore',['--no-owner','--no-acl','--exit-on-error','--single-transaction','--dbname='+urlFor(name),file],90000);
            postgres(admin,`ALTER DATABASE ${identifier(name)} SET default_transaction_read_only=on`);
            evidence[point.version] = {...(index===0?v2:v3), oid};
        }
        evidence.marker = marker;
        writeFileSync(manifestFile,JSON.stringify(evidence),{mode:0o600,flag:'wx'});
    }

    async function switchDatabase(next, worker, server, proxy, port) {
        assert.ok(isolated);
        assert.notEqual(mounted,next);
        const parked = objects.parked.name;
        const moving = mounted ? objects[mounted].name : parked;
        const source = next ? objects[next].name : parked;
        const beforeOid = mounted ? objects[mounted].oid : originalOid;
        const afterOid = next ? objects[next].oid : originalOid;
        assert.equal(lookup(alias),beforeOid);
        assert.equal(lookup(source),afterOid);
        assert.equal(postgres(admin,`SELECT count(*) FROM pg_database WHERE datname='${moving}'`),'0');
        assert.equal(postgres(replay.href,queueQuery),'0','Unfinished cash imports before switching database');
        const started = performance.now();
        assert.ok(!proxy.listening, 'Replay proxy must be drained before switch');
        assert.ok(worker.pid && server.pid && worker.exitCode === null && server.exitCode === null);
        const pid = worker.pid;
        let attempts = 0;
        const diagnostics = process.env.FT_PERF_REPLAY_FENCE_PHASES === '1';
        let phase = 'enter';
        let lastCheck;
        try {
            while (true) {
                attempts++;
                phase = 'worker-stop-signal';
                assert.ok(worker.kill('SIGSTOP'));
                const deadline = performance.now()+75;
                while (!stopped(pid) && performance.now()<deadline) await sleep(2);
                phase = 'worker-stop-check';
                assert.ok(stopped(pid),'Replay worker has a running thread');
                phase = 'connections-check';
                if (diagnostics && attempts === 8) {
                    try { lastCheck = observeFinalFenceCheck(admin,beforeOid,afterOid,pid,server.pid); }
                    catch { lastCheck = {unavailable:true}; }
                }
                const count = lastCheck?.count === undefined ?
                    postgres(admin,`SELECT count(*) FROM pg_stat_activity WHERE datid IN (${beforeOid},${afterOid})`) :
                    String(lastCheck.count);
                if (count==='0') break;
                phase = 'connections-busy';
                assert.ok(worker.kill('SIGCONT'));
                assert.ok(attempts<8,'Replay database did not become quiescent');
                await sleep(35);
            }
            phase = 'database-rename';
            postgres(admin,`BEGIN;
                SET LOCAL lock_timeout='250ms'; SET LOCAL statement_timeout='1s';
                ALTER DATABASE ${identifier(alias)} RENAME TO ${identifier(moving)};
                ALTER DATABASE ${identifier(source)} RENAME TO ${identifier(alias)}; COMMIT;`);
            mounted = next;
            phase = 'destination-identity';
            assert.equal(lookup(alias),afterOid);
            phase = 'complete';
        } finally {
            let resumed = false;
            try {
                worker.kill('SIGCONT');
                const deadline = performance.now()+100;
                while (['T','t'].includes(processState(pid)) && performance.now()<deadline) await sleep(2);
                assert.ok(!['T','t','Z'].includes(processState(pid)), 'Replay worker did not resume');
                resumed = true;
                fences.push({next:next??'original',attempts,ms:performance.now()-started,workerPid:pid,ktorPid:server.pid,port});
            } finally {
                if (diagnostics) fenceDiagnostics.push({next:next??'original',attempts,phase,resumed,lastCheck});
            }
        }
    }

    return {
        get checkpoint() { return evidence; },
        capture, materialize, switchDatabase,
        async stageState(destination) { await copyClosedState(stateSeed,destination); },
        cacheVersion(values, verify) { return tokenScope(values.state,values.origin,values.workspace,values.storageKey,values.openStore,verify); },
        startPollCount() { return +postgres(replay.href,queueScans); },
        async recordPolls(version, before, worker) {
            const pid = worker.pid;
            const assertRunning = () => assert.ok(worker.pid===pid && worker.exitCode===null && worker.signalCode===null &&
                !['T','t','Z'].includes(processState(pid)), 'Replay worker did not remain running');
            assertRunning();
            const windowCount = +postgres(replay.href,queueScans)-before;
            assert.ok(Number.isSafeInteger(windowCount) && windowCount>=0,'Invalid queue poll count');
            let afterCount = 0;
            let waitMs = 0;
            if (windowCount===0) {
                const started=performance.now();
                do {
                    await sleep(50);
                    assertRunning();
                    afterCount = +postgres(replay.href,queueScans)-before;
                    waitMs = performance.now()-started;
                } while (afterCount===0 && waitMs<1200);
                assert.ok(afterCount>0,'Replay worker did not resume polling');
            }
            polls.push({version,workerPid:pid,windowCount,afterCount,waitMs});
        },
        report() { return {identity: bothVersions(evidence), fences, polls,
        ...(fenceDiagnostics.length ? {fenceDiagnostics} : {})}; },
        async close() { await Promise.all(snapshots.map(point=>point.close())); },
    };
}

function bothVersions(evidence) {
    if (!evidence.v2 || !evidence.v3) return null;
    return {workspaceHash:digest(evidence.workspace),port:evidence.port,v2:{seq:evidence.v2.seq,epochHash:evidence.v2.epochHash},
        v3:{seq:evidence.v3.seq,epochHash:evidence.v3.epochHash}};
}

export function markerReceiptStatement({receiptId,workspace,accountId}) {
    assert.match(receiptId,/^[a-f0-9-]{36}$/);
    assert.match(accountId,/^[0-9]+$/);
    assert.match(workspace,/^[a-zA-Z0-9-]+$/);
    return `SELECT count(*) FROM cash_mutation_receipts r
        JOIN cash_mutation_results m ON m.workspace_id=r.workspace_id AND m.receipt_id=r.id
        JOIN accounts a ON a.workspace_id=r.workspace_id AND a.id::text=m.account_id
        WHERE r.id='${receiptId}' AND r.workspace_id='${workspace}' AND r.operation_kind='account_create'
            AND m.result_kind='account' AND m.account_id='${accountId}' AND m.item_ref=m.account_id
            AND r.result_summary->>'account_id'=m.account_id AND a.name='Synthetic refresh marker'`;
}

export function cleanupReplayDatabases(directory, adminUrl, replayUrl) {
    const registry = join(directory,'owned-databases.jsonl');
    if (!existsSync(registry)) return;
    const admin = checkedConnection(adminUrl,true).href;
    const replay = checkedConnection(replayUrl);
    const alias = replay.pathname.slice(1);
    const manifest = join(directory,'checkpoint.json');
    const recorded = readFileSync(registry,'utf8').trim().split('\n').map(line=>JSON.parse(line));
    const currentName = oid => {
        assert.match(oid,/^[0-9]+$/);
        return postgres(admin,`SELECT datname ${tableLookup} AND oid = ${oid}`);
    };
    if (existsSync(manifest)) {
        const {originalOid} = JSON.parse(readFileSync(manifest,'utf8'));
        const parked = alias.replace(/_test$/, '_parked_test');
        const current = currentName(originalOid);
        if (current===parked) {
            const occupying = recorded.filter(({oid})=>currentName(oid)===alias);
            assert.equal(occupying.length,1,'No unique checkpoint alias occupant');
            postgres(admin,`BEGIN; SET LOCAL lock_timeout='250ms'; SET LOCAL statement_timeout='1s';
                ALTER DATABASE ${identifier(alias)} RENAME TO ${identifier(occupying[0].name)};
                ALTER DATABASE ${identifier(parked)} RENAME TO ${identifier(alias)}; COMMIT;`);
        }
        assert.equal(currentName(originalOid),alias,'Original replay database was displaced');
    }
    for (const {name,oid} of recorded) {
        const current = currentName(oid);
        if (!current) continue;
        assert.equal(current,name,'Unexpected checkpoint database identity');
        postgres(admin,`DROP DATABASE ${identifier(current)}`);
    }
}
