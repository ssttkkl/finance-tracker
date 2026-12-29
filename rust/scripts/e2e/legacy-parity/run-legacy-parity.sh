#!/bin/bash
# 新旧 CLI 结果对照：在指定历史提交的 worktree 中构建并运行 Kotlin/JS CLI，
# 与当前 Rust CLI 跑同一批脱敏账单，逐条比（UTC 时间, 金额, 交易对方, 备注）。
#
#   REF=199065fe9 WT=/tmp/ft-legacy PORT=18400 scripts/e2e/legacy-parity/run-legacy-parity.sh
#
# 前置：docker（起旧后端要的 PostgreSQL）、JDK 21、node ≥ 26。
# 产物：scripts/e2e/legacy-parity/report.json
set -u
ROOT=$(cd "$(dirname "$0")/../../.." && pwd)
REPO=$(cd "$ROOT/.." && pwd) || exit 1
REF=${REF:?请用 REF 指定包含 Kotlin 后端与 CLI 的历史提交}
for module in backend cli; do
    git -C "$REPO" cat-file -e "$REF:compose/$module/build.gradle.kts" || exit 1
done
WT=${WT:-/tmp/ft-legacy}
PORT=${PORT:-18400}
PG_PORT=${PG_PORT:-15498}
PG_CONTAINER=${PG_CONTAINER:-ft-legacy-pg}
OUT="$ROOT/scripts/e2e/legacy-parity"
STATE=${STATE:-/tmp/ft-legacy-state}
KEY_FILE=${KEY_FILE:-/tmp/ft-legacy-key.txt}

echo "== 1/5 准备历史 worktree（${REF} → ${WT}）"
if [ -d "$WT/compose" ]; then
    if [ "$(git -C "$WT" rev-parse HEAD)" != "$(git -C "$REPO" rev-parse "$REF^{commit}")" ]; then
        echo "现有目录与指定提交不符，请用 WT 指定其他目录。" >&2
        exit 1
    fi
else
    git -C "$REPO" worktree add --detach "$WT" "$REF" || exit 1
fi

echo "== 2/5 构建旧后端与旧 CLI（gradle，可用缓存）"
cd "$WT/compose" || exit 1
sed -i.bak '/^toolchainVendor=/d' gradle/gradle-daemon-jvm.properties 2>/dev/null
./gradlew :backend:installDist :cli:stageNpm --no-daemon --console=plain > /tmp/ft-legacy-build.log 2>&1 || {
    echo "旧栈构建失败，见 /tmp/ft-legacy-build.log"; exit 1; }

echo "== 3/5 起旧库与旧后端"
docker rm -f "$PG_CONTAINER" >/dev/null 2>&1
docker run -d --name "$PG_CONTAINER" -e POSTGRES_PASSWORD=perf -e POSTGRES_USER=perf -e POSTGRES_DB=ledger \
    -p "$PG_PORT:5432" postgres:18-alpine >/dev/null || exit 1
for _ in $(seq 1 40); do docker exec "$PG_CONTAINER" pg_isready -U perf -d ledger >/dev/null 2>&1 && break; sleep 1; done
FT_WEB_ORIGIN=http://localhost:3000 FT_DATABASE_URL="postgresql://perf:perf@127.0.0.1:$PG_PORT/ledger" \
FT_HOST=127.0.0.1 PORT="$PORT" FT_IMPORT_STAGING_BACKEND=memory FT_IMPORT_STAGING_ALLOW_MEMORY=1 \
"$WT/compose/backend/build/install/backend/bin/backend" > /tmp/ft-legacy-server.log 2>&1 &
LEGACY_PID=$!
for _ in $(seq 1 60); do curl -s -o /dev/null "http://127.0.0.1:$PORT/openapi.json" && break; sleep 1; done

[ -f "$KEY_FILE" ] || python3 -c "import base64,os;open('$KEY_FILE','w').write(base64.b64encode(os.urandom(32)).decode())"
rm -rf "$STATE"

echo "== 4/5 旧 CLI 导入脱敏账单"
python3 "$OUT/drive_legacy.py" --cli-dir "$WT/compose/cli/build/npm" --state-dir "$STATE" \
    --key-file "$KEY_FILE" --server "http://127.0.0.1:$PORT" \
    --fixtures "$ROOT/scripts/gate/fixtures-real" --out "$OUT" || { kill $LEGACY_PID; exit 1; }

echo "== 5/5 新 CLI 对照"
python3 "$OUT/compare.py" --fixtures "$ROOT/scripts/gate/fixtures-real" \
    --workdir /tmp/ft-legacy-parity-new --docker-container "$PG_CONTAINER" --report "$OUT/report.json"
STATUS=$?

kill $LEGACY_PID 2>/dev/null
wait $LEGACY_PID 2>/dev/null
exit $STATUS
