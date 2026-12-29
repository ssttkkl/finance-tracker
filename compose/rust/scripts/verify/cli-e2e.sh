#!/bin/bash
# ft-cli 端到端测试的 run-all 入口：签名与其它 verify 脚本一致。
#
#   cli-e2e.sh <工作目录> <数据库URL> <端口> [pg]
set -u
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
exec "$ROOT/scripts/e2e/cli-e2e.sh" "$@"
