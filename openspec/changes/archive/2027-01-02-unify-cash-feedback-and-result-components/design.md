## Context

本变更对应全量复用度评审（[compose-bare-text.md](../../../../docs/reviews/compose-bare-text.md)）的第 1 批高优先级改造（52 处非投资裸 `Text` + 6 处死代码清理），按 B 类跨端共享展示变更在 `compose/shared/src/commonMain` 统一落地，Web、Android 和 iOS 共享实现与语义。不涉及后端协议、数据库持久化、Git token 或投资业务逻辑改动。

### Material 3 与 Hallmark 设计门禁记录

- **依赖核对**（`compose/gradle/libs.versions.toml`）：`composeMultiplatform = "1.12.1"`、`org.jetbrains.compose.material3:material3:1.12.0-alpha03`。本次仅使用 `commonMain` 稳定 API（`Surface`、`OutlinedTextField`、`CircularProgressIndicator`、`HorizontalDivider`、`Icon`、`Text`、`TextButton`、`Button`），不新增依赖或实验 API。
- **官方 Material 3 页面正文核验**（真实 Chromium 加载正文阅读）：
  - **Cards – Material Design 3**（Overview & Specs）：采用 filled／outlined 卡片变体、`surfaceContainerLow` 容器与内容驱动高度，避免卡片套卡片；用于导入结果摘要卡与空状态容器。
  - **Text fields – Material Design 3**（Overview & Specs）：单字段错误置于 `OutlinedTextField.supportingText`；只读输入保留标签与支持说明，用于工作区改名校验与同币种转账编辑连动转入金额。
  - **Progress indicators – Material Design 3**（Overview & Specs）：不定加载态统一使用 `CircularProgressIndicator`（`Primary` 活动指示 + `Secondary container` 轨道），用于 `StateMessage` 加载变体。
  - **Color roles - Material Design 3**：每个语义容器明确配对容器色与前景色（`errorContainer`/`onErrorContainer`、`secondaryContainer`/`onSecondaryContainer`、`warningSurface`/`ledgerStatusText`、`surfaceContainerLow`/`onSurfaceVariant`），确保亮暗主题均满足可访问对比度。
- **Hallmark 预检与组件级设计方向**：
  - `Pre-flight`：保留既有 `FinanceTheme`（Cobalt 亮暗配色、圆角 token、字体栈）和 `GeneratedTokens` 间距体系，不引入独立配色或字体。
  - `Component-scope`（跳过页面级 macrostructure／nav／footer）：收敛共享提示条、结果摘要卡、流水摘要复用与金额展示，遵守对比度规则（任意设底色的 `Surface` 必须同时设匹配 `contentColor`，内嵌 `TextButton` 继承容器 `LocalContentColor` 而非默认蓝色，避免深色红底出现低对比蓝字）与无布局跳动原则。
  - `/* Hallmark · pre-emit critique: P5 H5 E5 S5 R5 V4 */`

## Goals / Non-Goals

**Goals:**
- 收敛公共提示与状态底层：新增轻量的 `FinanceNoticeBanner`（`NoticeTone.INFO` / `WARNING` / `ERROR`），升级 `SessionConnectionNotice`、`StateMessage`、`InlineError` 与 `CashPendingCard`，杜绝框套框和裸文本任务错误。
- 新增 `ic_info.xml` 与 `ic_error.xml`（24dp，与现有 `ic_notice.xml` 保持一致 2dp 描边字重），使信息、警告、错误、完成在单色／色觉异常下也能凭图形区分。
- 导入结果页升级为语义状态提示条 + `CashImportResultSummaryCard`（标题含总笔数，等宽右对齐非零分项计数）+ 带内嵌重试动作的恢复提示条。
- 详情顶部金额（`CashRecordSummary`）与分摊金额统一接入 `FinanceAmount`，显式区分 `amountUnknown` 并以 `onSurfaceVariant` 中性展示。
- 修改确认页“当前信息／保存后”、疑似重复合并候选与多成员账单原文头部全部复用紧凑 `CashLedgerRow`／`AssociationRow`；合并候选采用整行单选高亮（复用 `AssociationChoice` 交互样式）。
- 同币种转账编辑连动转入金额改为只读 `OutlinedTextField`，与新建转账一致；清理 `CashReadonlyFields` 与 `CompactCashFields(fieldLabels = true)` 共 6 处死代码。

**Non-Goals:**
- 不在本次变更处理评审清单中的“随后”批次（77 处）与投资模块观察项（11 处）。
- 不新增 Git token、不改后端 API 或存储层、不修改 `docs/shared/ui-design-rules.md`。

## Decisions

