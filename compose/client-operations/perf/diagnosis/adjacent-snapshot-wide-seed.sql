\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'cash_adjacent_snapshot_test' OR NOT EXISTS (
        SELECT FROM workspaces WHERE id = '00000000-0000-4000-8000-000000000007'
    ) THEN
        RAISE EXCEPTION 'This control requires the dedicated synthetic page database';
    END IF;
END
$$;
BEGIN;
INSERT INTO workspaces (id, name, ledger_seq, created_at)
VALUES ('00000000-0000-4000-8000-00000000000a', 'Synthetic wide page workspace', 3, '2026-01-01 00:00:00+00');
INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at)
VALUES ('00000000-0000-4000-8000-00000000000a', '00000000-0000-4000-8000-000000000008', 'editor', '2026-01-01 00:00:00+00');
INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, expires_at, created_at)
VALUES ('00000000-0000-4000-8000-00000000000b', '00000000-0000-4000-8000-000000000008',
    :'token_digest', '00000000-0000-4000-8000-00000000000a', '2099-01-01 00:00:00+00', '2026-01-01 00:00:00+00');
INSERT INTO accounts (workspace_id, name, type, metadata_json, created_at, updated_at, currencies)
VALUES ('00000000-0000-4000-8000-00000000000a', 'Synthetic wide account', 'cash', '{}',
    '2026-01-01 00:00:00+00', '2026-01-01 00:00:00+00', '["CNY"]');
WITH inserted AS (
    INSERT INTO cash_transactions (
       workspace_id, account_id, source_type, record_id, manual_overrides, occurred_at,
       amount, currency, record_type, record_origin, created_at)
    SELECT workspace_id, id, 'alipay', 'wide', '{}', '2026-01-01 00:00:00+00',
           '-10', 'CNY', 'consumption', 'legacy', '2026-01-01 00:00:00+00'
    FROM accounts WHERE workspace_id = '00000000-0000-4000-8000-00000000000a'
    RETURNING workspace_id, id
)
INSERT INTO cash_source_bindings (
    workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key,
    identity_kind, identity_key, identity_strength, strategy_version, coverage, created_at, updated_at)
SELECT workspace_id, id, 'alipay', 'account', 'synthetic-wide', 'provider_id', n::text,
       'provider', 'fixture-source-identity-v1', json_build_object('evidence', repeat('x', 5 * 1024 * 1024)),
       '2026-01-01 00:00:00+00', '2026-01-01 00:00:00+00'
FROM inserted CROSS JOIN generate_series(1, 8) n ORDER BY n;
COMMIT;
