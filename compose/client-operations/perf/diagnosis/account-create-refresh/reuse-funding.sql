\set ON_ERROR_STOP on
BEGIN;
SELECT setval('public.accounts_id_seq', :'missing_id'::bigint - 3, true);
WITH cash AS (
    SELECT id, workspace_id, occurred_at, amount FROM cash_transactions
    WHERE workspace_id = :'workspace_id' ORDER BY occurred_at DESC, id LIMIT 1
), event AS (
    INSERT INTO investment_events(workspace_id, account_id, occurred_at, record_type, record_subtype,
        currency, to_amount, payload, created_at)
    SELECT workspace_id, :'missing_id'::bigint, occurred_at, 'funding', 'external', 'USD', -amount, '{}', occurred_at
    FROM cash RETURNING id, workspace_id
)
INSERT INTO cash_investment_funding_relations(workspace_id, cash_transaction_component_id, investment_event_id,
    direction, status, rule_id)
SELECT event.workspace_id, parts.id, event.id, 'cash_to_investment', 'accepted', 'fixture'
FROM event JOIN cash USING (workspace_id)
JOIN cash_transaction_components parts ON parts.workspace_id=cash.workspace_id AND parts.cash_transaction_id=cash.id;
COMMIT;
