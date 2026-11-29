import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const section = 'cash_transactions';
const bundledRows = 8192;
const groupSize = 16;
const maximumRowBytes = 64 * 1024;
const rules = 'cash-rules-v1';

// The exact raw selection in LedgerSnapshotRepository.cashTransactions, in column order.
// Fixed scalars use the same 132-byte upper bound as fitsSnapshotFetchBatch.
const columns = [
  ['id', 'fixed'], ['account_id', 'fixed'], ['state', 'text'], ['record_origin', 'text'],
  ['manual_transfer_id', 'text'], ['row_revision', 'fixed'], ['cash_granularity', 'text'], ['source_type', 'text'],
  ['record_id', 'text'], ['source_payload', 'json'], ['relation_metadata', 'json'], ['source_fingerprint', 'text'],
  ['manual_overrides', 'json'], ['occurred_at', 'fixed'], ['amount', 'fixed'], ['currency', 'text'],
  ['counterparty', 'text'], ['counterparty_account', 'text'], ['counterparty_account_attrs', 'json'], ['note', 'text'],
  ['category_id', 'text'], ['record_type', 'text'], ['record_subtype', 'text'], ['created_at', 'fixed'],
  ['deleted_at', 'fixed'], ['deleted_by', 'text'], ['delete_reason', 'text'],
];

const readReport = (directory, name) => JSON.parse(readFileSync(join(directory, name), 'utf8'));
const digestPattern = /^[0-9a-f]{64}$/;

export function pageWindows(details) {
  const refresh = details.requestReports.filter(report => report.flow === 'refreshed-snapshot');
  assert.equal(refresh.length, 1);
  assert.deepEqual(refresh[0].errors, []);
  const pages = refresh[0].requests.filter(request => request.page !== undefined);
  assert.equal(pages.length, 16, 'Expected complete formal 16-page refresh');
  let expectedOffset = 0;
  const windows = pages.flatMap((page, pageIndex) => {
    assert.equal(page.status, 200);
    assert.ok(page.bundled);
    assert.match(page.responseSha256, digestPattern);
    const items = page.pageChunks.filter(chunk => chunk.section === section);
    if (pageIndex > 3) assert.equal(items.length, 0);
    else assert.equal(items.length, 1);
    return items.map(chunk => {
      assert.equal(chunk.total, 12724);
      assert.equal(chunk.offset, expectedOffset);
      assert.equal(chunk.fragmentOffset, 0);
      assert.equal(chunk.fragmentTotal, 0);
      assert.equal(chunk.fragmentBytes, 0);
      assert.ok(Number.isSafeInteger(chunk.rows) && chunk.rows > 0 && chunk.rows <= bundledRows);
      if (pageIndex > 0) assert.deepEqual(page.page, { section, offset: chunk.offset, fragmentOffset: 0 });
      expectedOffset += chunk.rows;
      return { page: pageIndex + 1, offset: chunk.offset, emitted: chunk.rows,
        limit: bundledRows };
    });
  });
  assert.equal(expectedOffset, 12724);
  return windows;
}

