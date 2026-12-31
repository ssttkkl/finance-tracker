## 1. 思考

- [x] 1.1 已按 `grill-me → grilling` 核实本轮配对、性能和现有语义，核对产品编码规范、关系和现金导入规格、服务端及 CLI 用例。B 级，三处现有读取出现重复扫描，无协议、财务语义或存储变更。

## 2. 计划

- [x] 2.1 使用 `openspec-propose` 明确流水编号、关系端点和建议备选的边界。保留工作区、权限、排序、时区与精确金额，不改变自动确认或转正式的规则。

## 3. 任务拆分

- [x] 3.1 用七批各 1,000 笔的 CLI 用例复现，再比较已知慢查询的执行计划与结果，修改查询并复核双库和实单。

## 4. 构建

- [x] 4.1 使用 `openspec-apply-change`。PostgreSQL 18 新工作区的七批 CLI 回归两次超出原有 15 秒时限。独立计时第六、七批分别为 16.74 秒、16.78 秒。自动采样后不一定复现。测试只在新工作区建立前对专用测试库的已有数据执行 `ANALYZE`。用工作区单值子查询保留筛选条件，单笔建议在关系的端点编号上过滤，未改应用连接设置和超时。

## 5. 审查

- [x] 5.1 独立复核产品、工程、性能、数据隔离及最终差异。单笔两端和成组查询保留工作区、正式状态、删除校验、外键、排序及备选规则。SQLite 合成对照含无效对侧和跨工作区，未发现阻断。
- [x] 5.2 独立执行 `codebase-degradation-review` 与契约检查，156 组合成条件下原结果与调整后相同。共享读取还影响历史扫描与既有抵扣，已纳入双库和实单复验。无契约、权限、日志、UI 或客户端改动。Web、Android、iOS 与共享层沿用现有合同，UI 复用检查不适用。审查未独立测 PostgreSQL，执行计划和双库证据见第 6 阶段。

## 6. 测试与 QA

2026-12-31 15:53 +0800。验证 HEAD `c6716b296ea4440b0fb7fafbdc0c546e3fe5b51d`，目标 `origin/main` 为 `25c1685cd134a6be35378194b4753cd071f67ff3`。与同期账户余额读取共用工作树和服务验证。

- [x] 6.1 在 `rust/` 执行 `cargo fmt --all -- --check`、`cargo build --locked -p ft-server -p ft-cli`、`cargo test --locked --workspace --no-fail-fast`、`cargo clippy --locked --workspace --all-targets -- -D warnings`。295 项通过，单独在专用 PostgreSQL 18 测试库执行 `cargo test --locked -p ft-store --test investment postgres -- --ignored --exact`，1 项通过。运行 `python3 scripts/gen-identity.py --check`、`python3 scripts/gen-routes.py --check`、`python3 scripts/verify/parse-worker.py target/debug/ft-server`、`scripts/verify/run-all.sh --pg`。生成检查、解析隔离、双库 30 组验证通过。另以隔离服务和 `ft-cli` 在两库运行 `scripts/verify/associations.py` 与 `scripts/verify/cash-page.py`，覆盖工作区、权限、重试、失败回滚、未决和已确认关系、日志脱敏。
- [x] 6.2 PostgreSQL 18 另用合成临时库固定旧统计，七次各导入 1,000 笔，最慢 3.24 秒。对同一批参数用 `EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)` 核对查询。1,000 笔有序结果一致，用时从 14,408 到 15.49 毫秒，缓冲命中从 78,122,324 到 35,915。3,500 条关系及备选结果集一致，从 5,132 到 2.63 毫秒。单笔建议从 2.10 到 0.11 毫秒。诊断设置仅用于独立测试库，不以这些单次耗时作线上承诺。
- [x] 6.3 SQLite 实单对照 14 次流水、8 次关联与 131 次建议查询，所有结果及规定顺序一致。使用本地 CLI 和 13 个合成账户重导 19 份账单，六种文件顺序的 12,722 笔和 3,436 条关系与本步前逐笔一致，独立账户对照 361 条关系不变。整批、银行优先和平台优先的预览与入账无差异。接受 10 组四笔及 22 笔已全退后到达的消费建议，净额保持零。另一测试账本忽略 37 条组内建议。两次重导均无新增或更新。
- [x] 6.4 以新双库样例运行 `./gradlew --offline --no-configuration-cache --max-workers=4 :shared:testAndroidHostTest`，本地离线依赖，排除 5 项无关投资集成测试，960 项通过。Chromium，`http://127.0.0.1:62668/`，1440 × 1180 和 412 × 860，运行 `playwright test tests/compose-local-import.e2e.ts --workers=1 --grep 导入核对`，5 个流程通过。使用测试会话，覆盖账号更正、同批、分批全退和整组核对，控制台与网络断言通过，12 张合成截图逐字节相同。没有新的客户端改动，无需重复原生构建或设备操作。

## 7. 发布

- [x] 7.1 核对 README、功能地图、词表、操作指引、接口和命令示例、配置与迁移。无用户可见变动，更新导入评审的性能说明。用户已确定的关系与核对要求不变，无新增通用规范。用 `openspec archive --skip-specs` 归档，检查 `openspec validate --all --strict`、`openspec doctor`、链接、脱敏和 `git diff --check`。回退三处读取即可恢复原计划及其耗时风险，无数据迁移。未合并、部署或改动线上账本。
