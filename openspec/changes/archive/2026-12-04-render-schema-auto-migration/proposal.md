## Why

Render Free 的后端镜像已经可以构建，但线上 PostgreSQL 仍在 `20261104_54`，现有启动校验会在监听端口前退出。运维需要让每次 Render 部署和实例重启自行应用该镜像已经支持的 PostgreSQL 迁移。

## What Changes

- Render 后端在启动前将已知 PostgreSQL 旧版本沿登记路径升级到当前版本。首次上线从 `20261104_54` 经过 `20261127_55` 升至 `20261129_56`。
- 重启或并发启动可安全重复检查。已是当前版本且结构完整时直接启动。未知、较新、残缺或迁移失败的数据库阻止启动。
- 普通启动和 SQLite 沿用既有校验与初始化合同。现有手动命令保留。改动范围不含生产写入、部署配置变更、自动降级及恢复数据。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `shared/runtime-database` 修改 Render 上的 PostgreSQL 启动与迁移合同。

## Impact

Kotlin 后端复用现有迁移 SQL、事务和锁。验证覆盖 PostgreSQL 两个起点、并发与重试、拒绝和回滚，以及普通启动与 SQLite。首次发布前核对并备份生产库。迁移提交后，回滚到只接受 54 的镜像需要匹配的数据库恢复方案。
