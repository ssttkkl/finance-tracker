#!/bin/bash
# 差分模糊：生成随机 fixture，起独立 ft-server，字段级比对规范化结果与身份。
#
#   fuzz-gate.sh <工作目录> <数据库URL> <端口> [fixture 数]
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3; CASES=${4:-24}
B=http://127.0.0.1:$PORT/api/v1

rm -rf "$D" && mkdir -p "$D/fixtures"
cd "$ROOT" || exit 1
python3 "$ROOT/scripts/gate/gen-fuzz.py" "$D/fixtures" --cases "$CASES" || exit 1

FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 40); do curl -s "$B/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done

python3 "$ROOT/scripts/gate/fuzz.py" "http://127.0.0.1:$PORT" "$D/fixtures/cases.json" "$D/fixtures"
STATUS=$?

echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
