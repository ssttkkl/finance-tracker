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
$CLI auth register --email rel$PORT@example.com --password password-123456 >/dev/null
$CLI workspace create --name REL >/dev/null
$CLI account create --name 零钱 >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")
send() { curl -s -X "$1" "$B$2" -H "authorization: Bearer $T" -H 'content-type: application/json' --data-binary @"$3"; }

# 退款配对：同一对方、同额、一出一进（走导入链路）
printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R1,M1,\n2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,R2,M2,\n' > $D/refund.csv
echo "import confirm: $($CLI import run $D/refund.csv --account-id 1 | python3 -c 'import json,sys;print(json.load(sys.stdin)["confirm"])')"
echo "relations after import: $(curl -s "$B/ledger/pages?section=transaction_relations&limit=5" -H "authorization: Bearer $T")"

# 转账配对：同额一出一进、对方相同、间隔 1 天、类型是转账
printf '{"account_id":1,"amount":"-500","currency":"CNY","occurred_at":"2023-07-01T02:00:00Z","record_type":"transfer_out"}' > $D/t1.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: tr-1' -H 'content-type: application/json' --data-binary @$D/t1.json >/dev/null
printf '{"account_id":1,"amount":"500","currency":"CNY","occurred_at":"2023-07-02T02:00:00Z","record_type":"transfer_in"}' > $D/t2.json
curl -s -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: tr-2' -H 'content-type: application/json' --data-binary @$D/t2.json >/dev/null
echo "decide adopt: $(curl -s -X POST "$B/cash-relations/1/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"adopt"}')"
echo "decide reject: $(curl -s -X POST "$B/cash-relations/2/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"reject"}')"
echo "decide invalid: $(curl -s -X POST "$B/cash-relations/1/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"maybe"}')"
echo "decide 404: $(curl -s -X POST "$B/cash-relations/999/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"adopt"}')"

if [ -n "$PG" ]; then
  echo "relations: $($PGB -c "select id||'|'||kind||'|'||state||'|'||primary_role||'|'||secondary_role||'|'||applied_amount from transaction_relations order by id" | tr '\n' ' ')"
  echo "candidates: $($PGB -c "select relation_id||'|'||candidate_transaction_id||'|'||validity from cash_relation_candidates order by id" | tr '\n' ' ')"
  echo "record types: $($PGB -c "select id||'|'||record_type from cash_transactions order by id" | tr '\n' ' ')"
else
  echo "relations: $(sqlite3 $D/l.db "select id||'|'||kind||'|'||state||'|'||primary_role||'|'||secondary_role||'|'||applied_amount from transaction_relations order by id" | tr '\n' ' ')"
  echo "candidates: $(sqlite3 $D/l.db "select relation_id||'|'||candidate_transaction_id||'|'||validity from cash_relation_candidates order by id" | tr '\n' ' ')"
  echo "record types: $(sqlite3 $D/l.db "select id||'|'||record_type from cash_transactions order by id" | tr '\n' ' ')"
fi
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
