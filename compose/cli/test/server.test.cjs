const assert = require('node:assert/strict');
const { spawn, execFile, execFileSync } = require('node:child_process');
const { randomUUID } = require('node:crypto');
const { createServer } = require('node:http');
const { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync, truncateSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const { once } = require('node:events');
const { DatabaseSync } = require('node:sqlite');
const { test } = require('node:test');
const { pathToFileURL } = require('node:url');
const { setTimeout: sleep } = require('node:timers/promises');

const fixture = resolve(__dirname, '../../backend/src/test/resources/cash-import-slice/alipay-01.csv');

const postgres = process.env.FT_TEST_POSTGRES_URL;
if (postgres) assert.match(new URL(postgres).pathname, /_test$/);
const receiptPages = '/api/v1/cash-import/write-set/receipt/pages';
const receiptSections = ['header', 'transactions', 'source_bindings', 'issues', 'statement_account_mappings',
    'relations', 'entries', 'resolved_issue_ids', 'retired_entry_ids', 'pending_transaction_ids'];

function checkOriginalReceiptPages(observations, workspace, operationId, receipt, bundle) {
    assert.ok(observations.length > 0);
    if (!bundle) assert.ok(observations.length >= 10, 'legacy recovery must cross physical receipt pages');
    const sections = new Map(receiptSections.map(section => [section, []]));
    let next = { section: 'header', offset: 0, fragment_offset: 0 };
    let sawBundle = false;
    for (const [index, { query, key, preference, page, chunkPositions }] of observations.entries()) {
        assert.equal(preference, '1');
        assert.equal(query.workspace_id, workspace);
        assert.equal(key, operationId);
        assert.deepEqual(query, index === 0 ? { workspace_id: workspace } : {
            workspace_id: workspace, receipt_id: receipt.receipt_id, section: next.section, offset: String(next.offset),
        });
        assert.equal(page.workspace_id, workspace);
        assert.equal(page.receipt_id, receipt.receipt_id);
        assert.equal(page.ledger_seq, receipt.ledger_seq);
        const chunks = [page.chunk, ...(page.more_chunks ?? [])];
        sawBundle ||= chunks.length > 1;
        const positions = [];
        for (const chunk of chunks) {
            assert.deepEqual(chunk.position, next);
            assert.equal(chunk.fragment, null);
            const { section, offset, fragment_offset: fragmentOffset } = chunk.position;
            const rows = sections.get(section);
            assert.equal(offset, rows.length);
            assert.equal(fragmentOffset, 0);
            rows.push(...chunk.items);
            const expectedCount = section === 'header' ? 1 :
                (section === 'pending_transaction_ids' ? receipt.pending_transaction_ids ?? [] : receipt.write_set_result[section]).length;
            assert.equal(chunk.total, expectedCount);
            assert.ok(rows.length <= expectedCount);
            const following = receiptSections[receiptSections.indexOf(section) + 1];
            next = rows.length < expectedCount ? { section, offset: rows.length, fragment_offset: 0 }
                : following ? { section: following, offset: 0, fragment_offset: 0 } : null;
            assert.deepEqual(chunk.next, next);
            positions.push(`${section}:${offset}:${fragmentOffset}:${chunk.total}:${chunk.items.length}:0:0`);
        }
        assert.equal(chunkPositions, bundle ? positions.join(',') : null);
    }
    assert.equal(next, null);
    assert.equal(sawBundle, bundle);
    const [header] = sections.get('header');
    assert.equal(header.receipt.receipt_id, receipt.receipt_id);
    assert.equal(header.receipt.ledger_seq, receipt.ledger_seq);
    assert.equal(header.receipt.operation_kind, receipt.operation_kind);
    assert.equal(header.receipt.committed, true);
    assert.equal(header.has_pending_transaction_ids, receipt.pending_transaction_ids != null);
    for (const section of receiptSections.slice(1, -1)) assert.deepEqual(sections.get(section), receipt.write_set_result[section]);
    assert.deepEqual(sections.get('pending_transaction_ids'), receipt.pending_transaction_ids ?? []);
}

const backends = postgres ? ['sqlite', 'postgres'] : ['sqlite'];
const receiptModes = backends.flatMap(database => [true, false].map(bundle => ({ database, bundle })));
for (const { database, bundle } of receiptModes) test(
    `the installed CLI resumes the original cash import after the response is lost on ${database} (${bundle ? 'bundled' : 'legacy'} receipt)`,
    async () => {
    const dir = mkdtempSync(join(tmpdir(), 'ft-server-'));
    const reservation = createServer();
    reservation.listen(0, '127.0.0.1');
    await once(reservation, 'listening');
    const port = reservation.address().port;
    await new Promise((resolve) => reservation.close(resolve));
    const origin = `http://127.0.0.1:${port}`;
    const backend = spawn(resolve(__dirname, '../../backend/build/install/backend/bin/backend'), [], {
        env: {
            ...process.env,
            PORT: String(port),
            FT_HOST: '127.0.0.1',
            FT_WEB_ORIGIN: 'http://127.0.0.1:5173',
            FT_IMPORT_STAGING_BACKEND: "memory", FT_IMPORT_STAGING_ALLOW_MEMORY: "1",
            FT_DATABASE_URL: database === 'postgres' ? postgres : `sqlite+pysqlite:///${join(dir, 'ledger_test.db')}`,
        },
        stdio: ['ignore', 'ignore', 'pipe'],
    });
    let backendLogs = '';
    backend.stderr.on('data', (data) => { backendLogs = (backendLogs + data).slice(-5000); });
    const requestedPaths = [];
    const receiptPageObservations = [];
    let writeCount = 0;
    let acceptedConfirmation;
    let sentBody;
    let sentKey;
    let manualWrites = 0;
    let transferWrites = 0;
    let transferReceipt;
    let maintenancePreviews = 0;
    let maintenanceCommit;
    const maintenanceResolutions = [];
    let loseMaintenanceResult = false;
    let afterManualCommit;
    let lostManualRejection;
    let authorization;
    let dropAccountRequest = false;
    let damageAccountReceipt = false;
    let rejectReceiptLookup = false;
    let rejectResultRows = false;
    let disconnected = false;
    let oversizedImportReply;
    const oversizedImportAttempts = [];
    const proxy = createServer(async (req, res) => {
        try {
            const url = new URL(req.url, origin);
            const requestIndex = requestedPaths.push(url.pathname) - 1;
            const isReceiptPage = url.pathname === receiptPages;
            const bundlePreference = req.headers['x-ft-read-page-bundle'];
            if (isReceiptPage && !bundle) delete req.headers['x-ft-read-page-bundle'];
            const body = Buffer.concat(await Array.fromAsync(req));
            if (disconnected) {
                req.socket.destroy();
                return;
            }
            if (oversizedImportReply && req.method === 'POST' && req.url.startsWith('/api/v1/cash-import/write-set?')) {
                oversizedImportAttempts.push(req.headers['idempotency-key']);
                res.writeHead(413, { 'Content-Type': 'application/json' }).end(JSON.stringify(oversizedImportReply));
                return;
            }
            if (dropAccountRequest && req.method === 'POST' && req.url.startsWith('/api/v1/accounts?')) {
                dropAccountRequest = false;
                req.socket.destroy();
                return;
            }
            if (rejectReceiptLookup && req.method === 'GET' && req.url.startsWith('/api/v1/cash-import/write-set/receipt/pages?')) {
                rejectReceiptLookup = false;
                res.writeHead(409, { 'Content-Type': 'application/json' }).end(JSON.stringify({
                    error: { code: 'ledger_base_changed' }, commit_state: 'not_committed',
                }));
                return;
            }
            if (rejectResultRows && req.method === 'GET' && /\/receipt\/[^/?]+\/rows\?/.test(req.url)) {
                rejectResultRows = false;
                res.writeHead(502, { 'Content-Type': 'application/json' }).end('{}');
                return;
            }
            const response = await fetch(origin + req.url, {
                method: req.method,
                headers: {
                    ...req.headers,
                    host: `127.0.0.1:${port}`,
                    'accept-encoding': 'identity',
                },
                body: body.length ? body : undefined,
            });
            const text = await response.text();
            if (isReceiptPage && response.ok) receiptPageObservations.push({
                requestIndex, query: Object.fromEntries(url.searchParams),
                key: req.headers['idempotency-key'], preference: bundlePreference, page: JSON.parse(text),
                chunkPositions: response.headers.get('x-ft-read-page-chunks'),
            });
            if (req.method === 'POST' && req.url === '/api/v1/cashflow/transfer/commands') {
                transferWrites++;
                if (response.ok && transferWrites === 1) {
                    transferReceipt = JSON.parse(text);
                    req.socket.destroy();
                    return;
                }
            }
            if (damageAccountReceipt && req.method === 'GET' && req.url.startsWith('/api/v1/cash-mutations/receipts/by-key?') && response.ok) {
                const receipt = JSON.parse(text);
                if (receipt.operation_kind === 'account_create') {
                    damageAccountReceipt = false;
                    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ ...receipt, account: null }));
                    return;
                }
            }
            if (req.method === 'POST' && req.url === '/api/v1/cash-mutations/plans') maintenancePreviews++;
            if (req.method === 'POST' && req.url === '/api/v1/cash-mutations/resolve') maintenanceResolutions.push(JSON.parse(body));
            if (loseMaintenanceResult && req.method === 'POST' && req.url.endsWith('/commit') && response.ok) {
                loseMaintenanceResult = false;
                maintenanceCommit = { receipt: JSON.parse(text), key: req.headers['idempotency-key'] };
                req.socket.destroy();
                return;
            }
            if (req.method === 'POST' && req.url.startsWith('/api/v1/cash-import/write-set?')) {
                authorization = req.headers.authorization;
                writeCount++;
                if (response.ok && writeCount === 1) {
                    assert.equal(response.status, 202);
                    acceptedConfirmation = JSON.parse(text);
                    sentKey = req.headers['idempotency-key'];
                    sentBody = JSON.parse(body);
                    req.socket.destroy();
                    return;
                }
            }
            if (req.method === 'POST' && req.url === '/api/v1/cash-records/commands') {
                manualWrites++;
                if (response.ok && afterManualCommit) {
                    const done = afterManualCommit;
                    afterManualCommit = undefined;
                    done(JSON.parse(text));
                    req.socket.destroy();
                    return;
                }
                if (response.status === 409) {
                    lostManualRejection = JSON.parse(text);
                    req.socket.destroy();
                    return;
                }
            }
            const readPages = response.headers.get('X-FT-Read-Pages');
            res.writeHead(response.status, { 'Content-Type': 'application/json',
                ...(readPages ? { 'X-FT-Read-Pages': readPages } : {}) }).end(text);
        } catch {
            res.writeHead(502).end('{}');
        }
    });
    try {
        for (let attempt = 0; attempt < 150; attempt++) {
            if (backend.exitCode !== null) assert.fail(`Backend exited: ${backendLogs}`);
            const ready = await fetch(origin + '/health').then((response) => response.ok, () => false);
            if (ready) break;
            if (attempt === 149) assert.fail(`Backend did not start: ${backendLogs}`);
            await sleep(100);
        }
        proxy.listen(0, '127.0.0.1');
        await once(proxy, 'listening');
        const [archive] = JSON.parse(execFileSync('npm', [
            'pack', '--json', '--pack-destination', dir, resolve(__dirname, '../build/npm'),
        ], { encoding: 'utf8' }));
        execFileSync('npm', ['install', '--no-audit', '--no-fund', '--ignore-scripts', join(dir, archive.filename)], { cwd: dir });
        const bin = join(dir, 'node_modules', '.bin', 'ft');
        const env = {
            ...process.env, FT_CLI_SERVER: `http://127.0.0.1:${proxy.address().port}`,
            FT_CLI_STATE_DIR: join(dir, 'state'), FT_CLI_STORAGE_KEY: Buffer.alloc(32, 23).toString('base64'),
        };
        const run = (args, input = '', override = {}, executable = bin) => new Promise((resolve, reject) => {
            const child = execFile(executable, [...args, '--json'], { cwd: dir, env: { ...env, ...override }, timeout: 20000 }, (error, stdout, stderr) => {
                if (error && typeof error.code !== 'number') return reject(error);
                try { resolve({ status: error?.code || 0, value: JSON.parse(stdout), stdout, stderr }); }
                catch (failure) { reject(new Error(`Invalid CLI response: ${stdout} ${stderr}`, { cause: failure })); }
            });
            child.stdin.end(input);
        });
        const ok = async (args, input, override, executable) => {
            const output = await run(args, input, override, executable);
            assert.equal(output.status, 0, JSON.stringify(output));
            return output.value;
        };
        const email = `synthetic-${randomUUID()}@example.test`;
        const password = 'synthetic password both sides';
        await ok(['auth', 'register', '--email', email, '--password-stdin'], password);
        const workspace = (await ok(['workspace', 'create', '--name', 'Receipt integration'])).active_workspace_id;
        const account = (await ok(['account', 'create', '--name', 'Synthetic wallet', '--type', 'cash', '--currency', 'CNY'])).account;
        damageAccountReceipt = true;
        const unproved = await run(['account', 'create', '--name', 'Receipt identity check', '--type', 'cash', '--currency', 'CNY']);
        assert.equal(unproved.value.error?.code, 'result_unknown');
        const proved = await ok(['cash', 'resume', unproved.value.error.operation_id]);
        assert.equal(proved.account.name, 'Receipt identity check');
        const lines = new TextDecoder('gb18030').decode(readFileSync(fixture)).split(/\r?\n/);
        const statement = join(dir, 'synthetic.csv');
        writeFileSync(statement, [...lines.slice(0, 7), lines[9], ''].join('\r\n'));
        const prepared = await ok(['import', 'prepare', statement, '--workspace', workspace]);
        assert.ok(prepared.source_accounts.length > 0);
        const invalidMapping = join(dir, 'invalid-account-choice.json');
        writeFileSync(invalidMapping, JSON.stringify({
            expected_session_revision: Number(prepared.revision), previous_plan_id: null,
            account_selections: [{
                source_account_ref: prepared.source_accounts[0].source_account_ref,
                account_id: '9223372036854775807', expected_account_revision: 1,
            }],
            row_choices: [], relation_choices: [], entry_choices: [],
        }));
        assert.equal((await run(['import', 'review', prepared.batch_id, '--choices', invalidMapping])).value.error?.code, 'account_not_found');
        let revision = prepared.revision;
        for (const group of prepared.source_accounts) {
            const review = await ok(['import', 'map', prepared.batch_id, '--revision', revision,
                '--source-account', group.source_account_ref, '--account', account.account_id, '--account-revision', account.account_revision]);
            revision = review.review_revision;
        }
        const review = await ok(['import', 'review', prepared.batch_id]);
        assert.equal(review.can_commit, true);
        dropAccountRequest = true;
        const lostAccount = await run(['import', 'account', 'create', prepared.batch_id, '--revision', revision,
            '--name', 'Synthetic wallet', '--type', 'cash', '--currency', 'CNY']);
        assert.equal(lostAccount.value.error?.code, 'result_unknown');
        const blocked = await run(['import', 'confirm', prepared.batch_id, '--review', revision]);
        assert.equal(blocked.value.error?.code, 'account_result_unknown');
        assert.equal(writeCount, 0);
        const accountOperation = (await ok(['cash', 'pending'])).operations[0].id;
        const accountRejected = await run(['cash', 'resume', accountOperation]);
        assert.equal(accountRejected.value.error?.code, 'account_name_unavailable');
        const lost = await run(['import', 'confirm', prepared.batch_id, '--review', revision]);
        assert.equal(lost.value.error?.code, 'result_unknown', JSON.stringify(lost));
        assert.equal(lost.value.error.commit_state, 'unknown');
        assert.equal(writeCount, 1);
        assert.equal(sentKey, prepared.batch_id);
        assert.equal(sentBody.base_ledger_seq, review.ledger_seq);
        assert.equal(acceptedConfirmation.operation_id, sentKey);
        assert.equal(acceptedConfirmation.status, 'accepted');

        rejectReceiptLookup = true;
        const failedLookup = await run(['import', 'resume', prepared.batch_id]);
        assert.equal(failedLookup.value.error?.code, 'result_unknown');
        assert.equal(failedLookup.value.error.commit_state, 'unknown');
        assert.equal(writeCount, 1);
        const cancelStart = requestedPaths.length;
        const alreadyCommitted = await ok(['import', 'cancel-confirmation', prepared.batch_id]);
        assert.equal(alreadyCommitted.status, 'committed');
        assert.equal(alreadyCommitted.receipt.receipt_id, alreadyCommitted.receipt_id);
        assert.ok(requestedPaths.slice(cancelStart).includes('/api/v1/cash-import/write-set/receipt/pages'));
        assert.ok(!requestedPaths.slice(cancelStart).some((path) => path.startsWith('/api/v1/ledger/')));
        const localDb = join(env.FT_CLI_STATE_DIR, 'client.sqlite');
        const parentSuffix = `.import.${prepared.batch_id}`;
        const journalSuffix = parentSuffix + '.file.committed-receipt';
        const checkpointRows = (file = localDb) => {
            const database = new DatabaseSync(file, { readOnly: true });
            try {
                const read = database.prepare(
                    'SELECT slot, wrapped_key, payload FROM client_state WHERE substr(slot, -length(?)) = ?');
                return [parentSuffix, journalSuffix].map(suffix => read.get(suffix, suffix));
            } finally {
                database.close();
            }
        };
        const changeCiphertext = slot => {
            const database = new DatabaseSync(localDb);
            try {
                const { payload } = database.prepare('SELECT payload FROM client_state WHERE slot = ?').get(slot);
                payload[12] ^= 1;
                database.prepare('UPDATE client_state SET payload = ? WHERE slot = ?').run(payload, slot);
            } finally {
                database.close();
            }
        };
        const [frozen, previousJournal] = checkpointRows();
        assert.ok(frozen);
        assert.equal(previousJournal, undefined);
        const resumeStart = requestedPaths.length;
        rejectResultRows = true;
        const provisional = await ok(['import', 'resume', prepared.batch_id]);
        assert.equal(provisional.receipt.receipt_id, alreadyCommitted.receipt_id);
        assert.equal(provisional.items_complete, false);
        assert.ok(!Object.hasOwn(provisional, 'page'));
        const coldResumeStart = requestedPaths.length;
        const checkpointed = checkpointRows();
        assert.deepEqual(checkpointed[0], frozen, 'saving the receipt must preserve the encrypted frozen request');
        assert.ok(checkpointed[1], 'the committed receipt must survive a new process');
        disconnected = true;
        try {
            for (const command of ['result', 'resume']) {
                const offline = await ok(['import', command, prepared.batch_id]);
                assert.deepEqual(offline, provisional);
            }
            for (const { slot } of checkpointed) {
                changeCiphertext(slot);
                try {
                    const damaged = await run(['import', 'resume', prepared.batch_id]);
                    assert.deepEqual(damaged.value, { error: { code: 'local_state_unreadable' } });
                } finally {
                    changeCiphertext(slot);
                }
            }
        } finally {
            disconnected = false;
        }
        const newSessionState = mkdtempSync(join(dir, 'receipt-new-session-'));
        copyFileSync(localDb, join(newSessionState, 'client.sqlite'));
        await ok(['auth', 'login', '--email', email, '--password-stdin'], password, { FT_CLI_STATE_DIR: newSessionState });
        assert.deepEqual(checkpointRows(join(newSessionState, 'client.sqlite')), [undefined, undefined]);
        const archivePrefix = `.import.${prepared.batch_id}.file.archive-output-v1`;
        const interruptedArchive = join(dir, 'interrupt-archive.mjs');
        writeFileSync(interruptedArchive, `
            import { StatementSync } from 'node:sqlite';
            const run = StatementSync.prototype.run;
            StatementSync.prototype.run = function (...args) {
                const result = run.apply(this, args);
                if (String(args[1]).includes('.file.archive-output-v1.') && String(args[1]).endsWith('.receipt.0'))
                    process.kill(process.pid, 'SIGKILL');
                return result;
            };
        `);
        await assert.rejects(run(['import', 'resume', prepared.batch_id], '', {
            NODE_OPTIONS: `--import=${pathToFileURL(interruptedArchive)}`,
        }), error => error.signal === 'SIGKILL');
        const derivedSlots = () => {
            const database = new DatabaseSync(localDb);
            try {
                return database.prepare('SELECT slot FROM client_state WHERE instr(slot, ?) > 0 ORDER BY slot')
                    .all(archivePrefix).map(row => row.slot);
            } finally {
                database.close();
            }
        };
        assert.deepEqual(derivedSlots(), [], 'interrupted local archive must roll back every derived row');
        assert.deepEqual(checkpointRows(), checkpointed, 'interrupted archive must keep the original frozen batch and receipt');
        const resumedOutput = await run(['import', 'resume', prepared.batch_id]);
        assert.equal(resumedOutput.status, 0);
        const recovered = resumedOutput.value;
        assert.equal(checkpointRows()[1], undefined, 'complete archive consumes the receipt checkpoint');
        const slots = derivedSlots();
        assert.ok(slots.some(slot => slot.endsWith(archivePrefix)));
        assert.ok(slots.some(slot => slot.endsWith('.receipt.0')));
        assert.ok(slots.some(slot => slot.endsWith('.row.0')));
        const resumePaths = requestedPaths.slice(resumeStart);
        const pages = receiptPageObservations.filter(({ requestIndex }) => requestIndex >= resumeStart && requestIndex < coldResumeStart);
        assert.equal(pages.length, requestedPaths.slice(resumeStart, coldResumeStart).filter(path => path === receiptPages).length);
        checkOriginalReceiptPages(pages, workspace, prepared.batch_id, recovered.receipt, bundle);
        assert.ok(!requestedPaths.slice(coldResumeStart).includes(receiptPages),
            'a committed checkpoint must continue without looking up the receipt again');
        assert.ok(!resumePaths.some(path => path.startsWith('/api/v1/ledger/')));
        assert.ok(!resumePaths.includes('/api/v1/cash-import/write-set/receipt'));
        assert.equal(recovered.receipt.receipt_id, alreadyCommitted.receipt_id);
        assert.deepEqual(recovered.receipt, provisional.receipt);
        const openedOutput = await run(['import', 'result', prepared.batch_id]);
        assert.equal(openedOutput.status, 0);
        const reopened = openedOutput.value;
        assert.deepEqual(reopened, recovered);
        assert.equal(openedOutput.stdout, resumedOutput.stdout);

        const resultSlot = slots.find(slot => slot.endsWith('.receipt.0'));
        const parentSlot = slots.find(slot => slot.endsWith(archivePrefix)).replace('.file.archive-output-v1', '');
        for (const slot of [resultSlot, parentSlot]) {
            changeCiphertext(slot);
            try {
                const damaged = await run(['import', 'result', prepared.batch_id, '--limit', '1']);
                assert.equal(damaged.status, 1);
                assert.deepEqual(damaged.value, { error: { code: 'local_state_unreadable' } });
                assert.equal(damaged.stdout, '{"error":{"code":"local_state_unreadable"}}' + '\n');
            } finally {
                changeCiphertext(slot);
            }
        }
        const oneResult = await ok(['import', 'result', prepared.batch_id, '--limit', '1']);
        assert.deepEqual(oneResult.receipt, reopened.receipt);
        assert.deepEqual(oneResult.page.items, reopened.page.items.slice(0, 1));
        assert.equal(typeof oneResult.receipt.write_set_result.transactions[0].row_revision, 'string');
        assert.equal(reopened.page.nextAfter, null);
        const emptyResult = await ok(['import', 'result', prepared.batch_id, '--offset', String(reopened.page.items.length)]);
        assert.deepEqual(emptyResult.page, { items: [], nextAfter: null });
        const humanResult = await new Promise((resolve, reject) => {
            execFile(bin, ['import', 'result', prepared.batch_id, '--limit', '1'], { cwd: dir, env, timeout: 20000 },
                (error, stdout) => error ? reject(error) : resolve(stdout));
        });
        assert.equal(humanResult.split('\n')[0], `Batch ${prepared.batch_id}  Receipt ${reopened.receipt.receipt_id}`);
        const statusStart = requestedPaths.length;
        const statusProbe = join(dir, 'status-probe.mjs');
        const archiveReads = join(dir, 'status-archive-reads');
        writeFileSync(statusProbe, `
            import { StatementSync } from 'node:sqlite';
            import { appendFileSync } from 'node:fs';
            const get = StatementSync.prototype.get;
            StatementSync.prototype.get = function (...parameters) {
                const row = get.apply(this, parameters);
                if (row?.payload && String(parameters[1]).endsWith('.import.' + process.env.FT_TEST_ARCHIVE_BATCH))
                    appendFileSync(process.env.FT_TEST_ARCHIVE_READ_REPORT, '1');
                return row;
            };
        `);
        const confirmedOperation = await ok(['import', 'status', prepared.batch_id], '', {
            NODE_OPTIONS: `--import=${pathToFileURL(statusProbe)}`,
            FT_TEST_ARCHIVE_BATCH: prepared.batch_id, FT_TEST_ARCHIVE_READ_REPORT: archiveReads,
        });
        assert.deepEqual(requestedPaths.slice(statusStart), ['/api/v1/auth/session']);
        assert.equal(existsSync(archiveReads), false, 'archived status should not read the encrypted batch payload');
        assert.equal(confirmedOperation.status, 'committed');
        assert.equal(confirmedOperation.receipt_id, recovered.receipt.receipt_id);
        assert.equal(confirmedOperation.operation_id, prepared.batch_id);
        const previousPackage = process.env.FT_TEST_ARCHIVED_PREVIOUS_PACKAGE;
        if (previousPackage) {
            const previous = join(dir, 'previous');
            mkdirSync(previous);
            execFileSync('npm', ['install', '--prefix', previous, '--no-audit', '--no-fund', '--ignore-scripts', resolve(previousPackage)]);
            const oldBin = join(previous, 'node_modules/.bin/ft');
            assert.deepEqual(await ok(['import', 'status', prepared.batch_id], '', {}, oldBin), confirmedOperation);
            const oldOutput = await run(['import', 'result', prepared.batch_id], '', {}, oldBin);
            assert.equal(oldOutput.status, 0);
            assert.equal(oldOutput.stdout, openedOutput.stdout);
            const oldCancel = await ok(['import', 'cancel-confirmation', prepared.batch_id], '', {}, oldBin);
            assert.equal(oldCancel.status, 'committed');
            assert.deepEqual(oldCancel.receipt, alreadyCommitted.receipt);
        }
        assert.equal(recovered.receipt.committed, true);
        assert.equal(recovered.items_complete, true);
        assert.equal(recovered.page.items.filter((item) => item.result_kind === 'row' && item.transaction_id).length, 1);
        if (!bundle) {
            assert.equal(writeCount, 1);
            return;
        }
        const stale = await run(['import', 'confirm', prepared.batch_id, '--review', prepared.revision]);
        assert.equal(stale.value.error.code, 'plan_changed');
        assert.equal(writeCount, 1);
        execFileSync(process.execPath, ['--input-type=module', '-e', `
            import { openStore } from './node_modules/finance-tracker-cli/lib/host.mjs';
            const database = openStore(process.env.FT_CLI_SERVER, false);
            const slot = database.slots('').find(slot => slot.endsWith('.import.' + process.argv[1]));
            const batch = JSON.parse(database.read(slot));
            const archive = JSON.parse(batch.result);
            archive.receipt = archive.receipt.replace('"projection_version":null', '"projection_version":9223372036854775807');
            batch.result = JSON.stringify(archive);
            database.write(slot, JSON.stringify(batch));
            database.close(true);
        `, prepared.batch_id], { cwd: dir, env });
        const historical = await ok(['import', 'result', prepared.batch_id]);
        assert.deepEqual(historical, { ...reopened, receipt: { ...reopened.receipt, projection_version: '9223372036854775807' } });
        const legacyStatus = await ok(['import', 'status', prepared.batch_id], '', {
            NODE_OPTIONS: `--import=${pathToFileURL(statusProbe)}`,
            FT_TEST_ARCHIVE_BATCH: prepared.batch_id, FT_TEST_ARCHIVE_READ_REPORT: archiveReads,
        });
        assert.deepEqual(legacyStatus, confirmedOperation);
        assert.equal(existsSync(archiveReads), true, 'a legacy overwrite must follow the original authenticated read');
        const ledger = await ok(['cash', 'list']);
        assert.equal(ledger.page.items.length, 1);
        const balances = await ok(['account', 'show', account.account_id]);
        assert.equal(balances.balances.find((item) => item.currency === 'CNY').balance, '-13.00');

        const rejectedBatch = await ok(['import', 'prepare', statement]);
        const reviewedAgain = join(dir, 'repeat-import-review.json');
        const revisedChoices = { expected_session_revision: Number(rejectedBatch.revision), previous_plan_id: null,
            account_selections: rejectedBatch.source_accounts.map(({ source_account_ref }) => ({ source_account_ref,
                account_id: account.account_id, expected_account_revision: Number(account.account_revision) })),
            row_choices: [], relation_choices: [] };
        writeFileSync(reviewedAgain, JSON.stringify(revisedChoices));
        const initialRejectedPlan = await ok(['import', 'review', rejectedBatch.batch_id, '--choices', reviewedAgain]);
        revisedChoices.expected_session_revision = Number(initialRejectedPlan.review_revision);
        revisedChoices.previous_plan_id = initialRejectedPlan.plan_id;
        writeFileSync(reviewedAgain, JSON.stringify(revisedChoices));
        const rejectedPlan = await ok(['import', 'review', rejectedBatch.batch_id, '--choices', reviewedAgain]);
        assert.equal(rejectedPlan.can_commit, true);
        oversizedImportReply = { error: { code: 'payload_too_large' } };
        const opaque = await run(['import', 'confirm', rejectedBatch.batch_id, '--review', rejectedPlan.review_revision]);
        assert.equal(opaque.value.error.code, 'result_unknown');
        assert.equal(opaque.value.error.commit_state, 'unknown');
        assert.match(opaque.stderr, /ft import: submit_write_set/);
        assert.doesNotMatch(opaque.stderr, /ft import: (read_files|discover_relations)/);
        const listRejectedBatch = async () => (await ok(['import', 'batches'])).batches.find(({ batch_id }) =>
            batch_id === rejectedBatch.batch_id);
        assert.equal((await listRejectedBatch()).status, 'result_pending');
        oversizedImportReply.commit_state = 'not_committed';
        const refusal = await run(['import', 'resume', rejectedBatch.batch_id]);
        assert.equal(refusal.value.error.code, 'payload_too_large');
        assert.equal(refusal.value.error.commit_state, 'not_committed');
        assert.equal((await listRejectedBatch()).status, 'open');
        const retainedImport = await ok(['import', 'resume', rejectedBatch.batch_id]);
        assert.equal(retainedImport.files.length, 1);
        assert.deepEqual(oversizedImportAttempts, [rejectedBatch.batch_id, rejectedBatch.batch_id]);
        oversizedImportReply = undefined;
        assert.equal(writeCount, 1);
        assert.equal((await ok(['cash', 'list'])).page.items.length, 1);

        const add = ['cash', 'add', '--workspace', workspace, '--account', account.account_id, '--amount', '0.123456789012345678',
            '--currency', 'CNY', '--occurred-at', '2026-11-26T01:02:03Z', '--type', 'income', '--subtype', 'not_applicable'];
        const processKilled = spawn(bin, [...add, '--json'], { cwd: dir, env, stdio: 'ignore' });
        const stop = once(processKilled, 'exit');
        const first = new Promise((resolve) => {
            afterManualCommit = (receipt) => {
                processKilled.kill('SIGKILL');
                resolve(receipt);
            };
        });
        let killTimeout;
        const firstReceipt = await Promise.race([first, new Promise((resolve, reject) => {
            killTimeout = setTimeout(() => {
                processKilled.kill('SIGKILL');
                reject(new Error('Manual write did not reach the committed response boundary'));
            }, 15000);
        })]).finally(() => clearTimeout(killTimeout));
        assert.equal((await stop)[1], 'SIGKILL');
        const pending = (await ok(['cash', 'pending'])).operations;
        assert.equal(pending.length, 1);
        const replayed = await ok(['cash', 'resume', pending[0].id]);
        assert.equal(replayed.receipt.receipt_id, firstReceipt.receipt_id);
        assert.equal(manualWrites, 1);
        const another = await ok(add);
        assert.notEqual(another.receipt.receipt_id, firstReceipt.receipt_id);
        assert.equal(manualWrites, 2);

        const incompatible = add.map((argument) => argument === 'CNY' ? 'USD' : argument);
        const rejectedOriginal = await run(incompatible);
        assert.equal(rejectedOriginal.value.error?.code, 'result_unknown');
        assert.equal(lostManualRejection?.error?.code, 'account_changed');
        const failedOperation = (await ok(['cash', 'pending'])).operations[0].id;
        const recoveredRejection = await run(['cash', 'resume', failedOperation]);
        assert.equal(recoveredRejection.value.error?.code, 'account_changed');
        assert.equal(recoveredRejection.value.error?.commit_state, 'not_committed');
        assert.deepEqual((await ok(['cash', 'pending'])).operations, []);
        assert.equal(manualWrites, 3);

        const invitation = await ok(['workspace', 'invite', 'create', '--role', 'viewer']);
        const anonymous = { FT_CLI_STATE_DIR: join(dir, 'anonymous'), FT_CLI_STORAGE_KEY: undefined };
        assert.equal((await ok(['workspace', 'invite', 'preview', invitation.token], '', anonymous)).role, 'viewer');
        const viewer = { ...anonymous, FT_CLI_STORAGE_KEY: Buffer.alloc(32, 27).toString('base64') };
        await ok(['auth', 'register', '--email', `viewer-${randomUUID()}@example.test`, '--password-stdin'], 'synthetic viewer password', viewer);
        const access = await ok(['workspace', 'invite', 'accept', invitation.token], '', viewer);
        assert.equal(access.active_workspace_id, workspace);
        assert.equal(access.workspaces.find((item) => item.id === workspace).role, 'viewer');
        assert.equal((await ok(['cash', 'list'], '', viewer)).page.items.length, 3);
        assert.equal((await run(add, '', viewer)).value.error.code, 'workspace_forbidden');

        const categoryDirectory = await ok(['category', 'list']);
        const parent = await ok(['category', 'create', '--name', 'Synthetic parent', '--revision', categoryDirectory.revision]);
        const parentDirectory = await ok(['category', 'list']);
        const child = await ok(['category', 'create', '--name', 'Synthetic category', '--parent', parent.id,
            '--description', 'Keep this description', '--revision', parentDirectory.revision]);
        const childDirectory = await ok(['category', 'list']);
        const category = await ok(['category', 'edit', child.id, '--name', 'Synthetic renamed category', '--revision', childDirectory.revision]);
        assert.equal(category.parent_id, parent.id);
        assert.equal(category.description, 'Keep this description');
        const current = await ok(['cash', 'list']);
        const projection = current.page.items.find((item) => item.record_id === sentBody.changes.transactions[0].values.record_id)
            || current.page.items.find((item) => item.source_type === 'alipay');
        assert.ok(projection);
        const classified = await ok(['cash', 'categorize', projection.projection_id, '--category', category.id, '--ledger-seq', current.ledger_seq]);
        assert.equal(classified.category_id, category.id);
        const detail = (await ok(['cash', 'record', projection.transaction_id])).record;
        const input = join(dir, 'edit.json');
        writeFileSync(input, JSON.stringify({
            intent: 'edit_entry', transaction_id: detail.transaction_id, expected_revision: Number(detail.row_revision),
        }));
        const invalidPreview = await run(['cash', 'edit', '--input', input]);
        assert.equal(invalidPreview.value.error?.code, 'import_input_invalid');
        assert.equal(maintenancePreviews, 0);
        writeFileSync(input, JSON.stringify({
            intent: 'edit_entry', transaction_id: detail.transaction_id, expected_revision: Number(detail.row_revision),
            entry_id: detail.entry.entry_id, expected_entry_revision: Number(detail.entry.revision), patch: { note: 'synthetic edited note' },
        }));
        const plan = await ok(['cash', 'edit', '--input', input]);
        assert.equal(plan.can_commit, true);
        loseMaintenanceResult = true;
        const unclear = await run(['cash', 'commit', plan.plan_id, '--review', String(plan.plan_revision)]);
        assert.equal(unclear.value.error?.code, 'result_unknown');
        // Recreate the encrypted command record written by the previous ft version.
        execFileSync(process.execPath, ['--input-type=module', '-e', `
            import { openStore } from './node_modules/finance-tracker-cli/lib/host.mjs';
            import assert from 'node:assert/strict';
            const database = openStore(process.env.FT_CLI_SERVER, false);
            const id = process.argv[1];
            const slot = database.slots('').find(slot => slot.endsWith('.command.' + id));
            assert.ok(slot);
            const command = JSON.parse(database.read(slot));
            delete command.planId;
            database.write(slot, JSON.stringify(command));
            database.close(true);
        `, unclear.value.error.operation_id], { cwd: dir, env });
        const edited = await ok(['cash', 'resume', unclear.value.error.operation_id]);
        assert.equal(edited.receipt.committed, true);
        assert.equal(edited.receipt.receipt_id, maintenanceCommit.receipt.receipt_id);
        assert.deepEqual(maintenanceResolutions, [{ plan_id: plan.plan_id, idempotency_key: maintenanceCommit.key }]);
        assert.equal((await ok(['cash', 'show', projection.projection_id])).evidence.projection.note, 'synthetic edited note');

        const next = await ok(['import', 'prepare', join(dir, 'missing.csv'), statement]);
        assert.deepEqual(new Set(next.files.map((file) => file.status)), new Set(['parsed', 'failed']));
        const accountCreate = ['import', 'account', 'create', next.batch_id, '--revision', next.revision,
            '--name', 'Temporary import account', '--type', 'cash', '--currency', 'CNY'];
        const initial = await ok(accountCreate);
        const duplicate = await run(accountCreate);
        assert.equal(duplicate.value.error.code, 'account_name_unavailable');
        assert.equal(duplicate.value.error.commit_state, 'not_committed');
        const supplemented = await ok(['import', 'account', 'currencies', next.batch_id, '--revision', next.revision,
            '--account', initial.account.account_id, '--account-revision', initial.account.account_revision, '--currency', 'USD']);
        assert.deepEqual(supplemented.account.currencies, ['CNY', 'USD']);
        const undone = await ok(['import', 'account', 'undo', next.batch_id, '--revision', next.revision]);
        assert.deepEqual(undone.account_changes.map((item) => item.status), ['restored', 'restored']);
        assert.equal((await run(['account', 'show', initial.account.account_id])).status, 1);
        const cancelled = await ok(['import', 'cancel', next.batch_id, '--revision', next.revision]);
        assert.equal(cancelled.cancelled, true);
        assert.deepEqual(cancelled.account_changes, []);

        const sampleFolder = resolve(fixture, '..');
        const oversized = join(dir, 'oversized.csv');
        writeFileSync(oversized, '');
        truncateSync(oversized, 100 * 1024 * 1024 + 1);
        const formats = await ok(['import', 'prepare', join(sampleFolder, 'wechat-01.xlsx'),
            join(sampleFolder, 'ccb-debit-01.xls'), join(sampleFolder, 'icbc-debit-01.pdf'), oversized]);
        assert.deepEqual(formats.files.map((file) => file.status), ['parsed', 'parsed', 'parsed', 'failed']);
        assert.equal(formats.files[3].code, 'import_file_too_large');
        const listed = (await ok(['import', 'batches'])).batches.find((batch) => batch.batch_id === formats.batch_id);
        assert.equal(listed.file_count, 3);

        const accountData = (await ok(['account', 'show', account.account_id])).account;
        const ensure = (current, currency) => ok(['import', 'account', 'currencies', formats.batch_id, '--revision', formats.revision,
            '--account', current.account_id, '--account-revision', String(current.account_revision), '--currency', currency]);
        const previousLedger = await ok(['cash', 'list']);
        const redundant = await ensure(accountData, ' cNy ');
        assert.equal(redundant.changed, false);
        assert.equal(redundant.account.account_revision, accountData.account_revision);
        assert.equal((await ok(['cash', 'list'])).ledger_seq, previousLedger.ledger_seq);
        await ensure(accountData, 'USD');
        assert.deepEqual((await ok(['import', 'account', 'undo', formats.batch_id, '--revision', formats.revision]))
            .account_changes.map(item => item.status), ['restored']);
        const restored = (await ok(['account', 'show', account.account_id])).account;
        await ensure(restored, 'USD');
        assert.deepEqual((await ok(['import', 'account', 'undo', formats.batch_id, '--revision', formats.revision]))
            .account_changes.map(item => item.status), ['restored']);
        const settled = (await ok(['account', 'show', account.account_id])).account;
        const withUsd = await ensure(settled, 'USD');
        const external = await fetch(origin + `/api/v1/accounts/by-id/${account.account_id}?workspace_id=${workspace}`, {
            method: 'PATCH',
            headers: { Authorization: authorization, 'Content-Type': 'application/json', 'Idempotency-Key': randomUUID() },
            body: JSON.stringify({ expected_revision: Number(withUsd.account.account_revision), patch: { currencies: ['CNY', 'USD', 'EUR'] } }),
        });
        assert.equal(external.status, 200);
        const externalAccount = await external.json();
        const latest = await ensure(externalAccount, 'JPY');
        const conflicted = await ok(['import', 'account', 'undo', formats.batch_id, '--revision', formats.revision]);
        assert.equal(conflicted.account_changes.length, 2);
        assert.ok(conflicted.account_changes.every((item) => item.code === 'account_changed'));
        const latestDetails = await ok(['account', 'show', account.account_id]);
        assert.deepEqual(latestDetails.account.currencies, latest.account.currencies);

        const target = (await ok(['account', 'create', '--name', 'Transfer destination', '--type', 'cash', '--currency', 'CNY'])).account;
        const transfer = await run(['cash', 'transfer', '--from-account', account.account_id, '--to-account', target.account_id,
            '--from-currency', 'CNY', '--to-currency', 'CNY', '--amount', '5.80', '--date', '2026-11-26', '--time', '04:00']);
        assert.equal(transfer.value.error?.code, 'result_unknown');
        const transferRecovery = await ok(['cash', 'resume', transfer.value.error.operation_id]);
        assert.equal(transferRecovery.receipt.receipt_id, transferReceipt.receipt_id);
        assert.equal(transferWrites, 1);
        const targetBalance = await ok(['account', 'show', target.account_id]);
        assert.equal(targetBalance.balances.find(item => item.currency === 'CNY').balance, '5.80');
    } finally {
        if (proxy.listening) await new Promise((resolve) => proxy.close(resolve));
        if (backend.exitCode === null) {
            backend.kill('SIGTERM');
            await once(backend, 'exit');
        }
        rmSync(dir, { recursive: true, force: true });
    }
});