/** One metadata extraction per scoped row, shared by all overlapping candidate windows. */
export function sqlForWindows(identity, windows) {
  assert.match(identity.workspaceHash, digestPattern);
  assert.match(identity.v3.epochHash, digestPattern);
  assert.equal(identity.v3.seq, '3');
  for (const window of windows) {
    for (const number of Object.values(window)) assert.ok(Number.isSafeInteger(number) && number >= 0);
  }
  assert.ok(windows.length > 0);
  const sized = columns.map(([name, type]) => type === 'fixed' ? '132'
    : `coalesce(pg_catalog.pg_column_size(t.${name})::bigint, 0) + 4`);
  const compressed = columns.filter(([, type]) => type !== 'fixed').map(([name, type]) =>
    `when pg_catalog.pg_column_compression(t.${name}) is not null then '${type}:${name}'`);
  // The field crossing the summed row bound is positional. It is not necessarily the widest field.
  const firstOver = columns.map(([name, type], index) => index === columns.length - 1
    ? `else '${type}:${name}'`
    : `when wire_bytes - (${sized.slice(index + 1).map((_, i) => `c${index + i + 1}`).join(' + ')}) > ${maximumRowBytes} then '${type}:${name}'`);
  const columnTypes = columns.map(([name, type]) => {
    const sqlType = type === 'json' ? 'json' : type === 'text' ? (['note', 'delete_reason'].includes(name) ? 'text' : 'varchar')
      : ['id', 'account_id', 'row_revision'].includes(name) ? 'int8' : name === 'amount' ? 'numeric' : 'timestamptz';
    return `('${name}', '${sqlType}')`;
  });
  const valueRows = windows.map(({page, offset, emitted, limit}) => `(${page}, ${offset}, ${emitted}, ${limit})`);
  return `
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';
SET LOCAL lock_timeout = '500ms';
WITH
expected_column(name, type) AS (VALUES ${columnTypes.join(', ')}),
matched_column AS (
  SELECT a.attname, t.typname FROM pg_catalog.pg_attribute AS a
  JOIN pg_catalog.pg_type AS t ON t.oid = a.atttypid
  JOIN expected_column AS e ON e.name = a.attname AND e.type = t.typname
  WHERE a.attrelid = 'public.cash_transactions'::regclass AND a.attnum > 0 AND NOT a.attisdropped
    AND (a.attname <> 'amount' OR a.atttypmod = ((38 << 16) | 18) + 4)
),
scope AS MATERIALIZED (
  SELECT w.id FROM public.workspaces AS w
  JOIN public.ledger_change_heads AS h ON h.workspace_id = w.id
  WHERE w.ledger_seq = 3
    AND pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(w.id, 'UTF8')), 'hex') = '${identity.workspaceHash}'
    AND pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
      pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
        'ledger-change-v1/' || extract(epoch FROM pg_catalog.pg_postmaster_start_time())::text || '/' ||
        h.epoch::text || '/${rules}', 'UTF8')), 'hex'), 'UTF8')), 'hex') = '${identity.v3.epochHash}'
),
windows(page, row_offset, emitted, row_limit) AS (VALUES ${valueRows.join(', ')}),
metadata AS MATERIALIZED (
  SELECT row_number() OVER (ORDER BY t.id) - 1 AS position,
    ${sized.map((size, i) => `(${size}) AS c${i}`).join(', ')},
    CASE ${compressed.join(' ')} END AS first_compressed
  FROM public.cash_transactions AS t JOIN scope ON scope.id = t.workspace_id
),
bounds AS (
  SELECT *, 7 + ${sized.map((_, i) => `c${i}`).join(' + ')} AS wire_bytes FROM metadata
),
rows AS MATERIALIZED (
  SELECT position, first_compressed, wire_bytes,
    CASE WHEN wire_bytes > ${maximumRowBytes} THEN
      CASE ${firstOver.join(' ')} END
    END AS first_oversize
  FROM bounds
),
window_rows AS MATERIALIZED (
  SELECT windows.*, rows.*, (position - row_offset) / ${groupSize} AS group_index
  FROM windows JOIN rows ON position >= row_offset AND position < row_offset + row_limit
),
grouped AS (
  SELECT page, group_index, count(*) AS size,
    bool_and(first_compressed IS NULL AND first_oversize IS NULL) AS safe
  FROM window_rows GROUP BY page, group_index
),
window_results AS (
  SELECT page, row_offset, emitted, row_limit, count(*) AS selected,
    count(first_compressed) AS compressed, count(first_oversize) AS oversized,
    count(*) FILTER (WHERE first_compressed IS NOT NULL OR first_oversize IS NOT NULL) AS blocked,
    count(*) FILTER (WHERE position < row_offset + emitted AND
      (first_compressed IS NOT NULL OR first_oversize IS NOT NULL)) AS emitted_blocked,
    max(wire_bytes) AS max_wire_bound,
    (array_agg(first_compressed ORDER BY position) FILTER (WHERE first_compressed IS NOT NULL))[1] AS first_compressed_field,
    (array_agg(first_oversize ORDER BY position) FILTER (WHERE first_oversize IS NOT NULL))[1] AS first_oversize_crossing_field
  FROM window_rows GROUP BY page, row_offset, emitted, row_limit
)
SELECT json_build_object('scopes', (SELECT count(*) FROM scope),
  'transaction_rows', (SELECT count(*) FROM rows),
  'matching_projection_columns', (SELECT count(*) FROM matched_column),
  'eligible_settings', current_setting('server_version_num')::integer >= 140000 AND
    current_setting('server_encoding') = 'UTF8' AND current_setting('client_encoding') = 'UTF8' AND
    current_setting('DateStyle') LIKE 'ISO,%',
  'windows', (SELECT json_agg(summary ORDER BY page) FROM (
    SELECT window_results.*,
      (SELECT count(*) FROM grouped WHERE grouped.page = window_results.page AND size = ${groupSize}) AS full_groups,
      (SELECT count(*) FROM grouped WHERE grouped.page = window_results.page AND size = ${groupSize} AND safe) AS safe_full_groups,
      (SELECT bool_and(safe) FROM grouped WHERE grouped.page = window_results.page AND size < ${groupSize}) AS safe_partial_group
    FROM window_results
  ) AS summary));
ROLLBACK;`;
}

