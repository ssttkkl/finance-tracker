## Why

全量复用度评审（[compose-bare-text.md](../../../../docs/reviews/compose-bare-text.md)）发现 Compose 生产界面存在 129 处非投资裸 `Text` 滥用与 6 处死代码，集中分布在公共提示底层、现金账单导入（F-05）和收支详情与记账（F-04）。提示与状态分散在 7 套互不统一的写法中，同一确认页的交易金额和流水摘要存在多套手写实现，且详情“金额未知”被误染为主色，影响财务信息的可扫描性与可信度。

## What Changes

本变更按 B 类跨端共享展示变更落地第 1 批核心改造（52 处裸 `Text` 改造 + 6 处死代码清理），不改业务规则、服务端接口、存储或投资业务逻辑：

- **公共提示与状态底层收敛**：新增轻量的共享语义提示条（区分信息、警告、错误与对应图标，内嵌恢复动作）；升级 `SessionConnectionNotice` 为统一横幅；升级 `StateMessage` 显式区分错误、空状态和加载态；将 `InlineError` 独立调用升级为语义错误提示（嵌套在状态容器内时保持次级正文，避免框套框），并将工作区改名 `nameError` 归位到输入框 `supportingText`；新增 2 个标准 Material 24dp 图标（`ic_info`、`ic_error`），全部消费既有 `FinanceTheme` 亮暗语义色，不修改 Git token。
- **F-05 现金账单导入结果与提示统一**：导入结果页在正常入账时以结构化结果摘要卡顶部完成图标与处理总数呈现，并右对齐等宽展示非零分项计数；无新增、待处理引导、部分保存、失败与结果未明使用语义状态提示条，下方异常与重读提示及恢复动作收进同一状态区；导入权限／步骤错误、预览失效和账户未决／自动增补币种提示统一采用提示样式。
- **F-04 收支详情、关联与记账展示统一**：收支详情保存／重读与关联异常、失效状态使用同一提示容器并就近承接恢复动作；确认页“当前信息／保存后”、疑似重复合并候选和多成员账单原文头部统一复用紧凑流水行（合并候选采用整行单选高亮，多成员分摊保留分摊明细行）；详情摘要与分摊金额统一接入 `FinanceAmount` 并修复“金额未知”误染主色缺陷；同币种转账编辑连动转入金额改为只读输入框，与新建转账对齐。
- **清理无调用死代码**：移除生产代码 0 调用方的 `CashReadonlyFields`（2 处）和 `CompactCashFields(fieldLabels = true)` 分支（4 处）。

### Non-Goals

- 不包含全量评审中“随后”批次的其余 77 处（文件与预览次级提示、4 处字段对照统一、处理明细与诊断容器、认证／工作区／邀请／分类／助手／系统配置其余项），留待后续独立 change 推进。
- 不修改投资持仓与投资流水业务展示（遵守临时开发优先级，仅保证共享 `StateMessage`／`InlineError` 兼容不受破坏）。
- 不修改通用规范文档（`docs/shared/ui-design-rules.md` 规范沉淀由用户安排后续推进），不修改后端接口、数据库或 Git token 文件。

## Capabilities

### New Capabilities

### Modified Capabilities

- `shared/design-system`: 约定跨端共享语义提示条、`StateMessage` 三态分化及避免嵌套错误容器的呈现要求。
- `cash-ledger/cash-ledger-browser`: 明确导入结果摘要卡与恢复提示、详情与关联异常状态呈现、确认页流水摘要复用、未知金额中性呈现及同币种转账编辑只读连动金额的验收行为。

## Impact

- 受影响代码：`compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/`（`FeatureComponents.kt`、`SessionConnection.kt`、`ActionFailure.kt`、`CashRecordSummary.kt`、`CashImportTaskScreen.kt`、`CashImportPreparation.kt`、`CashImportAccountForm.kt`、`CashImportPreviewPanel.kt`、`CashCurrentRecordPanel.kt`、`CashDetailRelations.kt`、`CashIssueTreatment.kt`、`CashTransferEntryFields.kt`、`CashLedgerScreen.kt`、`WorkspaceScreens.kt`、`AdminSystemConfigScreen.kt` 等）、`compose/shared/src/commonMain/composeResources/drawable/`（新增 `ic_info.xml`、`ic_error.xml`）、受影响 Compose 单测与 Web Playwright 回归及功能地图。
- 兼容与回滚：纯 Compose 客户端共享呈现改造，无协议、数据或迁移变化；可按本次客户端提交直接回退，不影响已入账流水与会话数据。
