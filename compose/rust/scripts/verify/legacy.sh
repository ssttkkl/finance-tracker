#!/bin/bash
# 旧形状入口实测：账户、流水、分类、选项、快照、组合、收据与计划。
#
#   legacy.sh <工作目录> <数据库URL> <端口>
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3
B=http://127.0.0.1:$PORT/api/v1

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1
FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 40); do curl -s "$B/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done

python3 "$ROOT/scripts/verify/legacy.py" "http://127.0.0.1:$PORT"
STATUS=$?

echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
