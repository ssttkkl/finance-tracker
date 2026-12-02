import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { seed, seedDeletion } from './regular-fixture.mjs';

const fixtureTables = [
    'users', 'workspaces', 'workspace_memberships', 'accounts', 'cash_category_states', 'cash_categories',
    'cash_transactions', 'cash_transaction_components', 'cash_entries', 'cash_entry_members', 'ledger_snapshots',
];
const identities = ['accounts', 'cash_transactions', 'cash_transaction_components'];

export function postgresFixtureUrl(value) {
    const url = new URL(value);
    assert(url.protocol === 'postgresql:' && url.hostname === '127.0.0.1' &&
        /^\/[a-z][a-z0-9_]*_test$/.test(url.pathname) && !url.search && !url.hash,
        'The ordinary fixture requires a dedicated loopback PostgreSQL _test database');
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

function appendFixtureRows(statements, staging, tables, include = () => true) {
    for (const table of tables) {
        const columnInfo = staging.prepare(`PRAGMA table_info(${table})`).all();
        const columns = columnInfo.map(({ name }) => name);
        const jsonColumns = columnInfo.filter(({ type }) => type.toUpperCase() === 'JSON').map(({ name }) => name);
        const select = columns.map((name) => name === 'active' ? 'iif(active, \'true\', \'false\') AS active' : name);
        const rows = staging.prepare(`SELECT ${select.join(', ')} FROM ${table}`).all().filter((row) => include(table, row));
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
        appendFixtureRows(statements, staging, fixtureTables, (table, row) =>
            !(table === 'users' && row.id === owner) && !(table === 'workspaces' && row.id === initialWorkspace));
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
        workspaces: "SELECT count(*) FROM public.workspaces WHERE id=:'workspace';",
        memberships: "SELECT count(*) FROM public.workspace_memberships WHERE workspace_id=:'workspace';",
        activities: "SELECT count(*) FROM public.user_sessions WHERE active_workspace_id=:'workspace';",
        accounts: "SELECT count(*) FROM public.accounts WHERE workspace_id=:'workspace';",
        receipts: "SELECT count(*) FROM public.cash_mutation_receipts WHERE workspace_id=:'workspace';",
        rows: "SELECT count(*) FROM public.cash_transactions WHERE workspace_id=:'workspace' AND deleted_at IS NULL;",
        categories: "SELECT count(*) FROM public.cash_categories WHERE workspace_id=:'workspace';",
    };
    if (!Object.hasOwn(counts, kind)) throw new Error('Unsupported count in the ordinary PostgreSQL diagnostic');
    return Number(query(url, counts[kind], ['-v', `workspace=${workspace}`]));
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

const restoreBalancesSql = `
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
`;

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
        ${restoreBalancesSql}
        COMMIT;
    `, ['-v', `workspace=${workspace}`, '-v', `rows=${JSON.stringify(rows)}`, '-v', `expected=${rows.length}`]);
}

export function postgresRestoreCategoryRows(url, workspace, rows) {
    const entries = rows.map(({ id, entryId }) => ({ id, entry: entryId.slice('cash-entry:'.length) }));
    assert.equal(entries.length, 100);
    restoreCategoryCashRows(url, workspace, entries);
}

export function postgresRemoveAccount(url, workspace, account) {
    query(url, `
        BEGIN;
        SET LOCAL TIME ZONE 'UTC';
        CREATE TEMP TABLE removed (count integer CHECK (count = 1)) ON COMMIT DROP;
        WITH deleted AS (
            DELETE FROM public.accounts WHERE workspace_id=:'workspace' AND id=:'account' RETURNING id
        )
        INSERT INTO removed SELECT count(*) FROM deleted;
        ${restoreBalancesSql}
        COMMIT;
    `, ['-v', `workspace=${workspace}`, '-v', `account=${account}`]);
}

function cashParameters(workspace, lastFixtureId) {
    return ['-v', `workspace=${workspace}`, '-v', `last_id=${lastFixtureId}`];
}

export function postgresDiscardNewCash(url, workspace, lastFixtureId) {
    query(url, `
        BEGIN;
        SET LOCAL TIME ZONE 'UTC';
        DELETE FROM public.transaction_relations WHERE workspace_id=:'workspace'
            AND primary_transaction_id>:'last_id' AND secondary_transaction_id>:'last_id';
        DELETE FROM public.cash_entries WHERE workspace_id=:'workspace' AND root_transaction_id>:'last_id';
        CREATE TEMP TABLE removed (count integer CHECK (count IN (1, 2))) ON COMMIT DROP;
        WITH deleted AS (
            DELETE FROM public.cash_transactions WHERE workspace_id=:'workspace' AND id>:'last_id' RETURNING id
        )
        INSERT INTO removed SELECT count(*) FROM deleted;
        ${restoreBalancesSql}
        COMMIT;
    `, cashParameters(workspace, lastFixtureId));
}

export function postgresNewCash(url, workspace, lastFixtureId) {
    return JSON.parse(query(url, `
        SELECT coalesce(json_agg(r ORDER BY sort_id), '[]') FROM (
            SELECT id AS sort_id, id::text AS id, account_id::text AS account_id, amount::text AS amount, currency, note
            FROM public.cash_transactions WHERE workspace_id=:'workspace' AND id>:'last_id' AND deleted_at IS NULL
        ) r;
    `, cashParameters(workspace, lastFixtureId))).map(({ sort_id, ...row }) => row);
}

export function postgresNewCashLinks(url, workspace, lastFixtureId) {
    return JSON.parse(query(url, `
        SELECT coalesce(json_agg(r), '[]') FROM (
            SELECT kind,state,primary_transaction_id::text AS a,secondary_transaction_id::text AS b
            FROM public.transaction_relations WHERE workspace_id=:'workspace'
                AND primary_transaction_id>:'last_id' AND secondary_transaction_id>:'last_id'
        ) r;
    `, cashParameters(workspace, lastFixtureId)));
}

export function postgresCashRevision(url, id) {
    const row = query(url, `
        SELECT row_to_json(r) FROM (
            SELECT c.row_revision,e.id,e.revision FROM public.cash_transactions c
            JOIN public.cash_entry_members m ON m.workspace_id=c.workspace_id AND m.transaction_id=c.id
            JOIN public.cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id WHERE c.id=:'id'
        ) r;
    `, ['-v', `id=${id}`]);
    if (!row) throw new Error('Fixture entry missing');
    return JSON.parse(row);
}

export function postgresCashNote(url, id) {
    const note = query(url, `
        SELECT to_json(e.note) FROM public.cash_entry_members m
        JOIN public.cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id WHERE m.transaction_id=:'id';
    `, ['-v', `id=${id}`]);
    return note ? JSON.parse(note) : undefined;
}

export function postgresReceiptId(url, workspace, key) {
    return query(url, `
        SELECT id FROM public.cash_mutation_receipts WHERE workspace_id=:'workspace' AND idempotency_key=:'key';
    `, ['-v', `workspace=${workspace}`, '-v', `key=${key}`]) || null;
}

export function postgresCategoryRevision(url, workspace) {
    return Number(query(url, "SELECT revision FROM public.cash_category_states WHERE workspace_id=:'workspace';",
        ['-v', `workspace=${workspace}`]));
}

export function postgresCaptureCategory(url, id) {
    const row = query(url, "SELECT row_to_json(c) FROM public.cash_categories c WHERE id=:'id';", ['-v', `id=${id}`]);
    return row ? JSON.parse(row) : undefined;
}

export function postgresRestoreCategory(url, row) {
    query(url, `
        BEGIN;
        INSERT INTO public.cash_categories SELECT * FROM json_populate_record(NULL::public.cash_categories, :'row');
        UPDATE public.cash_category_states SET revision=revision+1 WHERE workspace_id=:'workspace';
        UPDATE public.workspaces SET ledger_seq=ledger_seq+1 WHERE id=:'workspace';
        COMMIT;
    `, ['-v', `workspace=${row.workspace_id}`, '-v', `row=${JSON.stringify(row)}`]);
}

export function postgresRestoreMember(url, workspace, user) {
    query(url, `
        INSERT INTO public.workspace_memberships (workspace_id,user_id,role,created_at)
        VALUES (:'workspace', :'user', 'viewer', '2025-01-01T00:00:00Z');
    `, ['-v', `workspace=${workspace}`, '-v', `user=${user}`]);
}

export function postgresSeedDeletion(url, id, owner) {
    assert(/^00000000-0000-4005-8000-[0-9]{12}$/.test(id), 'Unexpected disposable workspace ID');
    const staging = new DatabaseSync(':memory:');
    try {
        staging.exec(readFileSync('compose/backend/src/main/resources/schema/sqlite-baseline.sql', 'utf8'));
        staging.prepare('INSERT INTO users (id,email,password_hash,created_at) VALUES (?,?,?,?)').run(
            owner, 'perf-fixture-owner@example.test', 'fixture-without-login', '2025-01-01 00:00:00.000000');
        // Original generator allocates monotonically. No client request runs during this controller action.
        for (const table of identities) {
            const previous = Number(query(url, `SELECT last_value FROM public.${table}_id_seq;`));
            assert(Number.isSafeInteger(previous + 1000) && previous > 0, 'Unexpected fixture identity sequence');
            staging.prepare('INSERT INTO sqlite_sequence (name,seq) VALUES (?, ?)').run(table, previous);
        }
        seedDeletion(staging, id, owner);
        const statements = ['BEGIN;', "SET LOCAL TIME ZONE 'UTC';"];
        appendFixtureRows(statements, staging, [
            'workspaces', 'workspace_memberships', 'user_sessions', 'accounts', 'cash_transactions',
            'cash_transaction_components', 'cash_entries', 'cash_entry_members',
        ]);
        for (const table of identities) {
            statements.push(`SELECT setval(pg_get_serial_sequence('public.${table}', 'id'), (SELECT max(id) FROM public.${table}));`);
        }
        statements.push('COMMIT;');
        query(url, statements.join('\n'));
    } finally {
        staging.close();
    }
}

export function postgresDeleteDeletionRemainder(url, id) {
    assert.equal(postgresRowCount(url, 'workspaces', id), 0, 'Deleted workspace still exists');
    query(url, "DELETE FROM public.user_sessions WHERE id LIKE '00000000-0000-4003-8000-%';");
}
