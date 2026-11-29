\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'cash_member_snapshot_test' OR EXISTS (SELECT FROM workspaces) THEN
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
    workspace_id, account_id, source_type, record_id, manual_overrides, occurred_at,
    amount, currency, record_type, record_origin, created_at)
SELECT accounts.workspace_id, accounts.id, 'alipay', n::text, '{}', '2026-01-01 00:00:00+00',
       '-10', 'CNY', 'consumption', 'legacy', '2026-01-01 00:00:00+00'
FROM accounts CROSS JOIN generate_series(1, 12724) n ORDER BY n;
INSERT INTO cash_entries (id, workspace_id, root_transaction_id, identity_transaction_id, revision, note,
    counterparty, counterparty_account, counterparty_account_attrs, manual_fields)
SELECT md5('synthetic-entry:' || id)::uuid::text, workspace_id, id, id, 1, '合成收支凭证集',
    '合成商户' || id, '', '[]'::json, '[]'::json
FROM cash_transactions WHERE id <= 9729 ORDER BY id;
INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields)
SELECT workspace_id, id, md5('synthetic-entry:' || CASE WHEN id <= 9729 THEN id ELSE id - 9729 END)::uuid::text,
    json_build_object('category_id', null, 'note', '合成收支凭证集',
        'counterparty', '合成商户' || id, 'counterparty_account', '', 'counterparty_account_attrs', '[]'::json),
    '[]'::json
FROM cash_transactions ORDER BY id;
COMMIT;
ANALYZE cash_entries;
ANALYZE cash_entry_members;
