#!/bin/bash
# 真实切片门禁的 run-all 入口：签名与其它 verify 脚本一致。
#
#   real-slice.sh <工作目录> <数据库URL> <端口> [pg]
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
exec "$ROOT/scripts/gate/real-slice-gate.sh" "$@"
