\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'ft_ledger_changes_test' OR EXISTS (SELECT FROM cash_transactions) THEN
        RAISE EXCEPTION 'This fixture requires the dedicated empty test database';
    END IF;
END
$$;
BEGIN;
CREATE TEMP TABLE seed_input ON COMMIT DROP AS SELECT g, id AS account_id, workspace_id,
    '2026-01-01T02:00:00Z'::timestamptz + (g % 27) * interval '1 day' + (g / 250) * interval '1 month' AS stamp
FROM accounts CROSS JOIN generate_series(0, 2303) g WHERE id = :'account_id' AND workspace_id = :'workspace_id';
INSERT INTO cash_transactions (
    workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at,
    record_type, record_origin, source_type, record_id, source_payload, manual_overrides)
SELECT workspace_id, account_id, stamp, -12.40, 'CNY', '合成商户' || g, '合成日用品', stamp,
    'consumption', 'import', 'alipay', (1000000000000 + g)::text,
    json_build_object('交易分类','日用百货','交易对方','合成商户' || g,'商品说明','合成日用品',
       '收/支','支出','金额','12.40','收/付款方式','支付宝余额','交易状态','交易成功',
       '交易订单号',(1000000000000 + g)::text,'商家订单号',(1000000000000 + g)::text,
       'fixture_source',left(repeat(md5(g::text),20),620)), '{}'
FROM seed_input ORDER BY g;
INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, created_at)
SELECT workspace_id, id, account_id, amount, currency, 0, created_at
FROM cash_transactions WHERE workspace_id = :'workspace_id' ORDER BY id;
INSERT INTO cash_entries (id, workspace_id, root_transaction_id, identity_transaction_id, revision, note,
                          counterparty, counterparty_account, counterparty_account_attrs, manual_fields)
SELECT CASE WHEN record_id = '1000000000000' THEN repeat('🐾', 64) ELSE md5(record_id)::uuid::text END,
    workspace_id, id, id, 1, note, counterparty, '', '[]', '[]'
FROM cash_transactions WHERE workspace_id = :'workspace_id' ORDER BY id;
INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields)
SELECT workspace_id, root_transaction_id, id, json_build_object('category_id', category_id,
    'note', note, 'counterparty', counterparty, 'counterparty_account', '', 'counterparty_account_attrs', '[]'::json), '[]'
FROM cash_entries WHERE workspace_id = :'workspace_id' ORDER BY root_transaction_id;
WITH coverage AS (
    SELECT json_build_object('start','2025-12-31T16:00:00Z','end','2026-12-31T16:00:00Z',
      'complete',true,'evidence','synthetic source date range',
      'filters','{}'::json,'start_inclusive',true,'end_inclusive',false,'time_precision','second',
      'strategy_version','source-coverage-v1','document_key',NULL::text,'page_total',NULL::int,'page_fingerprints','{}'::json) AS body
)
INSERT INTO cash_source_bindings (workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key,
    identity_kind, identity_key, identity_strength, strategy_version, coverage, created_at, updated_at)
SELECT cash.workspace_id, cash.id, 'alipay',
    CASE WHEN kind = 0 THEN 'account' ELSE 'file_local' END,
    CASE WHEN kind = 0 THEN repeat('a',64) ELSE repeat('b',63) || kind::text END,
    CASE WHEN kind = 0 THEN 'provider_id' ELSE 'file_occurrence' END,
    encode(sha256(convert_to(cash.record_id || ':' || kind,'UTF8')), 'hex'),
    CASE WHEN kind = 0 THEN 'provider' ELSE 'file_local' END,
    'source-coverage-v1', coverage.body, cash.created_at, cash.created_at
FROM cash_transactions cash CROSS JOIN generate_series(0, 2) kind CROSS JOIN coverage
WHERE cash.workspace_id = :'workspace_id' ORDER BY cash.id, kind;
CREATE TEMP TABLE fixture_refunds ON COMMIT DROP AS
SELECT n.id AS refund, p.id AS expense, n.workspace_id FROM cash_transactions n
JOIN cash_transactions p ON p.workspace_id=n.workspace_id AND p.id=n.id-1
WHERE n.workspace_id=:'workspace_id' AND n.id % 8 = 2 AND n.id <= 384;
UPDATE cash_transactions SET amount=2.40, record_type='refund' WHERE id IN (SELECT refund FROM fixture_refunds);
UPDATE cash_transaction_components SET amount=2.40 WHERE cash_transaction_id IN (SELECT refund FROM fixture_refunds);
UPDATE cash_entry_members AS member SET entry_id=root.id FROM fixture_refunds AS r
JOIN cash_entries AS root ON root.workspace_id=r.workspace_id AND root.root_transaction_id=r.expense
WHERE member.workspace_id=r.workspace_id AND member.transaction_id=r.refund;
DELETE FROM cash_entries WHERE root_transaction_id IN (SELECT refund FROM fixture_refunds);
INSERT INTO transaction_relations (workspace_id,kind,primary_component_id,secondary_component_id,anchor_component_id,
    primary_transaction_id,secondary_transaction_id,anchor_transaction_id,primary_role,secondary_role,state,active,applied_amount)
SELECT r.workspace_id,'refund_offset',a.id,b.id,a.id,r.expense,r.refund,r.expense,'expense','refund','confirmed',true,2.40
FROM fixture_refunds r JOIN cash_transaction_components a ON a.cash_transaction_id=r.expense
JOIN cash_transaction_components b ON b.cash_transaction_id=r.refund;
UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = :'workspace_id';
COMMIT;
