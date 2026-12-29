-- 仅升级具有版本 7 业务表的库。同名视图不能用作迁移依据。
DO $migration$
BEGIN
    IF EXISTS (
        SELECT unnest(ARRAY[
            'workspaces', 'users', 'workspace_memberships',
            'user_sessions', 'workspace_invitations', 'accounts',
            'account_aliases', 'sync_cursors', 'statement_account_mappings',
            'cash_categories', 'cash_category_states', 'cash_transactions',
            'cash_transaction_components', 'cash_source_bindings', 'cash_source_empty_pages',
            'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries',
            'cash_entry_members', 'investment_events', 'transaction_relations',
            'cash_relation_candidates', 'cash_investment_funding_relations', 'cash_mutation_receipts',
            'cash_mutation_results', 'cash_import_batches', 'cash_mutation_plans'
        ])
        EXCEPT
        SELECT relname::text FROM pg_catalog.pg_class
        WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'p')
    ) THEN
        RAISE EXCEPTION 'missing required tables';
    END IF;
END
$migration$;

CREATE TABLE system_settings (
    setting_key VARCHAR(64) PRIMARY KEY NOT NULL,
    value_plain TEXT,
    value_cipher TEXT,
    revision BIGINT NOT NULL CHECK (revision > 0),
    updated_at_ms BIGINT NOT NULL,
    updated_by VARCHAR(36) NOT NULL,
    CHECK (CASE WHEN setting_key IN ('assistant.api_key','assistant.round_signing_key')
        THEN value_plain IS NULL ELSE value_plain IS NOT NULL AND value_cipher IS NULL END)
);
