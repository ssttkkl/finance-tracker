## 1. 思考

- [x] 1.1 使用 OpenSpec 探索、需求澄清、词表、中文文档和现金账单导入技能，核对项目上下文、编码规范、现行规格、在途变更、解析器、客户端和实单。用户选择直接来源取证、延后不改值、人工整对保护、保留已确认关系。A 级，影响跨批证据、交易与收支、关联建议和三端读取，需要完整验证。

## 2. 计划

- [x] 2.1 提案、设计和规格明确更新与缺列语义、证据来源、事务、兼容、客户端顺序和回退，记录 Hallmark 与 Material 3 预检。

## 3. 任务拆分

- [x] 3.1 先写来源、导入复核、详情采用和客户端失败回归，再按转换、业务写入、关联重算和展示逐段验证。核对相同快照、显式清空、缺列、手填、已合并、稍后处理、别名、旧计划和输出边界。

## 4. 构建

- [x] 4.1 先用 CSV 和工作簿复现提现漏尾号、短行及缺格被当成清空、不同别名取证不一致。只采信已归类为零钱提现且明确对应一张卡的连续四位尾号。优先列缺格可取下一列，明确空白时不改取别列。银行合列也遵循有编号才可更正和缺列不覆盖。
- [x] 4.2 本地 CLI 先复现确认后仍显示旧尾号、匹配不到新目标和已手动清空却仍用旧账号。统一预览、导入、稍后采用及跨批的有效值，手填或清空任一项保护整对值。详情只重验已有独立建议的两端。失效时先展示将撤下的建议，提交重验后原子写入收据。
- [x] 4.3 复现共享读取器拒绝对方账号变化、详情缺少到账账户与操作次序错误。共享层复用字段差异、收支摘要和已有提交动作。更新功能地图、CLI 指引及脱敏评审。已在对话中提供合成账单截图与本机演示入口。用户已确认同批展示，并授权后续按建议处理。

## 5. 审查

- [x] 5.1 独立范围、产品、工程、DX、安全、设计和最终差异复核覆盖产品编码规范的输入、保真、异常、写入和复杂度检查面。高风险项为账号户名合列与多个别名回显账号、缺格抹去账号或户名、稍后采用后建议占用、只核对转出方、旧候选凭证仍可提交。中风险项为多银行误取尾号、重复暂缓遗漏字段、最终分类与取证不一致。已加失败回归并复审。对方账号不参与新的来源身份，终端不把合列账号显示为户名。实单逐页比对还发现 52 项交易场所的数字前缀被误截，合成 PDF 先复现再修复，保持原文与账本不变。
- [x] 5.2 独立执行 `codebase-degradation-review`，调度 `contract-design-review` 与 `ui-reuse-review`。核对 CLI、三端字段白名单、暂存计划版本、导入开关、修订、候选证据、收据和展示归属。独立户名和工行信用卡交易场所按原列核实，明确的独立值不截断。合列遮盖全角数字、导出文本前缀及掩码，同时保护前后值。旧户名像账号且本次原文无法证明时，终端变化摘要仅提示有变化，可在授权详情核对。没有新增阻断。
- [x] 5.3 核对术语、四套资源、共享 token、Material 3 侧板、按钮及字号。Hallmark audit 和独立设计复核实看四张合成图。已修复到账账户缺失和宽屏主操作顺序，确认紧凑与宽屏摘要、换行、滚动和键盘操作，复核无 critical 或 major。未扩大到其他页面、全主题截图和设备交互。

## 6. 测试与 QA

2026-12-31 14:09 +0800。HEAD 和本步比较基线为 `019ba47eacc5248ed2724fa205a7ec7b218693e1`，目标 `origin/main` 为 `25c1685cd134a6be35378194b4753cd071f67ff3`。以下验证覆盖本步工作树。

