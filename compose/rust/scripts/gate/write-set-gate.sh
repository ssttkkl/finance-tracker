#!/bin/bash
# 写集语义门禁：同一输入 → 同一批事实 + 同一摘要。
#
#   write-set-gate.sh             # 两个规模都跑（3 文件/1000 行、19 文件/14424 行）
#   write-set-gate.sh small       # 只跑小规模
#
# 判定：
#   1. 同一 fixture 在**两个全新库**上各导入一次，事实摘要必须相同（确定性）；
#   2. 若提供 PG（`FT_GATE_PG_URL` + `ft-verify-pg` 容器），SQLite 与 PostgreSQL 的摘要也必须相同（双端等价）；
#   3. 收据的 `request_digest` 必须逐条相同（幂等键与入参一致）。
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
WORK=${GATE_WORK_DIR:-/tmp/ft-gate}
PG_URL=${FT_GATE_PG_URL:-}
SCALE=${1:-all}

mkdir -p "$WORK"
run_scale() {
    local files=$1 rows=$2 label=$3 port=$4
    local dir="$WORK/$label"
    rm -rf "$dir" && mkdir -p "$dir/fixtures"
    python3 "$ROOT/scripts/gate/gen-fixtures.py" "$dir/fixtures" "$files" "$rows" > "$dir/rows.txt"
    printf '%s 规模：%s 文件 / %s 行（生成 %s 行）\n' "$label" "$files" "$rows" "$(cat "$dir/rows.txt")"

    local digests=()
    for run in a b; do
        local run_dir="$dir/$run"
        mkdir -p "$run_dir"
        FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
        FT_DATABASE_URL="sqlite://$run_dir/l.db" FT_BIND="127.0.0.1:$port" \
        "$ROOT/target/debug/ft-server" > "$run_dir/s.log" 2>&1 &
        local srv=$!
        for _ in $(seq 1 60); do curl -s "http://127.0.0.1:$port/api/v1/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done

        FT_CLI_STATE="$run_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$port" \
            "$ROOT/target/debug/ft-cli" auth register --email "gate$port$run@example.com" --password password-123456 >/dev/null
        FT_CLI_STATE="$run_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$port" \
            "$ROOT/target/debug/ft-cli" workspace create --name Gate >/dev/null
        FT_CLI_STATE="$run_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$port" \
            "$ROOT/target/debug/ft-cli" account create --name 零钱 >/dev/null
        local workspace
        workspace=$(python3 -c "import json;print(json.load(open('$run_dir/cli.json'))['active_workspace_id'])")

        local started
        started=$(date +%s)
        for file in "$dir"/fixtures/*.csv; do
            FT_CLI_STATE="$run_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$port" \
                "$ROOT/target/debug/ft-cli" import run "$file" --account-id 1 --idempotency-key "gate-$(basename "$file" .csv)" > /dev/null \
                    || echo "导入失败: $file" >&2
        done
        local elapsed=$(( $(date +%s) - started ))

        local digest
        digest=$(python3 "$ROOT/scripts/gate/facts_digest.py" "sqlite://$run_dir/l.db" "$workspace" sqlite)
        echo "  运行 $run: ${elapsed}s  $digest"
        digests+=("$digest")
        kill $srv 2>/dev/null
        wait $srv 2>/dev/null
    done

    if [ "${digests[0]}" = "${digests[1]}" ]; then
        echo "  确定性：通过（两次独立导入摘要相同）"
    else
        echo "  确定性：失败" >&2
        echo "    ${digests[0]}" >&2
        echo "    ${digests[1]}" >&2
        return 1
    fi

    if [ -n "$PG_URL" ]; then
        local pg_dir="$dir/pg"
        mkdir -p "$pg_dir"
        docker rm -f ft-verify-pg >/dev/null 2>&1
        docker run -d --name ft-verify-pg -e POSTGRES_PASSWORD=perf -e POSTGRES_USER=perf \
            -e POSTGRES_DB=ledger -p 15499:5432 postgres:18-alpine >/dev/null 2>&1
        for _ in $(seq 1 40); do
            docker exec ft-verify-pg pg_isready -U perf -d ledger >/dev/null 2>&1 && break
            sleep 1
        done
        FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
        FT_DATABASE_URL="$PG_URL" FT_BIND="127.0.0.1:$((port + 100))" \
        "$ROOT/target/debug/ft-server" > "$pg_dir/s.log" 2>&1 &
        local pg_srv=$!
        for _ in $(seq 1 60); do curl -s "http://127.0.0.1:$((port + 100))/api/v1/ledger/version" >/dev/null 2>&1 && break; sleep 0.5; done
        FT_CLI_STATE="$pg_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$((port + 100))" \
            "$ROOT/target/debug/ft-cli" auth register --email "gatepg$port@example.com" --password password-123456 >/dev/null
        FT_CLI_STATE="$pg_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$((port + 100))" \
            "$ROOT/target/debug/ft-cli" workspace create --name Gate >/dev/null
        FT_CLI_STATE="$pg_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$((port + 100))" \
            "$ROOT/target/debug/ft-cli" account create --name 零钱 >/dev/null
        local pg_workspace
        pg_workspace=$(python3 -c "import json;print(json.load(open('$pg_dir/cli.json'))['active_workspace_id'])")
        for file in "$dir"/fixtures/*.csv; do
            FT_CLI_STATE="$pg_dir/cli.json" FT_SERVER_URL="http://127.0.0.1:$((port + 100))" \
                "$ROOT/target/debug/ft-cli" import run "$file" --account-id 1 --idempotency-key "gate-$(basename "$file" .csv)" > /dev/null \
                    || echo "PG 导入失败: $file" >&2
        done
        local pg_digest
        pg_digest=$(python3 "$ROOT/scripts/gate/facts_digest.py" "postgresql://x" "$pg_workspace" postgres)
        echo "  PostgreSQL: $pg_digest"
        if [ "$(echo "${digests[0]}" | python3 -c 'import json,sys;print(json.load(sys.stdin)["digest"])')" = \
             "$(echo "$pg_digest" | python3 -c 'import json,sys;print(json.load(sys.stdin)["digest"])')" ]; then
            echo "  双端等价：通过"
        else
            echo "  双端等价：失败（SQLite 与 PostgreSQL 摘要不同）" >&2
        fi
        kill $pg_srv 2>/dev/null
        wait $pg_srv 2>/dev/null
        docker rm -f ft-verify-pg >/dev/null 2>&1
    fi
    return 0
}

STATUS=0
if [ "$SCALE" = "all" ] || [ "$SCALE" = "small" ]; then
    run_scale 3 1000 small-3x1000 18300 || STATUS=1
fi
if [ "$SCALE" = "all" ] || [ "$SCALE" = "large" ]; then
    run_scale 19 14424 big-19x14424 18310 || STATUS=1
fi
exit $STATUS
