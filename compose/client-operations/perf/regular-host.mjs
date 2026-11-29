import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { closeSync, mkdtempSync, openSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer, request } from 'node:http';
import { once } from 'node:events';
import { join, resolve } from 'node:path';
import { tmpdir } from 'node:os';
import { DatabaseSync } from 'node:sqlite';
import { setTimeout as sleep } from 'node:timers/promises';
import { ordinaryImportSources, ordinaryLedgerCsv } from './cli-fixture.mjs';
import { cashOracle, seed, seedDeletion, deleteDeletionRemainder, restoreBalances, restoreMember, rowCount } from './regular-fixture.mjs';
import { forwardedLoopbackHeaders } from './loopback-headers.mjs';

async function listen(server) {
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return server.address().port;
}

async function reservePort() {
    const reservation = createServer();
    const port = await listen(reservation);
    await new Promise((done) => reservation.close(done));
    return port;
}

export async function startRegularHost() {
    const postgresFixture = process.env.FT_ORDINARY_TEST_PG;
    const postgresSupport = postgresFixture && await import('./diagnosis/regular-postgres-fixture.mjs');
    const postgresUrl = postgresSupport ? postgresSupport.postgresFixtureUrl(postgresFixture) : null;
    const root = mkdtempSync(join(tmpdir(), 'ft-operations-perf-'));
    const databasePath = join(root, 'ledger_test.db');
    const artifacts = process.env.FT_PERF_ARTIFACTS;
    const logPath = join(artifacts ?? root, 'regular-backend.log');
    const backendPort = await reservePort();
    const output = openSync(logPath, 'w');
    const backend = spawn(process.env.FT_PERF_KTOR ?? resolve('compose/backend/build/install/backend/bin/backend'), [], {
        env: {
            ...process.env,
            PORT: String(backendPort),
            FT_HOST: '127.0.0.1',
            FT_WEB_ORIGIN: 'http://127.0.0.1:5173',
            FT_DATABASE_URL: postgresUrl ?? `sqlite+pysqlite:///${databasePath}`,
            FT_IMPORT_STAGING_BACKEND: 'memory',
            FT_IMPORT_STAGING_ALLOW_MEMORY: '1',
        },
        stdio: ['ignore', output, output],
    });
    closeSync(output);
    let startupFailure;
    let stoppingBackend = false;
    backend.once('error', (error) => { startupFailure = error; });
    if (artifacts) {
        backend.once('exit', (code, signal) => {
            try {
                writeFileSync(join(artifacts, 'regular-backend-exit.json'),
                    JSON.stringify({ code, signal, requested: stoppingBackend }) + '\n');
            } catch (error) {
                process.stderr.write(`ordinary benchmark could not record backend exit (${error.code ?? 'write_failed'})\n`);
            }
        });
    }
    const requests = [];
    let dropResponse;
    const proxy = createServer((incoming, outgoing) => {
        const entry = { method: incoming.method, path: incoming.url };
        if (incoming.method === 'GET' && incoming.url.startsWith('/api/v1/cash-import/write-set/receipt')) {
            entry.receiptKey = incoming.headers['idempotency-key'];
        }
        requests.push(entry);
        const upstream = request({
            hostname: '127.0.0.1', port: backendPort, path: incoming.url, method: incoming.method,
            agent: false,
            headers: { ...forwardedLoopbackHeaders(incoming.headers), host: `127.0.0.1:${backendPort}` },
        }, (response) => {
            entry.status = response.statusCode;
            entry.requestId = response.headers['x-request-id'];
            if (dropResponse === incoming.method + ' ' + incoming.url.split('?')[0] && entry.status >= 200 && entry.status < 300) {
                dropResponse = undefined;
                response.resume();
                response.once('end', () => incoming.socket.destroy());
                return;
            }
            outgoing.writeHead(response.statusCode, forwardedLoopbackHeaders(response.headers));
            response.pipe(outgoing);
        });
        upstream.on('error', (error) => outgoing.destroy(error));
        incoming.on('error', (error) => upstream.destroy(error));
        incoming.pipe(upstream);
    });
    // Keep the ordinary benchmark connection policy consistent across client processes.
    proxy.maxRequestsPerSocket = 1;
    try {
        for (let attempt = 0; attempt < 150; attempt++) {
            if (startupFailure) throw startupFailure;
            if (backend.exitCode !== null) throw new Error(readFileSync(logPath, 'utf8'));
            if (await fetch(`http://127.0.0.1:${backendPort}/health`).then((response) => response.ok, () => false)) break;
            if (attempt === 149) throw new Error('Performance backend did not become healthy');
            await sleep(100);
        }
        const port = await listen(proxy);
        const sqlite = postgresUrl ? null : new DatabaseSync(databasePath);
        sqlite?.exec('PRAGMA foreign_keys=ON; PRAGMA busy_timeout=8000');
        const master = randomBytes(32).toString('base64');
        let fixture;
        let sessionWorkspaceName;
        let accountAccessToken;
        let importFiles;
        let importWorkspace;
        return {
            origin: `http://127.0.0.1:${port}`,
            configuration() { return { root, master, origin: this.origin, fixtureSeeded: fixture !== undefined }; },
            initialSessionWorkspaceName(name) {
                if (name !== undefined) {
                    if (sessionWorkspaceName !== undefined) throw new Error('Initial session workspace name is already set');
                    sessionWorkspaceName = name;
                }
                return sessionWorkspaceName;
            },
            saveAccountAccess(token) {
                if (accountAccessToken !== undefined) throw new Error('Ordinary account access is already prepared');
                accountAccessToken = token;
            },
            accountAccess() {
                if (accountAccessToken === undefined) throw new Error('Ordinary account access was not prepared');
                return accountAccessToken;
            },
            seed(owner, initialWorkspace) {
                if (fixture) throw new Error('Ordinary fixture was already seeded');
                fixture = postgresUrl
                    ? postgresSupport.seedPostgresFixture(postgresUrl, owner, initialWorkspace)
                    : seed(sqlite, owner, initialWorkspace);
                if (process.env.FT_PERF_ARTIFACTS) {
                    writeFileSync(join(process.env.FT_PERF_ARTIFACTS, 'ordinary-shared-fixture.json'), JSON.stringify({
                        backend: postgresUrl ? 'Ktor with dedicated PostgreSQL' : 'Ktor with a fresh SQLite database',
                        workspaces: fixture.workspaces.length,
                        membersInPrimaryWorkspace: fixture.members.length + 1,
                        accountsInPrimaryWorkspace: fixture.accounts.length,
                        rowsInPrimaryWorkspace: fixture.rows.length,
                        primaryWorkspaceFactsSha256: fixture.cashDigest,
                        categoriesInCategoryWorkspace: fixture.categories.length,
                        rowsInCategoryWorkspace: fixture.categoryRows.length,
                    }, null, 2) + '\n');
                }
            },
            fixture(group) {
                if (!fixture) throw new Error('Ordinary fixture is missing');
                const { rows, workspaces, accounts, members, owner, categories, categoryRows, cashDigest } = fixture;
                const workspace = workspaces[0];
                switch (group) {
                    case 'session':
                        return { workspace, emptyWorkspace: workspaces[1], member: members[0], owner };
                    case 'account':
                        return { workspace, account: accounts[0] };
                    case 'cash':
                        return {
                            workspace,
                            account: accounts[0],
                            transferAccount: accounts[1],
                            cash: cashOracle(rows, accounts[0]),
                            cashInputs: rows.slice(0, 100).map(({ id, entryId }) => ({ id, entryId })),
                            cashPrimary: { amount: rows[0].amount, note: rows[0].note },
                            cashAssociation: { sourceRef: rows[3].sourceRef, amount: rows[3].amount },
                            cashEnd: rows.at(-1).id,
                            cashDigest,
                        };
                    case 'category':
                        return {
                            workspace,
                            categoryWorkspace: workspaces[2],
                            firstCategory: categories[0],
                            secondCategory: categories[1],
                            unusedCategory: categories[999],
                            categoryRows: categoryRows.slice(0, 100).map(({ id, entryId }) => ({ id, entryId })),
                        };
                    case 'import':
                        return { workspace };
                    default:
                        throw new Error('Unknown ordinary fixture group');
                }
            },
            seedDeletion(id, owner) {
                if (postgresUrl) return postgresSupport.postgresSeedDeletion(postgresUrl, id, owner);
                return seedDeletion(sqlite, id, owner);
            },
            deleteDeletionRemainder(id) {
                if (postgresUrl) return postgresSupport.postgresDeleteDeletionRemainder(postgresUrl, id);
                return deleteDeletionRemainder(sqlite, id);
            },
            restoreMember(workspace, user) {
                if (postgresUrl) return postgresSupport.postgresRestoreMember(postgresUrl, workspace, user);
                return restoreMember(sqlite, workspace, user);
            },
            removeAccount(workspace, account) {
                if (postgresUrl) {
                    if (workspace !== fixture.workspaces[0] || fixture.accounts.includes(account)) {
                        throw new Error('Only the newly created primary fixture account may be removed');
                    }
                    return postgresSupport.postgresRemoveAccount(postgresUrl, workspace, account);
                }
                sqlite.prepare('DELETE FROM accounts WHERE workspace_id=? AND id=?').run(workspace, account);
                restoreBalances(sqlite, workspace);
                sqlite.prepare('UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=?').run(workspace);
            },
            discardNewCash(workspace, lastFixtureId) {
                if (postgresUrl) {
                    if (workspace !== fixture.workspaces[0] || lastFixtureId !== fixture.rows.at(-1).id) {
                        throw new Error('Only rows after the final primary fixture transaction may be removed');
                    }
                    return postgresSupport.postgresDiscardNewCash(postgresUrl, workspace, lastFixtureId);
                }
                sqlite.exec('BEGIN IMMEDIATE');
                try {
                    sqlite.prepare(`DELETE FROM transaction_relations WHERE workspace_id=?
                        AND primary_transaction_id>? AND secondary_transaction_id>?`)
                        .run(workspace, lastFixtureId, lastFixtureId);
                    sqlite.prepare('DELETE FROM cash_entries WHERE workspace_id=? AND root_transaction_id>?')
                        .run(workspace, lastFixtureId);
                    sqlite.prepare('DELETE FROM cash_transactions WHERE workspace_id=? AND id>?').run(workspace, lastFixtureId);
                    restoreBalances(sqlite, workspace);
                    sqlite.prepare('UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=?').run(workspace);
                    sqlite.exec('COMMIT');
                } catch (error) {
                    sqlite.exec('ROLLBACK');
                    throw error;
                }
            },
            newCash(workspace, lastFixtureId) {
                if (postgresUrl) return postgresSupport.postgresNewCash(postgresUrl, workspace, lastFixtureId);
                return sqlite.prepare(`SELECT id,account_id,amount,currency,note FROM cash_transactions
                    WHERE workspace_id=? AND id>? AND deleted_at IS NULL ORDER BY id`).all(workspace, lastFixtureId)
                    .map((row) => ({ ...row, id: String(row.id), account_id: String(row.account_id) }));
            },
            newCashLinks(workspace, lastFixtureId) {
                if (postgresUrl) return postgresSupport.postgresNewCashLinks(postgresUrl, workspace, lastFixtureId);
                return sqlite.prepare(`SELECT kind,state,primary_transaction_id AS a,secondary_transaction_id AS b
                    FROM transaction_relations WHERE workspace_id=? AND primary_transaction_id>? AND secondary_transaction_id>?`)
                    .all(workspace, lastFixtureId, lastFixtureId)
                    .map((row) => ({ ...row, a: String(row.a), b: String(row.b) }));
            },
            cashRevision(id) {
                if (postgresUrl) return postgresSupport.postgresCashRevision(postgresUrl, id);
                const result = sqlite.prepare(`SELECT c.row_revision,e.id,e.revision FROM cash_transactions c
                    JOIN cash_entry_members m ON m.workspace_id=c.workspace_id AND m.transaction_id=c.id
                    JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id WHERE c.id=?`).get(id);
                if (!result) throw new Error('Fixture entry missing');
                return result;
            },
            cashNote(id) {
                if (postgresUrl) return postgresSupport.postgresCashNote(postgresUrl, id);
                return sqlite.prepare(`SELECT e.note FROM cash_entry_members m
                    JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id WHERE m.transaction_id=?`).get(id)?.note;
            },
            categoryRevision(workspace) {
                if (postgresUrl) return postgresSupport.postgresCategoryRevision(postgresUrl, workspace);
                return Number(sqlite.prepare('SELECT revision FROM cash_category_states WHERE workspace_id=?').get(workspace)?.revision ?? 0);
            },
            ledgerRevision(workspace) {
                if (postgresUrl) return postgresSupport.postgresLedgerRevision(postgresUrl, workspace);
                return Number(sqlite.prepare('SELECT ledger_seq FROM workspaces WHERE id=?').get(workspace).ledger_seq);
            },
            categoryAssignmentCount(workspace, ids, category) {
                if (postgresUrl) return postgresSupport.postgresCategoryAssignments(postgresUrl, workspace, ids, category);
                const match = sqlite.prepare('SELECT category_id FROM cash_entries WHERE workspace_id=? AND id=?');
                return ids.filter((id) => match.get(workspace, id.slice('cash-entry:'.length))?.category_id === category).length;
            },
            captureCategory(id) {
                if (postgresUrl) return postgresSupport.postgresCaptureCategory(postgresUrl, id);
                return sqlite.prepare(`SELECT id,workspace_id,parent_id,parent_scope_key,name,normalized_name,description,
                    category_path,depth,sort_order,revision,created_at,updated_at FROM cash_categories WHERE id=?`).get(id);
            },
            restoreCategory(row) {
                if (postgresUrl) return postgresSupport.postgresRestoreCategory(postgresUrl, row);
                sqlite.prepare(`INSERT INTO cash_categories (id,workspace_id,parent_id,parent_scope_key,name,normalized_name,
                    description,category_path,depth,sort_order,revision,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)`)
                    .run(...Object.values(row));
                sqlite.prepare('UPDATE cash_category_states SET revision=revision+1 WHERE workspace_id=?').run(row.workspace_id);
                sqlite.prepare('UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=?').run(row.workspace_id);
            },
            restoreDeletedRows(workspace, rows) {
                if (postgresUrl) return postgresSupport.postgresRestoreCategoryRows(postgresUrl, workspace, rows);
                sqlite.exec('BEGIN IMMEDIATE');
                try {
                    const restore = sqlite.prepare(`UPDATE cash_transactions SET deleted_at=NULL, deleted_by='', delete_reason=''
                        WHERE workspace_id=? AND id=? AND deleted_at IS NOT NULL`);
                    const restoreEntry = sqlite.prepare(`INSERT INTO cash_entries
                        (id,workspace_id,root_transaction_id,revision,note,counterparty,counterparty_account,
                         counterparty_account_attrs,manual_fields,identity_transaction_id)
                        SELECT ?,?,id,1,note,counterparty,counterparty_account,counterparty_account_attrs,'[]',id
                        FROM cash_transactions WHERE workspace_id=? AND id=?`);
                    const restoreMember = sqlite.prepare(`INSERT INTO cash_entry_members
                        (workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
                        SELECT ?,id,?,json_object('category_id',category_id,'note',note,'counterparty',counterparty,
                            'counterparty_account',counterparty_account,'counterparty_account_attrs',json(counterparty_account_attrs)),'[]'
                        FROM cash_transactions WHERE workspace_id=? AND id=?`);
                    for (const row of rows) {
                        if (restore.run(workspace,row.id).changes !== 1) throw new Error('Fixture row was not soft-deleted');
                        const entry = row.entryId.slice('cash-entry:'.length);
                        restoreEntry.run(entry,workspace,workspace,row.id);
                        restoreMember.run(workspace,entry,workspace,row.id);
                    }
                    restoreBalances(sqlite, workspace);
                    sqlite.prepare('UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=?').run(workspace);
                    sqlite.exec('COMMIT');
                } catch (error) {
                    sqlite.exec('ROLLBACK');
                    throw error;
                }
            },
            count(kind, workspace) {
                return postgresUrl ? postgresSupport.postgresRowCount(postgresUrl, kind, workspace) :
                    rowCount(sqlite, kind, workspace);
            },
            receiptId(workspace, key) {
                if (postgresUrl) return postgresSupport.postgresReceiptId(postgresUrl, workspace, key);
                return sqlite.prepare('SELECT id FROM cash_mutation_receipts WHERE workspace_id=? AND idempotency_key=?')
                    .get(workspace, key)?.id ?? null;
            },
            async waitForReceipt(workspace, key) {
                const deadline = performance.now() + 120_000;
                do {
                    const receipt = this.receiptId(workspace, key);
                    if (receipt) return receipt;
                    await sleep(100);
                } while (performance.now() < deadline);
                throw new Error('The original import receipt did not finish before the resume test');
            },
            requestMark() { return requests.length; },
            requestCount(mark, method, path) {
                return requests.slice(mark).filter((item) =>
                    item.method === method && item.path.split('?')[0] === path).length;
            },
            cashImportReceiptStarts(mark, workspace, key, pagePath) {
                return requests.slice(mark).filter((entry) => {
                    if (entry.method !== 'GET') return false;
                    const url = new URL(entry.path, this.origin);
                    const params = url.searchParams;
                    if (params.get('workspace_id') !== workspace) return false;
                    if (url.pathname === pagePath) {
                        return entry.receiptKey === key &&
                            !['receipt_id', 'section', 'offset', 'fragment_offset'].some((name) => params.has(name));
                    }
                    if (url.pathname === '/api/v1/cash-import/write-set/receipt') return entry.receiptKey === key;
                    return url.pathname === '/api/v1/cash-mutations/receipts/by-key' && params.get('key') === key;
                }).length;
            },
            writeCount(mark) {
                return requests.slice(mark).filter(({ method, path }) =>
                    !['GET', 'HEAD', 'OPTIONS'].includes(method) && !path.startsWith('/api/v1/cash-mutations/resolve')).length;
            },
            dropReply(method, path) { dropResponse = method + ' ' + path; },
            async backendDuration(mark, method, path) {
                const matched = requests.slice(mark).filter((item) =>
                    item.method === method && item.path.split('?')[0] === path && item.status === 200);
                if (matched.length !== 1 || !matched[0].requestId) throw new Error('Expected one successful backend request');
                const id = matched[0].requestId;
                for (let i = 0; i < 30; i++) {
                    const line = readFileSync(logPath, 'utf8').split('\n').find((entry) => entry.includes(`http_request request_id=${id} `));
                    if (line) {
                        const ms = Number(/duration_ms=(\d+)/.exec(line)?.[1]);
                        if (Number.isFinite(ms)) return Math.max(ms, 0.001);
                    }
                    await sleep(20);
                }
                throw new Error('Backend timing missing');
            },
            prepareImportFixtures() {
                if (importFiles) throw new Error('Ordinary import files are already prepared');
                const sources = ordinaryImportSources();
                const replacement = 'preview-replacement.csv';
                const ledger = ordinaryLedgerCsv();
                const digest = createHash('sha256');
                for (const [name, content] of [ledger, ...sources]) {
                    writeFileSync(join(root, name), content);
                    digest.update(name + '\0');
                    digest.update(content);
                }
                writeFileSync(join(root, replacement), sources[0][1].replace('合成日用品', '合成替换日用品'));
                importFiles = {
                    names: sources.map(([name]) => name),
                    replacement,
                    ledgerName: ledger[0],
                    summary: { ledgerRows: 3000, sourceFiles: 3, sourceRows: 1000, posted: 985,
                        duplicates: 10, unpaidClosed: 5, sha256: digest.digest('hex') },
                };
                return importFiles;
            },
            saveImportWorkspace(id, name, account) {
                if (importWorkspace) throw new Error('Ordinary import workspace is already prepared');
                importWorkspace = { id, name, account };
            },
            preparedImport() {
                if (!importFiles) throw new Error('Ordinary import files were not prepared');
                return { files: importFiles, workspace: importWorkspace ?? null };
            },
            writeFixture(name, content) { writeFileSync(join(root, name), content); },
            async close() {
                sqlite?.close();
                proxy.closeAllConnections();
                await new Promise((done) => proxy.close(done));
                if (backend.exitCode === null && backend.signalCode === null && backend.pid) {
                    stoppingBackend = true;
                    backend.kill();
                    await once(backend, 'exit');
                }
                if (process.env.FT_PERF_KEEP_TEST_DATA !== '1') rmSync(root, { recursive: true, force: true });
            },
        };
    } catch (error) {
        proxy.close();
        if (backend.exitCode === null && backend.signalCode === null) {
            stoppingBackend = true;
            backend.kill();
        }
        throw error;
    }
}
