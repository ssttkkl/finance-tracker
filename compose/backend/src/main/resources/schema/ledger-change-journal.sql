CREATE TABLE public.ledger_change_heads (
    workspace_id varchar(64) PRIMARY KEY REFERENCES public.workspaces(id) ON DELETE CASCADE,
    epoch uuid NOT NULL DEFAULT gen_random_uuid(),
    invalidated_xid xid8
);

CREATE TABLE public.ledger_change_versions (
    workspace_id varchar(64) NOT NULL REFERENCES public.ledger_change_heads(workspace_id) ON DELETE CASCADE,
    ledger_seq bigint NOT NULL CHECK (ledger_seq > 0),
    epoch uuid NOT NULL,
    complete boolean NOT NULL DEFAULT false,
    row_count smallint NOT NULL DEFAULT 0 CHECK (row_count BETWEEN 0 AND 128),
    PRIMARY KEY (workspace_id, ledger_seq)
);

CREATE TABLE public.ledger_change_keys (
    workspace_id varchar(64) NOT NULL,
    ledger_seq bigint NOT NULL,
    section text NOT NULL CHECK (section IN ('accounts', 'cash_transactions', 'cash_transaction_components', 'cash_entries', 'cash_entry_members')),
    row_id varchar(64) NOT NULL,
    deleted boolean NOT NULL,
    PRIMARY KEY (workspace_id, ledger_seq, section, row_id),
    FOREIGN KEY (workspace_id, ledger_seq)
        REFERENCES public.ledger_change_versions(workspace_id, ledger_seq) ON DELETE CASCADE
);

CREATE FUNCTION public.ledger_changes_add_workspace() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    INSERT INTO public.ledger_change_heads(workspace_id) VALUES (NEW.id);
    RETURN NULL;
END
$$;

CREATE TRIGGER ledger_change_head AFTER INSERT ON public.workspaces
FOR EACH ROW EXECUTE FUNCTION public.ledger_changes_add_workspace();

INSERT INTO public.ledger_change_heads (workspace_id) SELECT id FROM public.workspaces;

CREATE FUNCTION public.ledger_changes_barrier(workspace text) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    capture_workspace text := current_setting('ft.delta_workspace', true);
    capture_version bigint := nullif(current_setting('ft.delta_version', true), '')::bigint;
    xid xid8 := pg_current_xact_id();
BEGIN
    IF current_setting('ft.delta_invalidated_workspace', true) = workspace THEN
        RETURN;
    END IF;
    UPDATE public.ledger_change_heads SET epoch=gen_random_uuid(), invalidated_xid=xid
        WHERE workspace_id=workspace AND invalidated_xid IS DISTINCT FROM xid;
    PERFORM set_config('ft.delta_invalidated_workspace', workspace, true);
    IF capture_workspace = workspace AND capture_version IS NOT NULL THEN
        DELETE FROM public.ledger_change_keys WHERE workspace_id=workspace AND ledger_seq=capture_version;
        UPDATE public.ledger_change_versions SET row_count=0, complete=false
            WHERE workspace_id=workspace AND ledger_seq=capture_version;
        PERFORM set_config('ft.delta_invalid', '1', true);
    END IF;
END
$$;

CREATE FUNCTION public.ledger_changes_begin(workspace text) RETURNS boolean
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    target bigint;
    base_epoch uuid;
BEGIN
    IF nullif(current_setting('ft.delta_started_workspace', true), '') IS NOT NULL THEN
        PERFORM public.ledger_changes_barrier(workspace);
        RETURN false;
    END IF;
    SELECT w.ledger_seq INTO STRICT target FROM public.workspaces w WHERE w.id=workspace FOR UPDATE;
    IF target = 9223372036854775807 THEN
        RETURN false;
    END IF;
    target := target + 1;
    SELECT h.epoch INTO STRICT base_epoch FROM public.ledger_change_heads h WHERE h.workspace_id=workspace;
    IF current_setting('ft.delta_invalidated_workspace', true) = workspace THEN
        RETURN false;
    END IF;
    INSERT INTO public.ledger_change_versions (workspace_id, ledger_seq, epoch) VALUES (workspace, target, base_epoch)
        ON CONFLICT DO NOTHING;
    IF NOT FOUND THEN
        PERFORM public.ledger_changes_barrier(workspace);
        RETURN false;
    END IF;
    PERFORM set_config('ft.delta_started_workspace', workspace, true);
    PERFORM set_config('ft.delta_workspace', workspace, true);
    PERFORM set_config('ft.delta_version', target::text, true);
    PERFORM set_config('ft.delta_invalid', '', true);
    RETURN true;