- [x] 6.1 在 `rust/` 运行 `cargo fmt --all -- --check`、`cargo build --locked -p ft-server -p ft-cli`、`cargo clippy --locked --workspace --all-targets -- -D warnings` 和 `cargo test --locked --workspace --no-fail-fast`，295 项通过。另建空白 PostgreSQL 测试库执行默认忽略的 `cargo test --locked -p ft-store --test investment postgres -- --ignored --exact` 通过。身份与路由生成检查、`python3 scripts/verify/parse-worker.py target/debug/ft-server` 和 `scripts/verify/run-all.sh --pg` 双库 30 组通过，覆盖语料隐私、权限、故障和重放。
- [x] 6.2 在本机 SQLite 和专用 PostgreSQL 18 测试库另跑 `scripts/verify/associations.py`、`scripts/verify/cash-page.py`。真实 CLI 验证直接采用、更正、缺列与移除、保护手填、稍后处理、关闭配对、保留已确认、过期凭证、失败回滚、重放收据、合列及多别名脱敏。同商户同方向 500 笔 SQLite 384 ms、PostgreSQL 512 ms。
- [x] 6.3 真实账单仅用本机隔离 SQLite 和测试账号，执行 `ft import prepare`、`preview`、`review`、`processing`、`confirm`。19 份文件映射到 13 个测试账户，六种顺序均保存 12,722 笔含 37 笔草稿，逐笔对比角色、关系、状态、抵扣金额及分组一致。23 个独立账户的对照组没有同笔支付合并。所有顺序下只有 4 笔微信零钱提现新增到账尾号，其他 12,718 笔的账号和属性不变。按每页 500 行读 26 页预览、31 页处理明细，逐项检查游标、笔数和敏感列，对照 5,778 笔银行流水的交易对方。预览与账本的流水事实一致。另查到 10 组共 20 条只供整组核对的关联未随 CLI 预览返回，独立变更 `show-joint-import-reviews-in-cli` 在 PR 前处理，不改变本步账号取证和写入规则。详见 `docs/reviews/cash-import.md`。
- [x] 6.4 跨端影响检查。Web、Android、iOS 共用新差异读取与收支维护展示。JDK 21 在 `compose/` 使用同版本离线依赖和双库合成响应执行 `./gradlew --offline --no-configuration-cache --max-workers=4 :shared:compileAndroidMain :androidApp:compileDebugKotlin :shared:compileAndroidDeviceTest :shared:compileKotlinIosArm64 :shared:iosSimulatorArm64Test :shared:compileKotlinWasmJs :client-operations:jvmTest :shared:testAndroidHostTest :webApp:wasmJsBrowserDistribution`。Android 主机 960、iOS 模拟器 923、JVM 35 项通过。排除需要独立投资合同和服务的 5 项外部集成，未改投资。按默认范围未做原生交互。
- [x] 6.5 `qa/web` 的 `npm run test:node` 45 项通过。Playwright 在 Chromium 151、`http://127.0.0.1:56119/` 通过 25 个导入、恢复和窄屏场景，另跑注册、登录和恢复 1 项。合成提现、到账和更正账单在 1440 × 1180 与 412 × 860 核对原文和字段、稍后处理、从收据打开详情、对侧摘要、按钮位置与提交回执。未发现非预期控制台、页面或网络错误。已查看 `account-change.png`、`account-later.png`、`account-adopt.png` 和 `account-compact.png`，演示在本机 `http://127.0.0.1:61741/`，不含实单。

## 7. 发布

- [x] 7.1 用户决定让明确到账尾号只作核对证据、手动改动优先、稍后处理不提前写入，限本业务。已在导入与分类规格说明，沿用项目现有的事实保真、写入和隐私边界，无新增通用规则。核对 README、功能地图、流程、CLI 参考、词表、脱敏报告、链接和锚点。无新增命令、配置或数据库迁移。归档用 `openspec validate --all --strict`、`openspec doctor`、主规格逐段比对和 `git diff --check` 验证。
- [x] 7.2 先更新三端读取能力，再部署服务端。旧的未确认预览需重做，已确认收据仍可查。观察来源变化冲突、手填保护、建议撤下、重复提交、读取错误及扫描耗时。回退时先回退服务端再回退客户端，保留已经采用的来源与决定。没有自动重扫历史账本、合并或部署。
