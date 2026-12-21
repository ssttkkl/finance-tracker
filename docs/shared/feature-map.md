# 共享规则与工程证据

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

本模块没有独立页面。账本记录、时间、跨端展示、设计系统和演示模式由各页面共同使用，见[共享规则规格](../../openspec/specs/shared/README.md)。

Compose Web、Android、iOS 共用 Kotlin 请求和展示逻辑，[账本 CLI](../../compose/README.md#账本-cli) 使用 Rust。三端启动时用已保存的令牌请求会话，直接显示结果。请求发不出去时提示“网络异常”，不额外检查网络状态。

收支页向 Rust 请求目录、分页、流水详情和账单原文。记账表单支持创建账户并重新读取所选账户。三端共用账户修改、删除与批量补齐币种请求，按操作键恢复。正式[现金导入入口](../import/feature-map.md)按会话绑定文件、预览和确认，按收据查看本次待处理收支。演示使用合成数据。旧端侧引擎和加密存储仍有代码或调用方，未完成迁移的范围见[客户端任务](../../openspec/changes/compose-online-client/tasks.md)。

## 工程与导航入口

Web 启动不预加载账单计算 Worker。旧本地调用通过[动态导入](../../compose/shared/src/wasmJsMain/kotlin/com/finance/tracker/data/CashComputeWorker.wasmJs.kt)按需加载。

Compose Web、Android、iOS 共用 `compose/shared/src/commonMain`，工程入口分别为：

- [Web 工程](../../compose/webApp) 与 [构建配置](../../compose/webApp/build.gradle.kts)
- [Android](../../compose/androidApp/src/main/kotlin/com/finance/tracker/MainActivity.kt)
- [iOS](../../compose/iosApp/iosApp/ContentView.swift)

页面路由和主要导航由 [路由解析](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/AppRouting.kt)、[主导航](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppNavigation.kt) 与 [页面分派](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppShell.kt) 决定。页面代码入口见各模块的实现证据，Web QA 位于 [浏览器测试目录](../../compose/qa/web/tests)。

Web 初始 HTML 在应用脚本与 Wasm 加载期间显示居中应用 Logo 的呼吸动画，跟随浅深主题；系统启用减少动态效果时静止显示。Compose 首帧绘制后撤下启动层，交给现有字体、会话及业务加载态，不显示进度条或百分比。Wasm 启动前检测实际运行能力，缺少 WebAssembly、GC 或当前需要的异常处理时，显示升级提示、四种主流浏览器的最低版本及 iPhone/iPad 系统说明，不继续请求应用包；不按品牌或 User-Agent 拦截，也不把普通网络失败说成浏览器过旧。版本参考见 [官方兼容说明](https://kotlinlang.org/docs/wasm-configuration.html#browser-versions)。

实现见 [初始页面](../../compose/webApp/src/webMain/resources/index.html)、[启动样式](../../compose/webApp/src/webMain/resources/styles.css)、[Wasm 能力检测](../../compose/webApp/src/wasmJsMain/resources/startup.js) 和 [Web 共用入口](../../compose/webApp/src/webMain/kotlin/com/finance/tracker/WebApp.kt)；[JS 开发目标](../../compose/webApp/src/jsMain/resources/startup.js)不额外要求 GC。Android、iOS 不经过此 HTML 层，保持原生启动路径。浏览器回归见 [初始加载及缺失特性](../../compose/qa/web/tests/compose-startup.node-test.mjs) 与 [实际分发启动](../../compose/qa/web/tests/compose-startup.e2e.ts)。

Wasm Web 启动与认证请求具备本地部署诊断，[Rust 服务端](../../compose/rust/crates/ft-server/src/diagnostics.rs)返回请求 ID，用同一编号关联访问日志和响应前的异常。配置后，API 与 Wasm Web 可将脱敏错误上报给 Sentry。页面覆盖见[功能地图总览](../feature-map.md)，排查步骤见 [Compose 部署说明](../../compose/README.md#部署后排查)。

## 跨页面呈现

F-01／F-02／未登录 F-06 共用登录式响应布局与居中卡片；已登录 F-06 保留 Scaffold 标题。F-03 至 F-10 的应用内任务由共享 `DestinationScaffold` 承载，F-05 使用全屏对话框与独立标题／关闭入口，其余任务使用应用顶栏标题。入口一致性见 [入口呈现](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation)。

桌面侧栏默认显示图标，鼠标进入展开、离开收回；鼠标点击导航产生的焦点不阻止收回，展开时可立即点击收起。键盘焦点可展开侧栏。头像悬停打开账号面板且停留时保持稳定，Enter／Space 可打开，Escape 关闭并把焦点返回头像。工作区切换、管理和退出位于侧栏底部，证据见 [侧栏折叠](../../openspec/changes/archive/2026-10-13-navigation-rail-collapse/tasks.md) 和 [账号面板](../../openspec/changes/archive/2026-10-13-account-menu-hover-stability/tasks.md)。

全局 `FinanceTheme` 将现有 token 映射到 `surfaceContainer*`，影响各 Compose 平台的 Material 3 默认容器色。按钮和文本输入直接使用 Material 3，保留 `FinanceDataTable`／`Amount` 展示辅助函数，见 [组件 Registry](design-system/registry.yaml) 与 [UI 设计规范](ui-design-rules.md)。具体视觉尺寸与实现细节集中于设计规范和各模块链接的实现记录。

## 跨端合同与验收边界

共享 HTTP 客户端已为凭据读写及条件删除提供同实例互斥，迟到的 401／退出不能清除后续登录；退出清理覆盖取消及双异常。会话重试及范围 source 支持捕获后固定原令牌／地址，认证、版本和整包可共用同一快照。该保护尚未与采集期代次、应用缓存生命周期、多个客户端或标签页组合。

Web、Android 和 iOS 按需打开[记账恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/SqlCashCreationJournal.kt)，按服务地址、账号、工作区和令牌摘要隔离。操作结果不确定时，重新打开表单后用原操作键查询收据。单个令牌失效只清理相应记录，最后一个会话清空后删除该范围的库和密钥。整个账号退出或工作区撤权时清除对应范围。

内部[离线访问恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionStorage.kt)与事实共用加密库和清理所有者，绑定原令牌摘要及对应身份／工作区，并要求存在完整快照。内部存储、同步及本地浏览均区分保留材料的关闭与显式擦除；确认关库后才释放范围租约，旧实例不得在释放后转为擦除。三平台恢复工厂提供已有库模式，缺库和零字节主库不创建替代库／钥。Android 与 Web JS／Wasm 已验证正式工厂关闭后重新读取加密文件，iOS 已编译该接口；内部[范围定位目录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionDirectory.kt)只保存非显示引用，封闭旧操作发布并按固定范围清理引用；原生限定单应用进程，Web 使用同源短锁。三端工厂可绑定目录，在真实租约内登记／清理，定位清理失败不释放租约。登录／注册内部结果固定同次响应身份及原凭据，内部绑定操作入口在请求前及响应写入前核代次，并在同客户端凭据互斥内重验原令牌，旧响应不覆盖后来已成功的登录；内部身份发布组合已连接原凭据、完整事实资格与目录 current，发布后再核存储、令牌及代次；不发起认证请求，也不代替恢复 owner。Web Worker 分步协议保持关库／擦除期间的租约，最终关闭才释放；三端已提供不打开数据库的固定范围清理，应用默认入口强制原操作 ticket，持实际租约后再核代次，拒绝删除后的重试仅释放原资源，内部跨范围清理已按同用户及可访问工作区固定目标，失败沿同对象继续且不重新枚举；Apple 已用真实 Keychain 和加密文件验证坏材料与重试隔离。固定范围缓存 owner 已组合原凭据、已有库恢复、完整刷新与分页，开库交付取消不丢租约，分页及目录均核绑定身份。内部恢复已在校验完整工作区范围后清理该用户已撤权缓存，再刷新并发布活动账本；服务端会话读取只把仍可访问的工作区作为活动项返回，已移除成员的活动项为空且不回写会话行，客户端仍要求活动项属于工作区列表；离线历史身份不触发删除，关闭只完成已开始资源，不扫描剩余目标。真实 Graph 的会话仓库已记录最近一次经服务端核验的使用者；退出先按发起时的令牌快照撤销会话，再封闭旧操作、关闭恢复对象并清除该使用者全部本地范围，未核验身份时不删除，清理失败保留原对象供同一使用者重试。静态站点必须发送跨源隔离响应头，产物根目录已包含 `_headers`。页面导入确认／核实已能通过原命令交付接口保存收据引用，写集收据保持无旧计划 ID；独立本地批次引用及页面恢复入口已提供，恢复及原命令未知时阻止新写入；实际本地生命周期仓储与 Graph 已切换，CSV 准备、核对与归档结果离线重开已有真实浏览器证据；持续联网核验、离线提示、详情与更广页面 QA 仍待完成。

Web 的[自动解锁密钥仓储](../../compose/webApp/src/webMain/resources/ledger-key-vault.mjs)按服务地址、使用者和工作区隔离，使用浏览器持久密钥包装随机数据库密钥，不增加缓存密码。真实 Chromium 已验证密钥重启、两标签页并发、损坏拒绝和范围删除；[加密 OPFS Worker](../../compose/webApp/src/webMain/resources/ledger-storage/worker.js)已组合实际数据库与范围密钥，验证精确文本／索引、DELETE 日志、缺钥／错钥不改文件、排他租约、事务中断恢复及清理失败围栏。固定官方 WASM 与校验和、完整第三方许可随资源分发。[Web 工厂](../../compose/shared/src/webMain/kotlin/com/finance/tracker/data/WebLedgerFactCache.kt)已组合真实 SQLDelight 驱动、完整快照与可重试清理围栏；JS／Wasm 真实浏览器验证精确值、打开时取消及线程故障后的活动／后续请求失败。这些存储模块仍在仓库，正式导入入口已改用在线任务。

Apple 的[底层加密驱动](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleEncryptedSqlDriver.kt)使用固定版本官方 SQLCipher 与 SQLDelight；macOS／iOS 原生回归已验证精确文本、活动回滚日志、错钥拒绝及失败打开的句柄清理。关闭异常保持不确定状态，不能用 SDK 标志推进删库。[Keychain 仓储](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerKeyVault.kt)保存独立随机密钥，真实 iOS 系统测试已验证只读缺项、重复创建保留原钥、设备本地解锁资格、损坏拒绝及指定记录删除；[范围文件租约](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerStorageLease.kt)提供完整服务地址／使用者／工作区的无歧义摘要及独占文件锁，事实目录删除不解除租约；关闭错误锁存后不重复关闭描述符。[Apple 缓存工厂](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerFactCache.kt)已组合范围标识、Keychain、实际数据库及清理，验证精确快照、缺钥／错钥保旧、实际文件删除失败和不确定关闭的租约围栏。当前 iOS 构建与测试范围见[客户端任务](../../openspec/changes/compose-online-client/tasks.md)。

Android 的[密钥仓储](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerKeyVault.kt)使用系统 Keystore 的不可导出 AES 包装密钥，将独立随机数据库密钥加密保存在不备份目录；读取缺项不建钥，缺失包装别名或损坏密文直接拒绝。实际 Android 系统回归已验证重复／并发首次创建、跨范围密文拒绝、文件删除拒绝后重试、符号链接和指定范围清理；host 回归验证锁释放失败时擦除未交付密钥。[范围文件租约](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerStorageLease.kt)复用原生完整范围摘要，实际系统回归验证互斥、事实目录删除期间继续持锁、路径／权限拒绝和关闭确认失败后的持续占用；独立 ART 进程探针验证重复打开被拒后内核仍持锁及释放后可取得锁。[底层加密驱动](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidEncryptedSqlDriver.kt)使用官方 SQLCipher 与 SQLDelight，真实系统测试验证精确文本、回滚日志、错钥保旧、初始化清理、关闭确认围栏及 24 MiB 文本读回。[Android 缓存工厂](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerFactCache.kt)已内部组合上述组件和完整快照，实际系统验证默认不备份目录、精确事实、范围隔离、缺钥／错钥保旧、删除失败重试、打开后取消及关闭不确定的租约保留。真实 Android 缓存与版本同步／本地分页的内部组合已验证失败保旧及 401／403 清除存储，HTTP 为合成 MockEngine，非应用登录或断网重启验证。应用登出已接共享仓储；应用层原生运行 QA 尚未完成，未验证硬件保护、锁屏、并发密钥创建的跨进程交错或进程崩溃恢复。

Web、Android 和 iOS 共用行为、文案、状态、语义和业务结果。导航、文件选择器及窗口呈现可以不同，差异和共同不变量以 [跨端展示规格](../../openspec/specs/shared/cross-platform-presentation/spec.md) 与各业务主规格为准。共享实现覆盖要求真实 Compose 入口及对应 API 流程；仅有后端接口、文案、原型、规格或不可达导航均不算实现。共享代码不代表每个 target 的设备 QA 已覆盖。

## Web 已知缺陷与历史验证

当前 Compose Web `1.12.1` 关闭详情弹层后无障碍树不恢复，关联 [CMP-10623](https://youtrack.jetbrains.com/issue/CMP-10623)。草稿保存按钮、公共备注空值决策的单选项与确认按钮，通过有限平台适配导出实际禁用和选中状态；适配复用 Material 控件状态，不改变原生控件或业务提交。其余控件未做全面语义修复，Web 返回与整体无障碍 QA 仍保留未通过状态，Native 设备体验另行验证。账本搜索框移到筛选控件时，Web 焦点桥在临时输入框销毁后保留 Canvas 接收后续键盘事件；不改变 Compose 当前逻辑焦点。当前修复与验证范围见 [浏览器回归任务](../../openspec/changes/archive/2026-11-05-fix-web-regression-gates/tasks.md)。

浏览器用例见[登录与访问](../../compose/qa/web/tests/compose-access.e2e.ts)、[核心流程](../../compose/qa/web/tests/compose-core-ui-workflows.e2e.ts)、[在线环境](../../compose/qa/web/tests/compose-live-demo.e2e.ts)和[语言设置](../../compose/qa/web/tests/compose-locale.e2e.ts)。

历史浏览器结果不能替代各模块当前记录的待验收范围，也不能据此认定代码已部署。

当前服务端使用 Rust。连接池由 [ft-store](../../compose/rust/crates/ft-store/src/lib.rs) 创建。旧版 [Kotlin 后端迁移证据](kotlin-backend-migration.md) 不代表 Rust 已验证 PostgreSQL 的全部连接参数。

Rust 启动时初始化空库并检查已有数据库版本。Render 配置指向 Rust 镜像，导入暂存可配置 R2，真实存储桶尚未联调，详见[部署限制](../../README.md#部署限制)。
