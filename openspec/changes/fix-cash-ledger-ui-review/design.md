# 设计

分级：B。范围是 3 个阻断项加 7 条界面缺陷，集中在演示图、账本分页排序和共享 Compose 页面；不含数据模型、权限或存储结构变化。跨层影响限于 `ft-core` 现金分页排序与月份区间、演示仓库、共享 Compose。验证用现有单元测试加相称构建，Web 代表视口冒烟。

## 演示模式（B1、B2、B4 之外的 M4）

- 恢复命名空间仍要求非空 origin，但演示图不传构建变量：`createCashRecoveryStores` 在演示分支使用常量 `demo://local`。演示存储本来就是进程内存储，命名空间只作隔离键，不涉及服务端身份。
- 演示助手复用 `FinanceTrackerGraph.withAssistant`：演示会话实现 `AssistantSession`，只读写进程内对话，发送后返回一条说明「演示模式不调用模型」的回复，写入动作沿用 `canWrite = false`。这样入口、历史菜单与空状态都走生产页面，不需要演示专用 UI。

## 全屏对话框（B3）

`SecondaryPageFullScreen` 与导入任务的 `Dialog` 都以 `usePlatformDefaultWidth = false` 打开，容器宽 560 dp 居中出现时，容器外仍是透明窗口，壳层抽屉页脚会透出。修复方式是在对话框窗口内先铺一层不透明 `surface` 背景，再放 560 dp 容器；不改变容器测量、标题栏、正文留白与底栏。

## 月份分组与排序（M3）

排序与分组同源：`ft-core` 现金排序键从「发生时间或创建时间 + 标识」改为「是否缺少发生时间 + 时间 + 标识」，缺少发生时间的行整体排前；`Monthly.accumulate` 已按发生时间是否为空累加 `unknown` 区间，排序调整后未知区间自然落在首段，`month_positions` 继续连续覆盖 `[0, total_count)`。演示仓库用同一规则（`occurredAt == null` 优先），共享 `cashProjectionMonthGroups` 的未知桶同样置顶。分组键继续用本地时区（`getLocalDateForInstant`），服务端按请求携带的时区计算月份，两端口径一致。

## 演示数据（M4）

演示账本在 `seedAuditScenarios` 里手工拼 `source_payload`，键名与枚举是内部英文标识。改为只保留业务可读字段（交易对方、金额、摘要、账户名），去掉 `record_subtype = not_applicable`、`source_type = icbc`、`account_id` 之类的机器取值。详情页「账单原文」仍按来源保留，只是演示数据不再伪造这类内部字段。

## 表单校验（M6）

`CashCreationPanel` 同时渲染聚合错误行、`errorCode` 横幅和字段级错误。改为：字段级错误只由字段自身展示；`errorCode` 仅在无法归属到具体字段时显示；空金额与格式错误分成两条文案（`cash_create_amount_required` / `cash_create_invalid_amount`）。`CashEntryEditor` 的空备注与转账错误保持现状。

## 按钮与强调色（M7）

沿用 `FinanceTheme` 的 `Shapes` 与 `colorScheme`，删除调用点的形状与颜色覆写：登录/注册页去掉局部 `MaterialTheme(shapes = …)` 与 `RoundedCornerShape(8.dp)`；悬浮按钮统一用 `FloatingActionButton` 默认形状；「添加文件」在选中与未选中时都用 `FilledTonalButton`；分段控件选中态用 `secondaryContainer`。

## 管理页与成员区（M10、M12、M13）

- M10：删除顶栏右侧文字「返回」，保留左侧导航图标与系统返回；`DestinationState` 的 `canNavigateBack` / `onNavigateBack` 随之移除。
- M12：账号弹层标题用 `onSurface`，副标题用 `onSurfaceVariant`；「退出登录」改为错误色 `TextButton` 并加确认对话框；弹层统一 28 dp 圆角。
- M13：成员行改为等高列表项，左侧首字母头像 + 邮箱，右侧权限下拉；「移除」作为独立动作行，与说明文字间留 8 dp，使用错误色 `TextButton`。
