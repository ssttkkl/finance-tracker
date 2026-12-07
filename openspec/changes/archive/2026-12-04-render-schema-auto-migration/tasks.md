## 1. 思考

- [x] 1.1 核对 Render Free 部署、现网 54 和主分支支持版本，完成三项取舍。
- [x] 1.2 定为 A 类。实现局限于启动与存储，但自动改变生产 schema、安装账本写入触发器并影响旧镜像回滚，需要独立复核和完整的适用后端回归。

## 2. 计划

- [x] 2.1 记录 Render 自动升级、普通启动、SQLite、失败关闭和部署回滚边界。

## 3. 任务拆分

- [x] 3.1 对齐 proposal、design 和 delta，先验证部署入口缺少自动迁移，再实现事务和测试。

## 4. 构建

- [x] 4.1 在真实 PostgreSQL 测试库从实际安装包入口得到失败回归。
- [x] 4.2 使用同一事务和锁执行已登记的 Render 升级链，复用显式升级 SQL。
- [x] 4.3 验证两个起点、重复和并发启动、第二步故障全部回滚、拒绝未知版本、残缺结构与失效触发器，以及数据与收据保留。

## 5. 审查

- [x] 5.1 独立检查范围、工程、安全、回滚及最终 diff，执行契约专项。

独立审查覆盖产品范围、启动事务、锁、异常、配置边界、手动入口、SQLite 和回滚。契约审查发现 56 若缺少或禁用变更触发器会遗漏增量事件。已在 Render 事务内校验函数、触发器绑定和启用状态，新增禁用触发器测试，复审无阻断项。现有业务表和接口职责保持，UI 专项不适用。审查范围不含任意外部 schema 漂移或生产滚动切换。

## 6. 测试与 QA

- [x] 6.1 完整受影响后端构建及 SQLite／真实 PostgreSQL 回归，安装包启动、健康与失败分支验证。
- [x] 6.2 校验 OpenSpec、文档及 diff。无前端、移动端或 HTTP 合同改动。

验证基线为 `a59c78abf37a1046ad8f7bc9e8f6c3b0344cdf93`，执行时 HEAD 位于该基线，验证工作树中的本次变更。日期为 2026-12-04（Asia/Shanghai）。

- 对照 `5e847a7e1` 的 54 版 PostgreSQL 基线，原镜像安装包以 `RENDER=true` 启动返回 `storage.schema`，退出 1。更新后的实际安装包在普通启动和 Render 暂存配置错误时保留 54，Render 正常启动和重启在 56 返回 `HTTP 200 ok`。SQLite 用 Render 环境启动仍是 55。
- 专用 PostgreSQL 16 `_test` 库的 `:backend:test --tests '*SchemaBootstrap*' --tests '*StartupBoundaryTest' :backend:installDist` 通过。验证了锁超时返回 `storage.busy`、释放后重试、并发启动、第二步失败整链回滚、残缺／禁用触发器拒绝、原收据保留与 55 继续升级。
- `:business-contracts:jvmTest :business-domain:jvmTest`、`:backend:ktlintCheck :backend:detekt --no-configuration-cache` 通过。
- `docker build --progress=plain --tag finance-tracker:render-schema-auto-migration-test .` 在 Linux/arm64 通过，Gradle 保存配置缓存。使用该镜像的默认入口连 Docker 网络中的 PostgreSQL 17 `render_exact_image_test`，实际从 54 迁到 56，首次启动和重启均返回 `HTTP 200 ok`。真实 Render / Neon 发布、旧实例并行写入和生产备份恢复由获授权的发布流程核对。

- 全量回归使用显式空 PostgreSQL 16 测试库，以 CI 同样的 `--no-configuration-cache` 执行 `:backend:test :backend:codegenTest :backend:installDist`。后端 1,612 项中 1,584 通过、28 跳过、0 失败，PostgreSQL schema 测试实际执行。56 专属现金导入和增量契约在原提交使用 55 库时同样失败，因此全量验收使用实际初始化到 56 的新库。旧版启动、向前迁移和失败路径由专项覆盖。
- `openspec validate --all --strict`、`openspec doctor`、改动链接／锚点和 `git diff --check` 通过。

## 7. 发布

- [x] 7.1 复核操作文档、发布与恢复边界，记录用户决策反思和交付证据。生产写入及发布需要单独授权。

- 已核对根 README、后端部署说明、文档索引、共享功能地图及 OpenSpec 实施提示。本次没有新增领域术语、业务 API、客户端功能或部署变量。
- 用户选择 Render Free、全部已登记迁移及启动时机，均归入运行时数据库规格。决定依赖 Render 启动方式及该库的迁移路径，无需新增通用规范。
- 本次交付为代码和规格。生产启用观察项包括启动错误和锁超时、数据库版本、部署健康、原收据和增量刷新。首次生产启用前按后端说明准备匹配备份与恢复版本。
