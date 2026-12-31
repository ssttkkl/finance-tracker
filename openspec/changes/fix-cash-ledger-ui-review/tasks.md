## 1. 思考

- [x] 依据用户对走查报告的逐条决定确定范围：修 B1、B2、B3、M3、M4（仅演示数据）、M6、M7、M10、M12（不含双层导航）、M13；不改 M1、M2、M5、M8、M9、M11、M14–M18。分级 B：3 个阻断项加 7 条界面缺陷，跨共享 Compose、演示仓库与 `ft-core` 分页排序，无数据模型、权限或存储结构变化。
- [x] 阅读 `cash-ledger/cash-ledger-browser`（月份汇总、月份区间与本地时区展示要求）、`shared/compose-demo-mode`、`shared/design-system`、`workspace/workspace-management` 与 UI 设计规范 §1–§3。

## 2. 计划

- [x] 演示恢复存储使用合成 origin；演示图装配 `DemoAssistantSession`。
- [x] 全屏对话框使用 `DialogProperties(decorFitsSystemWindows = false)` 铺到系统栏之后。
- [x] 排序与月份区间：`ft-core` 以「缺少发生时间」为最高排序位，未知月份区间落在首段；演示仓库与共享分组函数同规则。
- [x] 演示账单元数据改中文列名；校验只保留字段级反馈；按钮形状与强调色回到 Material 3 默认与现有 token。

## 3. 任务拆分

- [x] 失败回归先行：`cash_pages`（Rust 未知日期置顶与首段区间）、`CashLedgerDisplayTest`（未知分组置顶、分组键与行内日期同源）、`ComposeDemoModeTest`（空 origin 构建恢复存储、未知日期首段）、`DemoCashAuditScenariosTest`（演示原文不含 snake_case 与内部枚举）。

## 4. 构建

- [x] `compose/shared/src/commonMain`：`FinanceTrackerGraph`（合成 origin、演示助手接线）、`DemoAssistantSession`、`DemoRepositories`（排序）、`DemoCashAuditScenarios`（原文列名）、`CashLedgerDisplay`（未知分组置顶）、`CashCreationPanel`/`CashFormValidation`/`CashFieldErrors`（单一反馈位置与缺项文案）、`AppShell`/`WorkspaceScreens`/`FinanceComponents`（成员区、账号弹层、删除右上角返回）、`CashImportPreparation`（添加文件按钮）、`AccessScreens`（主按钮形状）、`FinanceTheme`（secondary 与强调色同族）。
- [x] `rust/crates/ft-core/src/cash/page.rs`：排序键加入缺时标记与规则版本 `cash-rules-v2`；`ft-server` 视图传入标记。

## 5. 审查

- [x] 范围 diff 复核：改动仅覆盖用户确认的范围；`git diff --check` 通过。未改动投资、导入契约与权限逻辑。
- [x] 未执行 `$codebase-degradation-review`／`$ui-reuse-review`（当前运行时未提供该技能）。人工替代检查：成员区复用新增共享 `MemberAvatar`，未引入页面级重复组件；提交与反馈位置符合 UI 规范 §2.4–§2.5。

## 6. 测试与 QA

- [x] `FT_COMPOSE_DEMO_MODE=false FT_API_ORIGIN= ./compose/gradlew -p compose :shared:testAndroidHostTest`：946 项通过；27 项 `Kotlin*IntegrationTest` 因缺少 `FT_PAGE_FIXTURES`（本机未导出 Rust 响应夹具）失败，与本变更无关，未计入通过。
- [x] `cargo test -p ft-core --test cash_pages`：4 项通过（含新增未知日期用例）。
- [x] 演示包 `FT_COMPOSE_DEMO_MODE=true ./gradlew :androidApp:assembleDebug`（不设 `FT_API_ORIGIN`）：构建成功。
- [x] 平板 Pixel Tablet（2560×1600，zh-CN）：空 origin 演示包启动不再崩溃（B1）；展开导航出现「账本助手 / 新对话」（B2）；导入对话框在系统栏区域不再透出导航抽屉页脚（B3）；账本首段为「未提供时间」分组（M3）；管理页成员行显示头像、邮箱、角色，移除为独立动作行（M13）；管理页右上角无文字返回（M10）。
- [x] 平板临时切到 1080×2400 @420dpi 复核紧凑布局：账号弹层 28 dp 圆角、当前工作区标题不过灰、「退出登录」为错误色且二次确认（M12）；登录主按钮为默认药丸（M7）。
- [x] 平板记一笔空金额保存：仅字段下方显示「请输入金额。」，无顶部横幅与聚合错误行（M6）。
- [x] 截图：`qa/local-evidence/android-ui-audit/fix-round/`（Git 忽略）。
- [x] 未执行 iOS 模拟器测试与 Web 浏览器冒烟：本轮 UI 改动集中在共享 Compose 与 Android 对话框属性，Web 端 `decorFitsSystemWindows` 无影响；残余风险为 Web 上月份分组与字段反馈未实机复跑。

## 7. 发布

- [x] README 的演示命令（不设置 `FT_API_ORIGIN`）与现状一致，无需改文案；`compose/README.md` 已说明空 origin 演示。
- [x] 功能地图与词表无需变更：未新增页面、字段或业务术语。
- [x] 用户决策反思：本轮确认「未提供时间置顶」与「校验只在字段下方」两条产品口径，已写入 delta 规格；「按钮遵循 Material 3 标准而非逐页统一形状」记录在 design.md。
- [x] 未归档 change：后续需按仓库流程完成归档与主规格同步。
