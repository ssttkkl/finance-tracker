# 现金账本模块

创建、编辑和排序分类只接受字段名唯一的 JSON 对象。终端对照所选收支或分类检查返回版本和影响笔数。收支删除必须明确返回已删除。影响信息矛盾时无法预览，写入结果不明时提示先查看最新列表。

三端共用筛选条件和操作顺序。紧凑窗口从底部打开筛选，常规和宽窗口居中显示。滚动查看条件时，“清除”和“应用”始终可用。

金额筛选支持整数部分最多 20 位、小数部分最多 18 位。超限时保留输入、显示错误并禁用“应用”。“清除”只修改弹窗中的条件，关闭后仍使用上次应用的筛选。

终端与三端应用使用同一个[收据查询接口](../../rust/crates/ft-server/src/cash/receipts.rs)。终端在[记账、转账、提交编辑](../../rust/crates/ft-cli/src/cash/receipt.rs)和[导入确认](../../rust/crates/ft-cli/src/import_confirmation.rs)时共用这一接口。收到矛盾或不完整的结果时只查询一次原收据。仍不确定时返回原操作 ID，不自动重复提交。

导入后处理关联时，三端和终端共用[收支修改计划](../../rust/crates/ft-server/src/cash_page/draft/)。终端用 ft cash edit 生成预览，用 ft cash commit 提交指定版本。用 `ft cash plan PLAN --item ID --json` 查看预览项目，读取建议标识和备选流水。仅凭关联编号无法改变账本。

[转账建议](../../rust/crates/ft-server/src/relation/transfers.rs)优先匹配已登记的本人账号。唯一命中时可在 7 天内跨币种匹配。没有可靠归属时只建议转出后 72 小时内同币种等额的合规流水。转账建议都需要本人确认。提现时，从零钱扣款的流水可使用账单明确提供的到账卡尾号。需单独登记尾号才可据此识别目标账户，系统不会从已登记的完整卡号推断本人尾号。忽略一对转账后，后续导入新的合格对侧时仍可收到[其他转账建议](../../rust/crates/ft-server/src/relation.rs)。系统只排除这次忽略的组合，保留已有的确认、暂缓和成组决定。转账和[普通退款](../../rust/crates/ft-server/src/relation/refunds.rs)遇到同分候选时，按来源和业务行标识排序。有稳定交易编号的流水调换行序后，建议对象不变。排序不作为自动确认的依据。

