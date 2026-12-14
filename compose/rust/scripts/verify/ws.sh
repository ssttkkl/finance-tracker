#!/bin/bash
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1
URL=$2
PORT=$3
PG=${4:-}
B=http://127.0.0.1:$PORT/api/v1
PG_CONTAINER=${PG_CONTAINER:-ft-verify-pg}
PGB="docker exec $PG_CONTAINER psql -XqAt -U perf -d ledger"

rm -rf $D && mkdir -p $D
cd "$ROOT"
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > $D/s.log 2>&1 &
SRV=$!
for i in $(seq 1 40); do curl -s $B/ledger/version >/dev/null 2>&1 && break; sleep 0.5; done

export FT_CLI_STATE=$D/cli.json FT_SERVER_URL=http://127.0.0.1:$PORT
CLI="$ROOT/target/debug/ft-cli"
$CLI auth register --email ws$PORT@example.com --password password-123456 >/dev/null
W=$($CLI workspace create --name WS | python3 -c 'import json,sys;print(json.load(sys.stdin)["active_workspace_id"])')
$CLI account create --name 钱 >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")

python3 - <<'PY' > $D/ws.json
import json
body={"base_ledger_seq":"0","rules_version":"1","changes":{
 "transactions":[{"target":{"new":{"ref":"t1"}},
  "values":{"account_id":"1","state":"posted","record_origin":"import","manual_transfer_id":None,
   "cash_granularity":"atomic","source_type":"wechat","record_id":"wx-ws-1",
   "source_payload":{},"relation_metadata":{},"source_fingerprint":None,"manual_overrides":{},
   "occurred_at":"2023-06-12T08:00:00Z","amount":"-28.00","currency":"CNY","counterparty":"星巴克",
   "counterparty_account":"","counterparty_account_attrs":{},"note":"","category_id":None,
   "record_type":"consumption","record_subtype":"not_applicable"},
  "components":[{"reference":{"new":{"ref":"c1"}},"account_id":"1","amount":"-28.00","currency":"CNY","ordinal":"0","label":"","source_key":"","metadata_json":{}}]}],
 "entries":[{"root_transaction":{"new":{"ref":"t1"}},"category_id":None,"note":"n","counterparty":"星巴克",
  "counterparty_account":"","counterparty_account_attrs":{},"manual_fields":[],
  "members":[{"transaction":{"new":{"ref":"t1"}},"standalone_values":{},"standalone_manual_fields":[]}]}],
 "source_bindings":[{"transaction":{"new":{"ref":"t1"}},"source_type":"wechat",
  "source_scope_kind":"account","source_scope_key":"wx-account-1","identity_kind":"provider_id",
  "identity_key":"wx-ws-1","identity_strength":"provider","strategy_version":"v1","coverage":{}}]}}
print(json.dumps(body))
PY

post() { curl -s -X POST "$B/cash-import/write-set?workspace_id=$W" -H "authorization: Bearer $T" -H "idempotency-key: $1" -H 'content-type: application/json' --data-binary @"${2:-$D/ws.json}"; }

echo "submit: $(post ws-1)"
echo "replay: $(post ws-1)"
echo "status: $(curl -s "$B/cash-import/write-set/status?workspace_id=$W" -H "authorization: Bearer $T" -H 'idempotency-key: ws-1')"
echo "receipt: $(curl -s "$B/cash-import/write-set/receipt?workspace_id=$W" -H "authorization: Bearer $T" -H 'idempotency-key: ws-1' | head -c 220)"
echo "usage: $(curl -s "$B/diagnostics/deprecated-usage" -H "authorization: Bearer $T")"

python3 - <<PY > $D/extra.json
import json
body=json.load(open("$D/ws.json"))
body["changes"]["new_field"]=[]
print(json.dumps(body))
PY
echo "unknown field: $(post ws-2 $D/extra.json)"

python3 - <<PY > $D/relations.json
import json
body=json.load(open("$D/ws.json"))
body["changes"]["relations"]=[{"kind":"x"}]
print(json.dumps(body))
PY
echo "unsupported collection: $(post ws-3 $D/relations.json)"

python3 - <<PY > $D/stale.json
import json
body=json.load(open("$D/ws.json"))
body["base_ledger_seq"]="99"
print(json.dumps(body))
PY
echo "stale base: $(post ws-4 $D/stale.json)"

if [ -n "$PG" ]; then
  echo "counts: $($PGB -c "select (select count(*) from cash_transactions)||'/'||(select count(*) from cash_entries)||'/'||(select count(*) from cash_transaction_components)||'/'||(select count(*) from cash_source_bindings)||'/'||(select count(*) from cash_mutation_receipts where context_kind='write_set')")"
else
  echo "counts: $(sqlite3 $D/l.db "select (select count(*) from cash_transactions)||'/'||(select count(*) from cash_entries)||'/'||(select count(*) from cash_transaction_components)||'/'||(select count(*) from cash_source_bindings)||'/'||(select count(*) from cash_mutation_receipts where context_kind='write_set')")"
fi
echo "version: $($CLI ledger version | tr -d '\n ')"
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
