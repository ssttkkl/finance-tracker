#!/bin/bash
# 默认验证 SQLite。--pg 另需已配置 FT_TEST_POSTGRES_URL 的本机专用测试库。
set -eu
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
if [ ! -x target/debug/ft-server ] || [ ! -x target/debug/ft-cli ]; then
    echo "缺少 target/debug/{ft-server,ft-cli}，先跑 cargo build" >&2
    exit 1
fi

python3 -B scripts/test_rust_routes.py
python3 -B scripts/verify/online-client.py
python3 -B scripts/verify/web-origins.py
python3 -B scripts/gate/test_statement_diff.py
python3 -B scripts/gate/test_matrix.py
python3 -B scripts/gate/test_startup.py "$@"
audit=$(mktemp -d)
trap 'rm -rf "$audit"' EXIT
python3 -B scripts/gate/audit-selftest.py "$audit"
for corpus in scripts/gate/fixtures-full scripts/gate/fixtures-real; do
    python3 -B scripts/gate/audit-corpus.py "$corpus"
done
python3 -B scripts/gate/run_matrix.py "$@"
