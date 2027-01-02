## 1. 思考

- [x] 1.1 基于全量评审报告 [compose-bare-text.md](../../../../docs/reviews/compose-bare-text.md) 明确第 1 批范围（52 处核心裸 `Text` + 6 处死代码），与用户通过两轮 `grill-me → grilling` 确认范围、提示三层架构、结果组件形态与验证策略。定级为 **B 类跨端共享展示变更**：仅改 `compose/shared/src/commonMain` 呈现与图标，不涉及协议、持久化、财务口径或投资逻辑。

## 2. 计划

- [x] 2.1 完成 `compose-material3` 官方正文核验（Cards、Text fields、Progress indicators、Color roles）、依赖版本核对（Compose 1.12.1 / Material3 1.12.0-alpha03）与 Hallmark 组件级预检，写入 `proposal.md`、`specs/`、`design.md` 与 `tasks.md`。

## 3. 任务拆分

- [x] 3.1 校验 OpenSpec artifacts 一致性（`openspec validate unify-cash-feedback-and-result-components --strict` 通过；最终 `openspec validate --all --strict` 43/43 通过）。
- [x] 3.2 先写失败测试覆盖新增共享提示逻辑、导入结果摘要指标派生、导入未明结果与恢复提示映射、未知金额状态标记、确认页／合并候选流水行映射与转账编辑连动金额状态（[CashFeedbackAndResultDisplayTest.kt](../../../../compose/shared/src/commonTest/kotlin/com/finance/tracker/CashFeedbackAndResultDisplayTest.kt)），先验证编译／测试红灯，再驱动实现转绿。

## 4. 构建

- [x] 4.1 新增 [ic_info.xml](../../../../compose/shared/src/commonMain/composeResources/drawable/ic_info.xml)、[ic_error.xml](../../../../compose/shared/src/commonMain/composeResources/drawable/ic_error.xml)，在 `FeatureComponents.kt`、`FinanceComponents.kt`、`SessionConnection.kt`、`ActionFailure.kt` 实现 `FinanceNoticeBanner`（`action` 槽局部对齐亮暗容器前景／底色，直接调用标准 Material 3 `TextButton`/`Button`）与 `StateMessageKind` 三态分化，将 `FinanceColorRoles.ledgerStatusText` 移至共享层，升级 `SessionConnectionNotice`、`InlineError` 与 `ActionFailureStatus`（以 `secondaryMessage` 杜绝框套框），将 `WorkspaceScreens.kt` 单字段改名错误迁入 `supportingText`，并标注 4 处 `StateMessageKind.LOADING`（`WorkspaceScreens.kt`、`AdminSystemConfigScreen.kt`、`InvestmentScreens.kt`、`InvestmentEventScreen.kt`）。
- [x] 4.2 升级 F-05 现金账单导入：`CashImportTaskScreen.kt` 接入语义状态提示条、`CashImportResultSummaryCard`（顶部状态图标 + 处理总数 + 等宽右对齐非零计数）、`cashImportRecoveryNotice`/`cashImportUnknownResultBanner` 恢复动作内嵌提示与统一待处理引导；`CashImportPreparation.kt` 与 `CashImportAccountForm.kt` 升级未决账户、错误、重试保存合并提示与自动补币种提示。
- [x] 4.3 升级 F-04 详情、关联、确认页与转账编辑：`CashRecordSummary.kt`、`CashStatementUpdate.kt`、`CashLedgerDisplay.kt` 统一按 `cashRecordAmountUnknown` 接入 `FinanceAmount` 与中性未知金额；`CashCurrentRecordPanel.kt`、`CashRecordStatusBanner` 与 `CashDetailRelations.kt` 统一复用 `FinanceNoticeBanner`（`CashPendingCard` 经用户反馈统一采用 `NoticeTone.WARNING`，与列表／详情待确认警告语义一致）并修复深色 `AssociationChoice`/`SelectedAssociationRows` 与账单原文卡片对比度；`CashIssueTreatment.kt`、`CashImportReviewList.kt` 与 `CashImportPreviewPanel.kt` 4 处流水摘要统一复用紧凑 `CashLedgerRow`／`AssociationRow`（合并候选整行单选高亮，内嵌行与默认“保存后”行去多余分隔线与缩进，分摊金额接入 `FinanceAmount`）；`CashTransferEntryFields.kt` 连动转入金额改为只读 `OutlinedTextField`；清理 `CashReadonlyFields` 与 `CompactCashFields(fieldLabels = true)` 共 6 处死代码。
- [x] 4.4 跨端影响检查：Web、Android、iOS 共用全部 `compose/shared/src/commonMain` 组件、资源图标与语义 `testTag`，无平台特定分叉；已有 E2E 断言（`cash.entry.incoming-linked-amount`、`cash.import.result.retry`、`cash.import.pending-guide`、`cash.import.account-form.required-currencies`、`workspace-management.name`）均在真实 Chromium 中直接通过，无需弱化断言。

