-- Run after a PostgreSQL backup is restored, while all application writers are stopped.
-- A restored ledger can repeat both the workspace version and the epoch stored in its backup.
BEGIN;
DO $$
BEGIN
    IF to_regclass('public.ledger_change_heads') IS NULL THEN
        IF to_regclass('public.ledger_change_versions') IS NOT NULL
            OR to_regclass('public.ledger_change_keys') IS NOT NULL
            OR EXISTS (SELECT FROM public.alembic_version WHERE version_num = '20261129_56') THEN
            RAISE EXCEPTION 'Incomplete ledger change schema after restore';
        END IF;
        -- Backups from before the journal obtain new epochs when the service migrates them.
        RETURN;
    END IF;
    LOCK TABLE public.ledger_change_heads, public.ledger_change_versions, public.ledger_change_keys
        IN ACCESS EXCLUSIVE MODE;
    UPDATE public.ledger_change_heads SET epoch = gen_random_uuid(), invalidated_xid = NULL;
    DELETE FROM public.ledger_change_versions;
END
$$;
COMMIT;
