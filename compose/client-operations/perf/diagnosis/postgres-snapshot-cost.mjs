import { execFileSync } from 'node:child_process';
import { performance } from 'node:perf_hooks';

const probeSchema = 'ft_snapshot_probe';
const testDatabase = /^[a-z][a-z0-9_]*_test$/;
const localHosts = new Set(['127.0.0.1', '[::1]', 'localhost']);

function target(databaseUrl) {
    const url = new URL(databaseUrl);
    const database = url.pathname.slice(1);
    if (!['postgres:', 'postgresql:'].includes(url.protocol) || !localHosts.has(url.hostname) ||
        !testDatabase.test(database) || url.search || url.hash) {
        throw new Error('Snapshot costs require an explicit loopback PostgreSQL _test database');
    }
    return { url: url.href, database };
}

function sql(database, query, variables = {}) {
    const parameters = Object.entries(variables).flatMap(([name, value]) => ['-v', name + '=' + value]);
    try {
        return execFileSync('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', ...parameters, database.url],
            { input: query, encoding: 'utf8', timeout: 30_000, stdio: ['pipe', 'pipe', 'pipe'] }).trim();
    } catch {
        throw new Error('PostgreSQL snapshot cost query failed for ' + database.database);
    }
}

function walPosition(database) {
    const position = sql(database, 'SELECT pg_current_wal_insert_lsn()::text;');
    if (!/^[0-9A-F]+\/[0-9A-F]+$/.test(position)) throw new Error('Invalid PostgreSQL WAL position');
    return position;
}

function parseUsage(database) {
    return JSON.parse(sql(database, `
WITH tables AS (
    SELECT n.nspname AS schema_name, c.relname AS table_name, c.oid AS oid, c.reltoastrelid AS toast,
           EXISTS (
               SELECT FROM pg_attribute a
               WHERE a.attrelid = c.oid AND a.attname = 'workspace_id' AND NOT a.attisdropped AND a.attnum > 0
           ) AS has_workspace
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname IN ('public', '${probeSchema}') AND c.relkind = 'r'
)
SELECT json_build_object(
    'serverVersionNum', current_setting('server_version_num')::integer,
    'database', current_database(),
    'blockSize', current_setting('block_size')::integer,
    'fullPageWrites', current_setting('full_page_writes'),
    'walCompression', current_setting('wal_compression'),
    'databaseBytes', pg_database_size(current_database()),
    'clusterWalBytes', CASE WHEN has_function_privilege('pg_catalog.pg_ls_waldir()', 'EXECUTE')
        THEN (SELECT COALESCE(sum(size), 0) FROM pg_ls_waldir()) ELSE NULL END,
    'tables', COALESCE((
        SELECT json_agg(json_build_object(
            'schema', schema_name, 'table', table_name, 'hasWorkspace', has_workspace,
            'heapMainBytes', pg_relation_size(oid, 'main'),
            'heapFsmBytes', pg_relation_size(oid, 'fsm'),
            'heapVmBytes', pg_relation_size(oid, 'vm'),
            'indexesBytes', pg_indexes_size(oid),
            'toastHeapMainBytes', CASE WHEN toast <> 0 THEN pg_relation_size(toast, 'main') ELSE 0 END,
            'toastHeapFsmBytes', CASE WHEN toast <> 0 THEN pg_relation_size(toast, 'fsm') ELSE 0 END,
            'toastHeapVmBytes', CASE WHEN toast <> 0 THEN pg_relation_size(toast, 'vm') ELSE 0 END,
            'toastIndexesBytes', CASE WHEN toast <> 0 THEN pg_indexes_size(toast) ELSE 0 END,
            'totalBytes', pg_total_relation_size(oid)
        ) ORDER BY schema_name, table_name) FROM tables
    ), '[]'::json)
);
`));
}

// SQL identifiers originate in the catalog and require identifier escaping even in a test database.
function identifier(name) {
    return '"' + name.replaceAll('"', '""') + '"';
}

export function snapshotStorage(databaseUrl, workspace) {
    const database = target(databaseUrl);
    if (typeof workspace !== 'string' || !workspace.length || workspace.includes('\0')) {
        throw new Error('Snapshot costs require an explicit workspace');
    }
    const usage = parseUsage(database);
    if (usage.database !== database.database) throw new Error('Resolved unexpected PostgreSQL database');
    const counters = usage.tables.filter(table => table.schema === probeSchema && table.hasWorkspace);
    if (counters.length) {
        const query = counters.map((table, index) => {
            const relation = identifier(table.schema) + '.' + identifier(table.table);
            return `SELECT ${index} AS ordinal, count(*) AS rows FROM ${relation} WHERE workspace_id = :'workspace'`;
        }).join(' UNION ALL ');
        const counts = sql(database, 'SELECT rows FROM (' + query + ') counts ORDER BY ordinal;', {workspace})
            .split('\n').map(Number);
        if (counts.length !== counters.length || counts.some(count => !Number.isSafeInteger(count) || count < 0)) {
            throw new Error('Invalid PostgreSQL probe row counts');
        }
        counters.forEach((table, index) => { table.workspaceRows = counts[index]; });
    }
    return usage;
}

// Measure actual callback completion (including any first-read generation) and WAL from an exclusive cluster.
// Take storage observations outside this call. Never subtract the process RSS or change the open transaction.
export async function measureSnapshotAction(databaseUrl, action) {
    const database = target(databaseUrl);
    const before = walPosition(database);
    const started = performance.now();
    const value = await action();
    const elapsedMs = performance.now() - started;
    const after = walPosition(database);
    const walBytes = Number(sql(database, "SELECT pg_wal_lsn_diff(:'after'::pg_lsn, :'before'::pg_lsn);", {before, after}));
    if (!Number.isSafeInteger(walBytes) || walBytes < 0) throw new Error('Invalid PostgreSQL WAL delta');
    return { value, elapsedMs, walBytes, walBefore: before, walAfter: after };
}

export function snapshotStorageCsv(checkpoints) {
    const fields = [
        'arm', 'checkpoint', 'database', 'schema', 'table', 'workspaceRows', 'heapMainBytes', 'heapFsmBytes',
        'heapVmBytes', 'indexesBytes', 'toastHeapMainBytes', 'toastHeapFsmBytes', 'toastHeapVmBytes',
        'toastIndexesBytes', 'totalBytes', 'databaseBytes', 'clusterWalBytes',
    ];
    const csv = value => '"' + String(value ?? '').replaceAll('"', '""') + '"';
    const rows = checkpoints.flatMap(({arm, checkpoint, storage}) => storage.tables.map(table =>
        ({arm, checkpoint, database: storage.database, databaseBytes: storage.databaseBytes, clusterWalBytes: storage.clusterWalBytes, ...table})));
    return [fields.join(','), ...rows.map(row => fields.map(field => csv(row[field])).join(','))].join('\n') + '\n';
}