## 5. 审查

- [x] 5.1 独立工程与范围 diff 审查（Stage 5a，对照 [产品编码规范 §7](../../../../docs/shared/product-coding-rules.md#7-工程审查时如何使用)）：首轮提出 3 项 major（`read_snapshot_changed` 吞错与 `internalFailure` 误降警告、正常完成／无错码 `UNKNOWN` 与规格对齐、跨处 `amountUnknown` 来源与空串口径一致）与 3 项 minor（内嵌 `AssociationRow` 双分隔线、条件 `StateMessage` 空 `action` 留白、单测边界）；全部修复并经独立复审确认 **0 blocking / 0 major**（复审余 2 处文档措辞小项与 1 处范围外 `LedgerAssistantScreen.kt:649` 条件 `action` 已一并顺手收紧）。
- [x] 5.2 独立代码库防劣化检查（Stage 5b，`$codebase-degradation-review`）：范围判定 `$contract-design-review` 不适用（无库表／DTO／协议变化），调度 `$ui-reuse-review`。首轮提出 1 项 high（移除冗余 `FinanceNoticeAction` 按钮包装层以遵守 `shared/design-system`）、2 项 medium（统一 `projectedLedgerRow`/`importDisplayLedgerRowContent`/`AssociationRow` 及 `CashRecordStatusBanner`/结果页 `pending-guide`）、1 项 medium-low（`ledgerStatusText` 迁入 `FinanceComponents.kt`）、1 项 low（`StateMessage` 共享非错误 `Surface` 及合并 `CashImportAccountForm` 双错误条）；全部修复并经独立复审确认 **PASS（0 阻塞）**。
- [x] 5.3 文字自检、术语核对、`$hallmark audit` 与独立设计复核：首轮在实测暗色截图发现 1 项 critical（深色选中 `AssociationChoice` 金额对比度 2.15:1）与 1 项 major（深色默认填充账单原文 `Card` 内金额对比度 3.96:1）及 3 项 minor（10dp 非 4pt 间距、内嵌行 12dp 缩进、`LedgerAssistantScreen` 空 `action`）；修复并重新截图复审后，最终结论为 **Hallmark audit `0 critical · 0 major · 2 minor`（均非阻塞）、文案与词表核对 PASS（0 禁用词、0 英文泄漏）、独立设计复核 PASS（`critical = 0, major = 0, blocking = 0`）**。实测关键暗色对比度：`AssociationChoice` 选中金额 5.88:1（AA）、账单原文 `surfaceContainerLow` 4.72:1／4.81:1（AA）、深红错误条内按钮 7.24:1（AAA）、深琥珀警告条 8.85:1（AAA）、深蓝信息条 7.19:1（AAA）。

## 6. 测试与 QA

- [x] 6.1 编译与跨端单测证据（基线 `HEAD = 554edb6b2`，执行时间 `2027-01-02`，含 `CashPendingCard` 警告语义调整后全量复跑）：
  - `cd compose && ./gradlew :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 :shared:iosSimulatorArm64Test :webApp:wasmJsBrowserDevelopmentWebpack` → **BUILD SUCCESSFUL**
  - `cd compose && ./gradlew :shared:testAndroidHostTest --continue` → 非集成单测 **973/973 通过，0 失败，0 跳过**（含新增 `CashFeedbackAndResultDisplayTest` 及 `cashPendingNoticeTone() == NoticeTone.WARNING` 断言；27 项 `*IntegrationTest` 因未配置外部 `FT_PAGE_FIXTURES` 夹具失败，与基线一致）
  - `:shared:iosSimulatorArm64Test` → **958/958 通过，0 失败，0 跳过**（Android + iOS 跨端单测合计 **1,931/1,931 通过**）
  - 未运行项：Android／iOS 真机或模拟器交互测试（按 `AGENTS.md` 默认前端验证范围不默认执行，需用户明确要求后补跑）。
- [x] 6.2 真实 Chromium 浏览器验证与离线交互演示（`2027-01-02`，Playwright Chromium，390×844 与 1280×844，亮／暗主题）：
  - 针对临时本地 SQLite `ft-server` + Fresh `productionExecutable` 构建通过 **32/32** 受影响 E2E 用例（`compose-management` 12/12、`compose-online-cash` 4/4、`compose-local-import` 11/11、`compose-core-ui-workflows` 5/5），另通过暗色主题 E2E 复检（`修改手工转账金额一次保存两端`、`在线导入从选择文件返回默认账本后可反复查看待确认`、`新建账户被拒绝时保留已编辑的名称、类型和币种`）；`CashPendingCard` 调整为 `WARNING` 后针对新包复跑受影响 E2E `导入核对提现到账尾号的更正与稍后处理`（1/1 通过，20.8s），零意外控制台／网络错误。
  - 更新并发布最新离线交互演示至 `http://192.168.1.111:5296/w/demo-workspace/`（`app-b1-1798902018`），在 `1280-light`、`1280-dark`、`390-light` 走通导入→预览“金额未知”详情→导入结果→返回账本，零错误，待用户确认本轮截图与演示。
- [x] 6.3 故障恢复与合并候选专项验证（`2027-01-02`）：`CashPendingCard` 改为 `WARNING` 后重新捕获并视觉核查 `merge-candidates`（1280 亮／暗 + 390 亮，黄色警告条 + 已知／未知金额 + 整行单选高亮）、`account-missing-currency`（1280／390）、`import-result-partial_saved` / `import-result-no_changes`（1280／390）、`session-connection`（1280 亮）、`ledger-empty`（1280 亮／暗 + 390 亮）；另保留实时后端 `import-result-no-changes-real`、`receipt-retry`、`changed` 截图证据。执行 `openspec validate --all --strict`（43/43 通过）与 `git diff --check`（无问题）。
  - 残余未截屏抽检项：`StateMessage(LOADING)`、在线断连重连 `SessionConnectionNotice`、`ActionFailureStatus`、`WorkspaceScreens` 改名错误态、`CashImportAccountForm` `retrySave` 合并态、`CashMaintenanceConfirmation`（均已通过代码审查与单测／数学对比度核验，待有需要时补专项截图）。

## 7. 发布

- [x] 7.1 文档收尾与用户决策反思（`2027-01-02`）：
  - **文档核对范围与结果**：同组更新 [docs/shared/design-system/registry.yaml](../../../../docs/shared/design-system/registry.yaml)（登记 `Finance/NoticeBanner` 与 `Finance/StateMessage`）、[docs/feature-map.md](../../../../docs/feature-map.md)、[docs/cash-ledger/feature-map.md](../../../../docs/cash-ledger/feature-map.md)、[docs/import/feature-map.md](../../../../docs/import/feature-map.md)、[docs/shared/feature-map.md](../../../../docs/shared/feature-map.md) 与 [docs/reviews/compose-bare-text.md](../../../../docs/reviews/compose-bare-text.md)（标记第 1 批已完成）；已核对 [DOMAIN_GLOSSARY.md](../../../../DOMAIN_GLOSSARY.md)（已有“待处理事项—警示卡片”术语一致，无新增术语）与 `compose/README.md`（无部署／命令变化，无需改动）；遵循用户要求未改 [docs/shared/ui-design-rules.md](../../../../docs/shared/ui-design-rules.md)。
  - **用户决策反思**：
    1. 本次用户确认了公共反馈三层形态（`FinanceNoticeBanner` 三语义提示条 + `StateMessage` 三态分化 + 单字段 `supportingText`）、导入结果结构化摘要卡、四处交易摘要统一复用紧凑流水行，以及同币种转账编辑连动转入金额改为只读 `OutlinedTextField`。
    2. 演示反馈中用户明确纠正：`CashPendingCard`（疑似重复合并候选、账单变动待处理、成员关联待处理）属于**待人工确认的业务事项**，应使用**警告语义（`WARNING`）**而非错误语义（`ERROR`），后者仅用于请求、校验、权限或系统故障。
    3. 候选规则归属判断：上述“禁止裸 `Text` 充当区域提示／结果摘要”“提示三层分工”“待确认业务事项用 `WARNING` 而非 `ERROR`”具有跨页面复用价值，后续宜沉淀至 [docs/shared/ui-design-rules.md](../../../../docs/shared/ui-design-rules.md)；因用户明确指示“规范沉淀再推进”，本轮保留为待确认候选，不写入通用规范文档。
- [x] 7.2 交付与归档（`2027-01-02`）：用户已确认最新黄色警告条截图与离线交互演示（`app-b1-1798902018`）；已将 `shared/design-system` 与 `cash-ledger/cash-ledger-browser` delta 同步至主规格、归档本变更至 `openspec/changes/archive/2027-01-02-unify-cash-feedback-and-result-components/`、通过 `openspec validate --all --strict` 与 `git diff --check`，并提交推送至当前任务分支 `violent-pony`。
  - **发布与回滚说明**：本变更仅修改 `compose/shared/src/commonMain` 展示层、两枚 24dp 矢量图标与单元测试，无服务端／数据库／协议变更；如需回滚，直接 `git revert` 本次提交即可完整恢复且无数据迁移风险。
