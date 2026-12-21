#!/bin/bash
# 在仓库内重跑全部双端验证脚本。
#
#   scripts/verify/run-all.sh            # 只跑 SQLite
#   scripts/verify/run-all.sh --pg       # SQLite + PostgreSQL 18（每支脚本重建一个空库容器）
#
# 前置：`cargo build` 产出 target/debug/{ft-server,ft-cli}；PG 模式需要 docker。
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
python3 "$ROOT/scripts/verify/online-client.py" || exit 1
WORK=${VERIFY_WORK_DIR:-/tmp/ft-verify}
PG_MODE=0
[ "${1:-}" = "--pg" ] && PG_MODE=1

if [ ! -x "$ROOT/target/debug/ft-server" ] || [ ! -x "$ROOT/target/debug/ft-cli" ]; then
    echo "缺少 target/debug/{ft-server,ft-cli}，先跑 cargo build" >&2
    exit 1
fi

python3 -B "$ROOT/scripts/verify/web-origins.py" || exit 1
mkdir -p "$WORK"
PORT=18200
FAILED=0

# 语料审计先跑：脱敏口径（「城市是地板」+ 逐格双射）不成立时，后面所有导入结论都没有意义。
# 先跑负例自检，证明审计本身会失败——否则「0 命中」只是没人检查。
echo "=== audit: 负例自检 ==="
python3 "$ROOT/scripts/gate/audit-selftest.py" "$WORK/audit-selftest" || FAILED=$((FAILED + 1))

for corpus in "$ROOT/scripts/gate/fixtures-full" "$ROOT/scripts/gate/fixtures-real"; do
    [ -d "$corpus" ] || continue
    echo "=== audit: $(basename "$corpus") ==="
    python3 "$ROOT/scripts/gate/audit-corpus.py" "$corpus" || FAILED=$((FAILED + 1))
done
for script in cat inv rel mb fin chain legacy upload-limits fault real-slice full-bills cli-e2e; do
    PORT=$((PORT + 1))
    echo "=== sqlite: $script ==="
    "$ROOT/scripts/verify/$script.sh" "$WORK/$script-sqlite" "sqlite://$WORK/$script-sqlite/l.db" "$PORT" \
        || FAILED=$((FAILED + 1))
    if [ "$PG_MODE" = "1" ]; then
        PORT=$((PORT + 1))
        docker rm -f ft-verify-pg >/dev/null 2>&1
        docker run -d --name ft-verify-pg \
            -e POSTGRES_PASSWORD=perf -e POSTGRES_USER=perf -e POSTGRES_DB=ledger \
            -p 15499:5432 postgres:18-alpine >/dev/null 2>&1
        for _ in $(seq 1 40); do
            docker exec ft-verify-pg pg_isready -U perf -d ledger >/dev/null 2>&1 && break
            sleep 1
        done
        echo "=== postgres: $script ==="
        "$ROOT/scripts/verify/$script.sh" "$WORK/$script-pg" \
            "postgresql://perf:perf@127.0.0.1:15499/ledger" "$PORT" pg \
            || FAILED=$((FAILED + 1))
    fi
    PORT=$((PORT + 1))
    echo "=== sqlite: corpus ==="
    "$ROOT/scripts/corpus/run-corpus.sh" "$WORK/corpus-sqlite" "sqlite://$WORK/corpus-sqlite/l.db" "$PORT" \
        || FAILED=$((FAILED + 1))
    if [ "$PG_MODE" = "1" ]; then
        PORT=$((PORT + 1))
        docker rm -f ft-verify-pg >/dev/null 2>&1
        docker run -d --name ft-verify-pg \
            -e POSTGRES_PASSWORD=perf -e POSTGRES_USER=perf -e POSTGRES_DB=ledger \
            -p 15499:5432 postgres:18-alpine >/dev/null 2>&1
        for _ in $(seq 1 40); do
            docker exec ft-verify-pg pg_isready -U perf -d ledger >/dev/null 2>&1 && break
            sleep 1
        done
        echo "=== postgres: corpus ==="
        "$ROOT/scripts/corpus/run-corpus.sh" "$WORK/corpus-pg" \
            "postgresql://perf:perf@127.0.0.1:15499/ledger" "$PORT" pg \
            || FAILED=$((FAILED + 1))
    fi
done

if [ "$PG_MODE" = "1" ]; then
    docker rm -f ft-verify-pg >/dev/null 2>&1
fi

# 审计的负例自检：脏版必须失败、干净版必须通过，否则「0 命中」无法证伪。
echo "=== audit-selftest ==="
python3 "$ROOT/scripts/gate/audit-selftest.py" "$WORK/audit-selftest" || FAILED=$((FAILED + 1))

if [ "$FAILED" -gt 0 ]; then
    echo "失败 $FAILED 组" >&2
    exit 1
fi
echo "全部通过"
