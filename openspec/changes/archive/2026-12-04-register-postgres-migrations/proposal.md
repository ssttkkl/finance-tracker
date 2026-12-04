## Why

Render 启动已经可以自动执行 54→55→56。之后新增的已登记迁移也应沿同一个启动入口执行，避免版本推进时漏改部署逻辑。

## What Changes

- 使用一份有序的 PostgreSQL 迁移登记决定当前目标版本和待执行步骤。
- 新增下一步时只登记前后版本、SQL 和受影响的校验对象。启动入口、Render 配置和空库流程共用这份登记逻辑。
- 保留 PostgreSQL 现有版本兼容、手动单步命令和 SQLite 启动行为。范围不含生产发布或新的生产 schema 版本。

## Capabilities

### Modified Capabilities

- `shared/runtime-database` 明确以后登记的连续迁移使用同一自动迁移入口。

## Impact

后端启动和回归测试。只改变如何登记与调度迁移，生产发行仍以 56 为目标。
