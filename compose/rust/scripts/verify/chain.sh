#!/bin/bash
# 端到端冒烟链：注册 → 建工作区 → 记一笔 → 重放 → 收据 → 导入 → 确认 → 读回。
#
#   chain.sh <工作目录> <数据库URL> <端口> [pg]
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3; PG=${4:-}
B=http://127.0.0.1:$PORT/api/v1
PG_CONTAINER=${PG_CONTAINER:-ft-verify-pg}
PGB="docker exec $PG_CONTAINER psql -XqAt -U perf -d ledger"

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 40); do curl -s "$B/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done

export FT_CLI_STATE="$D/cli.json" FT_SERVER_URL="http://127.0.0.1:$PORT"
CLI="$ROOT/target/debug/ft-cli"

$CLI auth register --email "chain$PORT@example.com" --password password-123456 >/dev/null
$CLI workspace create --name CHAIN >/dev/null
$CLI account create --name 零钱 >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")

printf '{"account_id":1,"amount":"-12.30","currency":"CNY","occurred_at":"2023-06-12T08:00:00Z","record_type":"consumption"}' > "$D/c1.json"
echo "record: $(curl -s -X POST "$B/cash-records" -H "authorization: Bearer $T" -H 'idempotency-key: chain-1' -H 'content-type: application/json' --data-binary @"$D/c1.json")"
echo "replay: $(curl -s -X POST "$B/cash-records" -H "authorization: Bearer $T" -H 'idempotency-key: chain-1' -H 'content-type: application/json' --data-binary @"$D/c1.json")"
RID=$(curl -s -X POST "$B/cash-records" -H "authorization: Bearer $T" -H 'idempotency-key: chain-1' -H 'content-type: application/json' --data-binary @"$D/c1.json" | python3 -c 'import json,sys;print(json.load(sys.stdin)["receipt_id"])')
echo "receipt: $(curl -s "$B/cash-mutations/receipts/$RID" -H "authorization: Bearer $T")"

printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,W1,M1,\n2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,W2,M2,\n' > "$D/w.csv"
echo "import: $($CLI import run "$D/w.csv" --account-id 1 | python3 -c 'import json,sys;d=json.load(sys.stdin);print(d["confirm"])')"
echo "version: $($CLI ledger version | tr -d '\n ')"
echo "pages: $($CLI ledger pages --section cash_transactions --limit 2 | python3 -c 'import json,sys;d=json.load(sys.stdin);print(len(d["items"]),"items, next=",d["next"])')"
echo "relations: $($CLI ledger pages --section transaction_relations --limit 5 | python3 -c 'import json,sys;d=json.load(sys.stdin);print([(i["kind"],i["state"]) for i in d["items"]])')"

if [ "$PG" = "pg" ]; then
    echo "rows: $($PGB -c 'select count(*) from cash_transactions')"
else
    echo "rows: $(sqlite3 "$D/l.db" 'select count(*) from cash_transactions')"
fi
echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit 0
