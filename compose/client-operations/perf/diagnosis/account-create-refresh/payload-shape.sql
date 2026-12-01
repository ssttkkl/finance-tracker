BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
WITH page AS MATERIALIZED (
    SELECT source_type, source_payload
    FROM cash_transactions
    WHERE workspace_id = :'workspace'
    ORDER BY id OFFSET :row_offset LIMIT :row_count
), shape AS (
    SELECT coalesce(source_type, '[none]') AS source,
           coalesce(json_typeof(source_payload), 'sql-null') AS kind,
           source_payload::text AS raw,
           CASE WHEN json_typeof(source_payload) = 'object' THEN
               (SELECT count(DISTINCT key) FROM json_object_keys(source_payload) AS keys(key))
           END AS object_keys
    FROM page
)
SELECT json_build_object('page', :page_number, 'offset', :row_offset, 'returned', count(*),
    'nonnull', count(*) FILTER (WHERE kind NOT IN ('null', 'sql-null')),
    'jsonBytes', coalesce(sum(octet_length(raw)), 0),
    'objectAtMost16Keys', count(*) FILTER (WHERE object_keys <= 16),
    'eligibleTopLevelBytes', coalesce(sum(octet_length(raw)) FILTER (WHERE object_keys <= 16), 0),
    'distribution', (SELECT json_agg(row_to_json(groups) ORDER BY source, kind, object_keys)
        FROM (SELECT source, kind, object_keys, count(*)::int AS rows, count(DISTINCT raw)::int AS distinct_payloads,
            coalesce(sum(octet_length(raw)), 0) AS bytes
        FROM shape GROUP BY source, kind, object_keys) groups))
FROM shape;
ROLLBACK;
