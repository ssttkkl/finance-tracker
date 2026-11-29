\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'cash_adjacent_snapshot_test' OR EXISTS (SELECT FROM workspaces) THEN
        RAISE EXCEPTION 'This seed requires the dedicated empty test database';
    END IF;
END
$$;
BEGIN;
INSERT INTO workspaces (id, name, ledger_seq, created_at)
VALUES ('00000000-0000-4000-8000-000000000007', 'Synthetic read phase workspace', 3, '2026-01-01 00:00:00+00');
INSERT INTO users (id, email, password_hash, created_at)
VALUES ('00000000-0000-4000-8000-000000000008', 'snapshot-phases@example.invalid', 'unused', '2026-01-01 00:00:00+00');
INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at)
VALUES ('00000000-0000-4000-8000-000000000007', '00000000-0000-4000-8000-000000000008', 'editor', '2026-01-01 00:00:00+00');
INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, expires_at, created_at)
VALUES ('00000000-0000-4000-8000-000000000009', '00000000-0000-4000-8000-000000000008',
    :'token_digest', '00000000-0000-4000-8000-000000000007', '2099-01-01 00:00:00+00', '2026-01-01 00:00:00+00');
INSERT INTO accounts (workspace_id, name, type, metadata_json, created_at, updated_at, currencies)
VALUES ('00000000-0000-4000-8000-000000000007', 'Synthetic cash', 'cash', '{}', '2026-01-01 00:00:00+00', '2026-01-01 00:00:00+00', '["CNY"]');
INSERT INTO cash_transactions (
    workspace_id, account_id, source_type, record_id, manual_overrides, occurred_at,
    amount, currency, record_type, record_origin, created_at)
SELECT accounts.workspace_id, accounts.id, 'alipay', n::text, '{}', '2026-01-01 00:00:00+00',
       '-10', 'CNY', 'consumption', 'legacy', '2026-01-01 00:00:00+00'
FROM accounts CROSS JOIN generate_series(1, 12724) n ORDER BY n;
WITH documents AS (
    SELECT kind, json_build_object(
        'start', '2026-01-01T00:00:00+08:00', 'end', '2026-02-01T00:00:00+08:00',
        'complete', true, 'evidence', 'synthetic source date range' || left(md5(kind::text), 27), 'filters', '{}'::json,
        'start_inclusive', true, 'end_inclusive', false, 'time_precision', 'second',
        'strategy_version', 'source-coverage-v1', 'document_key', NULL::text,
        'page_total', NULL::int, 'page_fingerprints', '{}'::json
    ) coverage
    FROM generate_series(0, 3) kind
), bindings AS (
    SELECT n, (n - 1) % 12724 + 1 AS transaction_id, (n - 1) / 9640 AS kind,
           left(encode(sha256(convert_to('synthetic-id-' || n, 'UTF8')), 'hex'), 52) AS identity
    FROM generate_series(1, 38558) n
)
INSERT INTO cash_source_bindings (
    workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key,
    identity_kind, identity_key, identity_strength, stable_evidence_key, strategy_version,
    coverage, created_at, updated_at)
SELECT '00000000-0000-4000-8000-000000000007', b.transaction_id,
       (ARRAY['alipay', 'wechat', 'icbc_credit', 'ccb_debit'])[b.kind + 1],
       'account', 'fixture-account-' || repeat('a', 34), 'provider_id', b.identity, 'provider',
       left(b.identity, 24), 'fixture-source-identity-v1', d.coverage, '2026-01-01 00:00:00+00', '2026-01-01 00:00:00+00'
FROM bindings b JOIN documents d USING (kind) ORDER BY b.n;
COMMIT;
ANALYZE cash_source_bindings;
