import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { seed } from '../regular-fixture.mjs';

const fixtureTables = [
    'users', 'workspaces', 'workspace_memberships', 'accounts', 'cash_category_states', 'cash_categories',
    'cash_transactions', 'cash_transaction_components', 'cash_entries', 'cash_entry_members', 'ledger_snapshots',
];
const identities = ['accounts', 'cash_transactions', 'cash_transaction_components'];

export function postgresFixtureUrl(value) {
    const url = new URL(value);
    assert(['postgres:', 'postgresql:'].includes(url.protocol) && /^\/[a-z][a-z0-9_]*_test$/.test(url.pathname),
        'Ordinary PostgreSQL diagnostic requires an explicit dedicated _test database');
    return url.href;
}

function query(url, input, parameters = []) {
    try {
        return execFileSync('psql', ['-XqAt', '--dbname', url, '-v', 'ON_ERROR_STOP=1', ...parameters],
            { input, encoding: 'utf8', timeout: 120_000, stdio: ['pipe', 'pipe', 'pipe'] }).trim();
    } catch (failure) {
        throw new Error('Ordinary PostgreSQL fixture command failed', { cause: failure.stderr?.trim() });
    }
}

// Use the registered SQLite seed itself as a typed data generator for this parity diagnostic.
// Only PostgreSQL serves requests, and its version journal triggers stay enabled.
export function seedPostgresFixture(url, ownerEmail, initialWorkspace) {
    const owner = query(url, "SELECT id FROM public.users WHERE email=:'owner';", ['-v', `owner=${ownerEmail}`]);
    assert(owner, 'Authenticated PostgreSQL fixture owner not found');
    const staging = new DatabaseSync(':memory:');
    try {
        staging.exec(readFileSync('compose/backend/src/main/resources/schema/sqlite-baseline.sql', 'utf8'));
        staging.prepare('INSERT INTO users (id,email,password_hash,created_at) VALUES (?, ?, ?, ?)').run(
            owner, ownerEmail, 'fixture-without-login', '2025-01-01 00:00:00.000000');
        staging.prepare('INSERT INTO workspaces (id,name,created_at) VALUES (?, ?, ?)').run(
            initialWorkspace, 'Perf primary workspace', '2025-01-01 00:00:00.000000');
        const fixture = seed(staging, ownerEmail, initialWorkspace);
        const statements = ['BEGIN;', "SET LOCAL TIME ZONE 'UTC';",
            "UPDATE public.workspaces SET ledger_seq=1 WHERE id=:'initial_workspace' AND ledger_seq=0;"];
        for (const table of fixtureTables) {
            const columnInfo = staging.prepare(`PRAGMA table_info(${table})`).all();
            const columns = columnInfo.map(({ name }) => name);
            const jsonColumns = columnInfo.filter(({ type }) => type.toUpperCase() === 'JSON').map(({ name }) => name);
            const select = columns.map((name) => name === 'active' ? 'iif(active, \'true\', \'false\') AS active' : name);
            const rows = staging.prepare(`SELECT ${select.join(', ')} FROM ${table}`).all().filter((row) =>
                !(table === 'users' && row.id === owner) && !(table === 'workspaces' && row.id === initialWorkspace));
            if (!rows.length) continue;
            for (const row of rows) {
                for (const column of jsonColumns) {
                    if (row[column] !== null) row[column] = JSON.parse(row[column]);
                }
            }
            const payload = JSON.stringify(rows);
            assert(!payload.includes('$ft_fixture$'), 'Unexpected fixture delimiter');
            statements.push(`INSERT INTO public.${table} (${columns.join(', ')})
                SELECT ${columns.join(', ')} FROM json_populate_recordset(NULL::public.${table}, $ft_fixture$${payload}$ft_fixture$);`);
        }
        for (const table of identities) {
            statements.push(`SELECT setval(pg_get_serial_sequence('public.${table}', 'id'), (SELECT max(id) FROM public.${table}));`);
        }
        statements.push('COMMIT;');
        query(url, statements.join('\n'), ['-v', `initial_workspace=${initialWorkspace}`]);
        return fixture;
    } finally {
        staging.close();
    }
}