END
$$;

CREATE FUNCTION public.ledger_changes_finish(workspace text) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    target bigint := nullif(current_setting('ft.delta_version', true), '')::bigint;
    current_version bigint;
    captured smallint;
BEGIN
    IF current_setting('ft.delta_workspace', true) IS DISTINCT FROM workspace OR target IS NULL THEN
        RETURN;
    END IF;
    SELECT ledger_seq INTO STRICT current_version FROM public.workspaces WHERE id=workspace;
    IF current_version = target AND current_setting('ft.delta_invalid', true) IS DISTINCT FROM '1' THEN
        UPDATE public.ledger_change_versions SET complete=true
            WHERE workspace_id=workspace AND ledger_seq=target
                AND (current_setting('ft.delta_account_creation', true) IS DISTINCT FROM '1' OR row_count=1);
        IF NOT FOUND THEN
            PERFORM public.ledger_changes_barrier(workspace);
        END IF;
    ELSIF current_version <> target THEN
        SELECT row_count INTO captured FROM public.ledger_change_versions
            WHERE workspace_id=workspace AND ledger_seq=target;
        IF captured > 0 THEN
            PERFORM public.ledger_changes_barrier(workspace);
        END IF;
        DELETE FROM public.ledger_change_versions WHERE workspace_id=workspace AND ledger_seq=target;
    END IF;
    DELETE FROM public.ledger_change_versions
        WHERE workspace_id=workspace AND ledger_seq < greatest(0, current_version - 63);
    PERFORM set_config('ft.delta_workspace', '', true);
    PERFORM set_config('ft.delta_version', '', true);
    PERFORM set_config('ft.delta_account_creation', '', true);
END
$$;

CREATE FUNCTION public.ledger_changes_mark_version() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF NEW.ledger_seq = OLD.ledger_seq THEN
        RETURN NULL;
    END IF;
    IF NEW.ledger_seq < OLD.ledger_seq THEN
        PERFORM public.ledger_changes_barrier(OLD.id);
        DELETE FROM public.ledger_change_versions WHERE workspace_id = OLD.id;
        RETURN NULL;
    END IF;
    IF current_setting('ft.delta_workspace', true) IS DISTINCT FROM OLD.id OR
       nullif(current_setting('ft.delta_version', true), '')::bigint IS DISTINCT FROM NEW.ledger_seq OR
       NEW.ledger_seq - OLD.ledger_seq <> 1 THEN
        PERFORM public.ledger_changes_barrier(OLD.id);
    END IF;
    RETURN NULL;
END
$$;

CREATE TRIGGER ledger_change_version AFTER UPDATE OF ledger_seq ON public.workspaces
FOR EACH ROW EXECUTE FUNCTION public.ledger_changes_mark_version();

CREATE FUNCTION public.ledger_changes_mark_fact() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    capture_workspace text := current_setting('ft.delta_workspace', true);
    account_creation boolean := current_setting('ft.delta_account_creation', true) IS NOT DISTINCT FROM '1';
    workspace text;
    old_key text;
    new_key text;
    fact_key text;
    target bigint;
    captured_count smallint;
