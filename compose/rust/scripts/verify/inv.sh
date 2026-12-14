#!/bin/bash
set -u
D=$1; URL=$2; PORT=$3; PG=${4:-}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
B=http://127.0.0.1:$PORT/api/v1
PG_CONTAINER=${PG_CONTAINER:-ft-verify-pg}
PGB="docker exec $PG_CONTAINER psql -XqAt -U perf -d ledger"
rm -rf $D && mkdir -p $D
cd "$ROOT"
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" "$ROOT/target/debug/ft-server" > $D/s.log 2>&1 &
SRV=$!
for i in $(seq 1 40); do curl -s $B/ledger/version >/dev/null 2>&1 && break; sleep 0.5; done
export FT_CLI_STATE=$D/cli.json FT_SERVER_URL=http://127.0.0.1:$PORT
CLI="$ROOT/target/debug/ft-cli"
$CLI auth register --email inv$PORT@example.com --password password-123456 >/dev/null
$CLI workspace create --name INV >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")
send() { curl -s -X "$1" "$B$2" -H "authorization: Bearer $T" -H 'content-type: application/json' --data-binary @"$3"; }

$CLI account create --name 证券 >/dev/null

printf '{"account_id":1,"record_type":"trade","record_subtype":"security","occurred_at":"2023-06-12T02:00:00Z","currency":"CNY","from_ticker":"CNY","from_amount":"1000","to_ticker":"600519","to_amount":"1","commission":"5","commission_asset":"CNY","payload":{"venue":"test"}}' > $D/i1.json
echo "create trade: $(send POST /investment-events $D/i1.json)"
printf '{"account_id":1,"record_type":"dividend","occurred_at":"2023-06-13T02:00:00Z"}' > $D/i2.json
echo "bad type: $(send POST /investment-events $D/i2.json)"
printf '{"note":"修正备注"}' > $D/i3.json
echo "patch note: $(send PATCH /investment-events/1 $D/i3.json)"
echo "patch 404: $(send PATCH /investment-events/999 $D/i3.json)"

printf '{"account_id":1,"source_type":"wechat","cursor_value":"cursor-1"}' > $D/c1.json
echo "cursor put: $(send PUT /sync-cursors $D/c1.json)"
printf '{"account_id":1,"source_type":"wechat","cursor_value":"cursor-2"}' > $D/c2.json
echo "cursor update: $(send PUT /sync-cursors $D/c2.json)"
echo "cursor list: $(curl -s "$B/sync-cursors?account_id=1" -H "authorization: Bearer $T")"
printf '{"account_id":1,"source_type":"","cursor_value":""}' > $D/c3.json
echo "cursor invalid: $(send PUT /sync-cursors $D/c3.json)"

if [ -n "$PG" ]; then
  echo "events: $($PGB -c "select id||'|'||record_type||'|'||record_subtype||'|'||note||'|'||from_amount from investment_events order by id")"
  echo "cursors: $($PGB -c "select account_id||'|'||source_type||'|'||cursor_value from sync_cursors order by id")"
else
  echo "events: $(sqlite3 $D/l.db "select id||'|'||record_type||'|'||record_subtype||'|'||note||'|'||from_amount from investment_events order by id")"
  echo "cursors: $(sqlite3 $D/l.db "select account_id||'|'||source_type||'|'||cursor_value from sync_cursors order by id")"
fi
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
