\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_database() <> 'ft_ledger_changes_test' OR EXISTS (SELECT FROM workspaces) THEN
        RAISE EXCEPTION 'ledger journal tests require their empty dedicated database';
    END IF;
END
$$;



INSERT INTO workspaces (id, name, created_at) VALUES ('ledger-change-test', 'Synthetic', clock_timestamp());
INSERT INTO accounts (workspace_id, name, type, metadata_json, currencies, created_at, updated_at)
VALUES ('ledger-change-test', 'Synthetic', 'cash', '{}', '["CNY"]', clock_timestamp(), clock_timestamp());

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
INSERT INTO cash_transactions (workspace_id, created_at, state, record_origin)
VALUES ('ledger-change-test', clock_timestamp(), 'draft', 'manual');
INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, ordinal)
VALUES ('ledger-change-test', 1, 0);
UPDATE workspaces SET ledger_seq = 1 WHERE id = 'ledger-change-test';
SAVEPOINT rejected_attempt;
UPDATE cash_transactions SET note = 'rollback' WHERE id = 1;
INSERT INTO cash_transactions (workspace_id, created_at, state, record_origin)
VALUES ('ledger-change-test', clock_timestamp(), 'draft', 'manual');
ROLLBACK TO SAVEPOINT rejected_attempt;
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test'
        AND ledger_seq=1 AND complete AND row_count=2)
        OR (SELECT count(*) FROM ledger_change_keys WHERE workspace_id='ledger-change-test') <> 2 THEN
        RAISE EXCEPTION 'journal must publish only committed stable keys';
    END IF;
END
$$;

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
UPDATE cash_transactions SET note = 'new' WHERE id = 1;
UPDATE cash_transactions SET note = 'final' WHERE id = 1;
DELETE FROM cash_transaction_components WHERE id=1;
UPDATE workspaces SET ledger_seq = 2 WHERE id = 'ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM ledger_change_keys WHERE workspace_id='ledger-change-test' AND ledger_seq=2
         AND section='cash_transaction_components' AND row_id='1' AND deleted)
       OR (SELECT count(*) FROM ledger_change_keys WHERE workspace_id='ledger-change-test' AND ledger_seq=2) <> 2 THEN
        RAISE EXCEPTION 'repeated update and delete must retain their final state';
    END IF;
END
$$;

CREATE TEMP TABLE journal_before AS SELECT * FROM ledger_change_heads WHERE workspace_id='ledger-change-test';

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
UPDATE cash_transactions SET note = 'rolled back' WHERE id = 1;
UPDATE workspaces SET ledger_seq = 3 WHERE id = 'ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
ROLLBACK;

DO $$
BEGIN
    IF (SELECT ledger_seq FROM workspaces WHERE id='ledger-change-test') <> 2
       OR EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test' AND ledger_seq=3) THEN
       RAISE EXCEPTION 'rollback must undo both global version and journal';
    END IF;
END
$$;

-- A write without the current service entry point or a version advance cannot leave an old proof live.
UPDATE cash_transactions SET note = 'old writer' WHERE id = 1;
DO $$
BEGIN
    IF (SELECT epoch FROM ledger_change_heads WHERE workspace_id='ledger-change-test') =
       (SELECT epoch FROM journal_before) THEN
        RAISE EXCEPTION 'untracked SQL must invalidate previous proofs even with the same ledger_seq';
    END IF;
END
$$;

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
UPDATE cash_transactions SET note = 'mixed' WHERE id = 1;
UPDATE accounts SET name = 'Changed' WHERE workspace_id='ledger-change-test';
UPDATE workspaces SET ledger_seq=3 WHERE id='ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;

DO $$
BEGIN
    IF EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test' AND ledger_seq=3 AND complete)
      OR EXISTS (SELECT FROM ledger_change_keys WHERE workspace_id='ledger-change-test' AND ledger_seq=3) THEN
        RAISE EXCEPTION 'mixed mutation cannot be incrementally replayed';
    END IF;
