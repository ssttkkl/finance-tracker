-- 仅升级具有版本 8 业务表的库。同名视图不能用作迁移依据。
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
            'cash_mutation_results', 'cash_import_batches', 'cash_mutation_plans', 'system_settings'
        ])
        EXCEPT
        SELECT relname::text FROM pg_catalog.pg_class
        WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'p')
    ) THEN
        RAISE EXCEPTION 'missing required tables';
    END IF;
END
$migration$;

ALTER TABLE public.workspace_memberships
    ADD COLUMN import_pairing_revision BIGINT NOT NULL DEFAULT 1 CHECK (import_pairing_revision > 0),
    ADD COLUMN import_auto_pairing BOOLEAN NOT NULL DEFAULT TRUE;
