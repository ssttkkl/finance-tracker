#!/bin/bash
# 真实切片门禁：用脱敏真实账单跑「上传 → 解析 → 映射 → 核对 → 确认」，只经 ft-cli。
#
#   real-slice-gate.sh <工作目录> <数据库URL> <端口> [pg]
#
# 语料：scripts/gate/fixtures-real/（由 make-fixtures-real.py 从真实切片生成；
# 身份字段已匿名化，交易对方/备注/金额/日期原样保留，所以关系配对按真实语义触发）。
# 用法：SQLite 与 PostgreSQL 各跑一遍即为双端矩阵。
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3
B="http://127.0.0.1:$PORT"
FIXTURES="$ROOT/scripts/gate/fixtures-real"

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1

if [ ! -f "$FIXTURES/expected.json" ]; then
    echo "缺少 $FIXTURES/expected.json，先跑 python3 scripts/gate/make-fixtures-real.py" >&2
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

python3 "$ROOT/scripts/gate/run_real_slice.py" "$B" "$D" "$FIXTURES"
STATUS=$?

echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
