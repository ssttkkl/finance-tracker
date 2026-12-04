## 1. 思考

- [x] 核对已发布的迁移路径与用户补充。B 类，范围为 PostgreSQL 内部调度及校验，当前目标版本、部署和业务合同不变。

## 2. 计划

- [x] 明确单向连续登记、复用锁和版本兼容。

## 3. 任务拆分

- [x] 对齐规格、设计及模拟以后登记迁移的回归。

## 4. 构建

- [x] 先复现只新增登记但现有启动逻辑无法处理的情况，再完成登记和共用执行。
- [x] 验证新增一步自动执行、空库、重复启动和失败关闭。

基线 `5f5bca50b` 上先加入扩展登记回归，`:backend:compileTestKotlin` 因缺少登记和构造入口失败。实现后，用测试专用登记尝试从正式当前版本升级、初始化空库和重启，普通启动仍只校验，旧镜像拒绝测试版本。

## 5. 审查

- [x] 独立复核工程边界与契约设计。

独立工程和契约复核覆盖登记连续性、数据库锁、事务、功能门禁、现有手动命令与 SQLite，未发现阻断项。代码生成器当前仍绑定 56，已在后端说明保留涉及 jOOQ 模型时的版本门禁维护。无新接口、领域模型或用户界面。

## 6. 测试与 QA

- [x] 运行受影响的 SQLite／PostgreSQL、安装包、静态分析和规格验证。

基线及验证时的 HEAD 为 `5f5bca50bffc2c5c2841b84eb65fc1622a917d57`，日期 2026-12-04（Asia/Shanghai）。

- 使用仓库 Dockerfile 构建 `finance-tracker:render-registry-test`（Linux/arm64）。用默认入口连 Docker 网络的 PostgreSQL 17 测试库并设置 `RENDER=true`，从结构完整的 54 升到 56，`/health` 返回 200。
- `:backend:ktlintCheck :backend:detekt :backend:codegenTest --no-configuration-cache` 通过。测试仅使用专用测试数据库和测试版本，验证限制不涉及真实 Render、旧实例并行写入或生产恢复。

- 显式创建空 PostgreSQL 16 `render_registry_final_test`，通过 `FT_TEST_POSTGRES_URL` 运行 `:backend:test --tests '*SchemaBootstrap*' --tests '*StartupBoundaryTest' --tests '*StorageContractTest' --tests '*DatabaseConnectionRuntimeTest' --tests '*LedgerChangeHttpContractTest' --no-configuration-cache` 和测试源码静态检查，19 项通过，无跳过。复用上一轮专用库时，固定账号主键与存量夹具冲突，最终以新库重跑结果为准。
- `openspec validate --all --strict`、`openspec doctor`、新增链接／锚点和 `git diff --check` 通过。未重跑全量测试，当前验证聚焦数据库启动、双库合同及增量 HTTP，完整回归基线见前序变更。

## 7. 发布

- [x] 核对新增迁移的操作说明，同步及归档规格。生产操作不在此次变更内。

- 已将以后登记的迁移一并执行的用户要求写入运行时数据库规格，并交代登记与 jOOQ 维护入口。约定适用于当前后端的 PostgreSQL 迁移，无需新增通用规范。
