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
    if (kind !== 'rows') throw new Error('Unsupported count in the ordinary PostgreSQL account diagnostic');
    return Number(query(url, "SELECT count(*) FROM public.cash_transactions WHERE workspace_id=:'workspace' AND deleted_at IS NULL;",
        ['-v', `workspace=${workspace}`]));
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
