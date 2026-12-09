# 共享规则与工程证据

`:client-operations` 为 Compose 正式页面和 `ft` 提供同一组 Kotlin 操作。包括会话与工作区、现金账户、收支与分类，以及现金导入准备、核对、提交和恢复。各宿主负责本机加密存储、传输、后台调度和呈现。安装与操作见[账本 CLI](../../compose/README.md#账本-cli)。 Compose 三端和 `ft` 在服务声明支持时使用快照和原键收据分页，完整核验后沿原加密存储保存。


已知离线会话的现金写入、导入确认和账户修改由实际业务入口拒绝；界面消费同一离线资格和本地资源就绪状态，在当前任务内显示连接说明及“重新连接”，禁用保存并保留本地准备、核对和缓存读取。实际核验成功并恢复本地资源后才能继续保存，不自动提交；读取或事实刷新成功不单独恢复资格。原在线已冻结操作保留原键及材料，成功结果可沿原批次收尾。完整交付及工作区服务写入守卫仍见当前 change 的未完成任务。

实例级系统配置由 `/admin` 承载：一级分类「账本助手」，二级分类「连接」与「高级」；非紧凑屏复用工作区管理的分组骨架，右侧目录按这两个二级分类跳转。仅 `FT_ADMIN_EMAILS` 白名单内的登录邮箱可读写，入口在 Web 端侧边导航里只对系统管理员显示，非管理员打开该地址直接回到主页面、接口得到 403；它复用现有会话，与工作区角色正交，同一实例只有一套配置生效。凭据加密落库，加密密钥来自 `FT_CONFIG_SECRET`，缺失时服务照常启动而密钥字段只读。逐字段回写、协议可选 OpenAI／Anthropic／Gemini，行为合同见 [系统配置规格](../../openspec/specs/shared/system-configuration/spec.md)。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

本模块当前 **没有独立页面**。账本记录、时间、跨端展示、设计系统和演示模式由已有页面共同使用，见 [共享规则规格](../../openspec/specs/shared/README.md)。

离线导入的冻结文件批次已接同范围加密缓存和原会话 owner：与事实共用关闭／清理围栏，刷新保留输入，普通关闭可恢复，登出／撤权随库与密钥擦除。内部单次提交恢复已保存原请求、幂等键及完整收据，先核实原操作，再刷新至收据版本，按真实完整缓存水位清理；已提交后的本地故障不改判写入失败。明确基线拒绝随原请求保存，重开仍先核原键收据，发现成功以收据为准，无收据不重复旧 POST；该拒绝本身不授权换键。内部基线冲突重派已组合严格过期证明、再次查原收据、完整重算及新尝试原子保存，并限制三次重派与退避；完整生产计算已接内部 owner 预览及显式恢复入口，页面已接原批次显式恢复；离线状态呈现与重新联网完整流程仍待完成，见[导入模块](../import/feature-map.md)。

共享账户预选规则已同时供 SQL 和完整缓存使用，原会话 owner 已提供同范围批次资金组及预选读取，不保存选择或映射；本地生命周期已接页面，完整验收仍待完成，见[导入模块](../import/feature-map.md)。

会话仓储已能捕获原范围的本地导入入口，沿原 owner 与发表代次检查文件、计算和原键恢复；陈旧事实只阻止新计算，成功恢复按原 epoch 开放。账本页与导入结果定位复用同一派生快照和完整成员索引；原身份有效但事实资格关闭或跨刷新代次时，归档明细仍可读且不提供旧定位。生产 Graph 已接本地生命周期；离线状态呈现与重新联网完整流程、完整结果页面及整体离线 QA 仍待完成，见[导入模块](../import/feature-map.md)。

核对计划的分页、详情与月度汇总已共享，本地无到期时间的计划已对齐 typed DTO／页面模型；内部单批次任务已串起文件准备、生产预览、只读计划、确认冻结及原键恢复，原会话与陈旧计划围栏保持。成功收据交付入口在持久收据之后、刷新与清理之前执行；交付失败保留成功及恢复材料，恢复可重复交付同一收据。Graph 与页面已接本地生命周期，离线状态呈现与重新联网完整流程仍待完成，见[导入模块](../import/feature-map.md)。

原会话 owner 已组合成功文件批次的读取、解析与原子保存，固定远程解析凭据，错误或取消不保存半批结果；内部追加、替换和移除已接同范围原子保存，并使旧核对输入失效，已有提交保持冻结；内部逐文件准备已保存已知格式／密码失败的元数据状态，并在同一快照下读取文件、账户预选和保留选择；失败正文与密码不保存，逐文件调度与页面已接本地生命周期，完整验收仍待完成，见[导入模块](../import/feature-map.md)。

本地关系发现的内部累计配置已复用精确计算值，退款余量可超过单笔存储范围，保持无舍入加减及原金额表示；纳秒差保留原 JVM 溢出语义。平台退款及硬键配置已接同一宽累计值和原 JVM 日期语义，保持 ISO／SMART 顺序、UTC 偏移、纳秒和前 19 个 UTF-16 单元的处理。[内部商户文本处理](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashMerchant.kt)已提供同一 Kotlin 实现，保留原 Unicode 过滤、单码点映射和有状态 Σ 查询。[内部关系管线](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationPipeline.kt)已组合真实金额、时刻与商户文本适配，复用镜像、转账及退款规则。[完整关系规划配置](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationPlanning.kt)已组合 Phase A→D、完整图校验和稳定摘要；[完整文件计划入口](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportBusinessPlan.kt)已组合操作准备、预计事实、真实发现、选择及完整呈现，直接保留计算类型。页面已接本地生命周期；离线队列与完整验收仍待完成，验证范围见[任务证据](../../openspec/changes/offline-first-ledger-import/tasks.md#本地完整文件业务计划接线1364)。

关系选择的最小恢复上下文已由端侧与后端复用同一纯规则：只提取稳定引用，保留明确空值与精确失效代次，防止旧选择自动复活。四类原核对输入及所选条目目标依赖已接同一加密批次行和会话围栏；计算金额、时刻与精确整数可明确恢复，普通字符串不猜类型，已准备原提交后禁止改选择。确认结论指纹可随原输入恢复，旧版缺省不补造原确认。不持久化或恢复完整可执行计划。共享写入效果指纹已保留全部写入业务字段，按原唯一键或实际存量 ID 归一引用，保留原文精确数词；它不能单独授权重提交。完整核对结论比较已组合实际行／文件结果、联合候选、失效选择和只读参与者的旧关系、问题、资金及完整条目业务值；存量身份遵循原唯一键的存活条件。内部选择重绑定已分配对、条目两段恢复原决定，缺失、多义或更高失效代次拒绝沿用；原输入精确数词和 typed 目标副本保持。内部重算组合已沿显式原计算入口执行三次计算及完整结论比较，不更新原确认或执行提交；完整生产计算已接内部 owner 预览及显式恢复入口，页面已接显式恢复，离线状态呈现与重新联网完整流程仍待完成。

## 工程与导航入口

Compose Web、Android、iOS 共用 `compose/shared/src/commonMain`，工程入口分别为：

- [Web 工程](../../compose/webApp) 与 [构建配置](../../compose/webApp/build.gradle.kts)
- [Android](../../compose/androidApp/src/main/kotlin/com/finance/tracker/MainActivity.kt)
- [iOS](../../compose/iosApp/iosApp/ContentView.swift)

页面路由和主要导航由 [路由解析](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/AppRouting.kt)、[主导航](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppNavigation.kt) 与 [页面分派](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/AppShell.kt) 决定。页面代码入口见各模块的实现证据，Web QA 位于 [浏览器测试目录](../../compose/qa/web/tests)。

Web 初始 HTML 在应用脚本与 Wasm 加载期间显示居中应用 Logo 的呼吸动画，跟随浅深主题；系统启用减少动态效果时静止显示。Compose 首帧绘制后撤下启动层，交给现有字体、会话及业务加载态，不显示进度条或百分比。Wasm 启动前检测实际运行能力，缺少 WebAssembly、GC 或当前需要的异常处理时，显示升级提示、四种主流浏览器的最低版本及 iPhone/iPad 系统说明，不继续请求应用包；不按品牌或 User-Agent 拦截，也不把普通网络失败说成浏览器过旧。版本参考见 [官方兼容说明](https://kotlinlang.org/docs/wasm-configuration.html#browser-versions)。

实现见 [初始页面](../../compose/webApp/src/webMain/resources/index.html)、[启动样式](../../compose/webApp/src/webMain/resources/styles.css)、[Wasm 能力检测](../../compose/webApp/src/wasmJsMain/resources/startup.js) 和 [Web 共用入口](../../compose/webApp/src/webMain/kotlin/com/finance/tracker/WebApp.kt)；[JS 开发目标](../../compose/webApp/src/jsMain/resources/startup.js)不额外要求 GC。Android、iOS 不经过此 HTML 层，保持原生启动路径。浏览器回归见 [初始加载及缺失特性](../../compose/qa/web/tests/compose-startup.node-test.mjs) 与 [实际分发启动](../../compose/qa/web/tests/compose-startup.e2e.ts)。

Wasm Web 启动与认证请求具备本地部署诊断，后端通过请求 ID 提供日志关联。配置后，API 与 Wasm Web 可将脱敏错误上报给 Sentry。页面覆盖见[功能地图总览](../feature-map.md)，排查步骤见 [Compose 部署说明](../../compose/README.md#部署后排查)。

## 跨页面呈现

F-01／F-02／未登录 F-06 共用登录式响应布局与居中卡片；已登录 F-06 保留 Scaffold 标题。F-03 至 F-10 的应用内任务由共享 `DestinationScaffold` 承载，F-05 使用全屏对话框与独立标题／关闭入口，其余任务使用应用顶栏标题。入口一致性见 [入口呈现](../../openspec/changes/archive/2026-10-12-app-shell-entry-presentation)。

桌面侧栏默认显示图标，鼠标进入展开、离开收回；鼠标点击导航产生的焦点不阻止收回，展开时可立即点击收起。键盘焦点可展开侧栏。头像悬停打开账号面板且停留时保持稳定，Enter／Space 可打开，Escape 关闭并把焦点返回头像。工作区切换、管理和退出位于侧栏底部，证据见 [侧栏折叠](../../openspec/changes/archive/2026-10-13-navigation-rail-collapse/tasks.md) 和 [账号面板](../../openspec/changes/archive/2026-10-13-account-menu-hover-stability/tasks.md)。

全局 `FinanceTheme` 将现有 token 映射到 `surfaceContainer*`，影响各 Compose 平台的 Material 3 默认容器色。按钮和文本输入直接使用 Material 3，保留 `FinanceDataTable`／`Amount` 展示辅助函数，见 [组件 Registry](design-system/registry.yaml) 与 [UI 设计规范](ui-design-rules.md)。具体视觉尺寸与实现细节集中于设计规范和各模块链接的实现记录。

## 跨端合同与验收边界

共享 HTTP 客户端已为凭据读写及条件删除提供同实例互斥，迟到的 401／退出不能清除后续登录；退出清理覆盖取消及双异常。会话重试及范围 source 支持捕获后固定原令牌／地址，认证、版本和整包可共用同一快照。该保护尚未与采集期代次、应用缓存生命周期、多个客户端或标签页组合。

内部[离线访问恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionStorage.kt)与事实共用加密库和清理所有者，绑定原令牌摘要及对应身份／工作区，并要求存在完整快照。内部存储、同步及本地浏览均区分保留材料的关闭与显式擦除；确认关库后才释放范围租约，旧实例不得在释放后转为擦除。三平台恢复工厂提供已有库模式，缺库和零字节主库不创建替代库／钥。Android 与 Web JS／Wasm 已验证正式工厂关闭后重新读取加密文件，iOS 已编译该接口；内部[范围定位目录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionDirectory.kt)只保存非显示引用，封闭旧操作发布并按固定范围清理引用；原生限定单应用进程，Web 使用同源短锁。三端工厂可绑定目录，在真实租约内登记／清理，定位清理失败不释放租约。登录／注册内部结果固定同次响应身份及原凭据，内部绑定操作入口在请求前及响应写入前核代次，并在同客户端凭据互斥内重验原令牌，旧响应不覆盖后来已成功的登录；内部身份发布组合已连接原凭据、完整事实资格与目录 current，发布后再核存储、令牌及代次；不发起认证请求，也不代替恢复 owner。Web Worker 分步协议保持关库／擦除期间的租约，最终关闭才释放；三端已提供不打开数据库的固定范围清理，应用默认入口强制原操作 ticket，持实际租约后再核代次，拒绝删除后的重试仅释放原资源，内部跨范围清理已按同用户及可访问工作区固定目标，失败沿同对象继续且不重新枚举；Apple 已用真实 Keychain 和加密文件验证坏材料与重试隔离。固定范围缓存 owner 已组合原凭据、已有库恢复、完整刷新与分页，开库交付取消不丢租约，分页及目录均核绑定身份。严格会话恢复策略只对已识别传输 I/O／超时读缓存，已知 HTTP 拒绝不回退；Web 默认引擎已按本客户端原生 fetch Promise 拒绝及直接 SDK 异常桥识别传输故障，不按错误文案或任意原因链猜测；HTTP／存储错误及取消不授予离线资格。内部单次恢复默认委托三端正式存储工厂，强制传入目录登记，独立清理复用原平台对象；已组合严格认证、范围定位、完整刷新／已有库恢复，以及分页、现金账户、类型目录与分类目录；认证等待期间关闭或后续凭据／代次变更会封闭迟到结果，失败仍保留同一 owner 供关闭重试。内部恢复已在校验完整工作区范围后清理该用户已撤权缓存，再刷新并发布活动账本；服务端会话读取只把仍可访问的工作区作为活动项返回，已移除成员的活动项为空且不回写会话行，客户端仍要求活动项属于工作区列表；离线历史身份不触发删除，关闭只完成已开始资源，不扫描剩余目标。真实 Graph 的会话仓库已记录最近一次经服务端核验的使用者；退出先按发起时的令牌快照撤销会话，再封闭旧操作、关闭恢复对象并清除该使用者全部本地范围，未核验身份时不删除，清理失败保留原对象供同一使用者重试。启动恢复已接入同一内部恢复对象：在线成功刷新缓存后，现金账户、类型目录与分类目录已读本地，收支分页仍保服务端；识别到网络失败并从加密恢复记录取得身份时，收支分页也改读本地，因此断网启动可浏览已缓存账本；切换工作区与登录会先关闭旧恢复对象。真实生产 Wasm 预览 + 本机 Kotlin 后端已通过断网启动冒烟：在线重载写入缓存后仅拦截 API，重载仍进入账本且无诊断错误。静态站点必须发送跨源隔离响应头，产物根目录已包含 `_headers`。会话类请求返回 401 时，同一仓库按该请求实际使用的令牌清除恢复记录绑定一致的范围，冷启动也可清除且不影响新登录范围；本地合成 401、登录失败与业务读取 401 不清除。现金写入、账户／分类变更和已提交收据恢复会刷新请求前捕获的原会话缓存；同步所有者累计版本下限，刷新失败保留提交成功及安全诊断并封闭陈旧本地读取。页面导入确认／核实已能通过原命令交付接口保存收据引用，写集收据保持无旧计划 ID；独立本地批次引用及页面恢复入口已提供，恢复及原命令未知时阻止新写入；实际本地生命周期仓储与 Graph 已切换，CSV 准备、核对与归档结果离线重开已有真实浏览器证据；持续联网核验、离线提示、详情与更广页面 QA 仍待完成。

Web 的[自动解锁密钥仓储](../../compose/webApp/src/webMain/resources/ledger-key-vault.mjs)按服务地址、使用者和工作区隔离，使用浏览器持久密钥包装随机数据库密钥，不增加缓存密码。真实 Chromium 已验证密钥重启、两标签页并发、损坏拒绝和范围删除；[加密 OPFS Worker](../../compose/webApp/src/webMain/resources/ledger-storage/worker.js)已组合实际数据库与范围密钥，验证精确文本／索引、DELETE 日志、缺钥／错钥不改文件、排他租约、事务中断恢复及清理失败围栏。固定官方 WASM 与校验和、完整第三方许可随资源分发。[Web 工厂](../../compose/shared/src/webMain/kotlin/com/finance/tracker/data/WebLedgerFactCache.kt)已组合真实 SQLDelight 驱动、完整快照与可重试清理围栏；JS／Wasm 真实浏览器验证精确值、打开时取消及线程故障后的活动／后续请求失败。Web 工厂与同步／本地浏览已完成内部组合回归，401／403 后实际目录和密钥清除已验证；HTTP 使用合成响应；Android 工厂与同步组合见下文，应用登录／工作区与退出生命周期已接共享仓储；完整 Apple 应用运行及更广页面 QA 尚未完成，不宣称全部平台完整离线验收通过。实现与剩余边界见[离线账本任务](../../openspec/changes/offline-first-ledger-import/tasks.md)。

Apple 的[底层加密驱动](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleEncryptedSqlDriver.kt)使用固定版本官方 SQLCipher 与 SQLDelight；macOS／iOS 原生回归已验证精确文本、活动回滚日志、错钥拒绝及失败打开的句柄清理。关闭异常保持不确定状态，不能用 SDK 标志推进删库。[Keychain 仓储](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerKeyVault.kt)保存独立随机密钥，真实 iOS 系统测试已验证只读缺项、重复创建保留原钥、设备本地解锁资格、损坏拒绝及指定记录删除；[范围文件租约](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerStorageLease.kt)提供完整服务地址／使用者／工作区的无歧义摘要及独占文件锁，事实目录删除不解除租约；关闭错误锁存后不重复关闭描述符。[Apple 缓存工厂](../../compose/shared/src/iosMain/kotlin/com/finance/tracker/data/AppleLedgerFactCache.kt)已组合范围标识、Keychain、实际数据库及清理，验证精确快照、缺钥／错钥保旧、实际文件删除失败和不确定关闭的租约围栏。共享应用生命周期已接恢复／退出与本地导入，iOS 相称编译通过；iOS 应用实际运行验收尚未完成，不宣称 iOS 完整离线功能通过；具体测试入口及未验证边界见[任务记录](../../openspec/changes/offline-first-ledger-import/tasks.md)。

Android 的[密钥仓储](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerKeyVault.kt)使用系统 Keystore 的不可导出 AES 包装密钥，将独立随机数据库密钥加密保存在不备份目录；读取缺项不建钥，缺失包装别名或损坏密文直接拒绝。实际 Android 系统回归已验证重复／并发首次创建、跨范围密文拒绝、文件删除拒绝后重试、符号链接和指定范围清理；host 回归验证锁释放失败时擦除未交付密钥。[范围文件租约](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerStorageLease.kt)复用原生完整范围摘要，实际系统回归验证互斥、事实目录删除期间继续持锁、路径／权限拒绝和关闭确认失败后的持续占用；独立 ART 进程探针验证重复打开被拒后内核仍持锁及释放后可取得锁。[底层加密驱动](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidEncryptedSqlDriver.kt)使用官方 SQLCipher 与 SQLDelight，真实系统测试验证精确文本、回滚日志、错钥保旧、初始化清理、关闭确认围栏及 24 MiB 文本读回。[Android 缓存工厂](../../compose/shared/src/androidMain/kotlin/com/finance/tracker/data/AndroidLedgerFactCache.kt)已内部组合上述组件和完整快照，实际系统验证默认不备份目录、精确事实、范围隔离、缺钥／错钥保旧、删除失败重试、打开后取消及关闭不确定的租约保留。真实 Android 缓存与版本同步／本地分页的内部组合已验证失败保旧及 401／403 清除存储，HTTP 为合成 MockEngine，非应用登录或断网重启验证。应用登出已接共享仓储；应用层原生运行 QA 尚未完成，未验证硬件保护、锁屏、并发密钥创建的跨进程交错或进程崩溃恢复。

Web、Android 和 iOS 共用行为、文案、状态、语义和业务结果。导航、文件选择器及窗口呈现可以不同，差异和共同不变量以 [跨端展示规格](../../openspec/specs/shared/cross-platform-presentation/spec.md) 与各业务主规格为准。共享实现覆盖要求真实 Compose 入口及对应 API 流程；仅有后端接口、文案、原型、规格或不可达导航均不算实现。共享代码不代表每个 target 的设备 QA 已覆盖。

## Web 已知缺陷与历史验证

当前 Compose Web `1.12.1` 关闭详情弹层后无障碍树不恢复，关联 [CMP-10623](https://youtrack.jetbrains.com/issue/CMP-10623)。草稿保存按钮、公共备注空值决策的单选项与确认按钮，通过有限平台适配导出实际禁用和选中状态；适配复用 Material 控件状态，不改变原生控件或业务提交。其余控件未做全面语义修复，Web 返回与整体无障碍 QA 仍保留未通过状态，Native 设备体验另行验证。账本搜索框移到筛选控件时，Web 焦点桥在临时输入框销毁后保留 Canvas 接收后续键盘事件；不改变 Compose 当前逻辑焦点。当前修复与验证范围见 [浏览器回归任务](../../openspec/changes/archive/2026-11-05-fix-web-regression-gates/tasks.md)。

浏览器用例位于 [`compose-access.e2e.ts`](../../compose/qa/web/tests/compose-access.e2e.ts)、[`compose-pages.e2e.ts`](../../compose/qa/web/tests/compose-pages.e2e.ts)、[`compose-live-demo.e2e.ts`](../../compose/qa/web/tests/compose-live-demo.e2e.ts) 和 [`compose-locale.e2e.ts`](../../compose/qa/web/tests/compose-locale.e2e.ts)。2026-10-17 Compose Web 生产预览完整运行 67 项 Playwright 用例并通过，包含账本三尺寸、分页和导入浅色／夜间流程；诊断无浏览器 console error、failed request 或静态资源 HTTP 错误，Wasm MIME 为 `application/wasm`。详细截图、视口、命令与限制见 [`compose-cash-import-account-mapping-redesign/tasks.md`](../../openspec/changes/archive/2026-10-17-compose-cash-import-account-mapping-redesign/tasks.md)。Web 字体使用同源 Noto Sans SC 资源；Compose Playwright fixture 检查 UI／API 请求，本地 registration E2E 另通过 Kotlin 后端实测，两者都不替代 Kotlin 后端契约测试。

历史浏览器结果不能替代各模块当前记录的待验收范围，也不能据此认定代码已部署。

Kotlin 后端迁移的逐项实现与验证状态见 [Kotlin 后端迁移证据](kotlin-backend-migration.md)。生产入口支持 PostgreSQL／Neon URL 的显式 TLS 与通道绑定参数，未知或非法参数拒绝启动；配置、可信 CA 与运行边界见[后端部署参考](../../compose/backend/README.md#render-部署)。该能力不新增页面或改变 Web／Native 功能覆盖。

Render 上的 Kotlin 后端已接入 PostgreSQL 启动迁移。发布与恢复步骤见[后端部署说明](../../compose/backend/README.md#render-部署)，生产迁移待发布。该能力不涉及客户端页面。
