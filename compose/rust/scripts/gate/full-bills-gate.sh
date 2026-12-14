#!/bin/bash
# 全量账单门禁：14 份脱敏真实表格账单（微信 6 + 支付宝 6 + 建行 2）跑完整导入链，只经 ft-cli。
#
#   full-bills-gate.sh <工作目录> <数据库URL> <端口> [pg]
#
# 语料：scripts/gate/fixtures-full/（由 make-fixtures-full.py 从本机全量账单生成；
# 订单号/账号/卡号/抬头主体名已脱敏，交易对方/商品/金额/日期保持原值，关系配对按真实语义触发）。
# SQLite 与 PostgreSQL 各跑一遍即为双端矩阵。
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3
B="http://127.0.0.1:$PORT"
FIXTURES="$ROOT/scripts/gate/fixtures-full"

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1

if [ ! -f "$FIXTURES/expected.json" ]; then
    echo "缺少 $FIXTURES/expected.json，先跑 python3 scripts/gate/make-fixtures-full.py" >&2
    exit 1
fi
if [ ! -x "$ROOT/target/debug/ft-server" ] || [ ! -x "$ROOT/target/debug/ft-cli" ]; then
    echo "缺少 target/debug/{ft-server,ft-cli}，先跑 cargo build" >&2
    exit 1
fi

FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 60); do curl -s "$B/healthz" > /dev/null 2>&1 && break; sleep 0.5; done

python3 "$ROOT/scripts/gate/run_full_bills.py" "$B" "$D" "$FIXTURES"
STATUS=$?

echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
