# Compose 在线迁移

## 1. 思考
- [x] A 类。三端共用账本和写入恢复流程。用户确认不探测网络，发送失败提示“网络异常”，全部切换后删除旧链路。
- [x] 按功能地图和 FinanceTrackerGraph 盘点主要流程，入口与缺口见 design.md。每项切换前仍需按场景验证。

## 2. 计划
- [ ] 各流程切换前补齐业务 delta、界面验收与 Hallmark 预检，核对现有离线要求。

- [x] 身份流程沿用现有页面和错误文案，生成四项身份操作，保留令牌清理和取消行为。无 UI 设计改动。

- [x] 收支浏览 delta 及金额精度、分页和时区规则见 design.md。

## 3. 任务拆分

- [x] 在线会话先验证连续发送失败仍能再次请求、断网不能读历史身份、已确认写入无需下载账本，再移除本地收支读取和会话离线分支。覆盖过期令牌、并发关闭与工作区变更。

- [x] 用户确认导入后直接等待结果。先在真实浏览器拦截确认响应，检查等待时没有取消入口，关闭和返回不能中断操作。再让响应丢失，按原操作找回收据，检查写入次数。

- [x] 清理共享领域模块和请求模块的旧导入执行代码。先拦截离线计算依赖，再按声明检查调用方，保留仍被使用的辅助函数。写集请求与收据协议随 D12 路由删除。

- [x] 移除 Web Worker 在浏览器本地计算现金导入的导出函数，三端删除对应计算、原文件捕获、归档装配与重算适配。保留同一模块实际使用的快照、HTTP 请求、账本与投资展示，验证 Worker 调用隔离、取消及重建。

- [x] D12 旧导入提交类型仍由本地批次归档、离线预览和 Worker 使用。先用源码门禁复现存储依赖，拆除 SQL 归档与会话访问，再清理计算与旧服务接口。既有存储不迁移，不删除个人文件。

- [x] 现金导入旧入口。先检查三个平台是否仍可通过共享会话提交旧写集，再移除旧导入会话、提交和恢复请求。保留投资展示共用的 Worker、记账日志和助手会话。验证各端编译、单测、真实浏览器在线导入与旧调用计数。

- [x] 核实 Kotlin CLI 已无调用方后删除其专用操作与测试，保留设备消费的请求、收据和工作区授权合同。以 JVM 共享模块测试、三端编译和在线导入验证调用边界。


- [x] 按 shared/ledger-assistant 恢复现有交互，三端共享在线读路径。用冷启动、只读查询、版本变化、模型提议记账及用户授权后收据覆盖旧快照依赖。

- [x] 验证账单更新只展示最终变化，进入和返回不写入，更新或不更新一次完成，保留手填内容。

- [x] 选择只支持 USD 的账户后显示将自动添加 CNY。点击下一步时保留 USD 并补齐 CNY，验证目录过期、缺项时改动文件和原操作未决。三端共用。

- [x] 保存分摊后按当前情况显示草稿提示。填齐后详情显示待确认，清空一项后恢复缺项提示，列表标签和月度统计保持原规则。

- [x] 验证在线导入的详情、来源和保存后的刷新。覆盖微信普通转账缺少方向、同单号有效消费和重新打开处理明细，恢复后不显示内部来源代码。

- [x] 三端按需打开恢复库，覆盖空读、命令完成、混合令牌及最后一个会话清理。

- [x] 为投资账户和投资流水列表绑定当前会话及原工作区。验证请求的身份、工作区和会话切换时取消过时读取。沿用详情的共享入口，不变更查询参数和返回格式。

- [x] 合并身份草稿时同时保留指定账单更新的当前信息。验证按实例处理、合并目标唯一、过期和跨流水拒绝、事务失败、重放及预览和收据计数。

- [x] 支付项无法唯一对应时合并身份草稿并保留原分摊。双库验证缺少来源分摊金额和同账户同额多项，没有对应的引用保留在父流水。原财务矛盾、目标状态、问题正文和重复提交均须保护。

- [x] 合并身份草稿时保留其他流水指向双方的关联候选。覆盖草稿和正式目标、唯一支付项及父流水引用、相同证据去重、冲突、关联组变更、重放和回滚。双方直接参加的关联及资金关系仍须另行处理。

- [x] 按收据 ID 读取正式命令结果并分页查询流水和关联明细。用真实合并收据和追加测试结果对照操作键读取，覆盖分页、访问边界、当前归属和大计数。

- [x] 把记账与转账的跨端验收切到 Rust 单笔命令、失败收据和原键恢复。旧测试依赖已删除 Kotlin 服务、调用无操作键的旧入口而跳过。保留精确金额、成功及拒绝数量和单次提交要求，覆盖不同类型与币种的双向转账。

- [x] 用真实分类目录、改名、排序、批量分类和删除响应验证 Compose。替换因旧服务样本缺失跳过的四项验收，核验提交时的目录修订与删除影响、父分类改名、清除和重复设置。

- [x] 用 Rust 真响应验证账户命令、收支与投资账户列表和三种角色的账本选项。旧测试因缺少已删除服务的样本跳过。验证工作区请求头、请求正文、版本与操作键、收据、选项顺序和角色。正式界面经 cash-ledger/catalog 获取选项，移除无调用方的错误客户端请求，旧服务端兼容端点单独验证。

- [x] 接通同工作区独立身份草稿到已有流水的预览、提交与 Compose 收据。先用实际导入、两个目标状态及手填冲突复现缺失动作，覆盖来源、问题和候选变化、写入失败及同键重放。关联组与组合操作仍需单独验证。

- [x] 支持来源身份不明确的草稿另存为一笔收支。恢复现有 create_independent 选择，不推断原文身份。验证无绑定、别名、多个问题、当前证据冲突、提交重验、收据恢复，覆盖只确认和同时转正式。

- [x] 验证账单更新保留手填收支备注且来源流水保存账单值。旧 Compose 集成仍依赖已移除的服务样本。重放正式流水无手填、已有手填、人工清空、显式修改四种请求，对照预览的 entry、成员和保存后详情，检查原文、保护标记及收据。

- [x] 来源身份不明确的草稿。Rust 在银行账单缺少交易编号、无法证明新增次数时，保存疑似重复草稿、来源绑定和候选修订。单独保留和合并到目标沿用详情处理。人工值、组成项、绑定、并发和回滚见维护矩阵，真实导入与重传见 rust-server-migration 的无编号账单验证。

- [x] 迁移关联处理、转账两端和维护计划分页的三项集成测试。覆写旧样本依赖前确认三项失败。采集手工添加、联合建议、转账、换汇、分摊草稿的实际预览、详情和收据。

- [x] 用 Rust 双库的流水详情和来源响应验证在线读取。两项 Android 主机测试仍读取旧服务端目录。覆盖已入账、草稿、关联、相同来源候选及高精度原始账单，验证来源一次请求取全。

- [x] 恢复直接保存草稿的双库 Android 响应验证。当前测试缺少 Ktor 夹具，保留原操作键、流水修订、补丁、收据和保存后状态检查。

- [x] 用双库 Rust 响应验证关联搜索、收支成员和删除。三项 Android 集成测试依赖已移除的 Ktor 捕获程序。复用真实 CLI 和 HTTP 场景，保留查询、只读字段、长整型、确认与版本检查，验证真实工作区绑定。仅测试代码。

- [x] 修正旧本地导入恢复测试的版本断言。三项旧测试要求没有关联和条目选择时仍计算三次，和按需复用已算结果冲突。沿用三次重试上限，检查每次使用的实际版本、提交次数、落盘结果和保留选择。只改 Android 主机测试，不改在线导入规则。

- [x] 按投资流水身份读取详情、来源摘要和有效银证转账。先复现组合 ID 无法读取、响应与客户端缺字段，再验证双库身份隔离、金额、受限证据、生成代码与三端构建。

- [x] 生成成员列表、调整权限和移除成员的调用。先复现缺工作区仍写入、移除或角色响应对象不符却成功、无本人或重复成员、按位置及重复角色写入。验证双端点、最后管理员、权限变化及跨端。

- [x] 从身份合同生成邀请创建调用并验证签发结果。先测按位置传角色、缺工作区、响应角色与选择不一致、令牌为空及令牌意外出现在字符串。保留原期限约束和两种路径的权限检查。

- [x] 在线流水来源测试按登录会话和工作区读取完整流水。iOS 全量单测复现旧夹具在请求前报 workspace_not_selected。只改测试，保留无法判断、无更新和明确清空三种断言。

- [x] 邀请预览和接受从 Rust 身份合同生成。先复现接受后没有活动工作区却成功、无效预览和已使用链接仍可重试，再验证匿名预览、登录接受、令牌编码和一次性消费。

- [x] 工作区改名成功显示一次保存提示。验证自动消失和刷新不重放，保留已有编辑及删除操作。

- [x] 创建或切换后按原工作区 ID 改名、删除并校验响应。验证无工作区、切换后的旧请求、非对象确认、响应与操作不一致、确认名称、回滚和删除性能。

- [x] 生成创建和切换工作区的请求及响应。先验证错误活动工作区被误接收，再验证路径编码、名称、会话、真实服务、命令和三端构建。

- [x] 在线转账编辑。用真实 Rust 创建同币种转账，在 Web 一次更改双端金额，验证页面联动及账本版本。

- [x] 验证转账保存响应丢失后重启，原账户停用时仍按原操作键取收据，不重复发送，在线账本仅有一组转账。

- [x] 首笔记账流程使用在线分页和流水详情验证金额、账户和备注。覆盖已保存但客户端收到 503 后持原操作键取回结果。

- [x] 独立草稿转正式。验证未分摊、方向相抵、未解决来源、账户变更、有效分摊、空补丁、提交重放、收据、原身份和汇总。

- [x] 直接保存草稿。恢复带版本的 PATCH，验证正式流水拒绝、同键冲突、写入失败回滚、提交后读取现状与收据。按用户决定删除临时收支命令数组，验证无法再绕过草稿限制，保留单笔记账。

- [x] 草稿保存。用真实组合支付草稿验证 Compose 的 save_draft 预览、重预览、提交、原键查询和结果不明恢复。检查两库实存的流水、分摊、事项、账本与收据。直接 PATCH 和转正式另验，不以计划状态作为保存证据。

- [x] 导入目录覆盖首次加载、发送失败后重试、恢复未决账户操作、预览先于目录返回和切换工作区。

- [x] 复现组合支付草稿账户列缺失，覆盖同一账户多次出现、部分账户缺失、转账方向、两库顺序和客户端拒绝缺字段。

- [x] 恢复收支删除影响与确认，覆盖双库、CLI、三端在线刷新、过期和失败回滚、关系闭包与性能。

- [x] 按用户决定恢复分类和收支归类 CLI，验证帮助、版本、原 JSON 字段和双库命令链。补测工作区、切换服务、重复选择、重定向和写入结果未知。

- [x] 收支单笔、批量分类继续按 A 类实施。先验证真实 Compose 请求失败，再覆盖双库单成员和多成员、旧版本、失效选择、保护空值、回滚、大整数及百笔性能，最后验证三端调用和 Web。CLI 单独按用户决定推进。

- [x] 在线删除收支分类沿用 A 类范围。先复现仅公共分类漏计和旧名称确认，再验证双库并发、清空保护、事务回滚、万条引用性能、三端共享状态和 Web 删除。

- [x] 用真实 Compose 请求确认分类创建、改名、移动、过期目录和失败回滚。

- [x] 在线预览单笔详情先测行引用错配、原始文本和未知金额。

- [x] 在线导入预览读取先验证创建和重新打开、改选账户、分页与处理明细、版本及身份变化。

- [x] 在线账单文件请求先验证空会话、限量读取、身份切换、响应归属和失败后不自动重试，再接共享请求。

- [x] Rust 导入准备信息与共享请求。验证稳定会话、新旧批次隔离、多份文件、币种、无可靠匹配、建议修订、失效与权限、空库版本和 CLI 不变。

- [x] 三端共享账户修改、删除、批量补齐币种使用在线工作区与独立操作键。界面无变化，验证共享请求正文、结果和退回路径。
- [x] Web 从空账本新建账户并返回记账，验证目录、按键查询、创建、按 ID 读取无需完整快照。三端入口和表单相同。
- [x] Web 实测导入后详情和两种网络错误的恢复，验证共享依赖不再使用本地详情。Web、Android、iOS 共享同一入口及文案，无平台专属布局变化。
- [x] 验证流水详情、原备注和恢复凭据、只读成员、合并后的公共条目及关联，同步生成两端合同。
- [x] 验证来源成员、组成项、原备注与条目修改值、关联、工作区隔离和版本一致。
- [x] 验证详情成员与列表同源、只读权限、行版本、待处理状态、合并后的成员集合及工作区隔离。
- [x] 正式装配切换在线会话与收支浏览，验证凭据、撤权、恢复不读缓存、前台版本、发送失败与真实 Web 页面。
- [x] 父分类改名按主规格保留分类 ID、子树和原流水归属，目录、筛选和账本下次读取使用新名称。
- [x] 验证在线目录的完整性、树序、类型组合、读取权限及双库事务回滚，接入共享客户端。
- [x] 用共享 Ktor 模拟传输验证工作区头、精确金额、分页标识、过期失效、迟到响应和发送失败，再切换实际会话装配。
- [x] 单条关联的采纳、拒绝和旧页失效已由双库验证，见 rust-server-migration。
- [x] 非投资目录、账户和收支变更与账本版本同事务提交。分类写入走 publish_categories，账户保存返回新账本版本，账户改名使旧导入预览失效。
- [ ] 建立跨端合同和失败测试矩阵，核对导入、收支、关联、投资及剩余调用方。

- [x] 身份合同测试先复现 token 解码失败、残缺响应替换令牌和错误凭据返回 422，再验证两端一致性。

- [x] ft-core 的 cash_query 已覆盖 38 位边界、极端指数、跨月、草稿与多币种合计。双库 cash-page.py 覆盖转账、筛选、游标、读事务、权限和工作区隔离。

- [x] 对照既有 2592 个投影样例验证金额、成员与角色、状态、时间和失败码，补覆盖稳定来源、退款分摊及无效图。

- [x] 生成收支查询合同，覆盖两端字段、分页标识、权限、错误和生成过期检查，再接入真实读事务与三端页面。

## 4. 构建

- [x] 移除 KtorCashCreationRepository 无会话绑定的构造与写入分支，记账、转账都传入工作区、身份、操作键和账户 ID。演示模式保留演示仓库。删除未调用的编辑计划路径反推。

- [x] 移除离线身份恢复、本地收支查询和写入后刷新回调。会话只按需打开未决操作和助手对话存储，旧请求不能向新工作区发布结果。保留投资共享的存储与 Worker。

- [x] D12 删除旧写集提交、状态、收据和临时诊断四个接口、Kotlin 写集模型及本地批次恢复。三端共用在线确认与收据恢复。拒绝版本 2 的本地批次引用和其他操作的收据，保留原操作键，不清理设备数据。确认前允许退出，提交后等待结果。HTTP 路由与入口清单共用方法提取，补齐 8 个串联方法，无运行时新增入口。

- [x] 删除 KMP 旧导入计划、关系发现、账户映射计算、写集构造与离线重试。单独保留共用的快照摘要、数词解析与上传上限。三端客户端只读取在线预览和结果。

- [x] 移除浏览器 Worker 的本地账单解析、预览、确认材料组装、按原文件重算及结果归档，删除三端对应适配。保留 HTTP、快照、账本和投资展示调用。旧界面测试迁至 Rust 服务，原生端共用同一上传逻辑，无界面变化。

- [x] 移除共享会话的 LedgerImportBatches、旧归档 SQL、离线预览及平台适配。三端均不再保存本地账单批次。Worker 的账单计算实现和结果类型待清理。

- [x] 移除 Compose 共享会话的本地导入任务、写集提交、结果拼装及平台压缩。旧归档读写和投资展示依赖暂留。三端共用在线导入，Web 另修正 JS 编译器无法解析的时区回退表达式，未改界面。