export function postgresLedgerRevision(url, workspace) {
    return Number(query(url, "SELECT ledger_seq FROM public.workspaces WHERE id=:'workspace';", ['-v', `workspace=${workspace}`]));
}

export function postgresRowCount(url, kind, workspace) {
    const counts = {
        rows: "SELECT count(*) FROM public.cash_transactions WHERE workspace_id=:'workspace' AND deleted_at IS NULL;",
        categories: "SELECT count(*) FROM public.cash_categories WHERE workspace_id=:'workspace';",
    };
    if (!Object.hasOwn(counts, kind)) throw new Error('Unsupported count in the ordinary PostgreSQL diagnostic');
    return Number(query(url, counts[kind], ['-v', `workspace=${workspace}`]));
}

export function postgresSeedEvidence(url, workspaces, account) {
    const shapes = workspaces.map((workspace) => JSON.parse(query(url, `
        SELECT json_build_object(
            'accounts', (SELECT count(*) FROM public.accounts WHERE workspace_id=w.id),
            'rows', (SELECT count(*) FROM public.cash_transactions WHERE workspace_id=w.id),
            'entries', (SELECT count(*) FROM public.cash_entries WHERE workspace_id=w.id),
            'components', (SELECT count(*) FROM public.cash_transaction_components WHERE workspace_id=w.id),
            'members', (SELECT count(*) FROM public.cash_entry_members WHERE workspace_id=w.id),
            'categories', (SELECT count(*) FROM public.cash_categories WHERE workspace_id=w.id),
            'ledgerSeq', w.ledger_seq,
            'journalHead', h.epoch IS NOT NULL)
        FROM public.workspaces w JOIN public.ledger_change_heads h ON h.workspace_id=w.id WHERE w.id=:'workspace';
    `, ['-v', `workspace=${workspace}`])));
    assert.deepEqual(shapes.map(({ ledgerSeq, journalHead, ...shape }) => shape), [
        { accounts: 50, rows: 3000, entries: 3000, components: 3000, members: 3000, categories: 0 },
        { accounts: 50, rows: 0, entries: 0, components: 0, members: 0, categories: 0 },
        { accounts: 50, rows: 10000, entries: 10000, components: 10000, members: 10000, categories: 1000 },
    ]);
    assert.deepEqual(shapes.map(({ ledgerSeq }) => ledgerSeq), [3, 1, 1]);
    assert(shapes.every(({ journalHead }) => journalHead));
    const restored = JSON.parse(query(url, `
        SELECT row_to_json(v) FROM (
            SELECT a.name, a.revision, a.currencies, s.payload #>> ARRAY['accounts','cash',a.id::text,'CNY'] AS balance
            FROM public.accounts a JOIN public.ledger_snapshots s ON s.workspace_id=a.workspace_id
            WHERE a.id=:'account' AND a.workspace_id=:'workspace'
        ) v;
    `, ['-v', `account=${account}`, '-v', `workspace=${workspaces[0]}`]));
    assert.deepEqual(restored, { name: 'Perf account 0', revision: 3, currencies: ['CNY'], balance: '-163.20' });
    return { postgresVersion: query(url, 'SHOW server_version;'), shapes, restored };
}

export async function encryptedClientEvidence(root, origin, master, workspace) {
    process.env.FT_CLI_STATE_DIR = root;
    process.env.FT_CLI_STORAGE_KEY = master;
    const { openStore } = await import('../production-host.mjs');
    const store = openStore(origin, false);
    assert(!store.error, 'Could not authenticate existing shared client storage');
    let format;
    try {
        const binding = JSON.parse(store.read('session'));
        const slot = store.workspaceSlot(binding.token, binding.session.user.email, workspace);
        const manifest = store.readLedgerManifest(slot);
        assert.equal(manifest?.workspace, workspace);
        assert.equal(manifest.ledgerSeq, '1', 'Expected the original account directory cache generation');
        store.verifyLedgerSnapshot(slot, manifest);
        format = manifest.format;
    } finally {
        store.close(false);
    }
    const path = root + '/client.sqlite';
    const database = new DatabaseSync(path, { readOnly: true });
    try {
        const result = database.prepare(`
            SELECT count(*) AS encryptedLedgerSlots, max(length(payload)) AS maxEncryptedBytes
            FROM client_state
            WHERE slot LIKE '%.snapshot.%' AND length(wrapped_key)=60 AND typeof(payload)='blob'
                AND instr(payload, 'Perf statement 0')=0
        `).get();
        assert(result.encryptedLedgerSlots >= 1 && result.maxEncryptedBytes > 1000,
            'Expected an encrypted ledger slot from the real shared client');
        return { ...result, format, authenticated: true };
    } finally {
        database.close();
    }
}

