WITH fact_tables(name) AS (
    VALUES ('accounts'), ('account_aliases'), ('statement_account_mappings'),
        ('cash_categories'), ('cash_category_states'), ('cash_transactions'),
        ('cash_transaction_components'), ('cash_source_bindings'), ('cash_source_empty_pages'),
        ('transaction_relations'), ('cash_relation_candidates'), ('cash_transaction_issues'),
        ('cash_issue_candidates'), ('cash_entries'), ('cash_entry_members'),
        ('cash_investment_funding_relations'), ('investment_events')
), expected_triggers(table_name, trigger_name, function_name) AS (
    VALUES ('workspaces', 'ledger_change_head', 'ledger_changes_add_workspace'),
        ('workspaces', 'ledger_change_version', 'ledger_changes_mark_version'),
        ('cash_entries', 'ledger_entry_cascade', 'ledger_changes_guard_entry_cascade')
    UNION ALL SELECT name, 'ledger_versioned_fact', 'ledger_changes_mark_fact' FROM fact_tables
    UNION ALL SELECT name, 'ledger_truncated_fact', 'ledger_changes_truncated' FROM fact_tables
)
SELECT to_regprocedure('public.ledger_changes_begin(text)') IS NOT NULL
   AND to_regprocedure('public.ledger_changes_finish(text)') IS NOT NULL
   AND to_regprocedure('public.ledger_changes_barrier(text)') IS NOT NULL
   AND NOT EXISTS (
       SELECT 1 FROM expected_triggers AS expected
       WHERE NOT EXISTS (
           SELECT 1 FROM pg_catalog.pg_trigger AS trigger
           WHERE trigger.tgrelid = to_regclass('public.' || expected.table_name)
             AND trigger.tgname = expected.trigger_name
             AND trigger.tgfoid = to_regprocedure('public.' || expected.function_name || '()')
             AND trigger.tgenabled IN ('O', 'A')
       )
   )