[Rust CLI](../../compose/README.md#查询收支) 与 Compose 共用在线收支查询。终端用 `ft cash list` 分页读取，`ft cash summary` 按月和币种汇总。两者都按工作区和时区筛选。按位置续页可传账本版本，版本变化后重新读取。

记账、转账、保存草稿和修改收支时，服务端与 CLI 的编辑文件共用[请求字段检查](../../rust/crates/ft-contracts/src/cash_input.rs)。同一对象重复填写金额、版本或其他字段时，整条请求被拒绝，不生成收据。不同付款项可以分别填写金额。

终端用 `cash add` 记账，用 `cash transfer` 一次保存转账两端和关联，用 `cash record ID` 查看流水。使用 `cash candidates` 查找关联目标，`cash edit` 预览修改，`cash plan` 再次查看，`cash commit` 按预览版本提交。用 `cash show ID` 查看一笔收支及其组成流水、关联和退款。响应丢失后只在当前进程查一次原收据，无法确定时显示操作 ID。见[记账与查看流水](../../compose/README.md#记账与查看流水)。

收支页直接请求当前工作区的流水。成功导入后返回默认账本顶部，取消或失败保留原筛选和位置。搜索框内的清除按钮只清关键词，“清除全部筛选”同时重置其他条件。日期选择器标明开始或结束日期。从顶栏右侧或更多菜单刷新。发送失败时显示“网络异常”并提供重试。

同一工作区内重新筛选时，已有流水保留至新结果可用。期间不能选择流水或执行批量操作。切换工作区、退出或失去访问权限后清除原列表。

Rust 的[收支编辑接口](../../rust/crates/ft-server/src/cash_page/draft/mod.rs)支持修改独立及合并正式收支的分类、备注、交易对方、对方账号和属性。清空后保留人工选择，原始流水、支付项和余额不变。单账户手工收支还可修改金额、时间、账户、币种和流水类型。支付项和收支统计随之更新。[手工转账](../../rust/crates/ft-server/src/cash/command/transfer.rs)两端币种不同时显示为换汇，同币种涉及贷款账户时显示为还款。两种情况都不计入外部收支。修改手工转账时，预览列出双方金额和账户。保存时一起更新两条流水，任一端发生变化都需重新预览。从退款流水编辑整笔收支时，可恢复原消费的备注。合并前各条流水的独立值保留。

在[流水详情](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCurrentRecordPanel.kt)打开可编辑的已保存草稿时，表单直接列出需要补充的内容。只有一个可选子类型时自动选中，可以单独暂存该值。缺少分摊时先显示各账户的金额。顶部提示随输入更新。例如原来缺少流水类型和账户，选择消费后只提示补充账户。补齐后显示“修改尚未保存”。清空已填的信息会重新提示。切换窄屏和宽屏时保留输入。分摊金额格式错误或超出允许范围时，在对应金额旁说明。提交时定位第一处错误，逐位输入不会跳到另一个账户。

列表统一显示“草稿”。详情列出缺少的字段和需要核对的问题。组合支付填完各账户金额后，保存草稿不会改变月度收支。没有其他缺项时，详情显示“待确认”。Rust 的[草稿保存接口](../../rust/crates/ft-server/src/cash_page/draft/mod.rs)支持修改独立草稿的备注、交易对方、对方账号与属性、分类、账户、金额、币种、时间和类型。单账户草稿同步修改对应支付项。主字段已填、支付项缺少账户、金额或币种时，可点击“采用上方账户与金额”补齐。分摊草稿可以新增、移除支付项和调整顺序。独立草稿可以在分摊时转正式，也可保存后再转正式。账户不可用、分摊金额不符或存在未解决的来源问题时，流水仍为草稿。涉及已有关系的支付项调整和关联维护仍在迁移。

对于已有的疑似重复草稿，Rust 支持“另存为一笔收支”。[来源检查](../../rust/crates/ft-server/src/cash_page/identity.rs)通过后，原流水及来源绑定保留，只有选中的问题被清除。另存后仍是草稿，补齐并转正式才计入收支。选择“并入所选收支”时，Rust [检查双方财务事实和来源](../../rust/crates/ft-server/src/cash_page/draft/merge.rs)，保留目标流水、支付项和原有状态。新产生的待处理事项在保存前提示。原文件重传不会再新增同一笔流水。当前可处理没有关联的独立收支。合并时，服务端可同时采用所选账单更新中的备注、交易对方、对方账号及属性和分类。手填或清空过的值优先，双方手填值不同须明确指定。合并时暂不能同时替换原文、补全财务字段或迁移关系。无交易编号的银行账单中，无法确认是否重复的流水会保留为疑似重复草稿，不计入正式收支。

流水有多条账单更新时可以逐条处理。独立正式流水若可使用账单信息，点击“处理此项”可查看将变动的字段。返回不写入。选择更新直接应用该预览，选择“不更新”只移除该条提示。采用对方账号更正时，系统只核对原有的独立转账建议。原两端仍匹配就保留建议，失效时先显示另一笔的账户、金额和时间。选择更新后撤下该建议，两笔流水都保留。不会另找对侧或拆开已确认的关联。

手动填过或清空的收支备注优先。采用更新后，正式流水记录账单提供的备注，收支保留手填值。维护预览分别返回流水和收支的保存结果。更新明确要求清空原文时，采用后也会清空自动提取的备注，手填的备注不会被清空。缺少更新内容时只能保留当前信息。首次导入时，正式流水和草稿都会保留账单中的支付方式、订单号和退款信息。修改或清空草稿金额后，服务端按最终金额更新支付方式和退款信息，保留手填的备注。采用新原文时，服务端重新提取备注和这些信息，保留手填的备注和原有账户身份。再次导入同一订单时，预览列出实际变化。随导入更新时，原流水身份和收支归属不变。独立流水可以选择“稍后处理”。合并收支的账单变化暂不支持留到详情处理，调整资金仍在迁移。

[收支维护预览](../../rust/crates/ft-server/src/cash_page/draft/mod.rs)可以分别查看全部、已确认或待确认的收支。翻页只改变查看范围，保存仍会应用整份预览。切换筛选条件或重新预览后需从第一页开始。

直接保存沿用相同的字段限制。操作键相同且内容一致时返回原收据，当前详情另行读取。接口见[收支写入说明](../../compose/README.md)。Rust 在保存分摊时解除已解决的缺金额提示。清空已填金额时，维护计划会展示新增问题，确认后再写入。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

[Rust 导入建议](../../rust/crates/ft-server/src/relation.rs)按来源类型、金额和时间筛选两端流水。同一账户、同币种的等额消费和退款在 30 天内能凭[原订单](../../rust/crates/ft-server/src/relation/orders.rs)双向唯一对应、来源和关联校验通过且手填值不冲突时，默认随导入抵扣。三端预览把同批两条新增流水合为一项净额 0，按原出账月份显示，详情保留两条原文。仅同商户同金额只能给建议。微信用商户单号和退款单上的交易单号或商户单号，支付宝用交易订单号。不同来源的订单编号不互认。支付宝缺少来源账号时只按普通条件生成建议。普通收入不参与退款或转账配对，个人转账退回不能作为消费退款。微信账单里原消费仍是消费，原转账仍是普通转账转出。独立回款显示为退款或转账退回，历史已保存的类型不变。微信转账或红包在转出后 60 天内原路全额退回，同账户、同币种、原交易编号唯一对应且通过关联校验时自动抵扣，缺少原编号不配对。商品说明和自由备注中的“退款”或“转账”不能单独作为依据。

分批导入时，[历史流水](../../rust/crates/ft-server/src/relation/events.rs)仍参与同笔支付和原订单的唯一性判断。即使上次已拒绝关联，或本次只更新旧流水的备注，也会按当前账单信息判断。比如订单号相同的两笔消费分别为 28 元和 49 元，退款 49 元，仅凭等额不能自动抵扣第二笔。已有决定保持不变。

部分退款能通过平台原订单或银行本方账号与商户单号唯一对应一笔消费时，[原订单匹配](../../rust/crates/ft-server/src/relation/orders.rs)会同时检查已抵扣金额和待确认金额。总额不超过原消费时逐笔给出建议。只有确认的退款才减少支出。银行与平台已合并的消费共用一份退款额度。

银行和支付平台各有一笔独立消费时，[同笔支付匹配](../../rust/crates/ft-server/src/relation/mirrors.rs)要求同账户、同卡、同日、同币种和等额。双方都只有一笔候选，商户相同或支付凭证一致，且没有证据和手填值冲突时，导入后保留两条流水，只计一次支出。依据不足时只给建议。只有一个推荐对象时，从任一端都能预览同一结果并接受或拒绝建议。

工行信用卡记录中，微信付款可带 `财付通-`，支付宝付款可带 `支付宝-`。工行信用卡 PDF 优先使用对方户名，户名为空时才用交易场所。只有双方明确给出整秒且相差不超过 5 秒时，才去掉银行一侧对应的前缀一次，核对完整商户名。Excel 数值时间恰好整分或原文含非零小数秒时，保留待确认。原文不变。平台提供的商户编号别名可以排除冲突，不能单独证明同一笔支付。

两份账单同日各有多笔等额消费时，先推荐同卡且双方都只出现一次的相同支付凭证，再推荐同卡且双方都只出现一次的相同商户。每组建议单独确认。也可以拒绝后重新选择流水。

一笔银行消费可能对应多笔平台消费，反过来也一样。导入后打开只有一笔消费的一侧，在详情直接从最多 20 个[有效备选](../../rust/crates/ft-server/src/cash_page/draft/addition/suggestion/alternatives.rs)中选择一个。确认后仅合并所选两笔，拒绝则保留全部独立收支。用 CLI 在导入时直接接受或忽略建议，决定仅涉及预览所列的两笔。

一笔消费可以同时有同笔支付和退款建议。合并消费以前，各渠道只用本侧证据核对退款。原订单已经能全额抵扣时，先保留抵扣，跨渠道的消费合并留待确认。即使另一侧账单晚到，仍可核对一笔已全退的消费。部分退款、多笔退款、已有分组或已忽略的合并不按这个条件重配。忽略合并不影响后续按原订单分次退款。

两侧各有一笔全退时，先保留各自的抵扣或建议。两笔消费合并后会重复抵扣的，不单独建议合并。如果消费和退款均符合上面的工行信用卡前缀条件，各自渠道的消费和退款商户也完整对应，导入后要一起核对同笔支付和同笔退款。仅凭前缀不能合并独立退款。

两条消费确认同笔支付后，[退款匹配](../../rust/crates/ft-server/src/relation/events.rs)会读取两端证据。后续能唯一对应的两条退款只占用一次可退金额。解除本次新增的退款关联时，仍保留已确认的消费关联。银行账单仅有相同商户单号时，只给建议。平台和银行各有一笔或多笔退款时，双方的退款关系已确认或在本次导入接受，且消费和退款分别唯一对应、全部达到自动合并要求，服务端会[整组合并](../../rust/crates/ft-server/src/relation/joint.rs)，保留全部流水和原退款决定。比如同一笔 100 元消费分别退了 30 元和 20 元，两份账单共六条流水，净支出为 50 元。导入时能确定完整方案且没有拒绝项时，未确认的抵扣和同笔支付可在任一成员的详情整组处理。先后导入时仍可从任一侧处理，原建议保留编号。已分组、被拒绝或已失效的建议不会并入新组。拒绝或解除这组关联后仍保留先前单独接受的抵扣。其他情况见[当前限制](../../openspec/specs/baseline.md#同笔支付和原路退回)。

[Rust 关联搜索](../../rust/crates/ft-server/src/cash_page/association.rs)按交易对方、备注或账单标识查找导入流水，可按账户、当地日期和金额筛选。同笔支付、退款冲销和个人转账分别检查两端现金部分和已有关联，再对可选流水分页。[主动添加关联](../../rust/crates/ft-server/src/cash_page/draft/addition.rs)可预览两端收支的全部流水和最终金额，手填值冲突时先选择共同值，确认后合并收支并保留原始流水。详情可[接受或拒绝单条建议](../../rust/crates/ft-server/src/cash_page/draft/addition/suggestion.rs)。关联说明中交易对方的名称保留原文，名称之间的连接词随界面语言切换。拒绝双端建议后保留两笔收支，失效的备选不能接受。选择其他流水时沿用原建议类型，先预览全部结果，确认后一起保存原建议的拒绝决定和新关联。[移除已确认关联](../../rust/crates/ft-server/src/cash_page/draft/addition/removal.rs)前先查看拆出的收支。共同手填值与各自原值不同时，可以保留手填值或恢复原值。还没找到另一条流水时，可以拒绝建议或自行查找。双方都只有一项付款时，可从发起流水的备选中选择一条。改选后原推荐流水保留原收支。多项付款通过搜索选择具体账户和金额。联合建议的成员已确定、每条流水都只有一项付款且能合并时，可整组接受或拒绝。建议已失效但成员仍完整时，只能整组拒绝。多套联合方案的选择仍在迁移。见[双库测试](../../rust/scripts/verify/associations.py)。

本机演示包含合成关系场景、导入样例和操作索引；API 专属路径保持实际接口，故障模式仅在演示服务启用，未新增产品页面。

三端通过 Rust 服务查询收支、分类和账单原文，提交导入、删除、草稿和关联操作。记账、转账或编辑后，若响应中断或提交状态互相矛盾，客户端保留原操作 ID，恢复时先查[原收据](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/ClientCashCommandAdapter.kt)。手工记账、转账和助手记账共用[收据校验](../../compose/client-operations/src/commonMain/kotlin/com/finance/tracker/client/ClientCashWriteOperations.kt)。新请求先存入本次登录的加密库，存储失败时保留可编辑的输入。恢复时若原记录缺失或已被替换，停止发送。[流水编辑恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/CashMaintenanceRecoveryStore.kt)只保存操作定位信息，流水 ID 非法时停止恢复并保留原值。本机已保存的结果若缺少流水标识或与原操作矛盾，仅重新查询收据，无法确认时保留原操作。验证范围见[客户端任务](../../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。

本模块包含 **4 项页面级功能**：F-03 收支账本、F-04 收支详情与记账、F-07 收支分类管理、F-11 账本助手。F-04 由详情面板／表单承载，F-07 嵌入管理页；均保留独立任务编号。

本工作树的 UI 修复记录见 [fix-cash-ui-audit-findings](../../openspec/changes/archive/2026-10-31-fix-cash-ui-audit-findings/tasks.md) ：页面数不变，Web／Android／iOS 共用共享呈现；Web 代表视口、共享测试和相称跨端编译已验证，设备交互 QA 未执行。

离线演示提供合成收支、待确认关联建议、多币种和缺项草稿。内置账单含 7 行、5 个来源账户组。Web 与 Android 手机、平板模拟器已核对账本入口、选择与详情，iOS 已验证共享层编译和单元测试，未执行设备交互检查。

现金发生时间在服务端录入、规范写集及共享记录值／行归一沿 UTC 1900 年至 2100 年（含首尾日期）校验；投资、系统时间、原始账单与筛选日期保持各自合同。普通现金、含现金端转账及现金编辑在提交前校验，端侧金额筛选限制整数 20 位／小数 18 位，完整金额汇总不受单笔输入精度截断。

Rust 处理来源识别、关联候选、退款和转账配对，按工作区、筛选条件、时区和账本版本返回分页结果与完整月份的汇总。三端直接使用这些结果，不再下载账本快照来计算收支。

正式[应用入口](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/FinanceTrackerGraph.kt)在线读取收支、目录、流水详情、成员和账单原文。条目发生变化时隐藏过期的金额，点击重试重新读取详情。请求发不出去时提示“网络异常”，下一次操作仍可直接发起。记账结果不确定时，在原会话下查找收据。

[设置分类](../../rust/crates/ft-server/src/catalog/classification.rs)和[批量删除](../../rust/crates/ft-server/src/catalog/entry_deletion.rs)按收支 ID 和账本版本操作。三端和 [CLI](../../compose/README.md#删除收支) 都能先查看涉及的收支、流水和关联组数量。取消时保留选择。确认后整组删除并清理来源和相关候选，保留原流水与支付组成用于审计。列表有变化时需要重新选择。

刷新和筛选重新请求当前页，前台按已显示页的账本版本检查变更。翻页遇到版本变化时重新加载列表。

## F-03 收支账本

组合支付未分摊时，账本按支付顺序显示已选账户。同一账户只列一次，缺少账户时不猜测。分摊金额仍为空，草稿不计入月度收支。账户来自[服务端列表](../../rust/crates/ft-server/src/cash_page/views.rs)，三端共用[账户列](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerDisplay.kt)。

[服务端收支查询](../../rust/crates/ft-server/src/cash_page/mod.rs) 从一次读取返回当前页、全范围统计、筛选选项和月份位置。[收支目录](../../rust/crates/ft-server/src/cash_page/catalog.rs) 返回含停用账户的收支账户列表、按树序排列的分类及交易和关联选项。Web、Android 和 iOS 共用同一份在线读取合同。Rust 还可按流水标识[读取详情](../../rust/crates/ft-server/src/cash_page/record.rs)，按条目标识查询详情成员与[来源流水](../../rust/crates/ft-server/src/cash_page/sources.rs)。单条配对建议支持采纳和拒绝，决定后重新读取账本。独立手工记录不参与外部配对。[设置收支分类](../../rust/crates/ft-server/src/catalog/classification.rs)后重读列表，来源流水不变。联合决定和账户变更后的重新读取仍须验证。

**入口：** `/w/<workspaceId>/`，当前工作区默认账本。

**主路径：** 打开收支列表 → 搜索／筛选 → 连续浏览、分页或按序号定位 → 打开一笔收支进入 F-04。

**分支与操作：**

| 任务 | 可用路径 |
|---|---|
| 搜索与快捷筛选 | 按交易对方搜索；快捷项顺序为待确认、分割线、全部类型／支出／收入／转账；待确认按当前筛选范围计数，有结果或已选中时显示，切换时保留其他条件；筛选入口固定右侧并垂直居中，其余选项按可用空间自动换行 |
| 详细筛选 | 顶部两组单选标签分别为流水类型（与首页同步）、流水状态（全部／正常／草稿／关联建议）。正常仅含已确认流水。其他条件包括时间、币种和金额（含默认开启的“隐藏0元流水”）、分类、账户、转账细分、流水组成（单笔、支付镜像、退款抵扣、合并） |
| 记账与导入 | 从顶栏右侧的“记一笔”进入普通记账或转账 F-04。宽屏直接显示“导入账单” F-05，窄屏从更多菜单进入 |
| 批量维护 | 选中收支后可在线设置或清除分类，任一选择失效时全部保持原样。支持确认删除 |
| 刷新与恢复 | 筛选变化后从新结果浏览；整页读取失败可重新加载；追加分页失败保留已加载内容并可重试 |

金额筛选有误时，点“应用”可回到首个错误，其他条件保留。打开账本或重置筛选时，默认开启“隐藏0元流水”。按最终显示金额过滤，金额未知的草稿仍可查看。关闭开关后，也能看见带导入凭证的零元免押、消费和退款。余额校准和缺少凭证的历史零元记录保留原有可见性规则。筛选结果同步影响列表及其数量，端侧分页游标绑定当前筛选值及同一账本版本。无法识别的字段显示为未知值，不作为筛选项。当前筛选结果按准确总数、稳定顺序和绝对序号读取，并返回月份序号区间；读取版本变化时清理旧选择。

### 页面呈现

紧凑窗口上滑流水时，搜索框和快捷筛选一起收起。在列表任意位置下拉即可展开，顶栏保持可见，月份汇总跟随列表顶部移动。常规和宽窗口的筛选卡固定在顶部。搜索框与快捷项按可用空间并排或分行。快捷项自动换行，“待确认＋分割线＋全部类型”保持同组，“筛选”入口固定在右侧并相对快捷项整体垂直居中。空间足够时自然显示一行，页面不横向滚动。完整刷新隐藏旧流水与汇总并显示骨架，列表到顶、筛选完全展开后继续下拉可刷新，多选时停用下拉刷新。从顶栏刷新与下拉刷新都会先同步账本，再保留当前筛选重建列表。同步中不能重复触发。账本、导入预览与关联搜索共用瀑布流组件的时间分组、吸顶表头、右侧滚动条和收支行；账本与导入预览启用月度收支合计。手机上，月份标题独占首行并左对齐，单币种汇总在下一行显示币种、收入和支出，空间不足时按收支分组换行。多币种仍按列对齐。平板和宽屏在月份右侧显示汇总。矮窗口可以在汇总区滚动查看其余币种。月份汇总吸顶并由下月替换，`REGULAR`／`WIDE` 表头同步吸顶，`COMPACT` 只固定汇总。跨页记录逐笔懒加载，临近末尾自动追加。

手机流水在账户、分类和流水类型前分别显示图标。轻点流水打开全屏详情，长按进入选择模式。平板与宽屏保留行复选框，点击行打开右侧详情。选中后，顶栏显示数量、设置分类、删除与取消选择。退出选择时保持浏览位置。各窗口均无全选入口，删除入口及确认使用危险色。删除前的临时读取失败使用 Snackbar。批量操作结果待核实时，在操作区域提供在线核对入口，刷新完成后重新选择。

详细筛选先编辑草稿，点击“应用”后更新列表；日历确认只回填日期，关闭面板或 Escape 放弃未应用修改。详细筛选按时间、金额、分类、账户和其他条件分组；`COMPACT` 纵向排列并使用 Bottom Sheet，`REGULAR`／`WIDE` 在组内并排显示可配对字段并使用非全屏 Dialog。桌面表格依次显示选择、日期、账户、交易信息、分类、流水类型和金额，整行可打开详情；交易对方后显示备注。类型列按主流水显示类型及适用细分。交易信息列在核对原因下方显示“草稿”“配对建议”或“账单有变动”等有底色的标签，待处理行使用警告底色。行标签不使用“待确认”“已合并”。窄屏卡片保持同一信息关系。

窄屏滚动条滚动时显示、停止 2 秒后渐隐；桌面滚动条常驻。滚动条均覆盖列表而不挤占内容宽度，交互热区为 40 dp；拖动已加载内容时列表随距离连续移动，跨页仍按流水序号定位。桌面月份容器和吸顶栏与筛选卡右侧对齐，行内容内缩 16 dp、分隔线全宽。列宽、Dialog 尺寸和间距等实现细节见下方设计与任务证据，具体 UI 规范见 [UI 设计规范](../shared/ui-design-rules.md)。

### 实现与验证证据

当前导航、筛选草稿、日期、月份吸顶及编辑控件语义的回归范围见 [浏览器回归任务](../../openspec/changes/archive/2026-11-05-fix-web-regression-gates/tasks.md)。本次不增加页面或改变财务规则；Native 仅做相称编译与共享单测，未新增设备交互 QA。

- [`CashLedgerScreen.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerScreen.kt)
- [`CashLedgerScrollbar.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerScrollbar.kt)
- [`CashProjectionPagingSource.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashProjectionPagingSource.kt)
- [`FinanceRepositoryImpl.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/FinanceRepositoryImpl.kt)
- [`CashMaintenanceRepositoryImpl.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/CashMaintenanceRepositoryImpl.kt)
- [`FinanceComponents.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/FinanceComponents.kt)
- [`docs/shared/design-system/registry.yaml`](../shared/design-system/registry.yaml)
- [`compose-cash-ledger-redesign/tasks.md`](../../openspec/changes/archive/2026-10-21-compose-cash-ledger-redesign/tasks.md)
- [`compose-cash-import-account-mapping-redesign/tasks.md`](../../openspec/changes/archive/2026-10-17-compose-cash-import-account-mapping-redesign/tasks.md)

## F-04 收支详情与记账

新建时只切换支出、收入和内部转账可直接关闭。任一类型仍有未保存的输入或选择时，关闭前会询问是否放弃。

手记普通支出和收入在新建和编辑时都填写正数。支出记为负数，收入记为正数。仅修改备注时保留原金额。分摊、退款及原金额方向与类型不一致的记录保留原有符号。

内部转账可核对转出和转入账户及各自金额。同币种时转入金额跟随转出金额。选择发生时间时先核对日期，点时间后再输入时分。

在待确认列表核对提示和已知渠道。详情的「关联流水」按类型提示可能的对侧流水笔数。同一类型内按流水去重计数。单个候选默认选中，多个候选时点击整行选择。没有自动匹配的候选时，按橙色提示点「手动选择流水」。已有候选时可点「选择其他流水」。两种查找入口都在结果标题显示锁定的关联类型。点「接受建议」后先核对当前流水、要关联的流水和合并后的流水。已有合并时，当前流水显示原合并结果。新增流水逐行标注类型。导入详情使用相同的分组布局，直接展开且只读。在账本中也可点「关联流水」标题右侧的加号，按时间、渠道和金额区分同名流水。无匹配项时可清除已填的搜索条件。草稿详情在缺项下方显示橙色感叹号和补充提示，补齐后自动消失。正式入账前，表单定位到需要补齐的字段或分摊项。点「暂存草稿」可保留缺项，左侧「确认入账」会先检查并定位缺项。

**入口：** 从 F-03 打开详情面板或新增表单，不是独立路由。

[Rust 单笔记账](../../rust/crates/ft-server/src/cash/command.rs)按账户 ID 和指定币种保存收入或支出。成功和账户失效都有固定收据，使用相同操作 ID 重试不会重复入账。[内部转账](../../rust/crates/ft-server/src/cash/command/transfer.rs)在同一事务保存双方金额、转账关系、公共条目与收据。关闭隐藏零金额后可查看双端金额。记账时可直接[新建账户](../accounts/feature-map.md)，保存成功后保留原表单金额并选中新账户。Compose 将尚未拿到结果的操作按会话加密保存在设备上。

**查看主线：** 打开一笔收支 → 查看摘要、关联流水、账单原文和待处理事项 → 关闭返回账本。关联流水和账单原文直接展示；详情摘要与导入预览共用平面字段。

**业务路径与限制：**

| 任务 | 可用路径与边界 |
|---|---|
| 支出／收入／内部转账 | 在同一组按钮中选类型 → 填写必填项 → 保存。可留空的字段标题显示“（可选）”。支出与收入共用输入，切换内部转账分别保留两种表单的内容。账户不足时可在表单中创建，返回后自动选中新账户。保存响应中断时，原保存按钮接续同一操作。 |
| 编辑收支 | 导入收支只改允许共用的字段；普通手工收支可改完整业务字段；完整转账在同一任务保存双端，缺少完整组能力时只改公共字段 |
| 维护导入草稿 | 已有导入草稿可保存字段或分摊；普通保存仍为草稿，补齐后明确转为正式收支；保护成员身份与金额精度 |
| 处理关系建议 | 对符合资格的导入或历史正式收支，接受已选完整方案或拒绝整组；单方案默认选中，有备选时先单选完整方案 |
| 搜索关联流水 | 选择关系类型 → 后端仅返回可选的对侧流水并在资格过滤后分页 → 单选目标；建议搜索锁定关系类型；允许改选的建议可切换搜索并保留原方案，无备选时直接搜索 |
| 移除／解除关系 | 查看影响范围 → 确认；拒绝／移除在原确认页完成一次最终确认，冲突后可返回选择 |
| 处理来源差异 | 选择采用来源或保留当前值 |
| 处理身份问题 | 核对候选后明确合并 |
| 删除 | 核对并确认删除范围 |

只读角色只能查看，其他操作同时受工作区角色和流水来源资格限制。普通手工及手工转账不能对外关联。联合方案可查看、采纳或忽略完整建议。

**取消与恢复：** 关闭未保存内容时可取消关闭并继续编辑；保存失败留在当前任务重试；结果未知时核实原提交；事实已变化则刷新并重新选择。

### 页面呈现

手动记账显示来源，无原文时隐藏空分区。导入流水编辑页列出允许修改的字段。收支详情将对方账号完整程度放在账号后的括号内。详情摘要与导入预览的已知金额复用统一金额组件与语义色，金额未知时以中性色呈现。同币种内部转账编辑的连动转入金额使用与新建转账一致的只读输入框展示。记账表单使用 Material 3 Connected button group 单选支出、收入和内部转账，三项等宽铺满表单。币种列宽在各视口一致，发生时间在同一个字段中显示日期和时间。打开选择器后可一起修改，或点左下角的“现在”填入本地日期和时间。记账、流水详情和编辑在小屏覆盖顶部工具栏，在大屏以右侧面板和背景遮罩覆盖工具栏所在区域。

关联建议、查找结果、修改确认“当前信息／保存后”及疑似重复合并候选在手机、平板和桌面均复用紧凑流水行；疑似重复等待处理事项使用警告语义提示条，合并候选采用整行单选高亮并在暗色选中态保持可读对比度；详情与关联的错误、过期和结果未明提示统一使用语义提示条并内嵌重试入口。已关联和待确认的关系类型标签位于流水标题左侧。点加号打开查找页时，可用顶部标签切换关系类型。拒绝建议时用简短对话框确认整组操作。已有关系可按权限移除，账单原文按来源直接展示。

### 实现与验证证据

当前详情、来源原文、草稿字段／分摊保存和明确转正式已通过 Web 1440 px 合成账本真实 API 冒烟；普通记账／转账创建、普通金额及完整双端编辑、公共整笔编辑、来源采用和身份合并均有真实 API 冒烟证据。公共整笔编辑使用真实修订，保留来源字段和原文。旧直接编辑／任意关联页面及客户端 API 已移除。

关联 v6 及走查修复通过 22 项 Chromium 合成 API 流程、421 项共享单测及相称跨端编译；代表视口反馈验证、非性能回归和 SQLite／真实 PostgreSQL 契约有记录。复杂浏览器保存、最终演示及完整最终验收仍未完成，不能据入口接通或历史截图认定最终交付。

- [`CashCurrentRecordPanel.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCurrentRecordPanel.kt)
- [`CashRecordSummary.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashRecordSummary.kt)
- [`CashLedgerViewModel.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerViewModel.kt)
- [现金流水](cash-ledger.md)
- [`CashLedgerScreen.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerScreen.kt)
- [`维护任务`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashRecordTaskViewModel.kt)
- [关联实施记录](../../openspec/changes/archive/2026-10-28-cash-record-detail-relations-redesign/tasks.md)
- [`维护实施记录`](../../openspec/changes/archive/2026-10-28-compose-cash-ledger-maintenance/tasks.md#当前审查与验证)
- [操作流程](cash-ledger.md#5-操作流程及作用范围)
- [关联共享详情](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashDetailRelations.kt)
- [反馈与结果组件统一验收](../../openspec/changes/archive/2027-01-02-unify-cash-feedback-and-result-components/tasks.md)

## F-07 收支分类管理

更多菜单标明正在操作的分类。编辑时描述可留空，操作按钮紧随表单。

从管理目录选择“收支分类”可直接定位到标题。新建一级分类的入口位于列表末尾。名称错误显示在输入框下方。子分类跟随上级排列，搜索结果显示上级路径。

[命令行](../../compose/README.md#管理收支分类)可查看和维护分类目录、查看删除影响并确认删除。选中收支后可批量设置或清除分类。命令与三端使用相同版本检查。

Web、Android 和 iOS 通过 [Rust 分类接口](../../rust/crates/ft-server/src/cash_page/category_write.rs)创建、改名、移动和排序。改名或移动后，目录、筛选器和账本显示新路径，原流水仍属于原分类。其他分支的同名分类不受影响。目录已更新时，旧版本无法覆盖新内容。

**入口：** F-10 管理页的收支账本分组；`/w/<workspaceId>/cash-categories` 深链接定位本分组，无独立主导航。

**业务路径：**

- 浏览目录 → 搜索／排序 → 查看目标分类。
- 新建一级／子分类，或编辑名称、说明和父级。通过“调整顺序”可直接移到一个同级分类前或同级末尾。
- [删除分类](../../rust/crates/ft-server/src/catalog/deletion.rs)前查看受影响的流水笔数。先处理子分类。确认后，原来使用该分类的流水改为无分类，保留其他人工修改。目录或笔数变化时需重新发起删除。

**失败与恢复：** 目录读取失败可重试，保存和排序失败保留当前上下文。删除前的临时读取失败以 Snackbar 提示，删除结果未知时可刷新目录查看。查看者只能浏览，创建、编辑及更多操作保持禁用；语义激活不能打开编辑窗口。

### 实现与验证证据

分类已接入 Domain Repository、用例和 StateFlow ViewModel，Wasm 单测有通过记录。`COMPACT` 全屏编辑，`REGULAR`／`WIDE` 对话框编辑。Web Chrome 与 Android 搜索／创建 QA 通过，Android 新管理导航覆盖 390／768／1440 dp 的目录、分类保存和分类深链接定位。iPad 11 已验无结果搜索与创建；iOS 新布局仅共享编译，完整操作集仍需设备验证。

- [`CashCategoryScreen.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCategoryScreen.kt)
- [`CashCategoryViewModel.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCategoryViewModel.kt)
- [`CashCategoryUseCases.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/domain/CashCategoryUseCases.kt)
- [查看者物理与语义入口验证](../../openspec/changes/archive/2026-11-05-fix-compose-browser-regression-gates/tasks.md)
- [管理导航与分类模态验证](../../openspec/changes/archive/2026-10-21-unify-management-settings/tasks.md)

## 现金客户端接入证据

| 归档变更 | 功能边界 | 实现与验证状态 |
|---|---|---|
| [账本零元筛选与快捷筛选布局](../../openspec/changes/archive/2026-10-29-cash-ledger-zero-amount-filter/proposal.md) | 按最终显示金额精确隐藏零元结果，保留金额未知草稿；待确认数与分页共享筛选条件；窄宽度快捷项自动换行 | 已接服务端、Compose 共享筛选及重置行为；SQLite／PostgreSQL 合同、Android Host／iOS Simulator 共享测试和 Chrome 390×844／768×1024 交互检查通过。原生设备交互未运行 |
| [账单导入](../../openspec/changes/archive/2026-10-28-compose-cash-import-workflow/proposal.md) | 文件／账户准备、统一预览、确认、真实结果、未知核实与退出恢复 | 共享全屏对话框已接入上述流程；用户已确认账户分组与密码按钮方向。来源账号分组、同名合并选择、Material 3 排版和验证状态见 [变更任务记录](../../openspec/changes/archive/2026-10-29-cash-import-source-account-grouping/tasks.md)。 |
| [账本与补处理](../../openspec/changes/archive/2026-10-28-compose-cash-ledger-maintenance/proposal.md) | 当前列表／详情、草稿、来源问题、已保存关系组、分类与删除 | 当前列表／详情、状态筛选和草稿维护已接入；来源问题已接线；关系完整组、公共冲突及解除继承已通过真实 API 验收，最终演示待确认 |
| [记账与编辑](../../openspec/changes/archive/2026-10-28-compose-cash-entry-editor/proposal.md) | 公共属性整笔编辑、普通手动记账、同入口转账及双端编辑 | 公共整笔编辑及创建方式权限已接入；普通记账、转账创建及模式输入保留已接入；完整转账在同表单编辑双端，缺少完整组能力时只改公共字段 |

上表只索引实现与验证记录，当前行为以主规格和共享 Compose 页面为准，未完成项统一见 [总览待办](../feature-map.md#跨端覆盖与待办)。

## 相关规格

- [收支账本](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashLedgerScreen.kt)
- [收支详情与编辑](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCurrentRecordPanel.kt)
- [分类管理](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashCategoryScreen.kt)
- [账本浏览规格](../../openspec/specs/cash-ledger/cash-ledger-browser/spec.md)
- [流水分类规格](../../openspec/specs/cash-ledger/cash-record-classification/spec.md)
- [分类管理规格](../../openspec/specs/cash-ledger/cash-category-management/spec.md)
- [对方账户转账匹配规格](../../openspec/specs/cash-ledger/counterparty-account-transfer-matching/spec.md)
- [交易关系规格](../../openspec/specs/cash-ledger/transaction-relations/spec.md)

## F-11 账本助手

收起侧栏时点“助手”可打开新对话，展开侧栏即可查看当前账号在该工作区的本机历史对话。离线演示可用示例填写问题，点发送后在输入框下方提示无法发送并保留原文。选择标题可直接继续对话。三端与服务端使用 v3 工具协议，只能接续当前格式的对话和确认卡。已有对话有本机地址，当前账号与工作区可以在这台设备上刷新或直接打开。可从侧栏或当前对话的页头操作置顶、重命名和删除历史。已写入账本的流水保留，记账结果核实期间暂停删除。助手通过 Rust 在线查询当前工作区的账户、分类、流水详情及汇总，打开对话无需下载账本快照。模型由[服务端配置](../../compose/README.md#账本助手与系统配置)。CLI 可用 `ft assistant policy` 查询上下文预算和技能版本。查询和分析结果以 Markdown 逐段显示，后续筛选和查看详情直接在对话中提出。点击对应工具摘要可核对实际查询或记账状态。

只有记账确认使用业务卡。可查看并确认支出、收入或内部转账，确认后才写入账本。待确认时发出新消息会取消原卡；新卡替代后旧卡显示「已过期」。重开对话可继续编辑和确认未提交的原卡。提交期间，确认和取消按钮均不可用。[助手会话](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineAssistantSession.kt)只在原操作有有效成功收据时显示「已写入」。结果未确定时沿用原操作查收据。在首段回复前失败时，用户消息显示「未送达」。已有正文后中断时保留部分回复，并显示「回答已中断」。可重试原消息，部分回复会由新回复替换。重新打开应用或恢复网络时保留历史及发送状态，推理需要手动重试。

助手按意图调用内置的记账、查流水与详情、查收支汇总、分析与导出流程。脚本通过[在线查询](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineAssistantReader.kt)获取当前工作区的账本数据，记账脚本只准备待确认草稿。对话可生成 CSV、Markdown 和纯文本。助手用当前应用语言和设备时区理解相对日期，用户可在对话中明确指定其他语言或时区。助手根据查询结果在本机生成文件，发出后可点击附件卡直接保存，也可在 30 天内按该附件继续加工。到期后卡片保留文件名并显示「已过期」。每条已保存的对话菜单可打开「此对话的文件」。完成的回答和保留部分正文的中断回答可复制原始 Markdown，并显示已记录的本地时间。对话与附件留在当前设备和工作区。

Web、Android 和 iOS 共用该页面及缓存逻辑。推理需要服务端配置模型，本机预览可连接合成模型或已配置的 DeepSeek。当前分支的确认卡、Markdown 回复与附件实测范围见 [确认卡验收记录](../../openspec/changes/ledger-workflow-a2ui/tasks.md)。基础能力和流程技能的证据见 [助手验收记录](../../openspec/changes/archive/2026-12-02-add-client-ledger-assistant/tasks.md)和 [技能验收记录](../../openspec/changes/archive/2026-12-06-move-ledger-tools-to-skills/tasks.md)。

对话在推理预算内保留较早的工具调用及结果，供助手继续查账。长对话会自动压缩早期上下文，当前设备对话保留原始消息与结果。助手基于窗口内的记录和已压缩摘要继续。技能目录会随推理请求提供，已压缩的技能说明可重新读取。 [上下文验收记录](../../openspec/changes/archive/2026-12-06-preserve-ledger-assistant-context/tasks.md)。
