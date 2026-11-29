CREATE TEMP TABLE plan_input ON COMMIT DROP AS
SELECT g, nextval('cash_transactions_id_seq') AS id, ?::varchar AS workspace, ?::bigint AS account,
       CASE WHEN g <= ?::integer AND g % 2 = 1 THEN 'ccb_debit' ELSE 'alipay' END AS source,
       (1000000000000 + ?::bigint + g)::text AS record
FROM generate_series(1, ?::integer) AS g
ORDER BY g
;
INSERT INTO cash_transactions (
    id, workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at,
    record_type, record_subtype, record_origin, source_type, record_id, source_payload, manual_overrides)
SELECT id, workspace, account, '2026-01-20 02:00Z', -12.40, 'CNY', 'Synthetic source', 'Synthetic note', '2026-01-20 02:00Z',
    'consumption', 'not_applicable', 'import', source, record,
    json_build_object('source_record',record,'fixture_source', left(repeat(md5(record),10),300)), '{}'
FROM plan_input ORDER BY g
;
INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, created_at)
SELECT workspace, id, account, -12.40, 'CNY', 0, '2026-01-20 02:00Z'
FROM plan_input ORDER BY g
;
WITH coverage AS (
    SELECT json_build_object('start','2025-12-31T16:00:00Z','end','2026-12-31T16:00:00Z',
      'complete',true,'evidence','synthetic source date range',
      'filters','{}'::json,'start_inclusive',true,'end_inclusive',false,'time_precision','second',
      'strategy_version','source-coverage-v1','document_key',NULL::text,'page_total',NULL::int,'page_fingerprints','{}'::json) AS body
)
INSERT INTO cash_source_bindings (workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key,
    identity_kind, identity_key, identity_strength, strategy_version, coverage, created_at, updated_at)
SELECT workspace, id, source, CASE WHEN kind = 0 THEN 'account' ELSE 'file_local' END,
    CASE WHEN kind = 0 THEN ? ELSE encode(sha256(convert_to('synthetic-group:' || kind,'UTF8')), 'hex') END,
    CASE WHEN kind = 0 THEN 'provider_id' ELSE 'file_occurrence' END,
    encode(sha256(convert_to(record || ':' || kind,'UTF8')), 'hex'),
    CASE WHEN kind = 0 THEN 'provider' ELSE 'file_local' END,
    'source-coverage-v1', coverage.body, '2026-01-20 02:00Z', '2026-01-20 02:00Z'
FROM plan_input CROSS JOIN generate_series(0, 3) kind CROSS JOIN coverage
WHERE kind < 3 OR g <= ? ORDER BY id, kind
;
INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id,
    primary_component_id, secondary_component_id, anchor_transaction_id, anchor_component_id,
    primary_role, secondary_role, state, active, applied_amount, decided_at)
SELECT a.workspace, 'payment_mirror', a.id, b.id, pa.id, pb.id, a.id, pa.id,
    'expense', 'expense', 'confirmed', true, 12.40, '2026-01-20 02:00Z'
FROM plan_input a JOIN plan_input b ON b.g = a.g + 1
JOIN cash_transaction_components pa ON pa.workspace_id = a.workspace AND pa.cash_transaction_id = a.id
JOIN cash_transaction_components pb ON pb.workspace_id = b.workspace AND pb.cash_transaction_id = b.id
WHERE a.g <= ? AND a.g % 2 = 1 ORDER BY a.g