function psql(url, sql) {
  const result = spawnSync('psql', ['-XqAt', '-v', 'ON_ERROR_STOP=1', '--dbname', url.href], {
    input: sql, encoding: 'utf8', timeout: 15_000, maxBuffer: 256 * 1024,
  });
  if (result.status !== 0) throw new Error('Read-only PostgreSQL metadata probe failed');
  return result.stdout.trim();
}

function main(report) {
  const admin = new URL(process.env.FT_PERF_PG_ADMIN_URL);
  assert.ok(admin.protocol === 'postgresql:' && admin.hostname === '127.0.0.1' &&
    admin.pathname === '/postgres' && !admin.search && !admin.hash, 'Expected the dedicated loopback provisioner');
  const head = readReport(report, 'head/large-details.json');
  const replay = readReport(report, 'head/replay/large-details.json');
  const http = readReport(report, 'head-http.json');
  assert.equal(head.checks.completed, true);
  assert.equal(replay.checks.completed, true);
  assert.equal(http.valid, true); // Resource failures remain in the unchanged formal report.
  const identity = head.ledgerReplay.identity;
  assert.deepEqual(identity, replay.ledgerReplay.identity);
  const windows = pageWindows(head);
  assert.deepEqual(windows, pageWindows(replay));
  const database = psql(admin, `BEGIN READ ONLY;
    SELECT datname FROM pg_catalog.pg_database WHERE datname ~ '^ft_perf_head_[0-9]+_test$'; ROLLBACK;`);
  assert.ok(/^ft_perf_head_[0-9]+_test$/.test(database), 'Expected exactly one owned head database');
  admin.pathname = '/' + database;
  const summary = JSON.parse(psql(admin, sqlForWindows(identity, windows)));
  assert.equal(summary.scopes, 1, 'The v3 workspace and epoch must match the formal evidence');
  assert.equal(summary.matching_projection_columns, columns.length);
  assert.equal(summary.transaction_rows, 12724);
  assert.equal(summary.windows.length, windows.length);
  for (const row of summary.windows) {
    assert.equal(row.selected, Math.min(12724 - row.row_offset, row.row_limit));
    row.would_select_16 = summary.eligible_settings && row.blocked === 0;
  }
  writeFileSync(join(report, 'maximum-transaction-fetch-windows.json'), JSON.stringify({
    scope: 'Committed original v3, after all formal measurement windows',
    head: head.environment.git, ...summary,
  }, null, 2) + '\n');
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    assert.equal(process.argv.length, 3, 'Expected the maximum report directory');
    main(resolve(process.argv[2]));
  } catch {
    console.error('Maximum transaction fetch-window diagnostic did not produce evidence');
    process.exitCode = 1;
  }
}
