# 共享规则与工程证据

实例级系统配置由 `/admin` 承载：一级分类「账本助手」，二级分类「连接」与「高级」；非紧凑屏复用工作区管理的分组骨架，右侧目录按这两个二级分类跳转。仅 `FT_ADMIN_USER_IDS` 列出的用户可读写，入口在 Web 端侧边导航里只对系统管理员显示，非管理员打开该地址直接回到主页面、接口得到 403；它复用现有会话，与工作区角色正交，同一实例只有一套配置生效。凭据加密落库，加密密钥来自 `FT_CONFIG_SECRET`，缺失时服务照常启动而密钥字段只读。逐字段回写、协议可选 OpenAI／Anthropic／Gemini，行为合同见 [系统配置规格](../../openspec/specs/shared/system-configuration/spec.md)。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

本模块没有独立页面。账本记录、时间、跨端展示、设计系统和演示模式由各页面共同使用，见[共享规则规格](../../openspec/specs/shared/README.md)。

Compose Web、Android、iOS 共用 Kotlin 请求和展示逻辑，[账本 CLI](../../compose/README.md#账本-cli) 使用 Rust。三端启动时用已保存的令牌请求会话，直接显示结果。请求发不出去时提示“网络异常”，不额外检查网络状态。

收支页向 Rust 请求目录、分页、流水详情和账单原文。记账表单支持创建账户并重新读取所选账户。三端共用账户修改、删除与批量补齐币种请求，按操作键恢复。正式[现金导入入口](../import/feature-map.md)按会话绑定文件、预览和确认，按收据统计本次待确认数量，完成后返回默认账本。演示使用合成数据。演示中手动关联同笔支付或接受单条建议后，预览与保存使用相同的时间和金额，两份账单各自保留原始时间。三端不保存全量账本，未完成的验收见[客户端任务](../../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。

## 工程与导航入口

Web [按需加载后台线程](../../compose/shared/src/wasmJsMain/kotlin/com/finance/tracker/data/CashComputeWorker.wasmJs.kt)，用于封装请求和投资展示。账单解析、匹配与汇总由 Rust 完成。

Compose Web、Android、iOS 共用 `compose/shared/src/commonMain`，工程入口分别为：

- [Web 工程](../../compose/webApp) 与 [构建配置](../../compose/webApp/build.gradle.kts)
- [Android](../../compose/androidApp/src/main/kotlin/com/finance/tracker/MainActivity.kt)
- [iOS](../../compose/iosApp/iosApp/ContentView.swift)

页面路由和主要导航由 [路由解析](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/AppRouting.kt)、[主导航](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppNavigation.kt) 与 [页面分派](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppShell.kt) 决定。页面代码入口见各模块的实现证据，Web QA 位于 [浏览器测试目录](../../qa/web/tests)。

Web 初始 HTML 在应用脚本与 Wasm 加载期间显示居中应用 Logo 的呼吸动画，跟随浅深主题；系统启用减少动态效果时静止显示。Compose 首帧绘制后撤下启动层，交给现有字体、会话及业务加载态，不显示进度条或百分比。随包中文字体加载完成后，当前页面直接更新字体，保留已有输入和焦点。生僻字按需加载本站的回退字体。

Wasm 启动前检测实际运行能力，缺少 WebAssembly、GC 或当前需要的异常处理时，显示升级提示、四种主流浏览器的最低版本及 iPhone/iPad 系统说明，不继续请求应用包；不按品牌或 User-Agent 拦截，也不把普通网络失败说成浏览器过旧。版本参考见 [官方兼容说明](https://kotlinlang.org/docs/wasm-configuration.html#browser-versions)。

实现见 [初始页面](../../compose/webApp/src/webMain/resources/index.html)、[启动样式](../../compose/webApp/src/webMain/resources/styles.css)、[Wasm 能力检测](../../compose/webApp/src/wasmJsMain/resources/startup.js) 和 [Web 共用入口](../../compose/webApp/src/webMain/kotlin/com/finance/tracker/WebApp.kt)；[JS 开发目标](../../compose/webApp/src/jsMain/resources/startup.js)不额外要求 GC。Android、iOS 不经过此 HTML 层，保持原生启动路径。浏览器回归见 [初始加载及缺失特性](../../qa/web/tests/compose-startup.node-test.mjs) 与 [实际分发启动](../../qa/web/tests/compose-startup.e2e.ts)。

Wasm Web 启动与认证请求具备本地部署诊断，[Rust 服务端](../../rust/crates/ft-server/src/diagnostics.rs)返回请求 ID，用同一编号关联访问日志和响应前的异常。配置后，API 与 Wasm Web 可将脱敏错误上报给 Sentry。页面覆盖见[功能地图总览](../feature-map.md)，排查步骤见 [Compose 部署说明](../../compose/README.md#部署后排查)。

## 跨页面呈现

F-01／F-02／未登录 F-06 共用登录式响应布局与居中卡片；已登录 F-06 保留 Scaffold 标题。F-03 至 F-10 的应用内任务由共享 `DestinationScaffold` 承载，F-05 使用全屏对话框与独立标题／关闭入口，其余任务使用应用顶栏标题。入口一致性见 [入口呈现](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation)。

桌面侧栏默认显示图标，鼠标进入展开、离开收回；鼠标点击导航产生的焦点不阻止收回，展开时可立即点击收起。键盘焦点可展开侧栏。头像悬停打开账号面板且停留时保持稳定，Enter／Space 可打开，Escape 关闭并把焦点返回头像。工作区切换、管理和退出位于侧栏底部，证据见 [侧栏折叠](../../openspec/changes/archive/2026-10-13-navigation-rail-collapse/tasks.md) 和 [账号面板](../../openspec/changes/archive/2026-10-13-account-menu-hover-stability/tasks.md)。

全局 `FinanceTheme` 将现有 token 映射到 `surfaceContainer*`，影响各 Compose 平台的 Material 3 默认容器色。按钮和文本输入直接使用 Material 3，保留 `FinanceDataTable`、`FinanceAmount`、`FinanceNoticeBanner` 与 `StateMessage` 展示辅助函数，见 [组件 Registry](design-system/registry.yaml) 与 [UI 设计规范](ui-design-rules.md)。跨页持续提示、连接横幅、任务错误、加载态与空状态统一按语义容器和图标区分呈现，恢复按钮内嵌于同一提示容器且不产生嵌套提示框；单字段校验归位到 `OutlinedTextField.supportingText`。具体视觉尺寸与实现细节集中于设计规范和各模块链接的实现记录。

## 跨端合同与验收边界

[会话仓库](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/SessionCacheRepository.kt)使用发起操作时的凭据。迟到的认证失败或退出结果不得清除后续登录。切换工作区后只读取当前工作区的记录。

Web、Android 和 iOS 按需打开[记账恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/SqlCashCreationJournal.kt)，按服务地址、账号、工作区和令牌摘要隔离。操作结果不确定时，重新打开表单后用原操作键查询收据。单个令牌失效只清理相应记录，最后一个会话清空后删除该范围的库和密钥。整个账号退出或工作区撤权时清除对应范围。

[本地存储](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionStorage.kt)还保存[助手对话和附件](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerAssistantConversations.kt)。[会话恢复](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionRestoration.kt)先向服务端验证身份与工作区权限，本地记录不能用来离线登录或查账。

Web 通过[自动解锁密钥仓储](../../compose/webApp/src/webMain/resources/ledger-key-vault.mjs)包装数据库密钥，由[加密 OPFS Worker](../../compose/webApp/src/webMain/resources/ledger-storage/worker.js)读写加密文件。[Web 存储工厂](../../compose/shared/src/webMain/kotlin/com/finance/tracker/data/WebLedgerFactCache.kt)按范围打开数据库。网站需要跨源隔离响应头，构建产物根目录包含 `_headers`。

iOS 使用[底层加密驱动](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleEncryptedSqlDriver.kt)和[Keychain 仓储](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerKeyVault.kt)。[范围文件租约](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerStorageLease.kt)保护同一范围的并发访问，见[Apple 存储工厂](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerFactCache.kt)。

Android 通过[密钥仓储](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerKeyVault.kt)调用系统 Keystore。[范围文件租约](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerStorageLease.kt)保护同一范围的并发访问，见[底层加密驱动](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidEncryptedSqlDriver.kt)和[Android 存储工厂](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerFactCache.kt)。

Web、Android 和 iOS 共用行为、文案、状态、语义和业务结果。导航、文件选择器及窗口呈现可以不同，差异和共同不变量以 [跨端展示规格](../../openspec/specs/shared/cross-platform-presentation/spec.md) 与各业务主规格为准。共享实现覆盖要求真实 Compose 入口及对应 API 流程；仅有后端接口、文案、原型、规格或不可达导航均不算实现。共享代码不代表每个 target 的设备 QA 已覆盖。

## Web 已知缺陷与历史验证

当前 Compose Web `1.12.1` 关闭详情弹层后无障碍树不恢复，关联 [CMP-10623](https://youtrack.jetbrains.com/issue/CMP-10623)。草稿保存按钮、公共备注空值决策的单选项与确认按钮，通过有限平台适配导出实际禁用和选中状态；适配复用 Material 控件状态，不改变原生控件或业务提交。其余控件未做全面语义修复，Web 返回与整体无障碍 QA 仍保留未通过状态，Native 设备体验另行验证。账本搜索框移到筛选控件时，Web 焦点桥在临时输入框销毁后保留 Canvas 接收后续键盘事件；不改变 Compose 当前逻辑焦点。当前修复与验证范围见 [浏览器回归任务](../../openspec/changes/archive/2026-11-05-fix-web-regression-gates/tasks.md)。

浏览器用例见[登录与访问](../../qa/web/tests/compose-access.e2e.ts)、[核心流程](../../qa/web/tests/compose-core-ui-workflows.e2e.ts)、[在线环境](../../qa/web/tests/compose-live-demo.e2e.ts)和[语言设置](../../qa/web/tests/compose-locale.e2e.ts)。

历史浏览器结果不能替代各模块当前记录的待验收范围，也不能据此认定代码已部署。

当前服务端使用 Rust。连接池由 [ft-store](../../rust/crates/ft-store/src/lib.rs) 创建。旧版 [Kotlin 后端迁移证据](kotlin-backend-migration.md) 不代表 Rust 已验证 PostgreSQL 的全部连接参数。

Rust 启动时初始化空库并检查已有库版本。[启动迁移](../../rust/crates/ft-store/src/migrate.rs)仅在 Render 的 PostgreSQL 上升级已登记的 Rust 版本。[双库启动测试](../../rust/scripts/gate/test_startup.py)覆盖并发启动、失败回滚与版本拒绝。首次切换使用独立空库，线上切换和真实 R2 联调仍待执行，见 [Render 部署](../../compose/README.md#render-部署)。
