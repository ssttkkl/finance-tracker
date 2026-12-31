# 导入模块

[账单分类](../../rust/crates/ft-import/src/record_type.rs)使用来源证据。银行摘要明确为跨境汇款时保留转入或转出方向。只有摘要明确购汇、结汇或汇兑等业务时才按换汇处理。有效交易缺少业务类型时保留金额和币种，保存为草稿，不参与统计。异常行跳过并在处理明细说明原因。完整对方账号仅在有权限的预览详情中读取。

建行和工行借记卡按[明确摘要和本方资金方向](../../openspec/specs/cash-ledger/cash-record-classification/spec.md)识别消费、费用、转账和提现。建行代理收款、工行金融付款等缺乏明确业务含义时保留草稿。微信零钱提现从零钱扣款。支付方式明确给出单张银行卡的四位尾号时，保留尾号供[核对转账](../cash-ledger/feature-map.md)使用。提现本身不生成银行卡的到账流水。微信原消费和原转账保留原来的类型，独立的消费退款或转账退回按[原订单和金额](../cash-ledger/feature-map.md)核对。

支付宝分期按[实际付款账户](../../rust/crates/ft-import/src/funding.rs)分组。银行卡分期保留银行、卡种和四位尾号，与同卡普通支付共用映射。账单原文保留分期期数和优惠。标注金额或优惠后仍能确认唯一付款卡时，沿用这张卡核对[同笔消费](../cash-ledger/feature-map.md)。

[支付宝付款金额](../../rust/crates/ft-import/src/funding/alipay.rs)按账单原文核对。单账户没有标注金额时使用总额。明确标注的金额损坏或与总额不符时，只跳过该行，原因见处理明细。组合支付能识别部分账户时，保留已知账户和金额。缺少账户、缺少分摊金额或分摊合计不符时可保存草稿，补齐并核对后再入账。

支付宝账单中，以下规则只适用于“不计收支”的交易。分类为“其他”、对方为网商银行、商品说明为“转出到网商银行”的成功交易，非零金额按账户间转账从付款账户转出。交易状态为“芝麻免押下单成功”的零元记录没有其他明确类型时，按“其他”保留。规则见[支付宝导入规格](../../openspec/specs/import/statement-import/spec.md)。

正式导入页一次读取账户、分类和账本选项。请求发不出去时显示“网络异常”，可以重试。[导入恢复记录](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/ImportRecoveryStore.kt)与[建户操作](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/ImportAccountRecovery.kt)分开保存。账户恢复完成后才可确认导入。

Rust 服务用[独立进程](../../rust/crates/ft-server/src/worker.rs)解析工行 PDF 和 XLS、XLSX 账单。PDFium 随镜像分发。工行明细按页核对声明笔数，排除页脚和水印。信用卡按表头位置区分入账金额、余额、对方和摘要，只有列位置明确时才能在缺余额的情况下使用入账金额。借记卡各页声明的本方卡号必须一致。服务先读取 CSV、XLS、XLSX 表头或 PDF 首页。只有一个渠道匹配时才解析业务行。识别失败时，三端允许移除文件后重新选择，CLI 停止准备，不入账。CLI 和在线文件请求复用同一解析逻辑，三端正式导入页共用[在线任务](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportWorkflow.kt)。