- [x] 移除旧 Kotlin CLI 的快照会话、导入账户操作、写入队列及专用恢复入口和测试。保留 Compose 依赖的传输、确认卡、收据及导入文件输入，旧写集服务端和设备端接口随 D12 退役。

- [x] 账本助手直接读取 Rust 目录、收支、汇总与详情。三端复用本地对话和脚本沙箱，读账与保存脚本结果前检查账本版本。确认卡将带偏移时间按原时刻转换为 UTC，通过原操作键和收据记账。打开助手和刷新不触发旧快照。

- [x] 独立正式流水选处理此项后展示实际变化，返回不写入，选更新或不更新直接处理该条。三端复用原详情面板、金额、投影账户及底部动作。手工保留字段不重复展示。

- [x] 三端在账户行显示将自动添加的币种。下一步按账户补齐再预览。提交前后目录有新缺项时先提示；文件变动可继续，缺币种拒绝不锁定账户选择。旧键无法确认时保留，其他已支持币种的选择可继续。

- [x] 工作区改名后，三端共享管理页按用户和工作区保留一次提示，其他页面状态仍随原会话销毁。

- [x] 正式导入在当前会话中用 Rust 的文件、预览、处理明细、收据和结果接口。确认前保存提交引用。账本版本变化时，先查询原操作，确定未提交后重新读取目录和来源，刷新预览。重新读取的目录替换旧名称、清除旧账户详情，保留未决操作和撤销记录。

- [x] 记账和转账的恢复记录与账本读取解耦。令牌摘要独立于未决操作登记，空读和命令完成后也能清理。

- [x] 投资账户和列表读取先复现工作区请求头缺失及旧结果仍可返回。两处复用会话作用域与在线凭据，关闭传输层自动清令牌。过时的成功结果和 401 均取消，当前 401 仍清令牌。Web、Android、iOS 共用仓库及读取入口，未改变界面、筛选或 CLI。

- [x] 草稿合并同时保留多项当前信息。先复现两个决定返回 400。按源流水、实例、类型和修订处理所选项，计划绑定正文和双向候选，原事务一起提交。版本、正文或归属改变时拒绝，未选择的来源更新随目标保留。

- [x] 支付项无法唯一对应时，双库先复现缺一项金额不能选择并入目标。保留目标资金和标识，只有唯一对应的支付项引用才迁移，其他保留为父引用。缺金额或同账户同额多项时保存来源分摊，支持之后保留当前信息。

- [x] 身份草稿合并先以反向关联候选复现 422。只处理未直接参加关联的两笔流水，保留其他流水的关联决定。比较整个决定组和关联候选，移动并停用原建议，按完整证明保留支付项，否则保留父引用。打开仅为有效候选的导入草稿时，空关联查询不允许提交，不再误报 422。

- [x] 正式收据按 ID 和原键复用同一解码逻辑，写集保留原摘要。rows、relations 按结果 ID 读一页，按当前版本批量找仍有效的收支。双库先复现按 ID 返回的结构与原键不同。Compose 通过原有请求层消费两库响应，覆盖 64 位计数和两种明细跨页。

- [x] 单笔记账及转账测试从失效的 Kotlin 服务采样改为 Rust 实际命令和原键收据。经正式 Compose save、resume 检查操作键、工作区、账户顺序、精确金额、失败收据及刷新版本。未改生产、UI 或跨端契约。

- [x] 分类测试接入两个 Rust 数据库的实际目录、创建、改名、排序、影响查询、确认删除和批量归类。校验请求正文、工作区、提交前目录版本、改名后路径和清空重放。测试侧使用实际客户端的 apiJson 处理现有额外响应字段，未改生产或 UI。

- [x] 账户及账本选项。Android 实测共享读取缺少 view=cash，已修正。三端正式选项共用 cash-ledger/catalog，删除没有调用方的旧客户端读取函数。双库实际响应验证创建、读取、停用、删除、账户列表与三种角色。Web、Android、iOS 共享命令读取受影响，现有在线页面路径和 UI 不变。

- [x] 身份草稿合并。先复现两库只允许另存，以及合并后原文件重传又生成一笔草稿。Rust 接通独立流水候选、原始财务验证、公共字段保护、未决问题与正反向候选转移、原编号别名、收据。保留目标类型和支付项。Compose 现有请求与响应改用双库实际样本。Web、Android、iOS 共享现有界面与请求，未修改客户端生产代码。

- [x] 已有身份草稿复用维护计划另存为一笔收支。后端在详情和提交验证当前绑定、账号、页指纹及活动归属，保留已有别名，按问题实例清除。同次转正式仍验证全部未决问题。疑似重复的银行流水可从导入计划生成此类草稿，再从详情合并到已有流水。

- [x] 正式流水独立保存账单提供的备注，收支手填值及清空保留。维护详情分别返回成员与收支，原文超长时沿用已有保护。对方账号与属性仍成组处理。

- [x] 维护计划分页按当前工作区、用户和有效计划读取。首屏 50 项，后续按状态筛选后分页，游标绑定计划和筛选。完整计划保留全部额外影响和提交范围。Compose 用真实关联、转账、换汇与分摊响应验证请求和收据。

- [x] 流水详情与来源测试改用工作区绑定的在线调用。分别采集草稿、同来源候选、消费、退款和含高精度数字的响应，直接保存原始 JSON。

- [x] Android 关联搜索、收支成员、直接草稿、删除测试统一读取 FT_PAGE_FIXTURES 下 Rust 实际响应。CLI 创建隔离工作区，脚本不保存凭据。双库分别验证工作区、成员状态、长整型、原键、草稿修订和同一组转账的删除前后结果。

- [x] LocalCashImportRecoveryTest 的三个无选择夹具分别记录第 9 版、第 8/9/10 版和第 9 版。保留原提交、落盘、退避、上限和保留文件断言。

- [x] 投资详情。旧 Rust 无法按组合 ID 查找，Compose 接受了其他事件。按 investment.json 生成双端响应和带工作区的调用，保留原来源字段和精确数量，采用已有收支账户类型与银证转账过滤。共享仓库沿用会话范围，Web、Android、iOS 均生效，不改页面、按钮、路由或 CLI。

- [x] 成员读取、角色更新和移除共用生成的身份合同。Rust 拒绝数组或重复角色并在原事务内调整权限。客户端固定原工作区，校验本人、成员列表、角色和移除对象。删除旧手写身份传输类和角色写入口。

- [x] 两个创建邀请入口先复现数组签发链接。请求仅接受对象，沿用有效期默认值、上下限和角色权限。Compose 保留 SDK 结果，要求工作区、签发角色与期限一致、令牌非空。生成响应、客户端结果及管理页状态不再把令牌写入对象字符串。

- [x] 流水来源回归使用正式在线调用，绑定原凭据与工作区，补全账本条目、来源和候选字段。未知、无更新、明确清空仍分别断言，另检查请求路径及两个身份头。

- [x] 邀请预览及接受生成两端调用、路由和预览响应。无工作区的成功响应和非法预览按协议错误处理，保留已是成员时的实际角色。Ktor 两个入口在映射到领域错误时将不存在及已使用的邀请归到现有失效状态。

- [x] 创建或切换后按原工作区 ID 改名、删除并校验响应。原接口接受数组删除，SQLite 可写超长名称，客户端接收旧名或未绑定工作区就发送。改用生成字段和请求，先检查对象、事务权限、准确确认名称和回传会话。

- [x] 生成创建和切换工作区的请求及响应。错误活动工作区先被当作成功，补齐生成模型、服务端路由、Compose 和 CLI 校验。成功 JSON、路径段编码与原有凭据管理不变。

- [x] 在线转账编辑复用真实 Rust 转账和账户测试准备。操作现有 Web 编辑器，验证转出金额联动转入金额、一次提交双端以及保存后返回详情。

- [x] Web、Android、iOS 共用导入页。修复冷启动预览已显示、账户尚未恢复时可以确认的问题。正式目录只请求一次，按会话重建页面，恢复账户操作后刷新列表。

- [x] 服务端按当前工作区代表流水的组成顺序返回已知账户，三端沿用账户列和预览分隔方式。单账户、金额与状态不变，未改 CLI。

- [x] Web 启动停止预加载账单计算 Worker，原本地入口仍可按需加载。Android、iOS 和共享层无需调整。

- [x] 按 shared/time-semantics 修正 Rust 在线导入预览与详情的发生时间。整秒和微秒统一使用账本的 UTC 偏移，数据库和 CLI 格式不变。

- [x] 批量删除先复现接口 501、CLI 缺命令、删除后全量刷新、分页残留和调拨关联失效流水。三端共用现有弹窗与列表刷新，服务端校验成员和关联、同一事务清理并发布新版本。

- [x] 分类 CLI 对照原命令和序列化器恢复六项分类操作及 cash categorize。复现命令缺失、清空说明返回空字符串、参数错误缺少 JSON。删除必须明确确认并携带两种版本及笔数，冲突时不自动重发。JSON 输出版本为十进制字符串，说明清空返回 null。

- [x] 收支单笔与批量分类从双库 400 assignments 和真实 Ktor 触发旧刷新开始，切换为显式选择、工作区锁、集合校验与一次发布。已保护且未变化的分类重复应用不推进版本。单成员同步拆分恢复值。双库每次只改一批，SQLite 物化选中的补丁集合。PostgreSQL 删除影响先按分类筛选条目，避免无统计信息时对全部成员反复扫描。

- [x] 在线删除分类复现两库公共分类漏计及三端共享旧名称确认。影响查询按流水去重，写事务校验版本和笔数，清空来源、收支、拆分恢复值中的分类并保留人工保护。三端共用原确认框，过期时关闭并刷新目录。

- [x] 按 D17 用 ft-server worker 隔离 PDF、XLS 和 XLSX，保留来源位置、原始行与本方卡号。PDFium 随镜像分发，启动和就绪探测检查可加载性。未扩展 CLI 命令及业务输出。

- [x] 分类创建、编辑和排序按工作区检查目录版本，写入与读取返回一致的名称路径。三端共享仓库保留写权限校验，成功后页面重读目录，不下载账本快照。沿用原有编辑窗口和反馈组件，刷新失败保留目录，提供刷新动作。CLI、DDL 不变。

- [x] 在线预览单笔详情，Rust 返回当前预计保存项的原始行、分摊和整笔引用。三端按列表项读取，只读，正式入口未切换。

- [x] 在线导入预览读取，按会话选择账户、创建、重新打开、筛选、翻页及查看处理明细，三端共享数据层已接。页面、详情、确认、编辑尚未接入。

- [x] 在线账单文件请求，三端共用创建和查询、追加、替换、移除请求。保持正式入口不变，不引入本地解析。

- [x] Rust 导入准备信息使用结构 6 的稳定会话及修订号，CLI 和三端共用账户建议。共享操作已生成，界面未切换。

- [x] 账户变更使用在线仓储，进入挂起调用前复制修改内容和币种列表，批量结果按输入账户验证。

- [x] 记账表单新建账户使用在线目录、创建、收据和当前账户读取。Web、Android、iOS 使用相同实现，保留既有入口和表单。
- [x] 三端正式详情使用 Ktor。原文随本次读取和条目版本加载，停止重复请求，版本不一致时不显示历史摘要。
- [x] Rust 单笔流水与同事务权限、问题及公共条目。生成契约和问题原因，Ktor 映射及严格读取。旧来源歧义和更新动作随写入迁移。
- [x] 生成来源读取契约，服务端同版本按条目选取来源，Ktor 仅做响应校验和映射。生产切换前须补齐 Rust 导入原文保存和单笔记录。
- [x] Rust 与 Kotlin 共用详情成员契约，Ktor 读取成员、版本和处理状态，详情页待单笔记录和来源接口就绪后接入。
- [x] 正式装配使用在线会话和 Ktor 收支分页、目录、整数版本。前台检查账本版本，切换工作区或拒绝访问时清除原列表。助手按需打开本地对话，账本数据使用在线接口。
- [x] 新增生成式 GET /api/v1/cash-ledger/catalog，按分页的同一读权限列出账户、分类和选项。共享 ViewModel 一次加载并丢弃过期请求的成功和失败。
- [x] 共享 Ktor 仓库支持在线收支分页，分页源传递首次响应的 snapshot。
- [x] Rust 的收支分页路由检查工作区与成员角色，事务读取两库的活跃事实，返回分页、选项和汇总。
- [x] 从 cash-ledger.json 生成两端类型和 Compose 请求。
- [x] 组成项关系和完整金额。部分镜像保留全部未镜像金额，退款必须分配至同一消费。
- [x] Rust 逻辑关系计算、退款分摊去重、成员角色和展示代表。接入时必须先校验组成项及金额基准，再绑定条目。
- [x] 收支筛选内核，含导入范围、账户组成项、分类、状态、类型、金额、关键词和当地日期。读取时校验分类归属。
- [x] 收支分页内核按排序时间和投影标识定位，序号请求用同一范围的定位标识复用完整汇总。
- [x] Rust 收支查询的筛选金额与月度汇总内核。
- [x] 身份合同生成。共享注册、登录、读取会话和退出的请求与响应，验证旧 access_token 字段与 Rust 不匹配、生成后未同步、认证失败及会话清理。
- [x] 共享在线请求层已覆盖请求发送失败、业务拒绝和写入结果未知。发送失败显示“网络异常”，结果未知使用原操作查询。
- [x] 三端共用在线准备、确认与恢复流程。Web 通过真实 Rust 服务验证工作区绑定、刷新恢复和本次待处理筛选。现金导入的旧计算、暂存与写集提交已移除。
- [x] 收支查询、编辑和关联操作使用 Rust 的在线接口。关联预览的付款组成展示沿用用户决定，未作调整。
- [ ] 投资计算与剩余存储依赖另行处理，当前范围排除投资。

## 5. 审查

- [x] 5a 与 5b 独立复核三端共享写入及命令契约。正式链路缺失工作区时不能发送，用户切换时取消，原操作键和恢复记录保留。演示仓库单独处理本地样本。无新增 UI、文案或样式。未发现本步阻断。

- [x] 在线会话独立 5a 和 5b 对照产品编码规范、契约与最终差异复核，未发现阻断。令牌、请求身份和代次保持隔离，关闭失败仍能清理原资源。无 UI 或持久化格式改动，UI 专项不适用。投资测试仅适配共用接口参数。

- [x] D12 独立 5a 产品、工程、安全、DX 与最终差异，5b 防劣化、契约与 UI 复用复审通过。修复收据 ID 正则错误，新增跨实例恢复。修正技能中关于 CSV、XLSX 不上传及旧接口的错误说明。对照主规格同步上传、暂存、等待和恢复场景。Hallmark 自查与独立设计复审确认全屏标题、进度和当前阶段沿用原组件及样式，移除不可用按钮和关联资源，术语搜索无残留。路由生成器仍按单行注册提取，未来改成跨行时需补解析测试。

- [x] 5a 与 5b 独立复核通过，抽出的共用函数与原实现一致，现有资金来源建议测试恢复所需的快照夹具。没有新增 DTO 或 UI。原写集请求和结果 DTO 随 Rust 路由下线。

- [x] 独立 5a 与 5b 契约复核指出 Worker JS 入口的多行导入被错误删除，导致保留的模块无法启动。恢复声明，补入口语法与真实浏览器重建检查，重审通过。账户重试验证补充目录刷新成功断言。无视觉或组件改动。

- [x] 独立 5a 及 5b 契约复核通过。没有删除已有数据库或清理设备文件，覆盖其他业务的存储、会话和密钥测试保留。正式 UI 和状态未改变。

- [x] 独立 5a 复核发现原导入夹具中还包含三项认证与退出并发测试。移至 SessionCacheRepositoryTest，覆盖原令牌、认证拒绝与清理期间同用户重新登录，重审通过。5b 契约审查确认正式入口无旧提交调用，检查脚本同时阻止旧路径常量。无 UI 变化，不涉及新组件和视觉复核。

- [x] Kotlin CLI 清理独立 5a、5b 通过。复审发现原收据续页回归仍有共享价值，已改为直接验证组装器的整包、多页、缺片、错收据及大整数版本。未改 UI 和 Rust 契约。