1. **三层提示架构，不造万能组件与按钮包装层**：
   - `FinanceNoticeBanner(message, tone, modifier, title, secondaryMessage, compact, liveRegion, action)` 仅承担区域与任务级提示／错误／连接状态；通过 `NoticeTone` 枚举映射现有主题色与图标；在 `action` 槽局部覆盖 `MaterialTheme(colorScheme = scheme.copy(primary = content, onPrimary = container))`，调用方直接使用标准 Material 3 `TextButton`/`Button`（遵守 `shared/design-system` 禁止按钮包装层约定），同时保证亮暗 `errorContainer`/`warningSurface`/`secondaryContainer` 上按钮文字均达 ≥ 4.5:1 对比度。
   - `secondaryMessage` 承接 `ActionFailureStatus` 的 `refreshError`、`SessionConnectionNotice` 的 `connection.error` 与 `CashImportAccountForm` 重试保存时的附加错误，杜绝在状态容器内再套一层 `InlineError` 框或堆叠双红框。
   - `CashRecordStatusBanner`、`CashPendingCard`（疑似重复合并候选、账单变动、成员待处理事项等待确认业务提醒）与 `CashImportTaskResult` 待处理引导均统一委托 `FinanceNoticeBanner(tone = WARNING)`，将真正的请求／校验／系统错误保留给 `NoticeTone.ERROR`；将 `FinanceColorRoles.ledgerStatusText` 移至共享层 `FinanceComponents.kt`。
   - `StateMessage` 新增 `kind: StateMessageKind? = null`（按 `resolveStateMessageKind` 兼容既有 `isError` 并支持 `EMPTY` / `ERROR` / `LOADING`），明确将 4 处加载态调用（管理页、系统配置、投资持仓、投资流水）切到 `StateMessageKind.LOADING`。
   - `InlineError` 升级为紧凑的 `FinanceNoticeBanner(tone = ERROR, compact = true, liveRegion = true)`；工作区改名单字段错误 [WorkspaceScreens.kt:341](../../../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/WorkspaceScreens.kt#L341) 迁入 `OutlinedTextField.supportingText`，不再使用区域错误条。
2. **结果展示优先复用，只新增 `CashImportResultSummaryCard`**：
   - `CashImportResultSummaryCard` 使用 `Surface(color = surfaceContainerLow, border = BorderStroke(1.dp, outlineVariant), shape = medium)`，顶部展示处理总数与图标，下方以 `HorizontalDivider` 分隔非零分项行（含 `created_posted` 保底行），数字采用 `titleMedium.withTabularNumbers()` 右对齐。
   - `CashRecordSummary` 新增 `amountUnknown: Boolean = false`，已知金额委托 `FinanceAmount`（复用 `financeAmountColor` 与等宽数字），未知金额显示中性 `onSurfaceVariant`；`CashImportPreviewPanel`、`CashCurrentRecordSummary` 与 `CashStatementSummary` 统一以 `cashRecordAmountUnknown(amount)` 显式传入。
   - 提取共享 `importDisplayLedgerRow` / 复用 `AssociationRow` 与 `CashLedgerRow` 替换 `CashAffectedRecordSummary`、`CashMaintenanceConfirmation` 默认结果、`CashIssueTreatment` 合并候选与 `CashImportMemberSummary` 四套手写摘要；多成员分摊保留 `CashSourcePatchValue("components", ...)`，其已知金额改用 `FinanceAmount`。
   - 疑似重复合并候选复用 `AssociationChoice` 整行单选高亮（保留 `cash.issue.target-${candidate.transactionId}` 语义标记），与关联建议多选体验一致。
   - `CashTransferEntryFields` 在同币种（`outgoing["currency"] == incoming["currency"]`）时在转入侧通过 `CashMoneyFields` 渲染只读 `OutlinedTextField`（保留 `cash.entry.incoming-linked-amount` 标签语义，复用 `cash_to_amount` 与 `cash_linked_same_amount` 文案），与新建转账表单保持一致。
3. **跨端影响检查**：
   - Web、Android、iOS 共用 `compose/shared/src/commonMain` 全部组件、资源图标、语义 `testTag` 与状态合同，三端呈现一致；无平台特定分支或差异登记新增。

## Risks / Trade-offs

- **测试语义标记兼容性**：`CashTransferEntryFields` 的 `cash.entry.incoming-linked-amount` 从 `Text` 切换为只读 `OutlinedTextField` 后，Web Playwright 测试通过 `toContainText` 或输入框值读取时需同步核对 DOM 语义，避免破坏已有回归。
- **暗色主题下按钮对比度**：`errorContainer` 在暗色主题为深红 `#93000A`，若内部 `TextButton` 使用默认主蓝色会导致不可读；通过 `FinanceNoticeBanner` 在 `action` 槽局部对齐 `primary`/`onPrimary` 到当前容器前景／底色（例如 `onErrorContainer` `#FFDAD6`）规避，直接调用标准 Material 3 按钮即可满足对比度，并在暗色截图复查确认。
- **共享组件波及范围**：升级 `StateMessage` 与 `InlineError` 会同步改善 F-03／F-07／F-10／F-11／F-12 与投资页（仅加载态与错误容器样式）；不改变投资业务数据与精度逻辑，并验证全量共享单测通过。
- **回滚策略**：纯前端共享展示提交，无数据迁移或接口变动，可整笔回退。
