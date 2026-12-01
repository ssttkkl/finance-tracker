\set ON_ERROR_STOP on
WITH removed AS (
    DELETE FROM workspace_memberships WHERE workspace_id = :'workspace_id' RETURNING 1
)
SELECT count(*) FROM removed;
