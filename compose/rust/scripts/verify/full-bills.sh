#!/bin/bash
# 全量账单门禁的 run-all 入口：签名与其它 verify 脚本一致。
#
#   full-bills.sh <工作目录> <数据库URL> <端口> [pg]
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
exec "$ROOT/scripts/gate/full-bills-gate.sh" "$@"