- [x] 助手独立 5a 及 5b 复审通过。修复首次加载依赖旧快照、筛选和版本错误无法返回脚本、传输失败误报助手不可用。403 和取消仍走会话处理。Hallmark 范围审查及文字自检沿用现有 StateMessage、重试位置及“网络异常”词条，无新增视觉元素和阻断。

- [x] 账单更新通过独立 5a 工程、产品、失败路径和设计复审，5b 复核契约与 UI 复用。修复全保留时误报原文更新、详情失败提前展示空计划、组合支付遗漏账户。Hallmark audit 按确认的原型检查返回、层次、间距、动作和用词，去掉重复确认。实际 Web 演示通过用户确认。

- [x] 自动补币种通过 5a、5b 独立复审，修复目录缺 ID 或新缺项未提示、恢复键阻塞无关预览、422 拒绝导致无法改选。Hallmark audit 和独立设计检查保留原行内提示及下一步操作，无新增按钮。复核术语、颜色、层次和共享布局。

- [x] 工作区改名反馈的 5a 工程、范围和独立设计复核、5b 组件复用复核无阻断。Hallmark audit 检查原有 Snackbar 层次、可读性、计时和位置。只复用“已保存。”，未改文案、协议或数据。

- [x] 在线导入及草稿经独立 5a 产品、工程、安全、最终差异和 5b codebase-degradation-review 调度的契约、UI 复用复审。已修正账户改名后仍提示原样确认、重新加载忽略新目录、过时账户详情仍可参与币种判断及提交后提示更新本机账本等问题。目录替换保留未决操作和撤销记录。页面复用原有导入步骤、错误区、明细、按钮和渠道名称。复审未发现剩余阻断。多份同渠道文件恢复后可能同名，仍按各自文件引用操作，未覆盖同名移除交互。

- [x] 恢复记录 5a 产品、工程、安全、最终差异与 5b 契约复审通过。复现最后一个令牌没有命令或离线身份时漏删库和密钥，补测试及独立登记。无 UI 变更。

- [x] 投资读取独立 5a 产品、工程、安全和 diff 复核发现同令牌切换后迟到 401 可清当前凭据。补齐响应前切换测试与凭据复查，5a、5b 契约复审通过。功能地图明确列表仍待接通。无组件或交互改动。

- [x] 同时处理草稿合并和账单更新的独立 5a 产品、工程、安全与最终差异复核及 5b 契约复核发现合并会忽略夹带的成员金额补丁。双库复现 200，改为单独或组合合并均拒绝非空成员补丁，增加多个保留决定及混入其他决定的回归，独立复审无剩余阻断。没有 UI 修改。

- [x] 身份合并保留原分摊的独立 5a 产品、工程、写入安全与最终差异复核、5b 防劣化与契约复核均未发现阻断。按建议补充部分唯一、部分不唯一时的候选迁移及实际提交 keep_existing 后目标不变。未修改 UI，组件复用审查不适用。

- [x] 反向关联候选的独立 5a 产品、工程、安全和最终差异复核与 5b 防劣化和契约复核发现证据键序误判、失效的引用挡住转正式。两库复现，改用无损数值结构比较，严格拒绝重复键、超深嵌套及内容不同的碰撞。转正式仅在不改支付项时允许保留失效引用。浏览器实测打开草稿的空关联请求返回 422，已修为只读结果，真实操作仍受原约束。各项复审通过。未改页面或交互，组件复用审查不适用。

- [x] 收据读取的独立 5a 产品、工程、安全与最终差异复核，5b 防劣化和契约复核均发现等锁期间切换工作区仍会返回旧结果。PostgreSQL 复现 200 后补读完复验，覆盖按 ID、按键及新旧明细。补关联翻页后两项复审通过。没有 UI 改动，组件复用审查不适用。

- [x] 单笔命令测试独立 5a 范围、工程与 5b 契约检查无阻断。GET 采样移除写请求头。保留成功与拒绝覆盖，增加恢复只查原收据的断言，不包含跨进程恢复。

- [x] 分类测试独立 5a 工程、范围和 5b 契约复核均无阻断。四项测试必须读取两库样本，保留旧断言并覆盖改名后的子级路径、批量分类及重复清除。

- [x] 账户读取及目录的独立 5a 范围、工程、权限、最终差异与 5b 契约评审无阻断。采样 GET 去掉无关操作键，写入仍比对实际请求、原操作键和收据。无 UI 改动。

- [x] 身份合并独立 5a 工程、产品、权限及最终差异，5b 防劣化与契约、UI 复用。已修复绑定修订溢出、无法映射的部分分摊、账号属性未配对和新增待处理事项未提示。反向候选沿用旧修订，处理时重读当前版本。补充别名被占用、目标删除后重传与 CLI processing 明细。复审无剩余阻断。

- [x] 身份草稿独立 5a 范围、工程、证据、事务安全、最终差异及 5b 契约审查发现筛选值及三个布尔标志可用错误结构。双库复现后补字段检查，复审通过。复用已有三端操作，无页面设计变化。

- [x] 账单备注独立 5a 范围、工程、写入安全和最终差异及 5b 契约审查发现用户填写备注会跳过原文派生。双库复现后改为正式流水单独派生并补手填及清空断言，复审通过。无页面调整。

- [x] 分页独立 5a 产品、工程、权限、差异及 5b 契约审查和复审无阻断。已补同工作区跨用户、待确认非空和首屏 51 项回归。沿用计划详情的到期检查，未另测自然时间到期。未改 UI。

- [x] 流水详情与来源独立 5a 范围、工程、数据保护、最终差异及 5b 契约审查无阻断。按建议将消费和退款分开采集并检查方向，避免覆盖。仅测试，无界面。

- [x] Rust 响应样本独立 5a 工程和 5b 契约复核通过。按建议增加删除后换目标、使用新版本预览的验证。只改测试，UI 复用不适用。

- [x] 旧恢复测试独立 5a 工程复核通过。版本顺序可识别漏算和重复执行。只改 Android 主机测试，无产品、契约、共享代码和 UI 变化，5b 不适用。

- [x] 投资详情独立 5a 工程、产品、安全、DX 和最终差异、5b 契约复核通过。补充来源与原编号矛盾、账户缺少 active 的拒绝测试，更新 Web 夹具和架构 §8.3。无页面变更，不涉及 UI 复用或演示。列表尚未接通。

- [x] 成员 5a 产品、工程、设计、DX、安全、最终差异和 5b 防劣化、契约及 UI 复用复核无阻断。按建议补交叉非法写入、Web 夹具保留修改及刷新后验证。切换工作区取消测试复用完整成员响应，避免在范围检查前因缺本人失败。复核者未代跑测试。

- [x] 创建邀请 5a 产品、工程、设计、DX、安全、最终差异与 5b 防劣化、契约和 UI 复用复审通过。修复时间无效、返回天数与默认请求不符仍进入分享，以及管理页对象字符串暴露完整邀请链接。原有两个时间格式与各自的失败用例均覆盖。复审者未代跑测试。

- [x] 流水来源测试 5a 工程、范围及最终差异审查，5b 代码库防劣化按现有合同复核。无阻断，未改生产逻辑、接口和 UI，复核者未重复执行测试。

- [x] 邀请 5a 产品、工程、设计、DX、安全及最终差异复审通过。已复用改名的空白处理，补 U+0085 和 U+001C。5b 通过代码库防劣化、契约和 UI 复用复审。首次测试只返回 HTTP 对象，未走 Ktor 先抛出的异常，已补两条真实宿主异常分支并统一转换，保留状态码、会话和已有提示。复审者未代跑实测。

- [x] 工作区改名与删除，独立 5a 产品、工程、权限、DX、范围和 5b 防劣化、契约复核。修复双库名称长度差异、旧名称被当作成功、Kotlin 首尾 U+0085 和 U+001C 与 Rust 不一致，回归与独立复审通过。本步不改页面。

- [x] 工作区入口独立 5a 产品、工程、安全、DX 和 5b 防劣化、契约复核发现 CLI 可接受数组形状的创建与切换结果。补响应对象及嵌套成员检查，独立复审通过。无界面调整。Web 测试首次创建的空账本模拟补齐后独立复审通过。

- [x] 转账编辑测试 5a、5b 复审通过。使用控件定位和状态断言。真实操作筛选能打开详情，但关闭弹层后 Wasm 无障碍树仍可能停在筛选。自动化仅给首次列表请求设置显示零金额，未覆盖筛选弹层，后续读写走真实接口。

- [x] 手工转账重启恢复。独立 5a 和 5b 发现冷启动时的自动提交可能被漏掉。监听已在再次打开账本前注册，表单关闭和分页验证后才断言，两项复审通过。仅更新 Web 验证。

- [x] 首笔记账的浏览器用例。独立 5a 和 5b 检查通过。移除测试对旧账本快照的依赖，沿用原页面控件，未改产品实现。

- [x] 独立草稿转正式。5a 增补换账户、同时分摊并转正式成功回归。5b codebase-degradation-review、contract-design-review 发现空字段对象和 JSON null 误判为未决来源，修复后保留对候选和实际来源内容的阻断。两项复审通过，无 UI 实现改动。

- [x] 直接保存与单笔记账。5a 范围、权限、原键重放与最终差异复审通过，已增加收据 ID 校验和详情已删或不可读回归。5b codebase-degradation-review、contract-design-review 发现按位置传数组会绕过对象契约。已在直接保存、分摊项和单笔记账拒绝，独立复审无剩余阻断。无 UI 改动。

- [x] 独立草稿保存。5a 复核产品范围、写锁、权限、幂等、DX 和差异。5b 执行 codebase-degradation-review、contract-design-review，无 UI 改动。两者发现公开 ID 不符合恢复指针格式、三种修订可能溢出、预览失败和计划失效后预留未释放。已修复并独立复审，无剩余阻断。直接 PATCH、转正式及跨成员编辑另验。

- [x] 导入目录独立复核。5a 处理会话隔离、目录重复读取和预览提前确认。5b 合同与组件复核处理账户列表残留、恢复时序及门禁，复审无阻断。沿用已有加载与重试控件，Hallmark 和设计复核范围为失败提示、重试与可用状态。

- [x] 组合支付显示已完成独立 5a、5b。修复严格解码的两处旧样例，补漏字段拒绝及重复和部分缺失账户断言。复审无阻断。Web、Android、iOS 共享 DTO、映射和显示逻辑，无新控件、资源或布局。

- [x] Web 启动脚本和诊断断言已独立复核 5a、5b。原动态加载与资源打包保留，无用户可见元素、接口或契约变化，未发现阻断。

- [x] 时间显示修复经独立 5a、5b 复核。发生时间沿用账本格式，原始时间不变，无新增权限、存储或 UI 契约，未发现阻断。

- [x] 收支删除独立 5a 产品、工程、安全、DX、设计和最终差异，5b 契约与 UI 复用。已修复删除成功后重读失败仍显示被删行和旧汇总，确认后立即清空，沿用已有骨架、网络异常和重试。按原有布局和 Hallmark 复查选择、弹窗、重试、空态，无新增视觉元素。补足每轮 200 条流水、审计身份和同源再导入。复审无阻断。

- [x] 分类 CLI 独立 5a 产品、工程、安全、DX 和最终 diff，5b 防劣化与契约评审。修复跨服务携带令牌、重定向、结果未知、可空字段缺失、错误码过滤、重复选择和帮助输出，复查无阻断。入口生成覆盖六个分类动作与归类。未改 UI，不涉及组件复用。

- [x] 收支分类设置与清除经 5a 产品、工程、权限、回滚、设计及最终范围复核和 5b 契约与 UI 复用检查。补充 D10 整数口径、失效成员、根和身份错位、Web 清除回归。Hallmark audit 发现完整路径重复末项，已按 ID 处理，保留同名上级。文字、术语、两行操作后的交互和视觉复查及独立增量复审通过。

- [x] 在线分类删除独立 5a 覆盖产品、工程、安全、交互、接口与范围，修复刷新成功后仍要求刷新的提示。5b 契约和 UI 复用发现已有其他分类时可能改写人工保护，已保留当前分类并把失效保护写成 JSON null，双库反例通过。两项静态复审无阻断。Hallmark audit 检查原弹窗、短提示和重选，复用现有组件、间距和操作颜色，文字及术语无新增问题，未做设备焦点验证。

- [x] D17 独立 5a 和 5b 复审通过。已修复无并发上限和旧查询串进入 HTTP 调试日志的问题。上传和独立解析在读取前共用 4 个名额，就绪探测独享 1 个，过载 503，读取限时 60 秒。日志只含请求方法和模板路径。未切换页面，无 UI 改动。

- [x] 分类在线维护独立 5a、5b 复审通过。修复相邻排序缺失、新建默认顺序、目录冲突后重试死循环和已保存但刷新失败时的重复提交与焦点风险。三端共享同一目录状态，读取失败时保留列表或编辑草稿，只允许刷新。复用 StateMessage、InlineError、现有刷新和网络错误文案。

- [x] 在线预览单笔详情，独立 5a、5b 发现同计划另一文件可能被误认，新增反例先失败，保留列表文件引用后整项校验，复审通过。

- [x] 在线导入预览读取，独立 5a、5b 发现可拼接笔数与原文件不符的汇总。创建和重新打开共用 Long 笔数校验，新增两条路径的反例，复审通过。

- [x] 在线账单文件请求，5a 工程与安全和 5b 契约独立审查发现错误响应能被当作替换或移除成功。已要求严格变更仅改变指定文件，修订增加一次，同修订追加只能幂等返回。反例修复前失败，独立复审通过。无 UI 改动。

- [x] Rust 导入准备信息独立 5a、5b 复审通过。并发上传替换暂存后重新鉴权读取，避免仍有效的会话误报已过期。上次选择不作为当前建议。

- [x] 账户变更独立 5a、5b 复审通过。共享请求先冻结再发送，未更改表单、组件、CLI 参数。

- [x] 账户创建独立 5a、5b 复审通过。旧会话迟到的 401 经测试可清除同令牌新会话，修复后创建、按 ID 读取和按键查询均在处理响应前验证会话归属。未新增 UI 和术语。
- [x] 详情 5a 工程、产品、设计和最终差异独立复审通过。修正旧金额混用、合并后重试、忙时重开与同版本重读。5b 合同及 UI 复用复审通过。Hallmark audit、术语和两种视口独立检查无阻断，沿用详情卡片与重试按钮。宽屏故障态和键盘焦点未单测。
- [x] 单笔查询独立工程与契约复审通过。候选账户已改按组成项序号及 ID 排序，双库逆序插入验证。缺条目、公共字段残缺、草稿被标为已确认均拒绝，手工清空值保留。无 UI 变化。
- [x] 来源查询独立工程与契约复审通过。已修复 JSON 数字精度丢失与缺字段被当成空值的问题，补测其他条目隔离。没有改页面，未覆盖大账本并发。
- [x] 详情成员独立工程及契约审查通过，无 UI 改动。按建议增加顺序、不可见记录、删除、跨工作区与性能验证。
- [x] 独立 5a 和 5b 复审通过。修复首屏筛选和刷新发送失败丢失已有内容、撤权后仍显示旧记录、相同身份重复登录合并状态、管理页读取撤权与轮询未绑定新实例。复用现有提示、重试按钮和页面状态，三端共享加载和错误语义，未新增组件。
- [x] 阶段 5a、5b 独立复审均通过。已修复同一工作区连续加载覆盖最新数据的问题。服务端直接返回祖先 ID 和名称，复用三端既有组件，未更改界面、交互或 CLI。
- [x] 独立 5a、5b 复审通过。已修复迟到的错误响应影响新会话的问题。三端共享数据层变化，无页面、视觉、CLI 或存储改动。
- [x] 收支读事务独立 5a、5b 复审通过。已修正越界时回显请求位置、实际前置数量单独截断，分类读真实修订。读端无剩余独立阻断。单条关联决定的条目合并、稳定来源和账本版本已修正。非投资写入的账本版本验证见阶段 3 和阶段 6。
- [x] 收支查询合同独立 5a、5b 复审通过。嵌套状态和月汇总漏字段曾沿用本地默认值，改在在线解码时逐层验证，保留旧页面解码。另验证定位范围、标识和行版本。未改 UI、CLI 或存储。
- [x] 组成项 5a 和 5b 独立复审通过。修正子项能覆盖父记录类型和子类型的问题。独立值与金额基准分离，未接入页面或写操作。
- [x] 收支投影内核 5a 和 5b 独立复审通过。修正发生及创建时间越界、同秒微秒先后和 UTF-16 来源键排序。暂不覆盖存储事实适配与页面。
- [x] 收支筛选 5a、5b 独立复审通过。修复已有分类但目录缺失时误判未分类，单独使用条目的分类标识。已比对字符折叠、大小写映射、字母范围和 603 项时区名称。实际接受名称还受内置时区库支持范围限制，与客户端的平台可用性检查一致。
- [x] 分页独立 5a 和 5b 契约复审通过。仅用版本号时，相同版本的另一工作区会沿用旧月份。已改为绑定工作区、筛选、时区、账本和规则版本的标识。HTTP 和三端切换时仍要覆盖过期重载。
- [x] 收支金额和月度汇总独立 5a 复审通过。币种尾部 U+001C 导致同一币种拆分，复现后统一处理金额和币种的空白字符。独立 5b 未发现阻断，已补有日期草稿及缺金额回归。范围限领域计算和浏览 delta，未改变存储、CLI、HTTP 或三端界面。
- [x] 身份接口独立 5a 与 5b 复审无剩余阻断。凭据类型错误返回安全的 400 invalid_credentials，缺省字段按空字符串验证。服务端路由、Rust 类型及客户端操作从同一源生成。Kotlin 要求响应包含用户 ID 与工作区列表。Web、Android、iOS 共用调用，无页面或视觉变更。
- [x] 立项范围独立复核无阻断。身份接口已接入生成与构建检查，其他接口待切换。
- [ ] 独立范围、工程、契约、UI 复用、设计、安全和最终差异复核。

