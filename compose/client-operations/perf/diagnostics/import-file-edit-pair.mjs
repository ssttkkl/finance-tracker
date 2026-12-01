
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtemp, cp, readFile, writeFile } from 'node:fs/promises';
import { readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { performance } from 'node:perf_hooks';
import { DatabaseSync } from 'node:sqlite';
import { createHash } from 'node:crypto';

const [tree, oldFt, newFt, evidence] = process.argv.slice(2).map(arg => resolve(arg));
assert.equal(process.platform, 'linux');
const { startRegularHost } = await import(pathToFileURL(join(tree, 'compose/client-operations/perf/regular-host.mjs')));
const host = await startRegularHost();
const { root, master } = host.configuration();
const runRoot = await mkdtemp(join(tmpdir(), 'ft-file-edit-pair-'));
const state = join(runRoot, 'seed-state');
const measure = (file, trace) => trace ? ['/usr/bin/time', ['-f', '%M', '-o', trace, file]] : [file, []];

async function run(file, argv, { dir = state, input = '', name } = {}) {
    const metrics = name && join(evidence, name + '.rss');
    const [command, args] = measure(file, metrics);
    const env = { ...process.env, FT_CLI_STATE_DIR: dir, FT_CLI_STORAGE_KEY: master };
    const started = performance.now();
    const child = spawn(command, [...args, ...argv, '--server', host.origin, '--json'], { env, stdio: ['pipe', 'pipe', 'pipe'] });
    let initialRssBytes = null;
    let initialSampleMs = null;
    const timer = metrics && setInterval(() => {
        if (initialRssBytes !== null || !child.pid) return;
        try {
            const [pid] = readFileSync('/proc/' + child.pid + '/task/' + child.pid + '/children', 'utf8').trim().split(/\s+/);
            if (!pid) return;
            const status = readFileSync('/proc/' + pid + '/status', 'utf8');
            if (!/^Name:\s+node$/m.test(status)) return;
            const kib = Number(/^VmRSS:\s+(\d+) kB$/m.exec(status)?.[1]);
            if (kib > 0) {
                initialRssBytes = kib * 1024;
                initialSampleMs = performance.now() - started;
            }
        } catch (error) {
            if (error.code !== 'ENOENT' && error.code !== 'ESRCH') throw error;
        }
    }, 2);
    let stdout = '';
    let stderr = '';
    child.stdout.setEncoding('utf8').on('data', chunk => { stdout += chunk; });
    child.stderr.setEncoding('utf8').on('data', chunk => { stderr += chunk; });
    child.stdin.end(input);
    const status = await new Promise((resolve, reject) => {
        child.once('error', reject);
        child.once('close', resolve);
    }).finally(() => clearInterval(timer));
    const ms = performance.now() - started;
    if (status !== 0) {
        let errorCode;
        try { errorCode = JSON.parse(stdout).error?.code; } catch { /* CLI can also fail before JSON output. */ }
        throw new Error(argv.slice(0, 3).join(' ') + ' exited ' + status + ' ' + (errorCode || stderr.slice(0, 160)));
    }
    const result = JSON.parse(stdout);
    if (!metrics) return result;
    const peakRssBytes = Number((await readFile(metrics, 'utf8')).trim()) * 1024;
    assert.ok(initialRssBytes && peakRssBytes >= initialRssBytes);
    return { result, ms, initialRssBytes, initialSampleMs, peakRssBytes };
}

function fingerprint(dir) {
    const db = new DatabaseSync(join(dir, 'client.sqlite'), { readOnly: true });
    try {
        const mac = createHash('sha256');
        const query = db.prepare("SELECT slot, payload, wrapped_key FROM client_state WHERE slot LIKE '%.snapshot.%' ORDER BY slot");
        let count = 0;
        for (const row of query.iterate()) {
            mac.update(row.slot).update(row.payload).update(row.wrapped_key);
            count++;
        }
        assert.ok(count > 0);
        return mac.digest('hex');
    } finally {
        db.close();
    }
}

try {
    await run(oldFt, ['auth', 'register', '--email', 'edit-bench@example.test', '--password-stdin'],
        { input: 'Synthetic file edit control password 2317\n' });
    const { active_workspace_id: workspace } = await run(oldFt, ['workspace', 'create', '--name', 'Synthetic edit proof']);
    const scope = ['--workspace', workspace];
    const { account } = await run(oldFt, ['account', 'create', '--name', 'Settlement', '--type', 'cash', '--currency', 'CNY', ...scope]);
    const files = host.prepareImportFixtures();
    const seed = await run(oldFt, ['import', 'prepare', join(root, files.ledgerName), ...scope]);
    const mapped = await run(oldFt, ['import', 'map', seed.batch_id, '--revision', seed.revision, '--source-account',
        seed.source_accounts[0].source_account_ref, '--account', account.account_id, '--account-revision',
        account.account_revision, '--timezone', 'UTC', ...scope]);
    const receipt = await run(oldFt, ['import', 'confirm', seed.batch_id, '--review', mapped.review_revision, ...scope]);
    assert.equal(Number(receipt.receipt.summary.created_posted), 3000);
    const before = await run(oldFt, ['import', 'prepare', ...files.names.slice(0, 2).map(path => join(root, path)), ...scope]);
    assert.equal(before.files.length, 2);
    const proof = fingerprint(state);
    // Check the prepared cache was published with the sidecar before opening any command window.
    const db = new DatabaseSync(join(state, 'client.sqlite'), { readOnly: true });
    try {
        assert.equal(db.prepare("SELECT count(*) AS n FROM client_state WHERE slot LIKE '%.snapshot.import-preparation'").get().n, 1);
    } finally {
        db.close();
    }
    const suffix = ['--revision', before.revision, ...scope];
    const edits = {
        add: ['import', 'file', 'add', before.batch_id, join(root, files.names[2]), ...suffix],
        replace: ['import', 'file', 'replace', before.batch_id, before.files[0].ref, join(root, files.replacement), ...suffix],
        remove: ['import', 'file', 'remove', before.batch_id, before.files[0].ref, ...suffix],
    };
    const metrics = [];
    for (const [edit, args] of Object.entries(edits)) {
        let golden;
        for (const [arm, cli] of [['old1', oldFt], ['new1', newFt], ['new2', newFt], ['old2', oldFt]]) {
            const name = edit + '-' + arm;
            const dir = join(runRoot, name + '-state');
            await cp(state, dir, { recursive: true });
            assert.equal(fingerprint(dir), proof);
            const mark = host.requestMark();
            const { result, ...measurement } = await run(cli, args, { dir, name });
            assert.equal(host.writeCount(mark), 0);
            assert.equal(host.requestCount(mark, 'GET', '/api/v1/ledger/snapshot'), 0);
            assert.equal(result.batch_id, before.batch_id);
            assert.equal(Number(result.revision), Number(before.revision) + 1);
            if (edit === 'add') {
                assert.deepEqual(result.files.slice(0, 2), before.files);
                assert.equal(result.files[2].name, files.names[2]);
            } else if (edit === 'replace') {
                assert.equal(result.files[0].ref, before.files[0].ref);
                assert.equal(result.files[0].name, files.replacement);
                assert.deepEqual(result.files[1], before.files[1]);
            } else {
                assert.deepEqual(result.files, before.files.slice(1));
            }
            assert.ok(result.files.every(file => file.status === 'parsed'));
            const normalized = edit === 'add'
                ? JSON.parse(JSON.stringify(result).replaceAll(result.files[2].ref, 'added-ref')) : result;
            golden ??= normalized;
            assert.deepEqual(normalized, golden);
            assert.equal(fingerprint(dir), proof);
            metrics.push({ edit, arm, ...measurement });
            await writeFile(join(evidence, 'measurements.json'), JSON.stringify(metrics, null, 2));
        }
    }
    await writeFile(join(evidence, 'fixture.json'), JSON.stringify({
        fixtureSha256: files.summary.sha256, rows: 3000, originalRevision: before.revision,
        authenticatedCacheEqual: true, fullOutputEqual: true, businessWrites: 0,
    }, null, 2));
} finally {
    await host.close();
}