BEGIN
    workspace := CASE WHEN TG_OP='DELETE' THEN OLD.workspace_id ELSE NEW.workspace_id END;
    IF TG_OP='UPDATE' AND OLD.workspace_id IS DISTINCT FROM NEW.workspace_id THEN
        IF nullif(capture_workspace, '') IS NOT NULL THEN
            PERFORM public.ledger_changes_barrier(capture_workspace);
        END IF;
        PERFORM public.ledger_changes_barrier(OLD.workspace_id);
        PERFORM public.ledger_changes_barrier(NEW.workspace_id);
        RETURN NULL;
    END IF;
    IF capture_workspace IS DISTINCT FROM workspace OR TG_NARGS=0 OR pg_trigger_depth()>1
        OR (TG_TABLE_NAME='cash_transactions' AND TG_OP='DELETE')
        OR (TG_TABLE_NAME='accounts' AND (NOT account_creation OR TG_OP<>'INSERT'))
        OR (account_creation AND TG_TABLE_NAME<>'accounts') THEN
        IF nullif(capture_workspace, '') IS NOT NULL AND capture_workspace <> workspace THEN
            PERFORM public.ledger_changes_barrier(capture_workspace);
        END IF;
        PERFORM public.ledger_changes_barrier(workspace);
        RETURN NULL;
    END IF;
    IF current_setting('ft.delta_invalid', true) = '1' THEN
        RETURN NULL;
    END IF;
    IF TG_ARGV[0]='transaction_id' THEN
        IF TG_OP <> 'INSERT' THEN old_key := OLD.transaction_id::text; END IF;
        IF TG_OP <> 'DELETE' THEN new_key := NEW.transaction_id::text; END IF;
    ELSE
        IF TG_OP <> 'INSERT' THEN old_key := OLD.id::text; END IF;
        IF TG_OP <> 'DELETE' THEN new_key := NEW.id::text; END IF;
    END IF;
    IF TG_OP='UPDATE' AND old_key IS DISTINCT FROM new_key THEN
        PERFORM public.ledger_changes_barrier(workspace);
        RETURN NULL;
    END IF;
    fact_key := coalesce(new_key,old_key);
    target := current_setting('ft.delta_version')::bigint;
    UPDATE public.ledger_change_keys SET deleted=(TG_OP='DELETE')
        WHERE workspace_id=workspace AND ledger_seq=target AND section=TG_TABLE_NAME AND row_id=fact_key;
    IF FOUND THEN
        RETURN NULL;
    END IF;
    SELECT row_count INTO STRICT captured_count FROM public.ledger_change_versions v
        WHERE v.workspace_id=workspace AND v.ledger_seq=target;
    IF captured_count >= 128 OR (account_creation AND captured_count > 0) THEN
        PERFORM public.ledger_changes_barrier(workspace);
        RETURN NULL;
    END IF;
    INSERT INTO public.ledger_change_keys (workspace_id, ledger_seq, section, row_id, deleted)
        VALUES (workspace, target, TG_TABLE_NAME, fact_key, TG_OP='DELETE');
    UPDATE public.ledger_change_versions SET row_count=captured_count+1 WHERE workspace_id=workspace AND ledger_seq=target;
    RETURN NULL;
END
$$;

CREATE FUNCTION public.ledger_changes_guard_entry_cascade() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF current_setting('ft.delta_workspace', true) = OLD.workspace_id AND
        EXISTS (SELECT FROM public.cash_entry_members WHERE workspace_id=OLD.workspace_id AND entry_id=OLD.id) THEN
        PERFORM public.ledger_changes_barrier(OLD.workspace_id);
    END IF;
    RETURN OLD;
END
$$;

CREATE TRIGGER ledger_entry_cascade BEFORE DELETE ON public.cash_entries
FOR EACH ROW EXECUTE FUNCTION public.ledger_changes_guard_entry_cascade();

CREATE FUNCTION public.ledger_changes_truncated() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
BEGIN
    IF nullif(current_setting('ft.delta_workspace', true), '') IS NOT NULL THEN
        PERFORM public.ledger_changes_barrier(current_setting('ft.delta_workspace'));
    END IF;
    UPDATE public.ledger_change_heads SET epoch=gen_random_uuid(), invalidated_xid=pg_current_xact_id();
    PERFORM set_config('ft.delta_invalid', '1', true);
    RETURN NULL;
END
$$;

DO $$
DECLARE
    table_name text;
    key_column text;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['accounts', 'account_aliases', 'statement_account_mappings',
        'cash_categories', 'cash_category_states', 'cash_transactions', 'cash_transaction_components',
        'cash_source_bindings', 'cash_source_empty_pages', 'transaction_relations', 'cash_relation_candidates',
        'cash_transaction_issues', 'cash_issue_candidates', 'cash_entries', 'cash_entry_members',
        'cash_investment_funding_relations', 'investment_events'] LOOP
        key_column := CASE table_name WHEN 'cash_entry_members' THEN 'transaction_id'
            WHEN 'accounts' THEN 'id' WHEN 'cash_transactions' THEN 'id'
            WHEN 'cash_transaction_components' THEN 'id' WHEN 'cash_entries' THEN 'id'
            ELSE NULL END;
        EXECUTE format('CREATE TRIGGER ledger_versioned_fact AFTER INSERT OR UPDATE OR DELETE ON public.%I
            FOR EACH ROW EXECUTE FUNCTION public.ledger_changes_mark_fact(%s)',
            table_name, coalesce(quote_literal(key_column),''));
        EXECUTE format('CREATE TRIGGER ledger_truncated_fact AFTER TRUNCATE ON public.%I
            FOR EACH STATEMENT EXECUTE FUNCTION public.ledger_changes_truncated()', table_name);
    END LOOP;
END
$$;