END
$$;

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
INSERT INTO cash_transactions (workspace_id, created_at, state, record_origin)
SELECT 'ledger-change-test', clock_timestamp(), 'draft', 'manual' FROM generate_series(1,256);
UPDATE workspaces SET ledger_seq=4 WHERE id='ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;

DO $$
BEGIN
    IF EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test' AND ledger_seq=4 AND complete)
      OR EXISTS (SELECT FROM ledger_change_keys WHERE workspace_id='ledger-change-test' AND ledger_seq=4) THEN
        RAISE EXCEPTION 'one oversized transaction must have bounded journal size';
    END IF;
END
$$;

SELECT format(
    'BEGIN; SELECT ledger_changes_begin(%L); UPDATE cash_transactions SET note = %L WHERE id=1;
     UPDATE workspaces SET ledger_seq=%s WHERE id=%L; SELECT ledger_changes_finish(%L); COMMIT',
    'ledger-change-test', n, n, 'ledger-change-test', 'ledger-change-test')
FROM generate_series(5, 74) AS versions(n)
\gexec

DO $$
BEGIN
    IF (SELECT count(*) FROM ledger_change_versions WHERE workspace_id='ledger-change-test') <> 64
       OR (SELECT min(ledger_seq) FROM ledger_change_versions WHERE workspace_id='ledger-change-test') <> 11 THEN
        RAISE EXCEPTION 'retention must discard whole versions';
    END IF;
END
$$;

UPDATE workspaces SET ledger_seq=6 WHERE id='ledger-change-test';
DO $$
BEGIN
    IF EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test')
       OR EXISTS (SELECT FROM ledger_change_keys WHERE workspace_id='ledger-change-test') THEN
        RAISE EXCEPTION 'version regression must clear the entire old history';
    END IF;
END
$$;

INSERT INTO workspaces (id, name, created_at) VALUES ('other-change-test', 'Synthetic', clock_timestamp());
CREATE TEMP TABLE journal_epochs AS SELECT workspace_id, epoch FROM ledger_change_heads;

BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
UPDATE cash_transactions SET note='mixed workspace' WHERE workspace_id='ledger-change-test' AND id=1;
INSERT INTO cash_transactions (workspace_id, created_at, state, record_origin)
VALUES ('other-change-test', clock_timestamp(), 'draft', 'manual');
UPDATE workspaces SET ledger_seq=7 WHERE id='ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;

DO $$
BEGIN
    IF (SELECT count(*) FROM ledger_change_heads h JOIN journal_epochs e
            ON e.workspace_id=h.workspace_id WHERE e.epoch<>h.epoch) <> 2
       OR EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test' AND ledger_seq=7 AND complete) THEN
        RAISE EXCEPTION 'cross-workspace writes require complete refresh in each affected scope';
    END IF;
END
$$;

INSERT INTO cash_transaction_components(workspace_id,cash_transaction_id,ordinal)
VALUES ('ledger-change-test',1,0);
BEGIN;
SELECT ledger_changes_begin('ledger-change-test');
DELETE FROM cash_transactions WHERE workspace_id='ledger-change-test' AND id=1;
UPDATE workspaces SET ledger_seq=8 WHERE id='ledger-change-test';
SELECT ledger_changes_finish('ledger-change-test');
COMMIT;
DO $$
BEGIN
    IF EXISTS (SELECT FROM ledger_change_versions WHERE workspace_id='ledger-change-test' AND ledger_seq=8 AND complete) THEN
        RAISE EXCEPTION 'unproven cascade must invalidate capture';
    END IF;
    IF EXISTS (SELECT FROM cash_transaction_components WHERE workspace_id='ledger-change-test' AND cash_transaction_id=1) THEN
        RAISE EXCEPTION 'test did not exercise the actual cascade';
    END IF;
END
$$;