export function postgresCategoryAssignments(url, workspace, ids, category) {
    const entries = ids.map((id) => id.slice('cash-entry:'.length));
    return Number(query(url, `
        SELECT count(*) FROM public.cash_entries
        WHERE workspace_id=:'workspace' AND id IN (SELECT json_array_elements_text(:'entries'))
            AND category_id IS NOT DISTINCT FROM (:'category'::json #>> '{}');
    `, ['-v', `workspace=${workspace}`, '-v', `entries=${JSON.stringify(entries)}`,
        '-v', `category=${JSON.stringify(category)}`]));
}

function categoryRestoreState(url, workspace, rows) {
    return JSON.parse(query(url, `
        WITH picked AS (
            SELECT id, entry FROM json_to_recordset(:'rows') AS r(id bigint, entry text)
        ), row_state AS (
            SELECT t.id, t.deleted_at IS NULL AS active, t.amount::text AS amount, t.row_revision,
                e.id AS entry, e.revision AS entry_revision, e.category_id, m.standalone_values,
                (SELECT count(*) FROM public.cash_transaction_components c
                    WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id) AS components
            FROM picked p
            JOIN public.cash_transactions t ON t.id=p.id AND t.workspace_id=:'workspace'
            LEFT JOIN public.cash_entries e ON e.id=p.entry AND e.workspace_id=t.workspace_id
            LEFT JOIN public.cash_entry_members m ON m.entry_id=e.id AND m.transaction_id=t.id AND m.workspace_id=t.workspace_id
        )
        SELECT json_build_object(
            'sequence', w.ledger_seq, 'epoch', h.epoch, 'balanceVersion', s.version,
            'rows', (SELECT json_agg(r ORDER BY r.id) FROM row_state r),
            'balance', s.payload::jsonb - 'updated_at'
        )
        FROM public.workspaces w JOIN public.ledger_change_heads h ON h.workspace_id=w.id
        JOIN public.ledger_snapshots s ON s.workspace_id=w.id WHERE w.id=:'workspace';
    `,
    ['-v', `workspace=${workspace}`, '-v', `rows=${JSON.stringify(rows)}`]));
}

