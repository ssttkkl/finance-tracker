#!/bin/bash
# ft-cli 端到端测试：起一个全新库，只用 CLI 跑完整命令面。
#
#   cli-e2e.sh <工作目录> <数据库URL> <端口> [pg]
#
# 与其它 verify 脚本同签名，因此 `run-all.sh` 直接编排；PG 模式即双端矩阵。
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
D=$1; URL=$2; PORT=$3
B="http://127.0.0.1:$PORT"

rm -rf "$D" && mkdir -p "$D"
cd "$ROOT" || exit 1

if [ ! -x "$ROOT/target/debug/ft-server" ] || [ ! -x "$ROOT/target/debug/ft-cli" ]; then
    echo "缺少 target/debug/{ft-server,ft-cli}，先跑 cargo build" >&2
    exit 1
fi

FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
for _ in $(seq 1 60); do curl -s "$B/healthz" > /dev/null 2>&1 && break; sleep 0.5; done

python3 "$ROOT/scripts/e2e/cli_e2e.py" "$B" "$D" --report "$D/report.json"
STATUS=$?

echo "storage errors: $(grep -c 'storage error' "$D/s.log")"
kill $SRV 2>/dev/null
wait $SRV 2>/dev/null
exit $STATUS