## 6. 测试与 QA

- [x] 2026-12-21 19:44 CST，基线 e9c0f0ca3，隔离副本。转账请求绑定测试先编译失败再通过。双库 cash-page.py 响应供 FT_PAGE_FIXTURES。Gradle 离线 business-domain、business-contracts、client-operations jvmTest 共 576 项，shared:testAndroidHostTest 959 项通过，排除独立投资响应集成。shared 两个 Web 目标测试编译、androidApp:compileDebugKotlin、webApp:wasmJsBrowserDevelopmentWebpack 通过。标准 shared:compileKotlinIosArm64 和 shared:iosSimulatorArm64Test 缺 Xcode iOS 26.2 目标，临时副本直接链接同版 SQLCipher 4.20.0 后通过 911 项，未改仓库构建。Chromium 127.0.0.1:29763 走通转账编辑、关闭浏览器后查原收据和在线导入。首笔记账 1280×720 固定滚动未定位备注，1440×1050 完成创建账户、记账、编辑和模拟 503 后查原收据。Web 和原生共用操作入口，无设备 QA。

- [x] 2026-12-21 16:10 CST，HEAD 与基线 33ecc897a，暂存隔离。SessionCacheRepositoryTest 连续两次成员操作、连续记账在旧分支只发送一次，失败后转绿。compose 下 ./gradlew :business-domain:jvmTest :client-operations:jvmTest :business-contracts:jvmTest :shared:testAndroidHostTest :shared:compileTestKotlinWasmJs :shared:compileTestKotlinJs :webApp:wasmJsBrowserDevelopmentWebpack 通过，Android 主机 961 项。iOS 临时直接链接 SQLCipher 4.20.0，:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 913 项通过。排除投资真实响应集成，未跑真机。三端共享会话和在线请求，无界面改动。Chromium 127.0.0.1 端口 29763（1440×1050）、29764（1440×1100、960×900）7 项通过，覆盖登录、目录失败恢复、跨工作区、无效转账、响应中断查收据、Worker 和账户重试，无意外请求或控制台错误。身份生成检查、两项 change 严格校验、文档链接和差异检查通过。

- [x] D12 三端检查，2026-12-21 15:36 CST，基线 f072aed09。Gradle 关闭旧增量缓存后 business-domain、business-contracts、client-operations 的 jvmTest 共 576，shared Android Host 1010，iosSimulatorArm64Test 962 通过。投资服务集成排除。iOS Arm64 编译和模拟器单测通过，隔离副本直接链接同版 SQLCipher 4.20.0，标准 SwiftPM 打包缺少 Xcode 26.2 目标。Web JS、Wasm 测试编译和开发构建通过。Chromium 127.0.0.1:29763，1440×1050，compose-core-ui-workflows.e2e.ts 在线导入 4 项，覆盖目录重试、切换工作区、微信非法行、版本冲突、草稿和待处理。29764 Worker 与账户 3 项覆盖撤销币种、保存失败原键重试。等待页改动后重跑受影响的主流程，关闭禁用、Esc 留在等待页，入账后主动断开响应，按原操作读到同一收据，刷新仍为 1 笔正式和 1 笔草稿，无再次提交、旧接口或意外控制台错误。用户确认 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/waiting.png。

- [x] 2026-12-21 15:36 CST，HEAD 和基线 f072aed09，隔离暂存树。D12 的四个旧路径、两项恢复回归和等待页取消入口检查先失败，再通过。cargo build --locked、cargo test --workspace --locked 207 通过，投资 PostgreSQL 专项 1 项忽略且未计入。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus、fault、cli-e2e、legacy、category-cli，两库会话过期、cash-page、associations 通过。500 笔同向流水 SQLite 256 ms，PostgreSQL 800 ms，故障检查无载荷泄露。gen-entrypoints.py、gen-routes.py --check 覆盖 122 HTTP、54 CLI。online-client.py 通过。两个 change 与三个受影响主规格严格校验、增量链接和差异检查通过。

- [x] 2026-12-21 15:04 CST，基线和 HEAD 86f915674，暂存副本。online-client.py 先报 3 处再通过。Gradle :business-contracts:jvmTest 35、:business-domain:jvmTest 525、:client-operations:jvmTest 42、:shared:testAndroidHostTest 除缺环境的投资集成类外 1040 项通过。:shared:compileTestKotlinJs、:shared:compileTestKotlinWasmJs、:webApp:wasmJsBrowserDevelopmentWebpack 通过。同版 SQLCipher 直接链接副本 :shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test 992 项通过。Chromium 127.0.0.1 端口 29763、29764，同 Worker 清理视口和场景，首次检测到 ERR_NETWORK_CHANGED，保持断言重跑 7 项均通过。无存储或服务端变化。

- [x] 2026-12-21 14:54 CST，基线与 HEAD 0d78664c4，隔离暂存。online-client.py 先报 19 处再通过，Worker 导出与入口语法检查均先失败再通过。qa/web 下 npm run test:node 45 项通过。Gradle :shared:compileTestKotlinJs、:shared:compileTestKotlinWasmJs、:webApp:wasmJsBrowserDevelopmentWebpack 通过，:shared:testAndroidHostTest 排除缺投资环境的集成类后 1040 项通过，直接链接同版 SQLCipher 副本 :shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 992 项通过。Chromium 127.0.0.1 端口 29763、29764，1440×1050、1440×1100、960×900 和默认视口，共 7 项通过。验证共享 Worker 取消重建、账户重试复用原键并刷新目录、补币种再撤销、导入失败恢复、非法行、上传时关闭、预览和确认。主流程监测无意外控制台错误或旧接口调用，故障分支按测试注入。

- [x] 2026-12-21 14:39 CST，基线和 HEAD 6d3c3002a，暂存副本。python3 scripts/verify/online-client.py 先报 11 处，再通过。Gradle :shared:compileTestKotlinJs :shared:compileTestKotlinWasmJs 通过，:shared:testAndroidHostTest 除缺少投资环境的集成类外 1078 项通过。同版 SQLCipher 直接链接副本 :shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test 1030 项通过。未触及已验证的浏览器在线任务及后端，无新交互和数据库写入，不重跑浏览器和双库。

- [x] 2026-12-21 14:32 CST，HEAD 和基线 35d0a74ed，隔离暂存。python3 scripts/verify/online-client.py 先报 13 处再通过。Gradle :shared:compileKotlinJs、:shared:compileKotlinWasmJs、:webApp:wasmJsBrowserDevelopmentWebpack 通过。Android 主机初跑仅 4 项投资响应环境缺失，排除对应投资集成类，:shared:testAndroidHostTest 1108 项通过。以同版 SQLCipher 4.20 直接链接的副本 :shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test 1030 项通过，标准 SwiftPM 仍需 Xcode 26.2 可用目标。Chromium 127.0.0.1 端口 29761 导入 4 项、29762 助手 1 项通过，1440 宽，涵盖网络中断重试、换工作区、跳过非法行、确认后查看待处理和模拟模型授权。隔离环境 diagnostics/deprecated-usage 为空，未观测生产流量。

- [x] 2026-12-21 13:29 CST，基线 e1c3ef5c6。隔离副本以同一助手和清理后的源码验证 :client-operations:jvmTest 46 项、:webApp:wasmJsBrowserDevelopmentWebpack、:shared:testAndroidHostTest 812 项、:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 743 项，原生筛选 *Cash*、*Workspace*、*Assistant*、*Session*，iOS 沿用同版 SQLCipher 独立链接。Chromium 127.0.0.1:29761 在线导入 4 例及 29762 助手查账授权通过，导入测试期间 diagnostics/deprecated-usage 为零。非生产用量。

- [x] 2026-12-21 13:17 CST，HEAD 与基线 933686acf 加暂存助手。Web、Android、iOS 共用数据层和提示。:webApp:wasmJsBrowserDevelopmentWebpack、:shared:testAndroidHostTest（387）、:shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test（370）通过，测试筛选 *Assistant*、*Session*。iOS 隔离副本直接链接同版 SQLCipher，标准 SwiftPM 仍需 Xcode iOS 26.2 目标。Chromium http://127.0.0.1:29762，1280×720 首次目录断网后重试、查账户、打开和关闭工具明细通过，预期拦截一次请求。1440×1600 真实 Rust 和本机模拟模型验证查两账户、草稿未授权零写入、确认支出 36.50 元、收据、分类、汇总、流水组成和刷新恢复，无旧快照、重复写入、页面异常或 HTTP 错误。截图 assistant-network.png 在仓库外临时演示目录。未执行原生设备交互。

- [x] 2026-12-21 12:51 CST，HEAD 与比较基线 7f479befb。账单更新过滤、预览不自动提交和详情失败先失败后通过。:shared:testAndroidHostTest 和 :shared:iosSimulatorArm64Test 过滤 *Cash* 和 *Workspace*、:shared:compileKotlinIosArm64 通过。iOS 在隔离副本直连已有 SQLCipher，未跑设备交互和 SwiftPM 应用包。:webApp:wasmJsBrowserDevelopmentWebpack 后 Chromium 1440×1050，http://127.0.0.1:29762，专用 SQLite 合成账单。处理此项、返回、重新进入、更新和不更新都通过。两分支均保留手填备注，检查了数据库和请求失败记录。截图 update-real.png。未做窄屏交互。

- [x] 2026-12-21 12:38 CST，HEAD 和基线 b75396856，暂存区隔离构建。新增三类账户边界及文件修改用例先失败再通过。:shared:testAndroidHostTest 和 :shared:iosSimulatorArm64Test 过滤 *Import*、:shared:compileKotlinIosArm64 通过。因缺 iOS 26.2 平台，iOS 在隔离副本直连已有 SQLCipher 框架，未跑应用包与设备交互。:webApp:wasmJsBrowserDevelopmentWebpack 后 Chromium http://127.0.0.1:29761 的 compose-core-ui-workflows.e2e.ts 过滤在线导入从，4 项通过，1440×1050 选择 USD 账户，看到将自动添加 CNY，点下一步后两种币种都在，生成预览并重开处理明细。截图 automatic-currency.png。未见意外请求失败。

- [x] 2026-12-21 02:34 CST，HEAD 与基线 d7f75fd10，Playwright compose-core-ui-workflows.e2e.ts -g 在线导入从，Chromium 1440×1050，http://127.0.0.1:29761，四项通过。复用相同的 Compose 构建，Rust 服务端在隔离副本仅信任回环测试证书，使用本地 HTTPS 模拟 R2。验证请求失败后重试和切换工作区，微信转账缺方向时只含非法行与混合同单号消费两种情况，刷新后均能查看跳过原因，双账户预览恢复、改名后旧预览 409、查询原操作、重新预览、返回账户显示新名、确认、收据重开、筛选、分摊 40 和 60、清空再填及转正式。单文件只上传一次，未请求旧写集、快照或计算 Worker。预期断网和 409 之外，浏览器报告 Kotlin/Wasm memory 访问弃用提示，未见其他异常。Hallmark audit 与文字自检覆盖版本变化、准备、处理明细和草稿状态，复用当前层级和可访问名称。截图在仓库外 online-r2-demo 下的 changed、renamed、wechat-skipped、saved-draft 等 PNG。

- [x] 在线导入，2026-12-21 01:46 CST，HEAD 和基线 7182be589，隔离暂存区。./gradlew :business-domain:jvmTest --tests '*LocalCashLedgerInputTest*' 6 项、:shared:testAndroidHostTest 的 Import、FinanceApiClientTest、CashLedger、Draft 共 620 项通过。先复现重新预览未发出请求、仍显示旧名称和内部渠道代码。:webApp:wasmJsBrowserDistribution 通过。Xcode 缺少 iOS 26.2 平台，标准 SwiftPM 配置失败。在隔离副本使用本机已有 SQLCipher.xcframework 链接，:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 1141 项通过。不修改仓库构建配置。安装相应平台后需按标准流程重跑。未做原生设备交互。FT_TEST_PDF=1 python3 scripts/verify/cash-page.py 在 SQLite 和 PostgreSQL 18 专用测试库通过，覆盖分摊、草稿、版本、提交恢复及实际汇总。

- [x] 2026-12-21 00:09 CST，HEAD 和基线 ba49afe56。隔离暂存 shared:testAndroidHostTest 会话、SQLite 和恢复 113 项通过，Web 生产构建通过。Chromium 390×844，http://127.0.0.1:29761 登录、创建工作区、新增 15.80 元、模拟提交成功后断连、重载后原键查询，收据相同，只发一次命令，无快照请求，只有注入的网络错误。三端共用恢复实现，iOS 标准构建因缺少 Xcode 26.2 目标失败，隔离副本直接链接相同 SQLCipher，shared:compileKotlinIosArm64 和 iosSimulatorArm64Test 1111 项通过。安装目标后按原配置重跑。不涉及服务端或设备交互。

- [ ] da3ca061d 加本步，Android 主机全量 1237 项中 1233 通过，旧 Kotlin 投资列表、持仓、刷新和推送 4 项仍需真实响应文件或服务。列表候选实现单独验证，CLI 契约决定后再切换，持仓流程仍待接入。安装 Xcode iOS 26.2 目标后按项目原配置重跑共享 iOS 验证。

- [x] 2026-12-18 03:40 CST，HEAD 与比较基线 da3ca061d 的隔离暂存。JVM 业务契约、领域和客户端操作测试、两个模块 iOS 编译和模拟器测试、shared:testAndroidHostTest 投资、会话和账户相关 306 项、webApp:wasmJsBrowserDistribution 通过。隔离目录依赖残缺，用 yarn install --offline --force --ignore-scripts --frozen-lockfile 恢复后重建。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、建工作区，ft 创建证券账户并导入一笔，打开投资流水确认两个请求都携带原工作区，HTTP 200、无控制台错误。仅验证身份与请求，响应仍缺正式分页字段。标准 iOS 在 dumpXcodebuildArgs 缺 26.2 目标，临时副本直接链接同版 SQLCipher 4.20.0 后 shared:compileKotlinIosArm64 和 iosSimulatorArm64Test 1108 项通过，未做设备交互。两项变更严格校验及 diff 检查通过。

