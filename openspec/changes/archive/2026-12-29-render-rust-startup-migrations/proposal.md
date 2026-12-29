## Why

Render 的 Kotlin 服务能在启动时升级已登记的 PostgreSQL 版本。Rust 当前只初始化空库或复用当前版本，部署后无法自动应用已验证的结构变化。主规格仍写版本 6，实现已是版本 8。

## What Changes

- 仅在 Render 的 PostgreSQL 自动应用 Rust 升级步骤，首个步骤为 7 到 8。并发启动只执行一次，失败不开放端口。
- 首次从 Kotlin 切换时使用独立空库，保留原库。支持 Render PostgreSQL 的 TLS 连接，补齐现有服务的部署与回退说明。

## Capabilities

### Modified Capabilities

- `shared/runtime-database` 限定启动迁移的条件、事务和失败处理。
- `shared/kotlin-backend-parity` 将 Rust 服务的数据库规则统一指向运行时规格。

## Impact

覆盖 ft-server、ft-store、PostgreSQL 驱动、验证脚本和 Render 运维说明。保留 SQLite 和普通 PostgreSQL 的版本限制。无 Kotlin 库转换、降级、自动切换数据库或生产部署。回退使用已验证的原服务和配套备份。
