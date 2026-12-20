# 导入模块

正式导入页一次读取账户、分类和账本选项。请求发不出去时显示“网络异常”，可以重试。账户恢复完成后才可确认导入。

Web 启动只请求应用脚本。旧本地流程在首次调用时加载账单计算 Worker。

Rust 服务用[独立进程](../../compose/rust/crates/ft-server/src/worker.rs)解析工行 PDF 和 XLS、XLSX 账单。PDFium 随镜像分发。CLI 和在线文件请求复用同一解析逻辑，Compose 正式导入页仍待切换。

Rust CLI 的[现金导入](../../compose/README.md#账本-cli)可同时准备多份文件，按来源选择账户。可靠匹配可预选，缺任一组时整批停止。预览只列确认后将保存的流水，同一订单只列一次。账户都已选好但金额分配不明的组合支付保留一笔待分摊草稿，其余流水正常入账。从预览返回改选账户可复用已上传文件。处理明细单列重复和冲突原因。文件、账户或账本变化后须重新预览。新流水在确认时保存账单原文。CSV 和工作簿保留未命名列与空值，列名重复时整批停止。微信必须提供交易单号，支付宝必须提供交易订单号。商家或商户单号不能代替它们。交易号缺失、为占位符或超过 512 个字符时拒绝整份文件。微信普通转账缺少收支方向时只跳过这一行，原因见处理明细。支持 8 位日期和 14 位交易时间。支付宝将信用借还标为不计收支时，还款从付款账户扣除。组合还款按每个账户的分摊金额扣除，账单原文保留原金额。银行文件没有可靠本方账号和流水号时，按文件内容和行位置区分交易。相同文件改名后重传不会新增，文件内不同位置的相同交易分别保留。工行 PDF 只保留解析器能从单笔记录识别的字段。实现见 [Rust 导入服务](../../compose/rust/crates/ft-server/src/import.rs)和 [CLI 测试](../../compose/rust/scripts/e2e/cli_e2e.py)。

Rust 和 [Kotlin 共享请求](../../compose/client-operations/src/commonMain/kotlin/com/finance/tracker/client/CashLedgerCalls.kt)支持按原会话读取文件、来源、币种与建议账户，追加文件后也可继续读取。上次选择与当前建议分别返回。Rust 和 [Compose 共享请求](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportFiles.kt)支持创建空会话、并发追加文件、替换或移除指定文件。同一引用重复追加相同内容时不重复解析。文件变化后需要重新预览。解析结果或会话超过[暂存限制](../../compose/README.md)时保留原版本。[导入暂存](../../compose/rust/crates/ft-server/src/import/staging.rs)支持内存和 R2。服务定期清理过期内容。R2 可在原期限内恢复解析结果和预览，真实存储桶尚未联调。Rust 与共享调用支持按本人会话取消，已提交时拒绝取消。按批次查询币种需求也仅限批次本人。Rust 按来源引用创建在线预览，返回去重后的正式与草稿笔数。在线预览项按时间倒序分页，可只看待处理或已确认项。Rust 按显示时区为全部、已确认和待确认项分别汇总逐月收支，覆盖未加载的页。退款抵减支出，转账和草稿不计收支。[共享预览读取](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportPlans.kt)可按原会话打开最新预览，重新选择账户时使用原计划 ID。单笔详情按需读取原始行和资金分摊，保留尚未确定的金额和账户。账户改名等操作改变账本版本后，旧预览不能再提交。原操作已经提交时，按原操作键可查回收据。正式导入页尚未切换。处理明细另列本次重复、已有流水和单号冲突。账户未选或资金方式不明的行可在 Compose 在线预览中保留为草稿。[Rust 确认服务](../../compose/rust/crates/ft-server/src/import/confirmation.rs)支持整笔修改、资金分摊和单行决定。提交后本人可在当前工作区按收据查看结果和本批待确认。正式页面待切换。

Compose Wasm 在后台读取和解析 CSV／XLSX、组装核对输入并生成现金导入预览。文件处理失败可重试该文件，保留同批已完成的文件。核对先返回摘要和首屏，后续分页与详情按需读取。确认时复用本次核对生成的请求正文。等待页的大标题为「正在导入」，下方显示当前阶段。服务器受理或正在保存时，可从「取消导入」或左上角关闭按钮确认取消；确认已保存后，两处均禁用。保存成功后，后台逐页校验明细并归档，再刷新本机快照，整理中断后重新打开原任务仍可继续。若账本变更使原写集被拒绝，先核实原收据，再由 Worker 基于最新完整快照重算。结论变化时重新核对。后台也处理账户准备、旧 XLS 归一化及较大结果的分页计算。Android 和 iOS 复用同一套业务规则。

[返回产品总览](../feature-map.md) · [跨端覆盖与待办](../feature-map.md#跨端覆盖与待办)

服务端旧会话、上传、计划、分页及确认 HTTP 方法已退役，维护核实只接收自己的计划。新导入继续使用本地完整计算、写集与永久收据；PDF／旧 XLS 保留无状态解析。原 11 份月度文件经本地计算和真实双库写集核对独立事实与重复导入；四份实际格式文件的浏览器回归已通过，验证本地 XLSX 无来源提示识别、原账户与补币种、有效选择恢复／冲突同名组重选、206 条事实及结果和本地账本；更广 parity、内部旧编排及导入专属暂存尚待清理。准确覆盖见[回归夹具](cash-import-fixtures.md)和[当前任务](../../openspec/changes/offline-first-ledger-import/tasks.md)。

公共字段编辑已由当前完整文件计算、真实 Task 和正式写集验证：首次选择当前目标可继续核对，未知／过期目标和不可用分类保留原核对，清空值可恢复，来源原文与整批回滚保持。当前 Compose 导入详情仍为只读，尚未提供公共字段编辑入口；这些内部验证不代表页面入口已接通。实现证据见 [Task](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportTask.kt) 与[当前合同测试](../../compose/rust/scripts/verify/deprecated.py)。

旧服务端的文件导入预览／确认协调器及专用提交器已移除；完整文件计算与正式写集覆盖多行双来源、公共人工值、组成项及精确余额，联合退款确认／暂缓、组内实际写后整体回滚，以及草稿更换／重排组成项后的实际身份。无状态 PDF／旧 XLS 解析、维护提交及永久收据保持；旧导入计划的暂存副本、页面缓存及批量写入准备器已移除，维护计划的通用存储与 TTL 清理保持；旧文件空页发现写入入口已移除，文件占用页与空页选择由真实本地计算完成，服务端校验并保存明确证据；物化表及 parity 清理仍待完成，不能据本片视为整个退役结束。

本模块包含 **1 项现有页面级功能**：F-05 现金账单导入。投资账单导入和连接器同步有后端能力规格，但没有独立 Compose 页面或路由。

本工作树的导入修复见 [规范对齐任务](../../openspec/changes/archive/2026-11-03-align-cash-import-product-rules/tasks.md)。页面数不变，Web／Android／iOS 共用共享呈现；共享测试与编译通过，Web 冒烟与独立设计复核已完成，设备交互 QA 不在默认范围。

离线演示 Graph 默认提供 24 条可见收支、待确认关联建议、多币种和缺项草稿；内置账单含 7 行、5 个来源账户组。Web 已完成代表视口入口与主要操作检查，Android／iOS 共用 Graph 并通过相称编译；设备 QA 未执行。本次不增加页面，具体 UI 审查与验证范围见变更任务。

账单账户映射发布维护服务端账本版本；同值重发不推进，实际变更与版本一起回滚。

核对计划的[共享只读规则](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/CashImportPlanViewRules.kt)已统一分页、公开字段、详情引用展开及可读校验，原服务端保留标量薄桥。[本地读取器](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportPlanReads.kt)可读取独立冻结的完整计算结果，保留原始 JSON 数词和旧 UTF-16 文本，月度汇总按全量行及原 80 位精度执行，日历使用实际平台时区。读取器不生成任务修订或 TTL，也不授予提交资格；本地预览及重读已能通过可空到期时间的 typed DTO／页面模型，保留已有非空时间。[内部任务协调器](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportTask.kt)已组合原会话上的逐文件准备、预览／保存核对、只读计划、确认冻结及原键恢复；任务修订和计划编号由当前实例实际产生，重开不复活旧计划。解析在任务锁外，最终文件保存与预览串行，取消不依赖可读事实。成功收据先持久化，再归档原批次的最小结果分量，随后交付原范围恢复引用，最后刷新与清理；交付失败保留成功及材料，后续恢复按同收据幂等保存，不重复写入。页面确认／核实已通过原冻结命令交付接口保存收据引用，支持无旧计划 ID 的写集成功；错命令、迟到或畸形响应不能授权清理，交付失败保留成功和原诊断。页面已能读取独立 local_batch 恢复引用，沿原批次恢复入口核实或回到准备，不恢复旧计划；引用 v2 不复制原请求或尝试键，旧 v1 继续读取。恢复中阻止编辑、取消和新确认，明确拒绝的本地批次仍保留恢复动作。[本地生命周期仓储](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportLifecycleRepository.kt)已接生产 Graph，在线与离线均沿同一任务；离线状态呈现与重新联网完整流程仍待完成。

[内部结果归档](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportResult.kt)已保存原永久收据及确认时冻结的跳过、批内重复、无保存操作重复、文件状态和已知关系失败；实际写数、身份、待处理和版本只取原收据。操作代表的重复不再补计，别名及失败父项按明确位置连接实际身份。[逐项结果读取](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/CashImportResultItems.kt)沿原凭据与工作区分页读取永久真实结果，核操作位置、身份及完整覆盖后同库归档；读取失败保成功及原材料，已有完整归档不重复联网。保留原提交的旧记录可同值补齐，已清理旧批次只标明明细缺失。结果与临时文件分表存于同一加密库，按原范围的收据、批次或实际尝试键恢复，清理文件、刷新快照及保留式关闭不会丢失，显式擦除仍清除同库。归档失败保留已知成功及原材料；该能力已接 Graph 与本地生命周期仓储，已验证页面重开与完整测试 Chrome 关闭后，同资料断网冷启动读取真实账本和原结果，并在重连后核验原身份；结果仓储已接同一可读本地快照的当前页条目定位，暂不可读时保留明细并移除定位；完整逐项结果页面及跳转交互仍待完成。


稳定重派的[文件输入编码](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportFile.kt)保留一次有界读取的原字节、文件引用／元数据和完整归一文档，恢复后沿原位置生成行引用；金额与来源 JSON 数字不转浮点，密码不进入编码。CSV／XLSX 在本地解析，PDF／旧 XLS 首次仍需联网，已有解析结果恢复不再次联网。文件批次已通过原会话 owner 接入同范围加密库，首次保存按固定引用同内容可重试、异内容拒绝，显式替换另核原文件编码，刷新保留，关闭可恢复，登出／撤权随库与密钥擦除。内部[原提交恢复](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionCacheOwner.kt)在 HTTP 前保存原请求与幂等键，结果未知时先按原键核实，确认收据后仅在完整缓存达到其版本才清理；提交后的本地故障保留成功结果和诊断。明确基线拒绝已随原请求保存，重开仍先按原键核实，成功收据优先，无收据不重复旧 POST；该单次拒绝不独立授权换键。首次发送前按同源 `OPTIONS` 能力声明选定并原子保存紧凑传输（`coverage_table`／`replay_groups`）；服务端先按解压正文查原键收据，再在锁内核对重复项证明，回执后客户端清空传输材料。内部[基线冲突重派](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashImportRebase.kt)已组合刷新、严格过期核对、再次原键查收据、完整重算和新尝试原子保存；结论变化保留文件及原选择供重新核对，相同结论最多自动重派三次并退避，取消或结果未知按已保存的新键恢复。完整生产计算已接内部 owner 预览及显式恢复入口；页面已接本地任务，离线状态呈现与重新联网完整流程及完整验收仍待完成。

内部 owner 的 `captureImportFiles` 已组合有界文件读取、格式分派和成功批次的原子保存；PDF／旧 XLS 解析固定原登录凭据，读取和网络期间不持有缓存资源锁，错误或取消不保存半批结果。该入口只创建全部成功解析的稳定输入。内部追加、替换和移除已接同范围原子保存，同时使旧核对输入失效；原提交存在时禁止改动，移除最后文件保留原尝试序号。内部逐文件准备可保存已知格式／密码失败的元数据、摘要、状态和安全错误码，不保存失败正文或密码；程序错误、网络、取消和鉴权拒绝继续传播。失败条目重试需由本次选择提供文件，完整调度及页面已接本地任务，完整验收仍待完成。

账户预选已由[共享规则](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/CashFundingSuggestionRules.kt)统一决定，SQL 入口保留分批只读查询，本地从同一完整快照读取确认映射、旧映射、完整账号别名和账户资格。当前映射存在但目标为空或失效时不回退，微信不预选；没有映射才对原数字账号别名取唯一合资格账户，不在预选时过滤币种。owner 的 `importFunding` 从同范围批次返回资金组及预选，不保存用户选择或发布默认映射；内部 `importPreparation` 已在同一 owner 锁内读取文件、完整事实与保留选择，生成原文件状态、资金组及预选；不补 TTL、计划或本地修订。本地生命周期与页面已接上述准备；账户选择读原可读缓存，实际编辑、补币种与撤销保留真实 API 校验。

[账户操作](../accounts/feature-map.md)使用当前会话和工作区。账户修改、停用、删除和补齐币种通过 Rust 独立提交，按原操作键查询收据，再读取当前账户。导入页面的文件选择、预览、确认和退出撤回仍需整体验证。


会话仓储已通过[原范围导入入口](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LedgerSessionImports.kt)提供在线／离线同一 owner 的文件、资金预选、计算及原键恢复能力。入口固定原会话和工作区，换代／关闭后不能转向新范围；陈旧事实阻止新计算，但保留原键恢复。真实 401 复用原令牌失效清理，同一存储租约内核原身份并擦除，不用旧拒绝封闭新登录。生产 Graph 已切换本地生命周期，按确切 Session 发表绑定仓储寿命；首次文件读取前保存原批次关联，零材料批次可恢复为空准备并取消，已完成批次拒绝取消。

内部 owner 的 `calculateImport` 从同范围已保存文件和完整缓存生成预览、确认恢复数据及原基线请求；输入在首次挂起前冻结，返回前核原会话资格。计算不联网、不保存确认或提交。用户确认后沿已有保存入口准备原请求，`resumeLocalCashImport` 用同一完整计算执行原键恢复及有界重派；已接本地生命周期与页面；离线状态呈现与重新联网完整流程仍待完成，验证范围见[任务证据](../../openspec/changes/offline-first-ledger-import/tasks.md#缓存-owner-的生产导入计算与重派接线6466)。

本地关系发现的[内部累计配置](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationArithmetic.kt)已复用精确计算值，退款余量可超过单笔存储范围，保持无舍入加减及原金额表示；纳秒差保留原 JVM 溢出语义。平台退款及硬键配置已接同一宽累计值和原 JVM 日期语义，保持 ISO／SMART 顺序、UTC 偏移、纳秒和前 19 个 UTF-16 单元的处理。[内部商户文本处理](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashMerchant.kt)已提供同一 Kotlin 实现，保留原 Unicode 过滤、单码点映射和有状态 Σ 查询。[内部关系管线](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationPipeline.kt)已组合真实金额、时刻与商户文本适配，复用镜像、转账及退款规则。[完整关系规划配置](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationPlanning.kt)已组合 Phase A→D、完整图校验和稳定摘要；[完整文件计划入口](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportBusinessPlan.kt)已组合操作准备、预计事实、真实发现、选择及完整呈现，直接保留计算类型。页面已接本地生命周期；离线队列与完整验收仍待完成，验证范围见[任务证据](../../openspec/changes/offline-first-ledger-import/tasks.md#本地完整文件业务计划接线1364)。

关系选择的[恢复上下文](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportChoiceContext.kt)已复用共享提取与校验规则，保留新记录的稳定引用、候选、失效选择和精确代次；最新计划替换单份上下文，不包含来源正文或可执行计划。后端沿原调用点委托同一规则，端侧恢复后的失效选择不会因原建议再现而自动接受。[核对输入恢复](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportReview.kt)保存四类原选择及所选条目的完整目标依赖，明确保留计算金额／时间及精确整数类型。原会话 owner 已接同一加密批次行，更新失败保留旧输入，准备原提交后禁止改选择；恢复后的 entry 目标变化仍拒绝沿用编辑。确认时的完整结论指纹可随原输入存读；旧版缺少该值时不补造原确认。[写入效果指纹](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportWriteConclusion.kt)已覆盖完整写集，排除临时编号和观察修订，保留来源、候选、公共选择、人工标记和成员独立值。[完整结论比较](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportConclusion.kt)已组合行／文件结果、预计条目、完整候选组合、实际失效选择及只读参与者业务值；历史候选中的已删除记录按实际身份区分。[稳定选择重绑定](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportRebinding.kt)已分配对、条目两段定位原决定，保留原公共值、清空、输入数词和失效历史；缺失、多义或更高失效代次拒绝沿用，旧格式不补造绑定。定位仅供同一快照的内部重算，最终仍须原规则和完整结论核对。[内部重算组合](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportRecalculation.kt)已沿显式计算入口串联三次完整计算、两段选择恢复及完整结论比较；缺少原确认或定位失败停止，业务结论变化返回需要重新核对的结果。该组合不更新原确认、不提交；完整生产计算已接内部 owner 预览及显式恢复入口，页面已接原批次显式恢复；离线状态呈现与重新联网完整流程仍待完成。

现金发生时间已在服务端现金录入和共享记录值／行归一限定为 UTC 1900 年至 2100 年（含首尾日期）；投资、系统时间、原始账单与筛选日期保持各自合同。客户端现金提交前校验已接入，最终新写集入口仍待接入，具体范围和证据见当前离线账本任务。

文档与归一、来源身份／查重与账户／支付组件决定、资金扫描／账户分摊及昵称 NFC 已复用共享核心。UTF-8／GB18030 解码、工银亚洲 UTF-16 TSV、[值型 XLSX 读取及归一](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashXlsx.kt)具备本地入口；所选 XLSX 工作表含公式时整份拒绝，普通等号文本保留，不使用公式缓存或服务端回退。[单文件分派入口](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/LocalCashStatementReader.kt)已组合这些本地读取器与 PDF／旧 XLS parse-only；按原字节／来源顺序分派，原文件只做一次有界读取。本地格式无需网络，PDF／XLS 继续需要联网；批次 owner、稳定身份保存与成功后快照同步已接本地导入页面；离线状态呈现与重新联网完整流程与整体验收仍待完成。PDF／旧建行 XLS 已有无状态解析接口和共享客户端：前者返回归一化文档，后者返回完整原始文档并继续端侧归一，均需联网且不读写账本；旧 XLS 端侧解码留待后续验证。候选类型、合并时间窗及平台硬键查询规划已由共享规则执行，backend 继续原 SQL，本地无 IO 入口已读取完整快照候选，平台编号优先标准化字段，仅缺失时按来源映射惰性读取原文，本地准备配置已组合账户、候选与关系上下文并接真实初始工厂，内部解析后完整计划已提供，文件解析调度与页面流程已接本地生命周期，更广应用回归仍待完成。关系选择的失效保留／generation 核心已共享，本地 JSON 入口复制建议组，保留旧选择不复活及新显式选择优先，拆分公共值恢复及图应用已复用共享规则；本地计算型建议组已直接复用保存选择，拆分恢复从同一完整快照按需读取独立公共值，计算金额和精确虚拟标识不经 JSON 往返，建议组／依赖及有界候选组合亦已共享，来源增强、保留目标及种子读取编排亦已共享，本地建议组已使用真实工厂及精确类型，内部解析后完整计划已提供，文件解析调度与核对页面已接本地生命周期，更广应用回归仍待完成。[本地关系上下文入口](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashRelationContext.kt)已按同一完整快照读取确认闭包、历史组及精确依赖；backend 保留原 SQL／权限合同，可变预览状态和正式图／草稿投影组合已共享，类型修改失效及整条操作回退亦由共享操作叠加执行，条目公共字段继承、手工值与编辑补丁合并亦已共享，存量值和条目已接完整快照，本地初始预览工厂已组合精确虚拟事实、草稿、操作和公共字段，内部解析后完整计划已提供，文件解析调度与核对页面已接本地生命周期，更广应用回归仍待完成。计算值摘要已共享原小数位、负零及 UTC 微秒文本，虚拟标识保留 2^64 偏移和 128 位摘要；完整端侧关系组与预计事实已由文件计划入口组合并供页面预览使用，完整关系分支验收仍待完成。公共字段编辑的目标依赖与选择应用已复用共享规则，冻结核对结果、成员详情／关系影响和文件结果亦由共享呈现规则执行，真实本地工厂后的图应用与呈现配置已通过全部原生呈现用例对照，本地公共字段编辑直接消费计算型计划并保留金额／时刻类型，JSON 入口仍复制计划后应用决定；[核对组装入口](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportPreviewPlan.kt)已组合已计算提案、保存选择、图应用、失败项及呈现，[计划冻结编码](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportPlanEncoding.kt)已在最终边界输出固定金额与 UTC 微秒文本，保留精确整数及原 JSON 的整数／浮点种类；内部解析后完整计划及稳定输入保存已提供，文件解析调度与核对页面已接本地生命周期，更广应用回归仍待完成。永久收据已能保存并按原键／ID 返回精确账本版本，shared 收据与核实模型保留该值；写集提交的服务端统计已从同事务真实前后事实计算来源操作、关系选择组、实际整笔公共修改和本次涉及收支的待处理数，随首份永久收据保持；文件／跳过／批内重复由确认时冻结的本地分量组合，内部归档已提供，完整结果页面尚未接入；可选实际身份结果的共享模型、严格存储与永久读取已提供，旧关系问题的保留核对与实际 ID 返回已提供，内部提交已按原请求位置保存完整实际身份与最终修订，共享客户端收据模型已保留同一快照；公开提交已接通，共享客户端的[内部 HTTP 调用](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/CashWriteSetApi.kt)已提供原凭据／工作区固定、提交前正文冻结及完整收据核实；完成计划的内部写集构造器已提供，内部解析后完整计划与稳定输入重算已提供，内部 owner 预览及显式生产恢复已接同一计算，页面已接本地任务，离线状态呈现与重新联网完整流程仍待完成；通用写集模型已分开表达本次人工编辑和来源事项动作，问题及合并目标的已有引用／修订预检已提供；当前来源事项补丁准备已复用共享规则和端侧精确 JSON 桥，稳定收支对象的身份保留、人工值合并／拆分及成员恢复已复用共享协调规则，公共字段编辑及合并前公共选择的归一、逐父修订和独立值边界亦已共享，原仓储继续负责事务与持久化，内部协调分组不依赖时刻，可供后续草稿结果核对复用；通用辅助模型仍保留维护用拆分选择，文件动作门拒绝该动作；条目结果只传业务分组，全部受影响旧条目以独立修订读集提交，旧存储身份／拆分标记／退休指令严格拒绝；内部拓扑检查已覆盖完整受影响最终成员／根、来源绑定新旧归属、旧条目依赖及无时间草稿，文件专用内部门已核全部受影响旧成员及身份锚存活且同组，完整效果和真实事务已接内部首次命令，内部来源／关系身份幂等已组合，公开服务已接通，完成计划的内部写集构造器已提供，内部解析后完整计划已提供，内部 owner 预览及显式生产恢复已接同一计算，方案页面已通过本地预览消费选择，完整关系分支验收仍待完成；行核对的前置公共补丁已单独表达，保留旧条目修订／不存在观察，与来源最终值及归并后公共编辑分开；按可信旧 owner 合并前置补丁的副本准备已提供，原操作管线复用同一冲突原语；受管事务中的前置编辑阶段已复用原 applyEdit，先核全部旧观察及实际引用，再按旧修订执行，完整服务已复用同一事务命令；公共及完整成员独立值的输入归一已提供，最终临时拆分标记不得提交；有序关系选择组另保存全部新边分区与合并前公共补丁，文件门拒绝缺漏、重复、旧引用、失效新边及非接受组的公共编辑，五字段浅归一和当前分类引用亦已核对；内部联合批次准备已保留全部关系状态及明确选择组顺序，不信客户端联合标签或关系数组顺序；生效公共补丁的批次一致性及可信前置人工字段覆盖已有内部门；首次写入的真实公共选择阶段按原批次／组序执行逐组逐父选择，内部外层服务已先消费精确命中的完整关系批次及其 B；实际协调后完整条目业务结果对照亦已提供；真实条目收尾已组合受管事务、实际引用与完整分区预检、原协调和普通后置编辑及写后完整事实核对，失败由外层回滚；首次内部命令已组合鉴权、基线与收据，内部来源／关系身份幂等已接，公开入口已复用同一事务服务；文件动作范围门已限制被写流水为存活的导入／历史记录，拒绝无文件维护与已有关系重写，并保留已软删旧父项的来源绑定复用；该内部门已由公开提交服务组合，通用事项／拆分辅助能力不代表新导入入口开放维护；固定字段纯校验同时拒绝已有正式流水退回草稿；人工标记推导与来源动作效果已由同一事务服务核对；完成计划的内部写集构造器已提供，完整解析后文件计划已在共享层组合，稳定输入恢复与重算已提供，页面已接本地任务；完整离线队列、结果明细和最终验收仍待完成。生产 Graph 使用本地生命周期，旧服务端导入端点仍待删除，验证范围见 [离线账本任务](../../openspec/changes/offline-first-ledger-import/tasks.md)。

来源数据身份已有同事务只读解析阶段：按完整自然键与稳定证据汇总真实存活归属，核来源业务值及按 ordinal 对齐的金融组成项，返回原新引用到实际身份的内部映射。新请求仍须符合新建默认值；旧隐藏字段与 legacy origin 保留，已冻结正式账户不重新要求启用。已删归属仅分类绑定复用，不复活父项；说明比较沿原写入器的方向性空值语义。该阶段不改引用、不补造修订、不落库或消费 C／B。共享引用、已确认图与通用条目拓扑已可接收该可信映射，按实际身份核重复、组成项归属、自然键和旧收支依赖，原 Existing 修订仍须由客户端声明；未命中新引用保留独立计算身份。内部来源及绑定保存已消费同一映射：精确来源不重复 DML／余额，新 alias 正常新增，软删绑定改指新父项并保留原绑定身份；原 Existing 修订照常核对。同一映射已贯穿内部命令的元数据、最终映射、文件条目拓扑、C／B 及首次关系写入；问题 owner／候选和 C 合并按实际身份校验，B 保持原逐组顺序。同值来源回执为 unchanged，本次新增 alias／映射／问题及公共效果仍执行；内部[关系整批身份解析](../../compose/rust/crates/ft-server/src/write_set.rs)已按真实边、证据／候选和完整旧联合组消费，返回原实际 ID 且不重复公共选择；部分或异值拒绝，其他新效果继续执行。来源实际更新按原行序使既有候选失效，保留原修订次数。内部完整身份快照已按原请求位置组装并永久保存，包含真实最终修订、条目根／锚点及旧对象退休集合；公开 HTTP 提交已接通；完成计划的内部写集构造器已提供，内部解析后完整计划已提供，内部 owner 预览及显式生产恢复已接同一计算，页面已接原批次恢复，结论变化后已验证同次回到原批次重新核对。

来源流水与组成项已有内部写集保存阶段：同事务读取真实旧事实，验证来源人工标记、指纹、组成项隐藏字段及明确编辑效果，再保存实际 ID 并返回余额前后值。新建／转正式及明确账户编辑核可用性、现金类型与币种，已有正式流水保留冻结账户；数值等价金额保留旧表示，传输数组换序不制造写入。该阶段仅保存来源值，不执行条目编辑；绑定、元数据、关系和收据由内部首次提交命令组合，内部来源／关系身份幂等已接，公开服务已复用同一事务命令。

账户映射写集使用既有最终增量，端侧沿共享规则确定应保存集合；内部保存校验真实账户资格、渠道、自然键和修订后复用原仓储，返回实际 ID，同值不改确认信息。新引用精确命中同自然键同账户时复用原映射；异账户、重复声明与陈旧 Existing 仍拒绝，不补造修订或修改原引用。没有资金组／逐行决定／原分配观察的额外传输。既有来源绑定最终增量已有共享不变量校验和内部真实保存：核对目标、身份／作用域／证据与文档页冲突，复用原绑定写入并返回实际 ID，同值不写、失败整体回滚。内部来源元数据保存已复用原仓储，支持空页、来源问题及候选的实际身份、修订、同值保留与整体回滚；空页和绑定共用文档一致性校验。来源问题的新引用可按实际归属、问题键及完整同值正文／候选观察复用实际身份；原歧义空候选保留整项，非保留分支在写后候选修订变化时拒绝，同键异值、重复声明和 Existing 原观察仍核对。首次关系与候选保存已复用真实关系图和原仓储，新增关系校验完整旧闭包及额度，按服务端联合批次执行公共选择；内部首次提交命令已组合工作区鉴权锁、原键收据重放、规则版本及基线守卫、来源／绑定／元数据／映射、C／B／关系／条目协调及 D、余额和永久收据；失败整体回滚，响应丢失可按原键核实。同值及空增量不为收据推进版本。正文摘要与解码共用有界固定快照，既有行／关系位置回执保持；同事务完整身份快照按原请求数组及组成项位置返回实际 ID、最终修订、条目根／锚点及明确问题退役和实际旧条目退休集合。来源精确身份已贯穿内部阶段，实际提交服务已验证同值重导及本次新增效果；关系整批精确身份幂等及其 B 消费已组合，独立首次批次仍正常保存；公开提交已通过独立 HTTP 路由复用同一事务服务和永久收据；共享客户端已提供固定范围的提交及 ID／原键读取，不自动重试或应用缓存；客户端[流水写集片段构造](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportTransactionWrites.kt)已提供，读取原操作来源值并保留组成项、虚拟引用、旧修订及独立 C；[来源写集组合](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportSourceWrites.kt)已覆盖绑定、来源问题／候选、空页与最终账户映射；[关系写集组合](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportRelationWrites.kt)已覆盖原决定、完整组顺序、候选拍平、精确修订和独立 B，开放退款／转入候选方向沿原变体；[最终条目与完整写集构造](../../compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain/LocalCashImportEntryWrites.kt)已复用公共编辑和条目协调规则，覆盖完整成员、独立值／人工标记及全部受影响旧条目依赖，并经同一提交 Application Service 双库验证；完整解析后文件计算已提供，页面已接本地任务，离线状态呈现与重新联网完整流程及完整验收仍待完成。

XLSX 本地读取已完整校验全部 XML／rels，未选中及非标准路径工作表也受坐标预算保护；合法未消费部件不进入账单结果。main 新增的唯一渠道探测、核对时区月汇总及超大预览恢复已保留在现有服务端／页面路径，端侧完整文件 owner 已接生产生命周期，更广格式及恢复分支仍须验证，不能据此视为本地导入已完成。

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
    E --> F[查看账本或处理本次待确认]
    D --> U[结果未知：核实原提交]
    U --> E
    C --> X[确认前退出]
    X --> Y[保留或撤销本次账户变更]
```

**步骤与分支：**

| 步骤 | 操作与结果 |
|---|---|
| 进入时加载失败 | 账户、分类或账本选项读取失败时阻断任务；明确网络或服务故障提供重试，程序错误显示“系统错误”。关闭保留恢复信息，加载中不显示错误或重试 |
| 文件准备 | 选择一个或多个账单逐份解析，上传过程中仍可继续追加（最多 3 个并发），可移除或替换单份文件；单份失败可重试或删除，成功文件保留；失败或需密码时下一步显示禁用样式，点击提示处理原因 |
| 短暂操作反馈 | 文件选择器失败和处理中尝试退出在当前任务、账户表单或处理详情显示 Snackbar，选择账户的临时读取失败提供 Snackbar 重试。超限追加汇总未加入数量，文件原因与移除入口仍保留。实现与验证状态见 [规范对齐任务](../../openspec/changes/archive/2026-11-03-align-cash-import-product-rules/tasks.md)。 |
| 密码重传 | 重新选择需要密码的文件并提交密码；按钮显示向右箭头和“提交” |
| 来源分组 | 本次账单涉及至少两种来源渠道时按渠道与账号分组；仅一种渠道时直接列出来源账户；同账号资金方式共组，不同账号分开 |
| 对应账户 | 为各来源账户选择对应账户；仅在多渠道时显示“合并不同渠道的同名账户”，默认共用无歧义同名组的目标选择；冲突清空选择，关闭后独立选择 |
| 账户准备 | 目标账户下拉优先展示名称相似或已确认建议的账户；必要时新建账户或补齐币种，独立账户按 ID、修订和幂等键即时保存，账户类型创建后固定。保存时显示进度。遇到问题时可用原「保存」接续，返回后刷新账户列表。依赖未完成账户操作的导入不能完成 |
| 预览 | 默认优先待确认，零待确认时默认全部；只读列表复用主页瀑布流组件、月度收支合计和右侧滚动条，按筛选准确计数、分页和序号定位；流水类型列显示主流水类型及适用细分，下方用有底色标签说明具体待处理原因，待处理行使用警告底色；整行可打开只读详情 |
| 返回修改 | 返回文件或账户步骤修改后重新生成预览 |
| 整批超限 | 预览发现超限，或接续确认时核实原提交明确未写入，返回文件步骤并保留账单和对应账户。结果未知时继续核实原提交 |
| 提交与结果 | 一次确认整份计划。等待时可以退出页面并稍后按原批次查看，也可显式取消已受理的导入。取得实际收据后更新账本，仍可直达本批待确认收支 |

**取消与恢复：** 确认前可退出，按提示保留或撤销本次账户变更，包括新建账户和补齐币种。提交结果未知时按原提交核实；预览过期或内容失效时重新生成预览。客户端不提供逐项失败处理入口。

**账户与来源边界：** 微信交易使用固定 `source_scope_key` 和非空交易单号，不再填写来源名称或保存跨导入账户映射。支付宝每条业务行必须有有效 `交易订单号`，同一工作区内跨支付宝账号按交易号匹配流水；账号分组和目标账户选择仍分别保留。微信昵称和支付宝脱敏账号只用于本次分组，跨渠道合并只共享本次目标选择。工银亚洲解析由本流程承载，不新增页面。支付宝流水号规则及验证见 [支付宝流水标识任务](../../openspec/changes/archive/2026-10-29-cash-import-alipay-transaction-identity/tasks.md)。

### 页面呈现与验证

导入预览复用 Paging3 连续加载、时间分组吸顶和右侧序号滚动条；月度收支合计按整份预计结果及当前筛选计算；compact 的月份独占首行，下方每币种的收入和支出横排右对齐；详情在宽屏侧滑、小屏切入；返回保留列表位置与筛选。用户已确认账户分组和密码操作方向，Material 3 排版及准确验证范围见 [账户分组变更任务](../../openspec/changes/archive/2026-10-29-cash-import-source-account-grouping/tasks.md)。

实际草稿摘要、原命令未知核实、新建账户后取消导入再撤销账户有 Web 实测证据；未知账户及账户编辑分支仍待最终验收。Android／iOS 共用入口，但账户分组与密码操作未执行原生设备 QA，尤其 iOS 文件选择器交回应用直到完成导入仍需实机验证。

### 实现与验证证据

- [真实格式回归夹具与执行入口](cash-import-fixtures.md)：11 份身份脱敏月度切片，默认双后端完整导入、收据、重放与重导去重；追加合并、独立批量币种及时区／完整月度汇总合同纳入自包含测试，真实浏览器覆盖四格式及补齐 USD。执行证据见[归档任务](../../openspec/changes/archive/2026-11-06-restore-concurrent-cash-file-append/tasks.md)。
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

生产 Graph 的现金导入由端侧生命周期承载；旧服务端会话／预览／确认端点仍存在，待本 change 删除。旧单笔直接写入口已关闭。六渠道先快速探测，唯一匹配后完整读取；微信 XLSX 使用完整 XML 校验，工行 PDF 的文字与表格使用一致的页面坐标。读取、单批容量及原始文件导入的当前验收见 [读取修复任务](../../openspec/changes/archive/2026-11-05-fix-migrated-cash-statement-parsers/tasks.md)。流水模型、展示和维护见 [现金流水](../cash-ledger/cash-ledger.md)，入库过程见 [现金账单导入](cash-import-flow.md)，业务规则见 [规则与设计取舍](cash-import-redesign.md)，协议见 [接口与数据契约](cash-import-redesign-contracts.md)。

| 能力 | 后端及共享基础的实现证据 | 客户端状态 |
|---|---|---|
| 多文件解析与临时内容 | 会话服务、六渠道有界探测、完整读取及[清扫配置](cash-import-r2-staging.md)；唯一匹配后解析一次，不留原文件，零／多匹配保留具体文件错误 | 已接共享准备页、逐文件重选与密码重传；微信来源名称设置入口及 `source_scope_label` 会话字段已移除。密码提交和文件分组回归见 [账户分组任务](../../openspec/changes/archive/2026-10-29-cash-import-source-account-grouping/tasks.md)。 |
| 来源对应与资金账户 | 来源规划、资金桥接、账户映射；微信和支付宝使用固定交易范围与必有交易号，支付宝交易号跨账号匹配，银行等来源仍按来源账户隔离 | 微信昵称、支付宝脱敏账号仅作本次分组；同账号资金方式共组，不同账号分开。支付宝交易号跨账号匹配不合并资金账户组或目标账户选择。跨渠道同名组默认共享本次目标账户选择，选择冲突清空，关闭开关后独立选择。账户新建、币种补齐和预览行为沿用当前合同。 |
| 统一预览与一次确认 | 业务计划、联合提交、计划 HTTP；不可变计划提供按筛选的准确总数及序号分页 | 已接待确认优先、零待确认时默认全部的只读列表；复用主页流水行、Paging3 连续加载与右侧序号滚动条，详情在宽屏侧滑、小屏切入并在返回时保留列表位置和筛选；整份确认和实际收据摘要可演示。 |
| 结果及失败恢复 | 失败项原因、命令收据、旧收据迁移；实际结果分页、未知核实、限时失败补处理 | 已接结果摘要与统一错误；实际草稿摘要及原命令未知核实均有 Web 证据，不提供逐项失败处理入口 |
| 草稿及正式流水维护 | 当前详情／草稿保存、维护规划、维护提交；创建方式权限、稳定公共属性整笔编辑、来源问题及身份合并；原子草稿仅联动实际财务修改，保留来源明确组成项 | F-04 已接当前详情、普通草稿保存、分摊编辑、明确转正式和只读账单原文；公共属性整笔编辑已接入并通过真实 API 冒烟；来源采用和明确身份合并已通过真实 API 冒烟，演示验收待完成 |
| 关系及当前展示 | 最终图校验、稳定对象、当前查询；待确认不合并，人工冲突延后、解除明确继承，只差量更新受影响闭包；全额退款净额 `0` 的投影保留，收支账本默认由“隐藏0元流水”筛选隐藏；列表直接返回根流水 `transaction_id`，来源编号保持独立 | 正式／草稿状态列表、未知值展示、待确认筛选及默认开启的零元筛选已接共享入口；关系维护已展示完整候选成员，选择失效须重新核对；完整组、公共冲突及解除继承已通过真实 API 冒烟；旧任意关联写入已移除，不新增关系一级入口 |
| 统计与删除 | 余额、投影、身份迁移；草稿不入金额统计，删除清理当前引用并释放来源绑定 | 现有删除入口及新草稿操作须随当前合同统一验收 |
| 独立账户 | 账户命令、账户 HTTP；按 ID、修订及幂等键立即保存，账户类型创建后固定；导入下一步的币种补齐经一次批量请求提交，每项仍是独立命令与收据 | 已接独立账户表单与即时保存；实际新建后取消导入再撤销账户已通过 Web 实测，未知账户及编辑分支仍待最终验收 |
| 客户端基础 | [当前领域合同](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/domain/CashImportLifecycle.kt)、[任务编排](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportTaskViewModel.kt)、[账户编排](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/ImportAccountViewModel.kt)、[最小恢复存储](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/core/ImportRecoveryStore.kt) | 任务与账户 VM、恢复存储已接真实 App／Graph 入口；Web 已有主流程证据，Android／iOS 共用入口，按默认编译／单测验证；不据共享代码宣称设备 QA 通过 |
| Agent 入口 | [导入技能](../../.agents/skills/cash-statement-import/SKILL.md) 和 [API 参考](../../.agents/skills/cash-statement-import/references/api-contract.md) 已切换当前后端合同 | 同一后端的操作指引，不新增页面，不替代 Compose QA |

现金—投资资金关联是独立能力：后端只允许导入或缺证历史的正式现金流水参与，普通手工与手工转账禁止对外关联。投资事件、账户别名、手工新建、资金调拨和余额校准不因旧现金导入入口退役而移除。真实库迁移、旧外部原文件对象清理及部署尚未执行，条件见实施记录。

## 无独立页面的能力

投资账单导入和投资连接器同步目前没有独立 Compose 页面或路由，不计入现有页面，也不据后端代码或规格存在认定客户端可用。Rust 的 [投资事件导入](../../compose/rust/crates/ft-server/src/invest/batch.rs) 接收事件 JSON。一个批次只推进一次账本版本，整批失败不入账。使用同一操作键重试成功的请求时返回原收据。同步请求仍逐项处理。券商原始文件解析尚未接入。

## 相关规格

- [现金导入任务](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/presentation/CashImportTaskScreen.kt)
- [现金导入会话规格](../../openspec/specs/import/cash-import-session/spec.md)
- [账单导入规格](../../openspec/specs/import/statement-import/spec.md)
- [工银亚洲导入规格](../../openspec/specs/import/icbc-asia-current-account-import/spec.md)
- [投资账单导入规格](../../openspec/specs/import/investment-statement-import/spec.md)
- [连接器同步规格](../../openspec/specs/import/investment-connector-sync/spec.md)