Rust CLI 的[现金导入](../../compose/README.md#账本-cli)可同时准备多份文件，按来源选择账户。可靠匹配可预选。未映射的流水保留草稿，预览后可以补选账户。预览或改选结果与指定账户不一致时，CLI 报错并停止，不确认导入。同一批文件里的同一订单只预览一次。银行账单逐行读取有效交易编号，消费和退款可能共用商户单号，因此不按商户单号去重。各文件修改时间齐全且互不相同时，使用最后修改的那份。否则使用最后选择的那份。固定财务字段或原文字段集合冲突时，跳过该订单的全部行，其他订单继续导入。建行和工行借记账单逐行读取币种。工行信用卡按入账币种和入账金额记账，交易币种和交易金额可在账单原文查看。CLI 预览和翻页均显示将保存的金额和币种。账户不支持实际入账币种时返回账户和缺少的币种，追加后可重新预览。Compose 在选择账户时提示将自动添加的币种，点下一步后先补齐再预览。若其他设备改变了账户的币种，页面会显示最新缺项。每个服务进程同时生成最多 4 个预览，后续请求在限额内排队。Compose 保持处理中，CLI 自动等待并只输出最终结果。一步导入在确认前检查预览是否来自本次准备的文件、账户选择是否一致。按批次确认时，CLI 发送空对象。服务端拒绝空数组或额外字段，拒绝后可继续确认仍然有效的预览。确认成功、同键重试和断线后查回都返回[相同的导入收据](../../rust/crates/ft-contracts/src/lib.rs)，显示首次保存的笔数和账本版本。`--json` 失败时返回错误码和可用的处理提示。预览只列确认后将保存的流水，同一订单只列一次。银行账单没有交易编号时，同一份文件中内容相同的两笔消费各自保留，可以单独选一笔存为草稿。重传原文件不重复入账。已识别本方账户、没有交易编号时，若另一份账单多出相同消费，只有完整范围和出现次数能证明是新增交易才自动补记。无法判断的部分保存为疑似重复草稿，不计入收支。可在流水详情单独保留或合并。账户都已选好但金额分配不明的组合支付保留一笔待分摊草稿，其余流水正常入账。从预览返回改选账户可复用已上传文件。处理明细单列重复和冲突原因。文件、账户或账本变化后须重新预览。新流水在确认时保存账单原文。CSV 和工作簿保留未命名列与空值，列名重复时整批停止。微信必须提供交易单号，支付宝必须提供交易订单号。商家或商户单号不能代替它们。缺少必需的交易号列时拒绝文件。单行的交易号、金额、时间、币种、收支方向或结构异常时，只跳过该行，处理明细逐行说明原因。支持 8 位日期和 14 位交易时间。支付宝将信用借还标为不计收支时，还款从付款账户扣除。组合还款按每个账户的分摊金额扣除，账单原文保留原金额。银行文件没有可靠本方账号和流水号时，按文件内容和行位置区分交易。相同文件改名后重传不会新增，文件内不同位置的相同交易分别保留。工行 PDF 只保留解析器能从单笔记录识别的字段。实现见 [Rust 导入服务](../../rust/crates/ft-server/src/import.rs)和 [CLI 测试](../../rust/scripts/e2e/cli_e2e.py)。

Rust 和 [Kotlin 共享请求](../../compose/client-operations/src/commonMain/kotlin/com/finance/tracker/client/CashLedgerCalls.kt)支持按原会话读取文件、来源、币种与建议账户，追加文件后也可继续读取。上次选择与当前建议分别返回。三端按[账户名称](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/domain/ImportAccountSuggestions.kt)排列下拉框中的建议。切换界面语言不改变排序和已选账户。Rust 和 [Compose 共享请求](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportFiles.kt)支持创建空会话、并发追加文件、替换或移除指定文件。同一引用重复追加相同内容时不重复解析。文件变化后需要重新预览。解析结果或会话超过[暂存限制](../../compose/README.md)时保留原版本。[导入暂存](../../rust/crates/ft-server/src/import/staging.rs)支持内存和 R2。服务定期清理过期内容。R2 可在原期限内恢复解析结果和预览，真实存储桶尚未联调。Rust 与共享调用支持按本人会话取消，已提交时拒绝取消。按批次查询币种需求也仅限批次本人。Rust 按来源引用创建在线预览，返回去重后的正式与草稿笔数。在线预览项按时间倒序分页，可只看待处理或已确认项。Rust 按显示时区为全部、已确认和待确认项分别汇总逐月收支，覆盖未加载的页。退款抵减支出，转账和草稿不计收支。[共享预览读取](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportPlans.kt)可按原会话打开最新预览，重新选择账户时使用原计划 ID。单笔详情按需读取原始行和资金分摊，保留尚未确定的金额和账户。账户改名等操作改变账本版本后，旧预览不能再提交。原操作已经提交时，按原操作键可查回收据。

单笔流水独立成条目时，可通过共享请求修改整笔备注、交易对方、对方账号、账号属性和分类。修改受当前权限和上次预览授权限制，保存后仍可查看账单原文。只改账户时保留整笔修改，撤销全部修改时恢复来源值。

预览和[收支账本](../cash-ledger/feature-map.md)按相同规则汇总新增流水。消费 100 元后收到一笔 20 元的退款，关联尚未确认时，分别计支出 100 元、收入 20 元。确认抵扣后，原消费按净支出 80 元统计。普通转账、还款和提现在没有明确内部调拨依据时按进出方向统计。明确的账户间转账只影响相关账户的余额。

同一交易号再次导入时，[更新预览](../../rust/crates/ft-server/src/import/updates.rs)列出未受手填保护的变化。新账单更正了对方账号时，可随导入一起更新，也可在收支详情稍后处理。只有卡尾号改变时，详情只列一次。账号已手填或手动清空时，收支保留人工值，仍可核对账单原文。

在「管理 → 收支账本 → 个人设置」中可切换「导入自动配对」。设置只影响本人在当前工作区新生成的预览，包括终端导入。已生成的预览按原设置确认。关闭后不生成关联建议，也不会自动配对。导入后仍可从收支详情搜索流水并手动关联。已有关系和账单去重不受影响。

默认开启时，服务端按[交易关联规则](../cash-ledger/feature-map.md)查找同批和历史流水。若曾忽略一对转账，补到另一笔合格流水后仍可收到新的待确认建议。选择“待确认”可以查看仍有建议的收支。点击“关联建议”所在的行，在只读详情核对双方金额、账户、时间和已折叠的账单原文。列表按已确定的关系计数和汇总，收据按原始流水计数。

| 预览时看到的情况 | 金额与核对方式 |
|---|---|
| 银行和平台已确定是同一笔消费，又有一笔退款待确认 | 支出只计一次。退款先按收入列出，确认抵扣后才减少原支出 |
| 原订单已经全额抵扣，同笔支付还需确认 | 抵扣后为 0 元，银行消费仍单列。后补银行账单时，详情会列出已有抵扣，确认合并后净额仍为 0 元 |
| 两个渠道都有退款，需要整组核对 | 保留已确定的抵扣，尚未合并的成员按各自金额列出。导入后从收支详情一起核对消费和退款。属于同一笔的退款只抵扣一次 |

CLI 的[预览和翻页](../../rust/crates/ft-server/src/import/pairing.rs)也会列出需整组核对的同笔消费和同笔退款。组内合并只供核对。独立建议可分别接受、延后或忽略。每次确认都会重新核对完整关系。手填值不一致时，预览列出有冲突的字段，导入后在收支详情选择。旧账单的建议不会因导入另一份账单自动确认。结果页按本次涉及的收支显示待确认关联笔数，草稿和延后更新只计入待确认总数。

导入收据按流水和关联分别提供结果。关联结果保留导入时的状态。之后在流水详情接受或拒绝建议，原收据仍显示当时的结果。

Compose 共享层的在线准备接口支持逐个上传文件、改选账户、重新预览和取消。单个文件读取失败时继续处理其他文件，请求中断时保留已上传文件和未处理文件列表。需要密码、工行借记卡缺少本方卡号或无法识别的文件单独显示原因。建行借记卡和工行信用卡缺少本方账号的有效流水按文件保存为草稿，不参与账户映射。替换或移除这些文件后可继续预览，成功文件无需重传。共享任务根据服务端返回的权限开放确认，提交前保存原操作引用。确认时只接受本次会话、预览和修订对应的收据。重启或结果不明时按原操作查询。如果同一会话中更新的预览已经提交，显示实际收据。仅在服务端允许时重试原请求。确认失败时可按错误编号和已知来源位置排查。收据分别列出正式流水、草稿、重复和跳过笔数。全为重复时没有新增，全部冲突时没有保存，部分冲突时保留其他行的实际结果。临时会话过期后，本人仍可在原工作区用收据 ID 或操作键找回收据，分页查看逐行结果。共享层退出前先查询未确定的提交，关闭时发现已经提交则返回实际收据。已删除或隐藏的流水保留原处理结果，只有当前账本可见的本次新增流水提供跳转。共享层可通过账本分页查看本次仍待确认的条目，排除重复导入的既有流水。已识别多种支付方式的新流水可逐项选择账户、填写金额。手工分摊只影响本笔，不改变来源账户建议。有写权限的成员可将新流水留作草稿，重新选择账户时保留这项决定。相同订单只能决定一次。已入账的订单只有账单内容变化时，预览列出变化，确认后更新原流水。手填的收支内容优先，金额不重复计算。独立流水可改选“稍后处理”，在流水详情中决定是否采用。重新打开同一预览时可恢复已选账户、行决定和整笔修改。替换文件后只保留相同来源的账户选择。处理明细另列本次重复、无需更新的已有流水、单号冲突和跳过原因。重新打开时没有原文件名的账单显示渠道名称。账户未选或资金方式不明的行可在 Compose 在线预览中保留为草稿。从本次待处理入口查看账本时按收据筛选。取消待处理筛选会同时清除收据范围。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

正式入口在[应用依赖配置](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/FinanceTrackerGraph.kt)按登录会话创建在线任务，演示仍使用合成数据。Web 的 Worker 不再解析账单、生成预览或组装导入结果。共享客户端按服务返回的来源和处理结果展示，不自行生成导入计划，见[在线流程](cash-import-flow.md)。确认前可以退出。确认后等待服务端返回收据，中断后按原操作查询。共享存储只保留在线导入恢复引用，不再读写本地导入批次。投资展示仍依赖 Worker。已合并收支的账单变化可随导入更新，暂不支持留到详情处理。完整验收范围见[在线客户端任务](../../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。

## F-05 现金账单导入

**入口：** `/w/<workspaceId>/cash-import`，从收支账本打开的全屏任务。

```mermaid
flowchart TD
    A[选择账单并解析] --> B[选择对应账户]
    A --> P[文件失败或需要密码]
    P --> A
    B --> C[预览]
    C --> B
    C --> D[一次确认整份计划]
    D --> E[查看实际结果]
    D --> V[账本版本已变化]
    V --> U
    U -->|未提交且旧预览已失效| C
    E --> F[查看账本或处理本次待确认]
    D -->|结果未知| U[查询原操作]
    U -->|已提交| E
    C --> X[确认前退出]
    X --> Y[保留已生效的账户改动]
```

**步骤与分支：**

| 步骤 | 操作与结果 |
|---|---|
| 进入时加载失败 | 账户、分类或账本选项读取失败时阻断任务；明确网络或服务故障提供重试，程序错误显示“系统错误”。关闭保留恢复信息，加载中不显示错误或重试 |
| 文件准备 | 选择一个或多个账单逐份解析，上传过程中仍可继续追加（最多 3 个并发），可移除或替换单份文件；单份失败可重试或删除，成功文件保留；失败或需密码时下一步显示禁用样式，点击提示处理原因 |
| 短暂操作反馈 | 文件选择器失败和处理中尝试退出在当前任务、账户表单或处理详情显示 Snackbar，选择账户的临时读取失败提供 Snackbar 重试。超限追加汇总未加入数量，文件原因与移除入口仍保留。实现与验证状态见 [规范对齐任务](../../openspec/changes/archive/2026-11-03-align-cash-import-product-rules/tasks.md)。 |
| 密码和重选 | 本机保有原文件时输入密码即可重试。需要重选时只替换该文件。服务中断先读取会话，按文件显示原因和错误编号 |
| 来源分组 | 本次账单涉及至少两种来源渠道时按渠道与账号分组；仅一种渠道时直接列出来源账户；同账号资金方式共组，不同账号分开 |
| 对应账户 | 可逐个选择目标账户，也可暂不选择并保存草稿。多渠道默认合并无冲突的同名账户。恢复不同的选择时保持分开，主动启用合并才清除冲突 |
| 账户准备 | 优先展示名称相似或已确认建议的账户。新建账户保存后立即生效。重名时保留名称、类型和币种。Web 导入账户与草稿表单可用键盘选择，按 Esc 只收起当前选项。缺少币种先提示，点击“下一步”时补齐。结果未知时用原「保存」接续，先查收据。只有明确查无收据、原请求与本机操作键都还在时才重发。返回后刷新账户列表 |
| 预览 | 默认优先待确认，没有待确认项时展示全部。复用账本列表，按筛选计数、分页和定位。列表和只读详情共用金额。列表统一标记“草稿”，保留核对说明，详情列出缺项。重复或跳过的原因见处理明细，有依据时显示 CSV 记录序号或工作表行号。重选后无法核实文件名时用渠道名 |
| 返回修改 | 返回文件或账户步骤修改后重新生成预览 |
| 整批超限 | 预览发现超限，或接续确认时核实原提交明确未写入，返回文件步骤并保留账单和对应账户。结果未知时继续核实原提交 |
| 提交与结果 | 一次确认整份计划。结果未知时先按原操作查询。确认后以收据为准，直达本批待确认收支。本机恢复信息写入失败时先补存。待处理数量读取失败时只重读列表。两种重试都不会重新确认导入 |

**取消与恢复**　确认前可以退出。已经生效的新建账户和补币种保留，未确定的账户操作单独核实。计划失效时重新生成预览。会话过期、不存在或已在别处确认时停止提交并提示关闭。提交结果未知时按原操作核实。

**账户与来源边界：** 微信交易使用固定 `source_scope_key` 和非空交易单号，不再填写来源名称或保存跨导入账户映射。支付宝每条业务行必须有有效 `交易订单号`，同一工作区内跨支付宝账号按交易号匹配流水；账号分组和目标账户选择仍分别保留。微信昵称和支付宝脱敏账号只用于本次分组，跨渠道合并只共享本次目标选择。工银亚洲解析由本流程承载，不新增页面。支付宝流水号规则及验证见 [支付宝流水标识任务](../../openspec/changes/archive/2026-10-29-cash-import-alipay-transaction-identity/tasks.md)。

### 页面呈现与验证

导入预览复用 Paging3 连续加载、时间分组吸顶和右侧序号滚动条；月度收支合计按整份预计结果及当前筛选计算；compact 的月份独占首行，下方每币种的收入和支出横排右对齐；详情在宽屏侧滑、小屏切入；返回保留列表位置与筛选。用户已确认账户分组和密码操作方向，Material 3 排版及准确验证范围见 [账户分组变更任务](../../openspec/changes/archive/2026-10-29-cash-import-source-account-grouping/tasks.md)。

Web 用合成账单验证多账户选择、预览、刷新恢复、整批确认和本次待处理筛选。另测目录加载失败后重试及工作区切换。Android 与 iOS 共用入口，未做原生设备交互验证。详见[客户端验收记录](../../openspec/changes/archive/2026-12-29-compose-online-client/tasks.md)。

### 实现与验证证据

- [格式回归夹具](cash-import-fixtures.md)列出账单样本。Rust 迁移的执行范围以[服务端验收记录](../../openspec/changes/archive/2026-12-29-rust-server-migration/tasks.md)为准。
- [`CashImportTaskScreen.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportTaskScreen.kt)
- [`CashImportTaskViewModel.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportTaskViewModel.kt)
- [`CashImportItemsPagingSource.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportItemsPagingSource.kt)
- [`CashImportReviewList.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportReviewList.kt)
- [`CashImportPreviewPanel.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportPreviewPanel.kt)
- [`CashImportDiagnostic.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportDiagnostic.kt)
- [变更任务](../../openspec/changes/archive/2026-10-29-cash-import-source-account-grouping/tasks.md)
- [`App.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/app/App.kt)
- [`CashImportPreparation.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportPreparation.kt)
- [`FinanceTheme.kt`](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/FinanceTheme.kt)
- [导入客户端范围与验证](../../openspec/changes/archive/2026-10-28-compose-cash-import-workflow/proposal.md)

## 后端能力与客户端边界

| 能力 | Rust 服务端 | Compose 客户端 |
|---|---|---|
| 多文件准备 | [上传与处理](../../rust/crates/ft-server/src/import/files.rs)按文件保存解析状态和原因 | 可替换、移除和重试，未就绪时不能预览 |
| 预览 | [生成预览](../../rust/crates/ft-server/src/import/online.rs)并返回[按条件分页的预计流水](../../rust/crates/ft-server/src/import/pages.rs)和处理明细 | 默认先显示待确认流水，没有时显示全部。返回后可修改账户 |
| 写入与恢复 | [确认](../../rust/crates/ft-server/src/import/confirmation.rs)按原操作查询结果，[收据明细](../../rust/crates/ft-server/src/import/results.rs)只读取本次新增的流水 | 刷新后可读取结果，按收据打开本次待处理范围。没有逐项失败处理入口 |
| 账户准备 | 账户命令即时保存并可按操作键查询 | 账户恢复与目录加载完成前禁止首次确认。账本版本变化后按原操作查结果，未提交时重新生成预览 |
| 后续维护 | 详情、来源、分类及删除已接在线服务 | 草稿补齐、收支修改与关联维护的支持范围见[收支账本](../cash-ledger/feature-map.md) |

## 无独立页面的能力

投资账单导入和投资连接器同步目前没有独立 Compose 页面或路由，不计入现有页面，也不据后端代码或规格存在认定客户端可用。Rust 的 [投资事件导入](../../rust/crates/ft-server/src/invest/batch.rs) 接收事件 JSON。一个批次只推进一次账本版本，整批失败不入账。使用同一操作键重试成功的请求时返回原收据。同步请求仍逐项处理。券商原始文件解析尚未接入。

## 相关规格

- [现金导入任务](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportTaskScreen.kt)
- [现金导入会话规格](../../openspec/specs/import/cash-import-session/spec.md)
- [账单导入规格](../../openspec/specs/import/statement-import/spec.md)
- [工银亚洲导入规格](../../openspec/specs/import/icbc-asia-current-account-import/spec.md)
- [投资账单导入规格](../../openspec/specs/import/investment-statement-import/spec.md)
- [连接器同步规格](../../openspec/specs/import/investment-connector-sync/spec.md)
