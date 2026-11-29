\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'cash_transaction_snapshot_test' OR EXISTS (SELECT FROM workspaces) THEN
        RAISE EXCEPTION 'This seed requires the dedicated empty test database';
    END IF;
END
$$;
BEGIN;
INSERT INTO workspaces (id, name, ledger_seq, created_at)
VALUES ('00000000-0000-4000-8000-000000000007', 'Synthetic read phase workspace', 2, '2026-01-01 00:00:00+00');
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
    workspace_id, account_id, source_type, record_id, source_payload, relation_metadata, manual_overrides,
    occurred_at, amount, currency, counterparty, counterparty_account_attrs,
    note, record_type, record_origin, created_at)
SELECT accounts.workspace_id, accounts.id,
       CASE WHEN seed.seed_index % 3 = 0 THEN 'wechat' ELSE 'alipay' END, seed.seed_index::text,
       json_build_object('status', '交易成功', 'counterparty', '合成交易' || seed.seed_index,
         'description', '真实形状的测试 JSON', 'source_id', seed.seed_index,
         'fixture_open', json_build_object('unrecognized', json_build_array('保留', seed.seed_index, null)),
         'extra', (SELECT string_agg(md5(seed.seed_index::text || ':' || k), '') FROM generate_series(1, 9) AS k)),
       json_build_object('payment_order', md5(seed.seed_index::text), 'shape', json_build_array('付款', seed.seed_index, null)),
       '{}', '2026-01-01 00:00:00+00', '-10.120000000000000001', 'CNY', '合成商户' || seed.seed_index,
       '[{"label":"付款账户","value":"合成账户"}]'::json,
       '合成账单' || seed.seed_index, 'consumption', 'import', '2026-01-01 00:00:00+00'
FROM accounts CROSS JOIN generate_series(1, 12724) AS seed(seed_index) ORDER BY seed.seed_index;
UPDATE cash_transactions SET source_payload=NULL, relation_metadata=NULL, manual_overrides=NULL
WHERE id=(SELECT max(id) FROM cash_transactions);
INSERT INTO cash_transaction_components(workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, created_at)
SELECT workspace_id, id, account_id, amount, currency, 0, created_at
FROM cash_transactions ORDER BY id;
INSERT INTO statement_account_mappings(workspace_id, source_type, identity_kind, source_account_key, account_id, created_at, updated_at)
SELECT workspace_id, 'alipay', 'account', 'synthetic-' || n, id, created_at, updated_at
FROM accounts CROSS JOIN generate_series(1, 7)n ORDER BY n;
INSERT INTO accounts (workspace_id, name, type, metadata_json, created_at, updated_at, currencies)
VALUES ('00000000-0000-4000-8000-000000000007', 'Synthetic marker', 'cash', '{}', '2026-01-01 00:00:00+00', '2026-01-01 00:00:00+00', '["CNY"]');
COMMIT;
ANALYZE cash_transactions;
ANALYZE cash_transaction_components;
