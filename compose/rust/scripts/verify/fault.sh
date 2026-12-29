#!/bin/bash
# 幂等与故障门禁：TTL 过期、版本冲突、重放、事务中断，以及日志不含载荷的隐私检查。
#
#   fault.sh <工作目录> <数据库URL> <端口>
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3
B=http://127.0.0.1:$PORT/api/v1

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_IMPORT_STAGING_TTL_SECONDS=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 40); do curl -s "$B/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done

python3 "$ROOT/scripts/verify/fault.py" "http://127.0.0.1:$PORT"
STATUS=$?

# 隐私：服务端日志不得出现账单载荷里的金额、对方、备注
LEAK=$(grep -c -E '故障演练|星巴克|28\.00' "$D/s.log")
echo "日志载荷泄露: $LEAK"
[ "$LEAK" -eq 0 ] || STATUS=1
echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