- [x] 2026-12-18 03:17 CST，HEAD 与比较基线 fcc79f214。独立索引 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期及 cash-page.py 通过。合并一次、保留两项更新的预览和收据都计三项，保留流水一笔。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、单独合并、返回详情无请求或控制台错误。组合操作通过双库 HTTP 与 :shared:testAndroidHostTest 维护计划、收据专项验证，Web 没有组合操作入口。Android 全量 1235 项中 1231 通过，未跳过，投资流水和组合四项仍待替换旧服务样本。

- [x] 2026-12-18 03:10 CST，HEAD 和比较基线 1350f2898。保留原分摊的独立索引 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期、cash-page.py、Android 共享层维护计划与收据专项通过。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、打开分摊缺金额的候选草稿并合并，保留目标 40 元和 60 元两项及来源缺失值，候选改指父流水，只提交一次，无控制台或网络错误。仓库外截图 merge-parent.png。

- [x] 2026-12-18 03:04 CST，HEAD 与比较基线 7ad5c7bf8，反向关联候选独立索引 cargo build --locked、cargo test --workspace --locked、路由与入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期、cash-page.py、associations.py 以及 Android 共享层维护计划和收据专项通过。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、打开导入草稿、选中已有草稿合并、保存并刷新通过。空关联请求成功，只提交一次，40 元对应候选已改指目标并失效，无控制台或请求错误。截图在仓库外 reverse-merge.png。

- [x] 2026-12-18 02:40 CST，HEAD 与比较基线 bb9762cdd。收据独立索引 cargo build --locked、cargo test --workspace --locked、路由与入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库会话过期和跨域、cash-page.py 通过。四条 PostgreSQL 等锁撤权返回 403，删除流水不再提供跳转。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --rerun 收据专项通过，全量 1235 项中 1231 通过、无跳过，投资流水一项及投资组合三项仍依赖旧服务，待接 Rust 后重跑。

- [x] 2026-12-18 02:29 CST，HEAD 和比较基线 30cfef71d，独立索引。cash-page.py SQLite、PostgreSQL 18 page_test 各 12 笔普通、66 笔转账成功、2 笔失败收据、21 次请求拒绝。:shared:testAndroidHostTest --rerun 对应两项通过，全量 1235 项通过 1230、投资列表和持仓 4 项失败、收据 1 项跳过。仅改采样与主机测试，不涉及原生和浏览器实现，无需重建。

- [x] 2026-12-18 02:22 CST，HEAD 和比较基线 224a26a95。独立索引 cash-page.py SQLite、PostgreSQL 18 page_test 通过。:shared:testAndroidHostTest --rerun 分类四项通过，全量 1235 项通过 1228、失败 4（投资列表及持仓）、跳过 3（记账、转账与收据）。仅测试数据及 Android 主机测试变化，Web、原生生产代码及共享层无变化，无需重复编译和浏览器验证。

- [x] 2026-12-18 02:19 CST，HEAD 和比较基线 cc21be7b6，独立索引。cash-page.py 在 SQLite 与 PostgreSQL 18 page_test 通过。Android 主机账户、账本选项和相关导入 204 项通过，全量 1235 项通过 1224、失败 4（投资列表及持仓）、跳过 7。生成身份合同检查，三模块 JVM 测试、合同和客户端 iOS 编译及单测、Wasm 生产构建通过。shared 在外部副本沿用本机 SwiftPM 的 SQLCipher 4.20 framework，iosArm64 编译与 iOS 模拟器单测 1106 项通过，缺 iOS 26.2 的默认构建不计通过。Chromium 1440×1050，http://127.0.0.1:29745 注册登录、加载目录、草稿合并和刷新通过，无控制台或请求错误。服务端生产代码无变更。

- [x] 2026-12-18 02:08 CST，HEAD 和比较基线 b16736475，独立索引。cargo build --locked、cargo test --workspace --locked 112 项、clippy --workspace --all-targets（既有警告）、路由及入口清单、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli 89、legacy 119、双库会话过期与工作区预检通过。cash-page.py 两库通过正式与草稿目标、原文件重传、绑定上限、修订过期、候选碰撞、同键重放、写收据失败回滚。Chromium 1440×1050，http://127.0.0.1:29745 注册登录、导入两笔、合成候选、处理此项、并入所选收支、查看新事项、确认、重读目标通过，前后均 12 点，单次提交，无控制台和请求错误，截图 merged-after.png。Android 主机 KotlinMaintenancePlanResponseIntegrationTest 通过，全量 1235 项通过 1221、跳过 10、失败 4（投资列表及持仓仍依赖旧服务）。未改原生实现，未重跑 iOS 和设备。

- [x] 2026-12-18 01:32 CST，HEAD 和基线 2691468f1。独立索引 cargo build --locked、cargo test --workspace --locked 105 项、入口和路由、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119 及会话检查通过。双库 cash-page.py 验证绑定、稳定证据、创建时间、候选、文档冲突、部分清除、写收据故障回滚及重放，草稿不计支出，转正式仅计一次。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 两项通过，全量 1235 项中 1220 通过、5 项合并及投资失败、10 项跳过。Web Chromium 1440×1050，http://127.0.0.1:29745，注册建工作区后 CLI 导入合成草稿，测试库插入身份问题，打开详情、处理此项、另存为一笔收支，请求一次、原 ID 仍是草稿且仅清除身份问题，无控制台或 API 错误。截图 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/independent-after.png。共享运行代码不变，未运行原生设备交互。

- [x] 2026-12-18 01:17 CST，HEAD 和基线 2118aeccf。独立索引 cargo build --locked、cargo test --workspace --locked 105 项、路由和入口检查、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119 及双库会话检查通过。cash-page.py 双库覆盖自动、手填、已保护、清空、已清空及收据重放。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 的来源更新测试通过，全量 1235 项中 1219 通过、6 项身份和投资失败、10 项跳过。Web 和原生端复用相同 DTO，未改三端实现及交互，无浏览器或设备验证。

- [x] 2026-12-18 01:06 CST，HEAD 与基线 e02af6ebc，独立索引。cargo build --locked、cargo test --workspace --locked 105 项、入口及路由检查、SQLite run-all.sh 和 PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119、两库会话过期和预检通过。双库 cash-page.py、associations.py 通过，万笔搜索各五次最高 348 和 254 毫秒。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 三项通过，全量 1235 项中 1218 通过，7 项来源、身份、投资集成失败，10 项跳过。Web、Android 和 iOS 共用现有请求，未改客户端运行代码和页面，本步不涉及浏览器或设备操作。

- [x] 2026-12-18 00:54 CST，HEAD 与比较基线 5d0fc843e。独立索引 SQLite 和 PostgreSQL 18 的 cash-page.py 通过。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --tests *KotlinRecordDetailResponse* 两项通过，原 29 位订单号和 21 位小数完整。全量 1235 项中 1215 通过，10 跳过，另 10 项维护和投资集成仍失败。仅 Android 主机测试及采样调整，无三端生产代码影响。

- [x] 2026-12-18 00:47 CST，HEAD 与比较基线 c810f9637，独立暂存。Rust 在 SQLite 和 PostgreSQL 18 专库执行 scripts/verify/associations.py 和 cash-page.py 成功，启用 FT_PAGE_FIXTURES 和 FT_TEST_PDF=1。./gradlew :shared:testAndroidHostTest 指定 KotlinAssociationResponse、KotlinCurrentProjectionResponse、KotlinDeletionResponse、KotlinDraftSaveResponse 集成测试 4 项均通过。全量 1235 项中 1213 通过、12 项依赖旧夹具或运行服务失败、10 项跳过。仅测试，无需 Web 和原生 UI 验证。

- [x] 投资详情 Chromium 1440×1050，http://127.0.0.1:29745 注册、刷新、建账本、CLI 写入交易、点开和关闭两次。列表用测试数据，账户及详情由实际 Rust 服务提供。核实原工作区请求、路径中冒号与斜杠、数量及手续费，控制台和请求无报错。截图 investment-detail-web.png、investment-closed-web.png。390×844 夹具冒烟连续三次通过。未执行原生设备交互。

- [x] 2026-12-18 00:34 CST，HEAD 与基线 b9c5fdeec，投资详情隔离暂存。cargo build --locked、cargo test --workspace --locked、生成模型、路由和入口 --check、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus/fault/cli-e2e/legacy（131/118/89/119）、双库会话与 investment-evidence.py 通过。Gradle 离线 business-contracts、business-domain、client-operations JVM 测试，合同与调用 iOS 编译和单测、shared:testAndroidHostTest 相关 117 项、另跑 12 项含 FT_PAGE_FIXTURES 双库实际响应解码、webApp:wasmJsBrowserDistribution 通过。标准 iOS 仍缺 Xcode 26.2 平台，临时副本链接同版 SQLCipher 4.20.0，shared:compileKotlinIosArm64 和 shared:iosSimulatorArm64Test 1106 项通过。Android 扩大到 Cash 相关 448 项有 3 个旧 LocalCashImportRecoveryTest 计数断言失败、2 项跳过，旧版独立 git archive 同样 3 项失败，另查。

- [x] 成员管理，2026-12-17 23:49 CST，HEAD 与比较基线 7c8868756。隔离暂存区 compose/rust 执行 cargo build --locked、cargo test --workspace --locked（104 项）、三个生成检查、scripts/verify/run-all.sh 通过。SQLite 和真实 PostgreSQL 18 专库（FT_TEST_POSTGRES_URL 指向 _test）执行 corpus、fault、cli-e2e、legacy、session-expiry 和 workspace-matrix.py 通过。20 轮 SQLite／PostgreSQL 成员查询 p95 为 4.24／23.93 ms，角色写入 3.80／9.29 ms，移除 3.04／9.76 ms。compose 执行 ./gradlew --offline --max-workers=3 -Pkotlin.daemon.jvmargs=-Xmx4608M -Pkotlin.incremental=false，business-contracts、business-domain、client-operations 的 jvmTest，合同和客户端的 compileKotlinIosArm64、iosSimulatorArm64Test，shared:testAndroidHostTest（FinanceApi、Workspace、Access、Session、ApiContracts、Invitation），webApp:wasmJsBrowserDistribution 通过。标准 shared iOS 验证仍需 Xcode 26.2 构建目标。临时副本直接链接同版 SQLCipher 4.20.0，:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 全量通过，未做设备交互。Android 范围 398 项，shared iOS 临时构建 1105 项。三端共用新合同及原有呈现。Chromium 在 http://127.0.0.1:29745 注册、创建账本，1440×950 在管理页创建编辑邀请，另一个账号加入。修改角色为仅可查看，截图 member-roles-check.png，刷新后再次读取，取消移除后再确认，刷新仅剩本人。无非预期网络或控制台错误。夹具覆盖取消不写、确认移除及防重复邀请。双 change 严格校验、diff 检查。

- [x] 创建邀请，2026-12-17 23:37 CST，HEAD 和比较基线 9e86d1609。隔离暂存区 compose/rust 执行 cargo build --locked、cargo test --workspace --locked（104 项）、三个生成检查、scripts/verify/run-all.sh 通过。SQLite 和真实 PostgreSQL 18 专库（FT_TEST_POSTGRES_URL 指向 _test）执行 corpus、fault、cli-e2e、legacy、session-expiry 和 workspace-matrix.py 通过。两个端点均拒绝数组和空期限，无落库。20 轮创建邀请 p95 分别 9.58／11.82 ms。compose 执行 ./gradlew --offline --max-workers=3 -Pkotlin.daemon.jvmargs=-Xmx4608M -Pkotlin.incremental=false，business-contracts、business-domain、client-operations 的 jvmTest，合同和客户端的 compileKotlinIosArm64、iosSimulatorArm64Test，shared:testAndroidHostTest（FinanceApi、Workspace、Access、Session、ApiContracts、Invitation），webApp:wasmJsBrowserDistribution 通过。标准 shared iOS 验证仍需 Xcode 26.2 构建目标。临时副本直接链接同版 SQLCipher 4.20.0，:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 全量通过，未做设备交互。Web、Android、iOS 共用管理页请求，展示和交互未改。Chromium 在 http://127.0.0.1:29745 注册并创建账本，1440×950 进入管理、创建可编辑链接，检查工作区、角色、七天期限、复制入口，再打开预览。无非预期网络和控制台错误，夹具验证防重复和权限显示。双 change 严格校验、diff 检查。

- [x] 2026-12-17 23:22 CST，HEAD 和比较基线 607f1bf16。隔离暂存区 compose 下 ./gradlew --offline :shared:testAndroidHostTest --tests *CashSourcePresenceApiTest* --tests *FinanceApiClientTest* 21 项通过。临时副本直接链接已缓存的 SQLCipher 4.20.0 模拟器框架，:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 1105 项全部通过。仅共用测试变更，无 Web 或原生应用行为变化，无需浏览器、设备交互或数据库测试。标准 SwiftPM 构建仍待 iOS 26.2。

- [ ] 本步标准 shared:compileKotlinIosArm64 及 shared:iosSimulatorArm64Test 因 Xcode 无 iOS 26.2 构建目标停在 dumpXcodebuildArgs。独立临时副本改为直接链接 SwiftPM 已解析的同版 SQLCipher 4.20.0 XCFramework，未改仓库配置。设备架构编译及邀请同范围 iOS 单测通过。全量测试见流水来源夹具验证。安装匹配平台后重跑标准流程。未执行设备交互。

- [x] 邀请预览和接受，2026-12-17 23:19 CST，HEAD 与比较基线 a0a6deb7d。隔离暂存区，compose/rust 下 cargo build --locked、cargo test --workspace --locked（104 项）、三个生成检查、scripts/verify/run-all.sh 通过。SQLite 和显式 PostgreSQL 18 专库 _test 跑 corpus、fault、cli-e2e、legacy、session-expiry 和 workspace-matrix.py，匿名预览、限时、并发消费、重复使用和本人会话通过。20 轮预览 p95 为 2.14／2.20 ms，接受为 7.46／9.99 ms。三端共用数据映射，无界面组件或文案改动。compose 下 ./gradlew -Pkotlin.incremental=false --offline 跑 business-contracts、business-domain、client-operations 的 jvmTest，合同及客户端的 compileKotlinIosArm64、iosSimulatorArm64Test，shared:testAndroidHostTest（FinanceApi、Workspace、Access、Session、ApiContracts、Invitation），webApp:wasmJsBrowserDistribution 通过。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、创建工作区、匿名预览、接受另一工作区邀请、进入对应账本，再访问原链接及不存在的邀请，分别收到 409 和 404 并提示索取新链接，控制台和网络无非预期错误。390×844 夹具覆盖换账号、预览和接受时已使用、接受时过期。OpenSpec 双 change 严格校验及 diff 检查。

- [x] 2026-12-21 12:23 CST，HEAD 与基线 5207e65dd。改名反馈演示通过用户确认。隔离暂存区 :webApp:wasmJsBrowserDevelopmentWebpack 和 :shared:testAndroidHostTest --tests '*Workspace*' 通过。Chromium 1440×1050 在 http://127.0.0.1:29761 注册登录并改名，PUT 200，新名与提示同时显示，8 秒内消失，刷新不重放，截图 workspace-renamed.png。Xcode 缺 iOS 26.2 平台，标准 SwiftPM 失败。隔离副本链接已有 SQLCipher 4.20.0 后 :shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test --tests '*Workspace*' 通过。未跑设备交互和提示期间切换工作区。

