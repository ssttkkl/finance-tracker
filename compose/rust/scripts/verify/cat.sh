#!/bin/bash
set -u
D=$1; URL=$2; PORT=$3; PG=${4:-}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
B=http://127.0.0.1:$PORT/api/v1
PG_CONTAINER=${PG_CONTAINER:-ft-verify-pg}
PGB="docker exec $PG_CONTAINER psql -XqAt -U perf -d ledger"
rm -rf $D && mkdir -p $D && printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,W1,M1,\n2023-06-13 09:00:00,转账,张三,转账,收入,100.00,零钱,已收钱,W2,M2,备注\n' > $D/w.csv

cd "$ROOT"
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" "$ROOT/target/debug/ft-server" > $D/s.log 2>&1 &
SRV=$!
for i in $(seq 1 40); do curl -s $B/ledger/version >/dev/null 2>&1 && break; sleep 0.5; done
export FT_CLI_STATE=$D/cli.json FT_SERVER_URL=http://127.0.0.1:$PORT
CLI="$ROOT/target/debug/ft-cli"
$CLI auth register --email cat$PORT@example.com --password password-123456 >/dev/null
$CLI workspace create --name CAT >/dev/null
T=$(python3 -c "import json;print(json.load(open('$D/cli.json'))['token'])")
send() { curl -s -X "$1" "$B$2" -H "authorization: Bearer $T" -H 'content-type: application/json' --data-binary @"$3"; }

printf '{"name":"微信零钱","currencies":["CNY"]}' > $D/a1.json
echo "account create: $(send POST /accounts $D/a1.json)"
printf '{"name":"微信零钱-改","active":true}' > $D/a2.json
echo "account patch: $(send PATCH /accounts/1 $D/a2.json)"
echo "account 404: $(send PATCH /accounts/999 $D/a2.json)"

printf '{"expected_revision":0,"name":"餐饮","sort_order":1}' > $D/c1.json
C1=$(send POST /cash-categories $D/c1.json)
echo "category create: $C1"
CID=$(echo "$C1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')

python3 -c "import json,sys;print(json.dumps({'expected_revision':1,'name':'外卖','parent_id':sys.argv[1]}))" "$CID" > $D/c2.json
echo "child create: $(send POST /cash-categories $D/c2.json)"

printf '{"expected_revision":2,"name":"吃喝"}' > $D/c3.json
echo "rename with children: $(send PATCH /cash-categories/$CID $D/c3.json)"

CHILD=$(curl -s "$B/ledger/pages?section=cash_categories&limit=10" -H "authorization: Bearer $T" | python3 -c 'import json,sys;items=json.load(sys.stdin)["items"];print([i["id"] for i in items if i["depth"]==2][0])')
printf '{"expected_revision":3,"name":"外卖改","sort_order":5}' > $D/c4.json
echo "child rename: $(send PATCH /cash-categories/$CHILD $D/c4.json)"
printf '{"expected_revision":4}' > $D/c5.json
echo "empty patch: $(send PATCH /cash-categories/$CHILD $D/c5.json)"
printf '{"expected_revision":4,"parent_id":null}' > $D/c6.json
echo "no name create: $(send POST /cash-categories $D/c6.json)"

$CLI import run "$D/w.csv" --account-id 1 | python3 -c 'import json,sys;print("confirm:",json.load(sys.stdin)["confirm"])' || {
  kill "$SRV"
  wait "$SRV"
  exit 1
}
if [ -n "$PG" ]; then
  echo "mapping: $($PGB -c "select source_type||'|'||identity_kind||'|'||source_account_key||'|'||account_id||'|'||revision from statement_account_mappings")"
  echo "categories: $($PGB -c "select name||'|'||category_path||'|'||depth from cash_categories order by depth, name" | tr '\n' ' ')"
else
  echo "mapping: $(sqlite3 $D/l.db "select source_type||'|'||identity_kind||'|'||source_account_key||'|'||account_id||'|'||revision from statement_account_mappings")"
  echo "categories: $(sqlite3 $D/l.db "select name||'|'||category_path||'|'||depth from cash_categories order by depth, name" | tr '\n' ' ')"
fi
echo "storage errors: $(grep -c 'storage error' $D/s.log)"
python3 scripts/verify/category-cli.py "$FT_SERVER_URL"
category_result=$?
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit "$category_result"
