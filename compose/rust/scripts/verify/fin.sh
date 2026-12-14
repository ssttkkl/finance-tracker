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
$CLI auth register --email fin$PORT@example.com --password password-123456 >/dev/null
$CLI workspace create --name FIN >/dev/null
$CLI account create --name 证券 >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")
send() { curl -s -X "$1" "$B$2" -H "authorization: Bearer $T" -H 'content-type: application/json' --data-binary @"$3"; }

printf '{"account_id":1,"amount":"-1000","currency":"CNY","occurred_at":"2023-07-01T02:00:00Z","record_type":"investment_out"}' > $D/c1.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-1' -H 'content-type: application/json' --data-binary @$D/c1.json >/dev/null
printf '{"account_id":1,"record_type":"funding","record_subtype":"external","occurred_at":"2023-07-01T02:00:00Z","currency":"CNY","to_ticker":"600519","to_amount":"1000"}' > $D/i1.json
echo "event: $(send POST /investment-events $D/i1.json)"

printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"cash_to_investment","rule_id":"manual","expected_revision":1}' > $D/f1.json
echo "funding create: $(send POST /investment-funding-relations $D/f1.json)"
printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"cash_to_investment","expected_revision":9}' > $D/f2.json
echo "funding stale: $(send POST /investment-funding-relations $D/f2.json)"
printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"sideways"}' > $D/f3.json
echo "funding bad dir: $(send POST /investment-funding-relations $D/f3.json)"
echo "funding list: $(curl -s $B/investment-funding-relations -H "authorization: Bearer $T")"
printf '{"decision":"accept","expected_revision":1}' > $D/f4.json
echo "funding accept: $(send POST /investment-funding-relations/1/decision $D/f4.json)"
printf '{"decision":"reject","expected_revision":9}' > $D/f5.json
echo "funding stale decide: $(send POST /investment-funding-relations/1/decision $D/f5.json)"

printf '{"account_id":1,"amount":"1000","currency":"CNY","occurred_at":"2023-07-05T02:00:00Z","record_type":"investment_in"}' > $D/c2.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-2' -H 'content-type: application/json' --data-binary @$D/c2.json >/dev/null
echo "portfolio: $(curl -s "$B/portfolio/summary?from=2023-01-01T00:00:00Z&to=2023-12-31T00:00:00Z" -H "authorization: Bearer $T")"
printf '{"account_id":1,"amount":"-0.10","currency":"CNY","occurred_at":"2023-08-01T02:00:00Z","record_type":"consumption"}' > $D/c3.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-3' -H 'content-type: application/json' --data-binary @$D/c3.json >/dev/null
printf '{"account_id":1,"amount":"-0.20","currency":"CNY","occurred_at":"2023-08-02T02:00:00Z","record_type":"consumption"}' > $D/c4.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-4' -H 'content-type: application/json' --data-binary @$D/c4.json >/dev/null
echo "portfolio precision: $(curl -s "$B/portfolio/summary?from=2023-01-01T00:00:00Z&to=2023-12-31T00:00:00Z" -H "authorization: Bearer $T" | python3 -c 'import json,sys;d=json.load(sys.stdin);print([b["total"] for b in d["buckets"] if b["record_type"]=="consumption" and b["month"]=="2023-08"])')"
echo "assistant policy: $(curl -s $B/ledger-assistant/inference -H "authorization: Bearer $T")"
echo "assistant infer: $(curl -s -X POST $B/ledger-assistant/inference -H "authorization: Bearer $T" -d '{}' -H 'content-type: application/json')"

echo "assistant infer: $(curl -s -X POST $B/ledger-assistant/inference -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{}')"

if [ -n "$PG" ]; then
  echo "funding table: $($PGB -c "select id||'|'||direction||'|'||status||'|'||rule_id from cash_investment_funding_relations order by id")"
else
  echo "funding table: $(sqlite3 $D/l.db "select id||'|'||direction||'|'||status||'|'||rule_id from cash_investment_funding_relations order by id")"
fi
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