- [x] 2026-12-17 22:52 CST，HEAD 和基线 119e5f565，工作区改名、删除独立暂存快照。cargo build --locked、cargo test --workspace --locked、生成合同、路由和入口 150 项通过。SQLite run-all.sh、PostgreSQL 18 测试库 corpus 131、fault 118、cli-e2e 87、legacy 119 和双库会话过期及工作区预检通过。workspace-matrix.py 两库各 20 次含权限、错误工作区、非对象确认、长度、回滚。每次 1000 活动会话、1000 流水、50 账户，删除 p95 分别 50.40 / 124.85 ms。共享请求影响三端。Gradle 增量编译无法解析 Role，隔离副本以 -Pkotlin.incremental=false 通过业务合同、领域与客户端 jvmTest，合同与客户端 compileKotlinIosArm64、iosSimulatorArm64Test，shared:testAndroidHostTest 的 FinanceApi、Workspace、Session、Access 和 ApiContracts，以及 webApp:wasmJsBrowserDistribution。未运行原生设备交互。Chromium 1440×1050 http://127.0.0.1:29745 登录、创建和切换两工作区、管理页改名、按完整新名称删除，刷新回原账本，CLI workspace list 验证剩余工作区。请求与控制台无异常。已保存的名称正确，原有管理页未显示短暂反馈，单列下步，截图在仓库外 workspace-renamed.png。

- [x] 2026-12-17 22:34 CST，HEAD 和基线 60c05e4a1，工作区创建与切换隔离索引。通过 python3 rust/scripts/gen-identity.py --check、路由和 148 项入口检查、cargo build --locked、cargo test --workspace --locked、SQLite run-all.sh 与 PostgreSQL 18 测试库 corpus 131、fault 118、cli-e2e 87、legacy 119 和双库会话过期及工作区预检。临时 HTTP 服务返回数组时两条实际 CLI 命令从错误改写状态转为 protocol_error，状态文件不变。共享客户端影响三端，Gradle :business-contracts、:business-domain、:client-operations 的 jvmTest，合同和客户端 compileKotlinIosArm64、iosSimulatorArm64Test，:shared:testAndroidHostTest 身份、会话、工作区和合同用例及 :webApp:wasmJsBrowserDistribution 通过。Chromium http://127.0.0.1:29745 1440×1050 注册、创建、CLI 登录创建另一本账、浏览器切换和刷新，账本范围正确，截图在仓库外 workspace-current.png。compose-access.e2e.ts 中英文首次创建 390×844 至 768×900 通过。无异常请求或控制台错误。未运行原生设备交互，未构建 iOS 应用包。

- [x] 2026-12-17 17:06 CST，HEAD 和基线 ef43feafd。Web 测试变更不改变 Android、iOS 或共享实现。Chromium 1440×1050，http://127.0.0.1:29743/，实际关闭隐藏零金额，打开转账、把 5.80 改为 12.34 并保存，账本双端金额和版本正确。npm run test:node 44 项、compose-core-ui-workflows.e2e.ts 转账编辑连续三次及与冷启动和首笔记账一起运行通过。pair-amounts.png、pair-saved.png 与 trace.zip 在仓库外。跟踪中无失败请求和页面异常，控制台有一条 Wasm memory 弃用提示。

- [x] 2026-12-17 16:34 CST，HEAD 与基线 abc21fb15。原账户准备请求缺工作区，修正后 Chromium 1100×950，http://127.0.0.1:29743，node scripts/run-compose-playwright.mjs compose-core-ui-workflows.e2e.ts -g 手工转账写入时 通过。独立浏览器目录写入转账 5.80 后截断响应，退出并停用转出账户。重启再次保存只查询同一收据，没有重发。在线账本一组转账，两端金额和账户一致。仅 Web 测试代码，无原生或共享实现变更。

- [x] 2026-12-17 16:27 CST，HEAD 与基线 92a1d630a，Rust 财务编辑工作树对应 64081df8c。Chromium 390×844，http://127.0.0.1:29743，node scripts/run-compose-playwright.mjs compose-core-ui-workflows.e2e.ts -g 首笔记账内创建账户 通过。新建账户后保留 15.80 元并预选账户。改成 16.25 元及交通费，模拟保存响应 503 后按原键恢复同一收据，仅一次提交，详情和原支付项均为 -16.25。截图 first-booking-account.png、updated-entry.png。仅 Web 验证代码，无原生或共享实现变化。

- [x] 2026-12-17 15:37 CST，HEAD 与基线 c2d4c95ab。暂存区隔离 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115、会话过期与 CORS、双库 cash-page.py 通过。由 400 到转正式成功，覆盖账户失效、相抵分摊、来源、写入失败回滚、原键重试、身份保留和汇总只增加一次。工作树 ActualDraftTest 经 :shared:testAndroidHostTest --rerun 实连双库通过。Chromium 1440×1050 在 http://127.0.0.1:29743 工作树在线导入两笔，选账户、预览、提交、查看待处理，实际拆分 40 和 60、保存草稿再确认保存，待确认标记消失，未触发旧写集。截图 saved-draft.png、finalized.png 在临时 final-results。保存后转正式前仍显示缺少金额，另修。两份变更 openspec validate --strict、git diff --check 通过。

- [x] 2026-12-17 15:21 CST，HEAD 与基线 d5db4933d。隔离暂存区 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115、双库会话过期、CORS、cash-page.py 通过。两库先复现正式流水转草稿和数组写入均返回 200，再验证拒绝、角色、修订、原键并发、注入结果写入失败、重读已删除或暂不可读。工作树 ActualDraftTest 临时 :shared:testAndroidHostTest --rerun 实连两库通过。两份变更 openspec validate --strict、git diff --check 通过。三端继续共用原请求，未改界面或 CLI。

- [x] 2026-12-17 15:06 CST，HEAD 与基线 b6e7fead9。隔离暂存区 cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 116、双库会话过期与 CORS、cash-page.py 通过。保存预览原返回 400，版本触顶原为 SQLite 200 和 PG 503，现三类版本均拒绝且无收据。验证并发原键、失效账户修订、回滚、角色、来源和实存分摊。工作树临时 ActualDraftTest 经 :shared:testAndroidHostTest --rerun 实连双库，ScopedCashMaintenanceRecoveryStore 原失败，现可重载指针、查询、提交并重读。两份变更 openspec validate --strict、git diff --check 通过。只改 Rust，三端共用同一请求，无客户端 UI 改动。

- [x] 2026-12-17 13:53 CST，基线 e6ed8f0c5。隔离暂存区在 compose 执行 ./gradlew :shared:compileKotlinWasmJs :shared:testAndroidHostTest（CashImportBlockingFailureTest、ImportAccount*、ImportTask*），224 项通过。Chromium 1440×1050 在 http://127.0.0.1:29743 执行 compose-core-ui-workflows.e2e.ts 的「在线导入目录请求失败后可重试」，从空账本进入，拦截首次目录请求，显示网络异常，重试后可添加文件。截图 import-offline.png。共享 iOS 编译仍需 Xcode 提供 iOS 26.2 目标。

- [x] 2026-12-17 13:46 CST，以 5c8c5fffb 为基线，组合账户与在线导入接线在工作树联测。Chromium 1440×1050，127.0.0.1:29743，compose-core-ui-workflows.e2e.ts 的两条在线导入流程通过。账本行展示“余额、花呗”、本地 1 月 1 日 00:01、草稿待补充和 -100 CNY，清除待确认后显示两笔。截图 tmp.gEq7ci3vpJ/import-demo/pending.png。预期的目录中断外未见业务请求错误，控制台有 Kotlin Wasm memory 访问弃用提示。沿用现有账户列与文案，Hallmark audit 范围内无新增 critical 或 major。

- [x] 组合支付账户，2026-12-17 13:44 CST，HEAD 与比较基线 5c8c5fffb。cash-page.py 在 SQLite 和 PostgreSQL 18 page_test 先复现 component_accounts 缺失，修复后隔离暂存内容两库通过。隔离验证 gen-identity.py --check、cargo build --locked、cargo test --workspace --locked（86 项）、SQLite run-all.sh、PostgreSQL corpus / fault / cli-e2e / legacy（131 / 118 / 89 / 116）、会话过期与跨域检查通过。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest（42 项）与 client-operations:jvmTest（49 项）通过。共享 iOS 应用仍受构建目标限制。

- [x] 2026-12-17 13:21 CST，基线与 HEAD 88115c8ed。在 compose/qa/web 执行 node --test tests/compose-startup*.node-test.mjs，预加载负例先失败，修改后 9 项通过，含 Chromium 正常启动、缺少 Wasm 能力和首屏。仅 Web 脚本变化，原生和双库不受影响。

- [x] 2026-12-17 13:17 CST，以 HEAD 279cc0ea1 为基线。cash-page.py 在 SQLite 和 PostgreSQL 18 page_test 先复现 12 点账单返回无时区的 04 点，修复后预览与详情均返回 04:00:00+00:00。隔离暂存内容运行该脚本、cargo build --locked、cargo test --workspace --locked、SQLite run-all.sh、PostgreSQL corpus / fault / cli-e2e / legacy（131 / 118 / 89 / 116）、双库会话过期和跨域检查均通过。正式页面冒烟随接线执行。

- [x] 收支删除跨端检查。Web、Android、iOS 共用仓库和列表状态。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest 相关 889 项中 886 通过、3 跳过，业务与请求模块 JVM 测试、合同与请求模块 iOS 编译和模拟器单测通过，Android 主机 Ktor 直连双库通过。shared iOS 仍受下述 Xcode 26.2 目标缺失限制。Playwright Chromium http://127.0.0.1:29743 1440×950，compose-core-ui-workflows 分类测试走通两笔选择、取消、重新查看影响、确认、模拟列表请求失败、重试和空态，无整本下载。仓库外截图 category-demo/{delete-impact,deleted-offline,deleted}.png。仅预期列表请求中断，未做原生设备交互。

- [x] 收支删除，2026-12-17 12:55 CST，HEAD 与比较基线 c6a1e731c。隔离暂存内容 cargo build --locked、cargo test --workspace --locked 86 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 116，双库 category-cli.py、session-expiry.py、cash-page.py 通过。断言同源重导生成新 ID、登录用户审计、并发只提交一次、触发器失败回滚、保留组成、清理关系及候选、拒绝过期或已删资金来源。万笔中每轮删 100 笔共 200 条流水，SQLite / PostgreSQL 15 条 SQL，P95 8.87 / 17.93 ms，RSS 增量 96 / 0 KiB。并发构建时 PostgreSQL 万笔分类删除 P95 1020.7 ms 超过 1 秒，停止并发构建后单跑 631.7 ms。三项生成检查、双 OpenSpec 严格校验与 diff 检查通过。

- [x] 分类 CLI，2026-12-17 12:34 CST，HEAD 与比较基线 11f449529，隔离暂存内容。cargo build --locked、cargo test --workspace --locked（86 项）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 116、双库 category-cli.py 和 session-expiry.py 全通过。覆盖断连、拒绝重定向、完整性、版本精度与无效参数无写入。gen-identity、gen-routes、gen-entrypoints --check、git diff --check 和两项 OpenSpec 严格校验通过。无新增存储查询或三端改动。

- [x] 三端共享收支分类设置与展示。真实 Ktor 双库设分类、重复应用、清空无整账刷新。Gradle :shared:compileKotlinWasmJs、Android 相关 889 项中 886 通过、3 项旧夹具跳过，business-domain、business-contracts、client-operations JVM 测试及后两者 iOS 编译和模拟器单测通过。共享 iOS 仍有 Xcode 平台限制。Chromium 1440×950 在 http://127.0.0.1:29743/w/<workspace>/ 选两笔收支，应用、复选并清空，列表刷新、金额与分类显示和显式 null 通过，无整账下载。分类专项用例未见其他请求失败，仓库外截图 classified、cleared。

- [x] 收支设置分类，HEAD 和基线 c1029ceae，2026-12-17 12:16 CST。独立暂存树 cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用库 corpus、fault、cli-e2e、legacy、两库会话和 CORS、cash-page.py 通过。10000 笔中选 100 笔共 200 个成员，双库 6 条 SQL，SQLite/PostgreSQL P95 8.54/10.36 ms，采样 RSS 增量均 0 KiB。删除影响 18.77/29.79 ms，删除 127.48/636.33 ms。三个生成器、两个变更 strict 校验与 diff 检查通过。

- [x] 三端共用删除调用与过期提示。Gradle :shared:compileKotlinWasmJs、:shared:testAndroidHostTest 相关 888 项中通过 885，3 项旧夹具跳过。business-domain、business-contracts、client-operations 的 jvmTest 与后两者 iOS 编译及模拟器单测通过。实际 Ktor 双库读写未触发快照刷新。共享 iOS 仍受下文 Xcode 平台条件限制。Chromium 1440×950 在 http://127.0.0.1:29743/w/<workspace>/workspace-management 执行 compose-core-ui-workflows 分类用例，确认前新增引用，409 后原行再次打开，显示 1 笔，确认并刷新，无整账下载。预期拦截一次目录请求和一次过期确认，未见其他流程错误。截图 category-changed、category-in-use、category-deleted 位于仓库外 category-demo。

- [x] 在线分类删除以 71b493ae0 为 HEAD 和基线，2026-12-17 11:52 CST。独立暂存树 cargo build --locked、cargo test --workspace --locked 86 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus/fault/cli-e2e/legacy 131/118/89/116 条、双库会话过期和 CORS 通过。cash-page.py 双库验证并发、过期、回滚和历史引用。万条引用影响查询 3 条 SQL，SQLite/PostgreSQL P95 25.01/69.67 ms、RSS 增量 0/656 KiB，删除 9 条 SQL、136.85/893.90 ms、32/240 KiB。空库执行计划检查消除交叉扫描。三个生成器 --check、两项 openspec validate --strict 和 diff 检查通过。

- [x] D17（2026-12-17 11:29 CST，HEAD 和基线 125e70cd5）。独立暂存副本 cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 corpus / fault / cli-e2e / legacy（131 / 118 / 89 / 116）、双库 cash-page.py、session-expiry.py、三份生成器检查通过。parse-worker.py 先复现子进程不可用和查询泄露，修复后测试 AES-128、RC4、口令重试、原文和卡号、损坏帧、超行数、缺库启动拒绝和就绪恢复、慢请求满载与 CLI prepare 脱敏。1 ms 时限实测 worker_timeout。macOS ARM64 和 docker build -f Dockerfile 的 Linux ARM64 镜像通过 PDFium 加载及两种加密样本解析。工作树额外在两库通过 FT_TEST_PDF=1 cash-page.py 和真实 Ktor ActualUploadTest 单文件重试。未验证 x86-64 运行环境或完整真实银行 PDF 语料。

- [x] 分类在线维护（2026-12-17 11:09 CST，HEAD 和基线 62f00696b）。真实 Ktor 双库测试先复现缺少 path，修复后创建、保留 ID 改名、过期拒绝、移到一级及排序通过。暂存副本 cargo build --locked、cargo test --workspace --locked、SQLite run-all.sh、PostgreSQL 18 corpus / fault / cli-e2e / legacy（131 / 118 / 89 / 116）、双库 session-expiry.py 与 cash-page.py 通过。独立服务以 RUST_LOG=sqlx::query=debug、FT_CATEGORY_PERF_LOG、FT_CATEGORY_SERVER_PID 测千节点五层 20 次，两库均 4 次 SELECT，SQLite 与 PostgreSQL P95 为 91.02 / 97.55 ms，RSS 增量 6320 / 6640 KiB。共享 Wasm、业务 JVM 及合同和客户端操作 iOS 编译和模拟器单测通过。Android 宿主相关套件 884 通过，3 个条件测试跳过。共享 UI iOS 编译仍缺 Xcode 平台。Chromium 1440×950 在 http://127.0.0.1:29743 运行 compose-core-ui-workflows.e2e.ts 分类排序用例，改名后模拟目录请求失败，保留原列表，点刷新看到新路径，继续调整顺序成功，未请求账本快照。Hallmark audit 和文字自查通过，复用现有反馈与焦点，截图 category-refresh / category-reloaded / category-new-order。浏览器观察到既有 WebGL 与 Kotlin Wasm 内存访问弃用提示。两项 OpenSpec strict 和 diff 检查通过。

- [x] 在线预览单笔详情，2026-12-17 07:38 CST，HEAD 与基线 cc834e891。cash-page.py 从 501 到两库通过，客户端错分摊、错行与错文件反例通过。临时 ActualUploadTest 实连 SQLite 和 PostgreSQL 18，读取第二页单笔来源后取消。共享 Wasm 编译及相关 Android Host 测试，领域与契约及客户端操作 JVM 测试，契约和客户端操作 iOS 编译及模拟器测试通过。Rust cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 专用库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库过期与 CORS、三个生成器 --check 通过。无页面改动。

