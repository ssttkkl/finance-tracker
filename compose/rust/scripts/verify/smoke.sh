# 各组冒烟测试只接受新目录，服务随脚本退出。
set -euo pipefail
D=$1
[[ "$D" == /* ]] || exit 2
URL=$2
PORT=$3
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
case "${4:-}" in
    pg)
        for setting in "${!PG@}"; do unset "$setting"; done
        (cd "$ROOT/scripts/gate" && python3 -B -c 'from verification_db import local_postgres
import sys
local_postgres(sys.argv[1])' "$URL")
        database=(psql -XqAtw -v ON_ERROR_STOP=1 "$URL" -c)
        ;;
    "")
        [[ "$D" != *[%?#]* && "$URL" == "sqlite://$D/l.db" ]] || exit 2
        database=(sqlite3 -readonly "$D/l.db")
        ;;
    *) exit 2 ;;
esac
unset FT_ASSISTANT_COMPLETIONS_URL FT_ASSISTANT_API_KEY
mkdir -m 700 "$D"
D=$(cd "$D" && pwd)
cd "$ROOT"
export FT_CLI_STATE="$D/cli.json" FT_SERVER_URL="http://127.0.0.1:$PORT"
CLI="$ROOT/target/debug/ft-cli"
B=$FT_SERVER_URL/api/v1

expect_rows() {
    local result
    result=$("${database[@]}" "$1")
    if [[ "$result" != "$2" ]]; then
        echo "数据库结果不符 $1" >&2
        exit 1
    fi
}

expect_error() {
    python3 -c 'import json,sys
if json.load(sys.stdin)["error"]["code"] != sys.argv[1]:
    sys.exit("未返回预期错误 " + sys.argv[1])' "$1"
}

send() {
    curl -sS -X "$1" "$B$2" -H "authorization: Bearer $T" \
        -H 'content-type: application/json' --data-binary @"$3" "${@:4}"
}

FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
FT_DATABASE_URL="$URL" FT_BIND="127.0.0.1:$PORT" \
"$ROOT/target/debug/ft-server" > "$D/s.log" 2>&1 &
SRV=$!
cleanup() {
    local status=$?
    kill "$SRV" 2>/dev/null || true
    wait "$SRV" 2>/dev/null || true
    if grep -q 'storage error' "$D/s.log"; then
        echo "出现存储错误，请检查 $D/s.log" >&2
        status=1
    fi
    exit "$status"
}
trap cleanup EXIT
for _ in $(seq 1 40); do
    kill -0 "$SRV"
    if curl -fs "$FT_SERVER_URL/healthz" >/dev/null; then
        return 0
    fi
    sleep 0.5
done
echo "服务未就绪" >&2
exit 1