function restoreCategoryCashRows(url, workspace, rows) {
    query(url, `
        BEGIN;
        SET LOCAL TIME ZONE 'UTC';
        CREATE TEMP TABLE target (id bigint PRIMARY KEY, entry text NOT NULL) ON COMMIT DROP;
        INSERT INTO target SELECT id, entry FROM json_to_recordset(:'rows') AS r(id bigint, entry text);
        CREATE TEMP TABLE restored (count int CHECK (count = :'expected'::int)) ON COMMIT DROP;
        WITH changed AS (
            UPDATE public.cash_transactions t SET deleted_at=NULL, deleted_by='', delete_reason=''
            FROM target r WHERE t.workspace_id=:'workspace' AND t.id=r.id AND t.deleted_at IS NOT NULL
            RETURNING t.id
        )
        INSERT INTO restored SELECT count(*) FROM changed;
        INSERT INTO public.cash_entries
            (id,workspace_id,root_transaction_id,revision,note,counterparty,counterparty_account,
                counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT r.entry,t.workspace_id,t.id,1,t.note,t.counterparty,t.counterparty_account,t.counterparty_account_attrs,'[]',t.id
        FROM public.cash_transactions t JOIN target r ON t.id=r.id WHERE t.workspace_id=:'workspace';
        INSERT INTO public.cash_entry_members
            (workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT t.workspace_id,t.id,r.entry,json_build_object('category_id',t.category_id,'note',t.note,
            'counterparty',t.counterparty,'counterparty_account',t.counterparty_account,
            'counterparty_account_attrs',t.counterparty_account_attrs),'[]'
        FROM public.cash_transactions t JOIN target r ON t.id=r.id WHERE t.workspace_id=:'workspace';
        CREATE TEMP TABLE balances_are_cny (valid boolean CHECK (valid)) ON COMMIT DROP;
        INSERT INTO balances_are_cny SELECT NOT EXISTS (
            SELECT 1 FROM public.cash_transactions WHERE workspace_id=:'workspace' AND state='posted' AND deleted_at IS NULL
                AND (currency <> 'CNY' OR amount <> round(amount,2))
        ) AND NOT EXISTS (SELECT 1 FROM public.accounts WHERE workspace_id=:'workspace' AND type <> 'cash');
        WITH amounts AS (
            SELECT a.id, coalesce(sum(t.amount),0) AS amount
            FROM public.accounts a LEFT JOIN public.cash_transactions t ON a.workspace_id=t.workspace_id AND a.id=t.account_id
                AND t.state='posted' AND t.deleted_at IS NULL
            WHERE a.workspace_id=:'workspace' GROUP BY a.id
        ), snapshot AS (
            SELECT json_build_object('updated_at','2025-01-01T00:00:00Z','accounts',json_build_object(
                'cash',json_object_agg(id,json_build_object('CNY',to_char(amount,'FM999999999999999990.00'))),
                'loan','{}'::json,'lend','{}'::json,'security','{}'::json)) AS payload FROM amounts
        )
        UPDATE public.ledger_snapshots s SET payload=snapshot.payload,version=s.version+1,
            updated_at='2025-01-01T00:00:00Z' FROM snapshot WHERE s.workspace_id=:'workspace';
        UPDATE public.workspaces SET ledger_seq=ledger_seq+1 WHERE id=:'workspace';
        COMMIT;
    `, ['-v', `workspace=${workspace}`, '-v', `rows=${JSON.stringify(rows)}`, '-v', `expected=${rows.length}`]);
}

export function postgresRestoreCategoryRows(url, workspace, rows) {
    const entries = rows.map(({ id, entryId }) => ({ id, entry: entryId.slice('cash-entry:'.length) }));
    assert.equal(entries.length, 100);
    const before = categoryRestoreState(url, workspace, entries);
    assert.equal(before.rows.length, entries.length);
    assert(before.rows.every((row) => !row.active && row.entry === null && row.components === 1));
    const invalid = entries.with(entries.length - 1, { ...entries.at(-1), id: '-1' });
    assert.throws(() => restoreCategoryCashRows(url, workspace, invalid),
        (error) => typeof error.cause === 'string' && error.cause.includes('restored_count_check'));
    assert.deepEqual(categoryRestoreState(url, workspace, entries), before, 'Rejected fixture restore must roll back every write');
    restoreCategoryCashRows(url, workspace, entries);
    const after = categoryRestoreState(url, workspace, entries);
    assert.equal(after.sequence, before.sequence + 1);
    assert.equal(after.balanceVersion, before.balanceVersion + 1);
    assert.notEqual(after.epoch, before.epoch, 'Real triggers invalidate this full-row fixture restoration');
    assert.deepEqual(after.rows.map(({ id, entry }) => [String(id), entry]), entries.map(({ id, entry }) => [id, entry]));
    assert(after.rows.every((row, index) => row.active && row.components === 1 && row.entry_revision === 1 &&
        row.row_revision === before.rows[index].row_revision && row.amount === before.rows[index].amount &&
        row.category_id === null && row.standalone_values.category_id === null));
    return { rowsRestored: after.rows.length, ledgerSeqBefore: before.sequence, ledgerSeqAfter: after.sequence,
        forcedRollbackVerified: true, epochChanged: true };
}