- [x] 在线导入预览读取，2026-12-17 07:30 CST，HEAD 与基线 9400e2c2f。OnlineImportFilesTest 先缺少调用与笔数校验，修复后通过。临时 ActualUploadTest 用 Android Host 实连 SQLite 与专用 PostgreSQL 18，重复文件上传、创建和重新打开同一预览、草稿翻页、读取重复项和取消通过。shared:testAndroidHostTest 相关套件、shared:compileKotlinWasmJs、领域与契约及客户端操作 JVM 测试、两契约及操作模块 iOS 编译与模拟器测试通过。共享层 iOS 仍受 SDK 限制。未改 UI。

- [x] 在线账单文件请求，2026-12-17 06:35 CST，HEAD 与基线 af42f333a。shared:testAndroidHostTest 相关用例、shared:compileKotlinWasmJs、领域和两契约模块 JVM 测试、business-contracts 和 client-operations 的 iOS 编译和模拟器测试通过。临时 ActualUploadTest 以 Android Host 的真实 Ktor 客户端连接 Rust 空库服务，SQLite 与 PostgreSQL 18 page_test 均完成创建、上传两行微信 CSV、幂等重传、替换、读取与移除，最终修订 4。共享 iOS 工程仍受本机平台缺失限制，正式页面未切换。

- [x] 2026-12-17 06:15 CST，基线与 HEAD e464f0632。Rust 导入准备信息最初双库 501，客户端错误会话测试先失败。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库语料 131、故障 118、CLI 89、旧入口 116、双库会话过期与跨域预检通过。两库版本 5 均拒绝启动且无版本变化。并发修正后双库重跑 cash-page.py 通过，覆盖两文件、历史映射、上次选择、并发读、缺失与过期，不保证连续两次换版的时序。Gradle shared:compileKotlinWasmJs、相关 Android 测试、业务域与操作及契约 JVM 测试、契约与操作 iOS 编译及模拟器测试、临时 CashLiveTest 解码双库响应通过。界面未切换，未计入 Web 完整导入验收。

- [x] 2026-12-17 06:05 CST，HEAD 与基线 746bc3b49。账户变更线上仓储和挂起前冻结回归先失败，修复后 shared:testAndroidHostTest 会话、收支和 ImportAccount 等相关用例、shared:compileKotlinWasmJs、业务域与契约及操作 JVM 测试、契约与操作 iOS 编译和模拟器测试通过。无新增页面操作，导入全流程 Web 冒烟待接通在线批次。

- [x] 2026-12-17 05:55 CST，基线与 HEAD 9130d6740。账户创建原表单未发请求，迟到 401 回归先失败。修复后 shared:compileKotlinWasmJs、业务域及契约与操作 JVM 测试、契约与操作 iOS 编译和模拟器测试、shared:testAndroidHostTest 会话、收支、账户与恢复相关测试通过。Chromium 127.0.0.1:29761，390×844，空账本记一笔输入 15.80、新建零钱、重读账户、选中并保留金额，通过。测试使用工作树中的记账恢复改动，覆盖请求中断与重试，未请求快照。共享 iOS 环境限制见下。
- [x] 2026-12-17 05:03 CST，HEAD 与基线 `8783d5833`。来源中断重复加载和同版本重读先失败。修复后 `node scripts/run-compose-playwright.mjs compose-live-demo.e2e.ts` 通过，Chromium 在 http://127.0.0.1:29743 注册、建工作区、重试列表和详情原文。另在本地 29753、29755、29757、29759、29761 使用 ft 导入并检查正常原文、金额从 28 变 42、条目返回 404、详情或来源中断及重试，390×844 与 1280×820 均通过，未下载账本。仅有注入的网络中断和 404，临时截图在 QA 目录 `tmp.gEq7ci3vpJ/{regular,changed,gone,broken,sourcefail}{,-wide}.png`，本机演示端口 29751。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest（会话、API、工作区、收支、详情及原文）、business-domain、business-contracts、client-operations 的 jvmTest 及后两者 compileKotlinIosArm64、iosSimulatorArm64Test 通过。shared 的 iOS 编译与测试仍待 Xcode 补齐 iOS 26.2 平台后重跑。OpenSpec 严格校验及差异检查通过。
- [x] 2026-12-17 04:49 CST，HEAD 与基线 5504ef0de。单笔流水从 501、旧 GET、清空字段丢失及候选顺序错误转绿。cargo build、77 个 Rust 测试、生成检查、SQLite run-all.sh、PostgreSQL 18 专用库 131/118/89/116、cash-page.py 双库与临时 JVM CashLiveTest 通过。CLI 导入的待分摊草稿覆盖编辑者及只读权限，退款合并覆盖两成员和凭据。Wasm、JVM、iOS 契约与操作及相关 Android 主机测试串行复跑通过，共享 iOS 限制不变。
- [x] 2026-12-17 04:34 CST，HEAD 和基线 ec7fd4a2a。来源接口从 501、Ktor 不支持、订单号失真和无效响应误接受转绿。cash-page.py 在 1010 行 SQLite 与 PostgreSQL 18 单次来源最慢 109.0 / 139.07 ms，原始响应交给 Kotlin CashLiveTest 验证 29 位订单号及 21 位小数。cargo build 与 test、双库业务回归 131/118/89/116、生成检查、Wasm、JVM 领域和契约及操作、相关 Android 主机、iOS 契约与操作编译和模拟器测试通过。共享 iOS 构建限制不变。
- [x] 2026-12-17 04:25 CST，HEAD 与基线 5233cfbea。成员接口从 501、Ktor 不支持和无效结果误接受转绿。生成检查、cargo build/test、双库业务矩阵 131/118/89/116 和 cash-page.py 通过，1010 行成员读取 SQLite / PostgreSQL 18 最慢 34.05 / 30.33 ms。JVM 965+35+43、iOS 模拟器契约与操作 38、Android 主机相关 537、Wasm 编译通过。尚无页面切换，沿用共享 iOS 构建限制。
- [x] 2026-12-17 04:21 CST，基线与 HEAD b901ae1b9。Compose Web 生产包用 Chromium 在 127.0.0.1:29743 运行 compose-live-demo.e2e.ts，390×844 注册、退出、登录、创建工作区、刷新、失败和重试通过，未请求全账本。29745 与 29749 独立 SQLite 实测 CLI 写入 28 元，筛选请求中断后显示“网络异常”和原流水，重试成功后更新。撤销测试令牌后 401 回登录，同一账号重新登录后重读目录和列表。删除测试成员后 403 回工作区选择。预期之外无已知网络错误，初始流程控制台无错误。1280×820 复查桌面表格。截图在本机临时目录 tmp.gEq7ci3vpJ 的 populated.png、retained.png、wide-online.png。三端复用现有控件，中文资源检索、设计复审与 Hallmark audit 范围内 0 critical · 0 major · 0 minor。已提供本机 29747 演示，待用户反馈。
- [x] 本步 Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest 483 项、business-domain、business-contracts、client-operations 的 jvmTest（965、35、42 项）及后两模块 compileKotlinIosArm64、iosSimulatorArm64Test（35、3 项）均通过。生产包构建与单独 Wasm 编译同时写同一路径曾导致编译报文件不存在，分开复跑通过。OpenSpec 严格校验、变更链接及差异检查通过。
- [ ] shared:compileKotlinIosArm64 和 shared:iosSimulatorArm64Test 在 SwiftPM 的 dumpXcodebuildArgs 失败。xcodebuild -showsdks 能列出 26.2 SDK，通用 iOS 及模拟器构建目标不可用，simctl 仅有 18.3 运行时。待 Xcode 可用目标就绪后重跑。
- [x] 2026-12-17，HEAD 与比较基线 b901ae1b9。会话恢复、精确版本、拒绝访问、迟到响应、等值会话和管理页拒绝回归先失败后通过。cargo test --workspace --locked 74 项、build、ft-core clippy（沿用 time.rs 例外）、生成器三项 --check、SQLite run-all.sh、PostgreSQL 18 独立测试库 corpus、fault、cli、legacy（131、118、89、116）、过期及 CORS、双库 scripts/verify/cash-page.py 均通过。
- [x] 目录漏字段、版本不符、请求次数与迟到结果回归先失败后通过。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest 476 项、business-domain、business-contracts、client-operations 的 jvmTest（965、35、42 项）以及后两模块 compileKotlinIosArm64、iosSimulatorArm64Test（35、3 项）通过。shared 的 iOS 构建仍缺 Xcode 可用的 iOS 26.2 构建目标，生产入口切换后做浏览器验证。
- [x] 2026-12-17 04:04 CST，HEAD 与基线 15a4d0acb。scripts/verify/cash-page.py 双库先报 501，最终 SQLite 与 PostgreSQL 18 独立 page_test 通过。覆盖超过千个账户、停用和投资账户、树序、祖先路径、分类版本与回滚、读权限及 1010 行分页。外部 CashLiveTest 读取双库实际响应通过。cargo test --workspace --locked 74 项、构建、ft-core clippy（排除既有 needless-question-mark）、三项生成器 --check、OpenSpec 严格校验与 git diff --check 通过。SQLite run-all.sh、PostgreSQL 专用测试库 corpus、fault、cli、legacy（131、118、89、116）、过期和 CORS 通过，最终祖先字段调整后补跑受影响的双库脚本和合同测试。
- [x] 2026-12-17 03:54 CST，比较基线 60c7ba780，验证内容对应 7b51af06d。FinanceApiClientTest 在线分页和迟到错误负例先失败后通过。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest（身份、工作区、映射、收支、分页及本地仓库等 474 项）、business-domain、business-contracts、client-operations 的 jvmTest（965、35、40 项）通过。后两模块 compileKotlinIosArm64 和 iosSimulatorArm64Test 通过。shared:compileKotlinIosArm64 与 shared:iosSimulatorArm64Test 因缺少 Xcode 可用的 iOS 26.2 构建目标 在 dumpXcodebuildArgs 失败。openspec validate compose-online-client --strict 和 git diff --check 通过。
- [x] 2026-12-17 03:33 CST，HEAD 和基线 5672c4ab1。scripts/verify/cash-page.py 从 SQLite 与 PostgreSQL 18 独立 page_test 的 501 开始，越界回显先失败后通过。覆盖 CLI 写入、导入待处理、只读成员、读取中切换工作区、筛选、跨月、过期、游标、越界与 1004 行，筛选后汇总 1000 条仅返回一条。调试构建本机各 10 次最大 32.37、33.06 ms。外部 Gradle 测试通过 CashLedgerCalls 解码两库真实首页、越界及待处理响应。关联决定另测，SQLite 拒绝仍返回旧版本 4，PostgreSQL 采纳后报 500，阻断页面接入，见阶段 3。
- [x] Rust cargo test --workspace --locked 74 项，build、ft-core Clippy（沿用原 time.rs 例外）、三项生成检查、OpenSpec 严格验证与差异检查通过。SQLite run-all.sh 及 PostgreSQL 18 各独立 _test 库 corpus、fault、cli、legacy 各 131、118、89、114 断言和双库会话过期、跨域预检通过。沿用合同阶段 Gradle 范围，新增越界反例，三模块 JVM、两个 iOS 模块、shared Android 主机筛选通过。未改 UI，页面烟测待切换。
- [x] 收支合同 2026-12-17 03:24 CST，HEAD 和基线 51cc647c9。两端新增用例先因缺类型失败，嵌套缺字段和混合版本回归先失败后通过。cargo test --workspace --locked 74 项、build、OpenSpec 严格验证与差异检查通过。隔离修改字段和路径后 gen-identity.py --check 拒绝两处过期文件，原件通过。Gradle business-domain、business-contracts、client-operations jvmTest 965、35、40 项，后两者 iosSimulatorArm64Test 35、3 项及 compileKotlinIosArm64 通过。shared:testAndroidHostTest 覆盖身份范围及 CashLedger、CashPage、FinanceModelMapper、CashRelationSummaryMapping 共 462 项。未切换业务入口，真实双库和浏览器待接线。
- [x] 2026-12-17 03:16 CST，基线与验证 HEAD 为 `ba147990b`。原 1766 例含超出 i64 的规则样例标识，测试以精确整数解码，不改变持久标识类型。补测 100 元组合支付、30 元镜像、40 元退款后净支出 60 元，拒绝交错覆盖和跨消费分配。父子类型冲突先失败后通过。`cargo test --workspace --locked` 72 项、构建、ft-core Clippy（排除已有 time.rs 单项）、OpenSpec 严格校验与差异检查通过。本步无存储与 UI 变更。
- [x] 2026-12-17 03:12 CST，基线与验证 HEAD 为 `9b2ee6c74`。投影回归先复现长尾零、大小写币种、时间和来源排序差异。Rust `cargo test --workspace --locked` 共 67 项通过，含全部 2592 个原投影样例及独立分摊、同一退款镜像、逆序和边界测试。构建、ft-core Clippy（同上排除既有 time.rs 检查）、OpenSpec 严格校验和差异检查通过。未接入存储及页面，不计双库或客户端已验收。
- [x] 2026-12-17 02:57 CST，基线与验证 HEAD 为 `44f4655f3`。筛选回归先复现柏林 9999 年夏令时一小时偏差、UTC 最后一天越界、缺分类路径误判。修复后 16 个原时区样例、23/25 小时和整天跳过、组合筛选与非法输入通过。Rust `cargo test --workspace --locked` 61 项、`cargo build --workspace --locked`、ft-core Clippy（沿用原 time.rs 单项排除）、OpenSpec 严格校验和差异检查通过。仅领域筛选，不涉及存储、HTTP 和三端页面。
- [x] 2026-12-17 02:51 CST，基线与验证 HEAD 为 `23e4b7a48`。新增跨工作区定位测试先失败，修复后含规则失效、时区、筛选和时间相同的翻页用例通过。Rust `cargo test --workspace --locked` 54 项、`cargo build --workspace --locked`、`cargo clippy --locked -p ft-core --all-targets -- -D warnings -A clippy::needless-question-mark`、OpenSpec 严格校验和差异检查通过。领域分页未接入数据库和界面，本步无对应双库及客户端变化。
- [x] 2026-12-17 02:49 CST，基线与验证 HEAD 为 `1b0601f11`。Money 解析 38 位边界先返回 cash_amount_out_of_range。Rust 的 `cargo test --locked --test cash_query` 4 项覆盖指数、完整边界、跨月、币种合并、超长合计、草稿和缺失金额。
- [x] `cargo test --workspace --locked` 50 项、`cargo build --workspace --locked`、`openspec validate compose-online-client --strict` 及差异检查通过。ft-core 严格 Clippy 仅报告原 time.rs 第 130、134 行 needless_question_mark，命令行单独排除该检查后通过。未改数据库或客户端，本步不执行双库和页面验证，接入时补跑。

- [x] 2026-12-17 02:41 CST，Playwright Chromium 390×844，`http://127.0.0.1:29743`，生产 Wasm 经同源代理与本地 Rust 服务、独立 SQLite 通信。`node scripts/run-compose-playwright.mjs compose-live-demo.e2e.ts` 通过注册、刷新恢复、退出和重新登录，控制台错误、失败请求及静态资源错误均为零。双库 workspace-matrix.py 各 20 组通过，删除 p95 为 18.22 和 81.36 ms。
- [x] 身份接口，2026-12-17，测试基线与 HEAD 为 `399b5d3ac`。旧登录样本换成 Rust 的 token 后，ApiContractsTest 先报 MissingFieldException。缺少用户 ID 或工作区列表的响应也曾覆盖原令牌，新增 FinanceApiClientTest 负例先失败后通过。隔离副本更改 token 字段及登录路径，`python3 rust/scripts/gen-identity.py --check` 报两份生成文件过期并退出 1，原件通过。路由和入口清单检查通过。
- [x] compose/rust 的 `cargo build --locked`、`cargo test --workspace --locked`（46 项）和 SQLite `scripts/verify/run-all.sh` 通过。显式使用 PostgreSQL 18 独立 `_test` 库，双库 corpus、fault、cli-e2e、legacy 各 131、118、89、114 断言均通过。错误凭据修复前 22 条失败，修复后通过。两库真实会话到期及跨域组合头通过。
- [x] compose 下 Gradle business-contracts、client-operations 的 jvmTest 共 72 项、iosSimulatorArm64Test 共 38 项均通过，两个模块 compileKotlinIosArm64 通过。shared:testAndroidHostTest 按 Session、Auth、FinanceApi、ApiContractsTest、Workspace、LedgerSyncApiTest、Credential 筛选 405 项均通过。qa/web 执行 npm run test:node 通过 44 项。
- [ ] 2026-12-18 00:37 CST，HEAD 与比较基线 4a71e0c20，Android 主机隔离暂存。./gradlew :shared:testAndroidHostTest --tests *LocalCashImportRecoveryTest* 复现 45 项中 3 项过时断言。修正后重跑 Cash、FinanceApi、ApiContracts 和投资范围 448 项，446 通过，旧手工记账和账户响应 2 项无 Ktor 夹具跳过。FT_PAGE_FIXTURES 指向 Rust 投资双库结果，全量 :shared:testAndroidHostTest 1235 项，1209 通过，16 项仍依赖旧响应或运行地址失败，另 10 项跳过。三项版本断言通过。无产品代码改动，本步不需重跑 Web/iOS。旧夹具需逐项切换 Rust，未计为通过。

- [ ] 测试及构建三端，Web 实际走通各流程及断网分支，演示确认。存储行为按双库验收。

## 7. 发布

- [x] 核查终端和客户端的转账入口，功能地图沿用同一在线合同。清理开发期直发接口，无需数据迁移或新增通用规则。

- [x] 2026-12-21 18:05 CST，HEAD 与基线 7f9463049。对照目录与账户写入、双库收支和 Web 测试、用户已确认的导入与账单更新，更新非投资待办及总览。草稿列表保留“草稿待补充”，金额补齐后的详情显示“待确认”。已确认的展示与异常行规则保留在对应业务规格，没有新增跨模块规范。标准 iOS 工程环境、外部存储验证和投资范围仍单列，未归档或部署。

- [x] 收支功能地图和总览按在线会话更新。网络异常仅影响本次请求，沿用既有决策，无新增通用规则。回退本步可恢复旧适配代码，无需回滚数据。

- [x] D12 已同步功能地图、导入指南、暂存配置、技能和接口参考。确认前退出、确认后等待并按原操作查结果只适用于现金导入，沿用现有术语，不扩展为通用规则。README 的上传及暂存配置仍适用。回退需配套恢复原客户端、服务端和清单，不改数据库。未执行生产发布或远端清理，真实 R2 仍未联调。

- [x] 导入流程与接口文档改为共享 Rust 预览与确认，功能地图已同步。不再调用的 Kotlin 计算可由原提交恢复，不触及已保存数据。属于用户已定的端与服务分工，无新增跨业务规则。

- [x] 更新 Compose 运行说明与功能地图。旧静态目录仍承载投资展示等请求，发布时保留整套匹配资源，回退也须整体替换。业务决定已落入在线导入规格，不新增通用规则。

- [x] 已同步功能地图。仅退役未接入的本地存储，不改在线暂存期限及其他业务的数据生命周期，无需扩展为通用规则。回退恢复对应客户端代码即可。

- [x] 同步在线导入流程、功能地图和收据说明。回退须配套恢复原平台适配及服务端路由。用户选择仅限定现有导入和在线模式，无需新增通用规则。

- [x] 旧 CLI 宿主已删除，本步只清除其专用路径。客户端能力与对外命令未变，功能地图与入口示例在该范围无需修改。回退可还原该模块与对应测试，无数据迁移。

- [x] 用户确认助手沿用原有“网络异常”和重试入口。按通用传输失败规则执行，无需新增规则。README、F-11 和总览已同步。退回时需同步恢复助手装配和对应模型合同，不改本机历史。

- [x] 用户确认账单更新只需展示实际变化并直接决定，已同步账本和总功能地图。仅适用服务端可预览的独立正式流水，不扩展到其他确认场景。回退共享详情和对应预览行为，不回退已提交的账目。

- [x] 用户确认 Compose 下一步自动补齐，CLI 显式追加。已更新导入 delta 与功能地图，属两种入口的业务取舍，不扩展成通用规则。可随共享页面及状态处理一并回退，已成功的账户操作保留。

- [x] 改名提示已核对功能地图与 workspace-management。用户确认沿用现有反馈，无新增通用规范。回滚仅还原共享管理页及其会话提示状态。

- [x] 导入页面接线已同步功能地图、README 和账本 delta。账本变化一律重新预览、非法微信转账只跳过该行、草稿列表统一而详情按实际缺项展示，均限定在本业务，不增加通用规则。三端共用恢复流程，演示走合成数据。回退须同步恢复装配与相应服务，保留现有操作键和收据，不能重发结果未知的导入。用户确认保留在线导入和草稿展示。未清理旧写集或归档，未发布。

- [x] 按用户决定将令牌隔离和最后会话清理写入 offline-ledger-cache 增量。功能地图已更新，无新用户选项、部署配置或 CLI 变化。回退须保留未决操作，不能以注销以外的整库清理代替恢复。

- [x] 投资读取同步总览和投资功能地图。沿用已有会话隔离规则，未引入新的通用规则或公共参数。无数据迁移，随客户端回退。分页与其他流程仍在迁移，暂不归档。

- [x] 草稿合并复用原有组合请求，未加 CLI 参数或 UI。已复核功能地图、命令示例、导入说明和词表，无需改变用户操作文档或新增通用规则。Web 和原生端共享既有请求模型，未改生产客户端，不需原生包及设备验证。回退本步会拒绝组合操作，已提交结果不变。其余在线业务切换和旧链路删除未完成，不归档。

- [x] 本步沿用已有合并和保留当前信息操作，仅调整服务端，Web 与原生端共用已有的待处理事项。未改客户端，无需重建 iOS 包或实机验证。已复核功能地图、导入说明、词表、命令及 README，入口不变，无新通用规则。回退本步代码不撤销已提交的合并。直接参加关联的端点和同次处理其他问题尚未接入，未归档。

- [x] 反向关联候选只影响 Rust 服务端，Web 和两原生端沿用详情与维护请求，无共享生产代码或布局改动。未执行原生设备或 iOS 包。已复核功能地图、词表、README、接口和命令，既有维护行为与入口不变。用户暂缓的多支付项预览未调整，不增加通用规则。回退代码不逆转已完成的合并。直接占用的关系端点与不完整支付项等仍待迁移，暂不归档。

- [x] 收据属于现有线上接口修复。复核 docs/import、功能地图、词表、README 和 CLI，用法未变。Web、Android、iOS 共享调用方式不变，仅调整 Rust 和 Android 测试，不影响页面和交互，未重跑浏览器、设备或 iOS 包。无新通用规则，回退本步无需更改存储。投资与其余迁移未完成，暂不归档。

- [x] 记账和转账单笔命令、文案及 CLI 契约无变化，功能地图、词表、README、配置和通用规则无需调整。可独立回退测试。

- [x] 分类用例迁移未改变功能、命令、配置和术语，功能地图与说明仍适用。父分类改名按主规格验证，无需新增规则。可独立回退测试与采样。

- [x] 账户和选项沿用已有契约与功能地图，无新增页面、命令、部署设置、术语或通用规则，README 和引用无需调整。可单独回退客户端提交。旧选项服务端接口仍有独立回归，在清理旧链路前保留。

- [x] 身份合并已更新功能地图和设计。CLI 参数和 JSON、配置、表结构及词表无变化，无需修改 README 或增加通用规则。仅限独立流水，首次导入生成身份草稿、财务补全、同时采用来源和完整关系组仍待接通，不归档。回退时停用合并入口并保留原编号别名查询，勿撤销已提交的账本。

- [x] 已同步功能地图、来源检查设计。沿用既有按钮、参数和收据，无新命令、术语、配置、表和通用规则。回退前停止新操作，旧服务不提供独立选择，已完成的草稿保留。观察来源冲突及旧计划拒绝。

- [x] 已同步功能地图和账单更新设计。未新增界面、命令、配置或通用规则。回退服务后须重开未提交预览，已保存的收支和账单备注保留。观察原文派生、人工清空和保护标记。用户已确认在侧栏只展示实际变化，选择后直接回到详情。

- [x] 已同步功能地图和维护分页设计。既有 HTTP 接口与客户端参数不变，无新术语、CLI、配置、表结构和通用规则。回退服务会使在线列表恢复 404，未提交操作需重新预览。观察失效游标和计划读取错误。整体迁移仍在进行。

- [x] 流水详情测试沿用已有样本目录，不改变用户操作、接口、部署、功能地图或术语，无新增规则。可单独回退采样及断言，整项迁移待完成。

- [x] Rust 收支响应样本仅用于测试，不改变业务或用户操作方式。核验测试入口和环境变量，产品文档、功能地图、词表及通用规则无变动。回退测试不影响账本。

- [x] 本地恢复测试只对齐未退役路径的现有行为，未改变产品可用性或在线版本冲突决定，功能地图、词表、README、示例与规则无需修改。可独立回退测试，不影响数据。

- [x] 投资详情已同步投资架构与功能地图，检查词表、README、调用示例与 CLI，无新通用规则。回退需同时撤回服务和客户端并保留隐私过滤。列表、估值及旧依赖尚未完成，暂不归档。

- [x] 成员权限与移除已同步身份合同、入口清单、功能地图和总览。HTTP 成功响应、CLI、操作、部署及词表不变，沿用已有权限和事实保真原则，无新增规范。可独立回退，其他账本流程未完，暂不归档。

- [x] 创建邀请已同步合同、总览和工作区地图。保留原 CLI、操作、部署和存储，README 和词表无需修改。既有凭据保密原则适用，无新增规范。可独立回退。成员和其余在线流程待完成，暂不归档。

- [x] 流水来源夹具只恢复既有三态断言。文档、功能地图、接口及原生构建无变化，不增规则。可独立撤回测试改动。

- [x] 邀请预览和接受同步身份合同、入口清单、工作区功能地图和总览。操作、术语、部署、CLI 与存储不变，README 无需更新。沿用原邀请规则，无新增通用约定，可回退本步。创建邀请及其他流程待完成，暂不归档。

- [x] 工作区管理请求已同步功能地图与生成清单。命令、数据结构与部署配置不变。无需新增通用规范。回退客户端保留服务端的非对象拒绝和长度检查，避免恢复误删风险。工作区改名保留一次保存提示，用户已确认。整体尚未归档。

- [x] 工作区创建和切换同步功能地图、合同和入口清单。CLI、配置、用户操作与部署不变。可回退本步，无需转换数据。既有工作区隔离与响应校验原则适用，无新增通用规则。管理、邀请和其余在线流程待完成，暂不归档。

- [x] 转账编辑仅补 Web 自动化，功能地图与服务端同组更新，无新产品决策、文案、配置或契约。撤回测试不影响账本。

- [x] 转账恢复测试沿用已有合同。没有新增规则、界面或命令，测试回退会恢复对旧快照的依赖。

- [x] 首笔记账验证覆盖旧规格与已有交互，没有新增用户规则或命令。退回旧测试会重新依赖已停用的快照接口。

- [x] 独立草稿转正式沿用主规格，未新增通用规则。README、功能地图已更新，不改 CLI、部署配置或词表。观察账户变化和未解决来源导致的拒绝。回退服务时保留正式流水及其收据。

- [x] 用户选择只保留单笔记账和有版本的直接保存。临时数组已删除，属该接口决策，无需新增通用规则。已更新 README、功能地图和入口清单，词表与部署配置不变。观察拒绝的旧请求和重试，回退时禁止恢复绕过修订的数组入口。

- [x] 功能地图标明独立草稿保存范围。保持既有 Compose 指针、接口、词表及原有分摊草稿规则，无新增通用规范。无 CLI 或部署配置改动。发布前关注暂存容量与过期，回退本步时保留已写入的流水及永久收据。

- [x] 目录加载沿用已确认的网络错误文案，无需新增通用规则。功能地图已更新。可单独回退页面、账户恢复和对应测试，不涉及数据迁移。

- [x] 组合支付保留已知账户与空分摊，遵循既有主规格，不引入额外规则。已检查功能地图、词表、接口及运行说明，无新命令和配置。先升级服务端再升级客户端，回退逆序执行。

- [x] 启动脚本和功能地图一致。无配置、部署和权限变化，回退恢复原启动加载顺序即可。按轻量在线目标实施，无需新增通用规则。

- [x] 发生时间遵循已有主规格，无需新规则、示例或配置。回退只涉及预览响应格式和断言，无历史值迁移。

- [x] 收支删除已更新命令、技能、功能地图与验证说明。用户确认沿用命令、版本、确认方式和 JSON，保留在业务合同内。无新通用规则或表迁移。观察冲突与结果未知，回退代码不恢复已删除流水。未部署。

- [x] 分类 CLI 已同步操作说明、技能、功能地图及入口清单。用户指定原命令、版本和 JSON，仅适用于本业务，未新增通用规则。观察工作区冲突与结果未知，不自动重试。回退本步代码无需改表，未部署。

- [x] 收支分类设置与清除已更新功能地图和 D10。延用现有选中对象与原子更新规则，无新通用规范。回退需停用写入口，保留公共分类及独立恢复值，关注大账本时延。分类 CLI 按用户决定独立验证。

- [x] 分类删除按主规格恢复既有行为，延续用户保留分类归属的决定，未提炼额外规则。同步功能地图和双库性能验证说明。无 CLI、配置或数据结构变动。回退成对恢复调用和处理器，保留已提交的清空。关注大账本删除延迟，未部署。

- [x] D17 沿用已确认的隔离与随包分发决定，仅适用于本项目账单处理，无需新通用规范。更新安装、CI、镜像、功能地图和测试说明。直接部署时分发 ft-server、libpdfium 和许可文件，CLI 与服务应同步升级。回退使用同版本整包，观察 worker_busy、worker_timeout 和 pdfium_unavailable。未执行外部部署。

- [x] 分类改名沿用主规格，用户决定只约束分类 ID、流水归属和路径，无需新通用规则。已同步两个功能地图及设计，CLI、词表和服务配置未变。旧 HTTP 调用方须提交目录版本。回退须成对恢复服务与共享客户端，保留父分类改名能力。
- [x] 已更新总览、共享及收支地图与 Compose README。沿用网络异常与账单原文术语，无新通用规则。可成组回退详情装配和面板，未部署。
- [x] 记录查询功能地图与请求说明已更新，沿用已有编辑权限规则。回退须同步接口与生成物。
- [x] 来源读取的说明和功能地图已更新。精度与字段保真沿用已有规则。可同步回退两端生成物和读取逻辑。
- [x] 成员查询用于详情，已更新 Compose 说明与收支功能地图，无新增通用规则。回退时同步恢复双方契约。
- [x] 总览、工作区、共享、收支功能地图及 Compose README 已更新。会话和错误处理沿用已确认的在线原则，无需新通用规则。可成组回退入口、页面和契约，未部署。
- [x] 已同步收支模块、总览与 Compose README。沿用现有账户与分类术语，无通用规则新增。生成源、路由及客户端可成组回退。未部署。
- [x] 复查 README、功能地图与合同。无新增通用规则，分页适配和测试可一起回退。
- [x] README、功能地图及入口清单说明服务端查询。未改变 CLI，无通用规则新增。该路由不写数据，可连同生成清单回退。
- [x] Compose README 说明收支合同的生成和未接入状态。实际功能及术语未改，无新增通用规则。可成组回退生成源、生成器、类型、客户端和构建检查。
- [x] 身份操作同步 README 和功能地图。合同生成遵循既有规格，用户对 CLI 输出的要求保留在业务范围内，无新增通用规则。未部署；回退生成文件时须同时回退合同、调用方和配套服务。
- [ ] 同步功能地图、词表和操作说明，核对回退、决策沉淀、归档及授权。
