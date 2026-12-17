# 任务

分级：A（完整变更）。七阶段按 AGENTS.md 执行，构建阶段按阶段门禁推进，不设并存迁移期（D6）。

范围提醒（D1/D4/D5）：**前端代码不改**。`shared/presentation`、`cashImportWorker` 不在本变更的改动面内，但目标形态已定为在线优先：Compose 的端侧导入能力**冻结**（不新增格式、不改规则、不放宽校验），其迁移由后续独立变更完成。本变更的构建面是 `ft-*` crate 与部署配置。

弃用口径（D5/D12）：服务端导入链路是唯一目标链路；`POST /api/v1/cash-import/write-set` 进入弃用状态——窗口内可用、不得新增能力、调用量可观测；**Compose 迁移完成即删除代码**（路由、校验入口、DTO、语料、测试），不留长期共存。

兼容口径（D13）：产品未发布，不为兼容留实现——不写旧库迁移脚本、不做密码双格式校验、不保留 CLI 旧参数与旧缓存格式、不做客户端版本协商。字节级等价只是语义 oracle，允许的偏离登记在 `design.md` §5.1。

## 1. 思考（已完成）

- [x] 定位受影响能力：`import/local-import-pipeline`、`import/cash-import-session`、`shared/client-operations`、`shared/kotlin-backend-parity`、`shared/ledger-cli`。
- [x] 明确不在范围内：`shared/cross-platform-presentation`、`shared/presentation`、`cashImportWorker`（前端与端侧预览不改，D1/D4）。
- [x] 量化现状：生产 Kotlin 约 113k 行（domain 29.6k / shared 43.5k / backend 28.8k / client-operations 6.9k / cli 4.3k），CLI node host 另 1.3k 行 JS；后端 67 入口、28 表、两套基线 DDL。
- [x] 建立性能基线：`ft import review` 1,000 行 2,781 ms / 662 MB；阶段热点与内存曲线见 design.md §10。
- [x] 建立等价性基线：Rust 重建同链路 63 ms / 55.8 MiB，写集 4,787,623 字节逐字节一致（除 100 条随机 `import-v1:` UUID），计数与引用 1,000/998/2/2,900/2 全等。
- [x] 语言与架构归因：同代码 demo 对照见 design.md §10，语言差距 3–7 倍，其余来自重复编码与对象图常驻。
- [x] 记录决策 D1–D12 于 proposal.md / decisions.md。

## 2. 计划（已完成）

- [x] `proposal.md`：意图、范围、非目标、能力、影响、迁移与回滚。
- [x] `design.md`：目标结构、模块映射、数据流、备选方案、接口、事务边界、双后端差异、预算、风险、回滚。
- [x] 五个 delta 规格。
- [x] 范围确认：本次不改 Compose 端代码，React 方案撤回；Compose 后续接入新链路（D1）。
- [x] 收口口径确认（D5）：服务端提供完整导入链路并成为唯一目标链路；端侧计算冻结，旧写集入口弃用（D12）。
- [x] 暂存介质与 TTL 已确认（D11）：沿用既有 `FT_IMPORT_STAGING_*` 配置，`memory`/`r2` 显式选择，TTL 默认 1800 s 且上限 1800 s，清理 30 s/100 条，R2 键位与 CAS 不变。
- [x] 消费者顺序确认：先 Rust CLI 全量切换，Compose 在其迁移变更中接入批次链路；两者都消费同一服务端链路，故本项不阻塞服务端实现。

## 3. 任务拆分

- [x] 读取工作区成员后再次检查会话和访问权。真实 PostgreSQL 阻塞读取后登出，两个入口都不得返回成员，SQLite 与 PostgreSQL 验证正常访问和角色修改。

- [x] 从任一成员接受或忽略固定成员的联合建议。先验证四条流水和三条关联，再覆盖成员或证据失效、收据失败、回放和两种数据库。

- [x] 按收支和投资用途返回账户。复现投资筛选返回普通账户和千条截断，双库验证停用账户、排序、币种、类型、工作区隔离和无筛选调用。

- [x] 在 Rust 处理投资流水筛选和翻页。对照旧服务端与投资架构，覆盖夏令时、标的字面量、账户类型、正式交易类型、同秒倒序、游标越界、跨工作区及版本失效。

- [x] 限制投资流水详情返回的来源信息和资金关系。复现详情返回内部字段及未确认关系，验证允许字段、超长与嵌套值、跨工作区和双库合同。

- [x] 从已有推荐对象的单条建议中改选备选流水。验证从消费和退款固定端发起、原对象与新对象、无效选择、旧收支变化、拒绝及写入回滚。

- [x] 从未配对的单条建议选择备选流水。验证多个选择、非法选项、反向退款、过期证据和原子提交。

- [x] 处理还没有对侧的单条关联建议。复现详情不显示选项。验证只有当前流水、不能直接接受、忽略及搜索补选、旧建议失效、回滚和重放。

- [x] 读取已保存流水的时区偏移。复现非零偏移追加 Z 后读取失败和非法多字节输入，验证带偏移的流水关联建议能预览、确认和恢复。

- [x] 解除已确认的流水关联。先复现无移除选项，验证拆出结果、身份、原文、共同手填值的保留和恢复、整组约束、过期及原子回滚。

- [x] 在单条关联建议中选择其他流水。复现组合请求被拒，验证同类限制、完整结果、旧建议与新目标失效、原子性、冲突和恢复。

- [x] 从详情处理单条关联建议。复现详情缺少建议，覆盖双向查看、接受、拒绝、公共字段、失效、权限、原键重放与回滚。

- [x] 主动添加一条关联。先复现请求被空数组限制拒绝，验证预览、完整组、冲突处理、失败回滚、过期和原键恢复。

- [x] 从流水详情搜索可关联的流水。先复现返回手动流水和缺少现金部分选项，再验证双库的筛选、跨页、组合、完整组和只读边界。

- [x] 草稿修改金额后刷新退款标记。双库验证正负金额、清空、仅改类型、手写备注保护、旧预览、精确原文和失败回滚。

- [x] 首次导入保存账单的支付和退款信息。验证平台和银行卡身份、首笔正式收支和待分摊草稿、双库一致性、暂存限额、失败回滚和收据边界。

- [x] 采用账单原文并更新来源说明。校验原有来源样本、双库采用和清空、精确原文、多份冲突、手动保护、版本变化及失败回滚。

- [x] 区分明确清空账单原文与缺少更新。验证新旧事项、原文冲突、原文和解释重验、手工值保护、身份与金额、重复确认和回滚。

- [x] 采用账单中的公共字段。覆盖独立正式流水、草稿与转正式、多份冲突、权限、缺原文与异常结构、明确清空、人工保护、版本、重放和回滚。

- [x] 按事项保留当前信息。验证多项同码、权限、跨流水、原文或来源变化、只删选中事项、父修订不变、重放、草稿转正式及异常回滚。

- [x] 补齐草稿资金字段和支付项。覆盖单账户联动、分摊增删与重排、时间和类型、清空与填齐、金额方向、币种、权限、账户版本、保留来源、转正式和整体回滚。

- [x] 合并正式收支公共编辑。覆盖从退款成员编辑、恢复消费备注、只读来源、预览净额、版本冲突、完整成员及收据恢复。

- [x] 整笔编辑手工转账。覆盖预览、双端提交、空补丁、错成员、版本、换汇、还款、权限、回滚与收据恢复。

- [x] 手工转账类型与关系依据。验证贷款账户位于两端的同币种还款、跨币种换汇、普通转账、重放和月度收支。

- [x] 编辑单账户普通手工收支财务字段。验证跨月、方向、类型、币种、权限、账户撤销、输入精度、原位支付项、公共属性共同提交和回滚。

- [x] 编辑独立正式收支公共属性。按 Compose 预览与提交，覆盖过期版本、保留原始流水、显式清空、已有事项、重复提交与事务失败。

- [x] 保存分摊时更新待处理原因。验证分摊填齐消除旧缺项、只改备注或未填齐时保留缺项、其他来源事项不变，保持草稿和统计状态。

- [x] 独立草稿转正式。验证未分摊、方向相抵、未解决来源、账户变更、有效分摊、空补丁、提交重放、收据、原身份和汇总。

- [x] 直接保存草稿。恢复带版本的 PATCH，验证正式流水拒绝、同键冲突、写入失败回滚、提交后读取现状与收据。按用户决定删除临时收支命令数组，验证无法再绕过草稿限制，保留单笔记账。

- [x] 草稿保存。用真实组合支付草稿验证 Compose 的 save_draft 预览、重预览、提交、原键查询和结果不明恢复。检查两库实存的流水、分摊、事项、账本与收据。直接 PATCH 和转正式另验，不以计划状态作为保存证据。

- [x] 收支详情与记账命令区分收支和流水 ID，旧临时写法不能写入。

- [x] 新增收支、查单笔流水。覆盖非规范账户、收据 JSON、响应丢失、原文精度、问题与候选。

- [x] 收支读取命令按原 JSON 测试列表、月份、工作区、时区、分页、版本过期和大整数。

- [x] 复现组合支付草稿账户列缺失，覆盖同一账户多次出现、部分账户缺失、转账方向、两库顺序和客户端拒绝缺字段。

- [x] 恢复收支删除影响与确认，覆盖双库、CLI、三端在线刷新、过期和失败回滚、关系闭包与性能。

- [x] 按用户决定恢复分类和收支归类 CLI，验证帮助、版本、原 JSON 字段和双库命令链。补测工作区、切换服务、重复选择、重定向和写入结果未知。

- [x] 收支单笔、批量分类继续按 A 类实施。先验证真实 Compose 请求失败，再覆盖双库单成员和多成员、旧版本、失效选择、保护空值、回滚、大整数及百笔性能，最后验证三端调用和 Web。CLI 单独按用户决定推进。

- [x] 在线删除收支分类沿用 A 类范围。先复现仅公共分类漏计和旧名称确认，再验证双库并发、清空保护、事务回滚、万条引用性能、三端共享状态和 Web 删除。

- [x] 用真实 Compose 请求确认分类创建、改名、移动、过期目录和失败回滚。

- [x] 按收支分类主规格验证父分类改名后子孙路径、分类 ID、原流水、筛选、同级重名、删除保护和写入回滚。

- [x] 在线预览单笔详情验证原文、列表一致性、分摊、未选账户、失效引用及归属。（进行中）

- [x] 在线预览月度汇总先测跨页、跨月、退款、转账、草稿、重复与旧预览失效。
- [x] 在线预览与处理明细分页验证筛选、乱序和重复文件、游标串用、旧计划和工作区隔离。

- [x] 在线预览账户选择先验证未知来源、重复、缺少账户、币种、旧修订、重复订单与确认隔离，再共享去重与预览发布。CLI 币种缺项的处理待决定。

- [x] 过期清理先验证无新请求也清理、分页及配置拒绝，再接入运行时。

- [x] 内存暂存容量先验证大字段扩张、会话和总量边界、重复键、拒绝后旧会话可读，再实施单份、会话和总量计量。

- [x] 旧批次币种需求查询漏掉用户条件，按原会话隔离规格修复。先以同工作区另一编辑者验证 body 与 query 传参均拒绝，再验证本人可读、已关闭不可读。保留原成功响应及新 items 写入口。

- [x] 取消在线导入先验证无权限、重复取消、已过期、旧预览、提交竞争与账本不变，再接入同一工作区写事务。

- [x] 在线文件操作用两库真实请求验证并发追加、同引用重试、修订前后界、替换与移除、上限拒绝、预览失效、空会话和工作区权限，检查 multipart 新依赖。

- [x] Rust 导入准备信息与共享请求。验证稳定会话、新旧批次隔离、多份文件、币种、无可靠匹配、建议修订、失效与权限、空库版本和 CLI 不变。

- [x] 批量补齐币种保留原币种，按项校验、提交、返回收据及重试，覆盖部分成功、修订过期与字段越界。

- [x] 账户修改和删除覆盖双库修订并发、一次改多字段、跨账户键冲突、停用和引用、删除重放、旧入口保护以及失败后版本不动。
- [x] 验证 Compose 建账户类型、币种、按键恢复和按 ID 重读，双库、只读用户、重复与冲突。
- [x] 双库验证同币种、同账户跨币种、重放、两端失败回滚与单条展示。三端共用 Kotlin 输入和回执，无新增 UI。
- [x] 验证 Compose 普通记账请求和按键查收据，覆盖双库、重复和冲突、无权限、账户变动、分类及字段保真。
- [x] 补齐新流水账单原文，验证重复列、未命名列、空字段、金额和备注、同事务及 CLI 不回显。
- [x] 目录删除和排序、投资账户归属与缺失资金决定，验证负例、版本和双库一致性。
- [x] 账户、分类、投资事件和资金关联发布。验证版本变化、旧定位、跨表读取、失败回滚与复用同一服务的旧路径。
- [x] 关联决定。先用导入和手工转账复现采纳后查询失败、拒绝后旧页有效，再验证双库角色、版本、候选过期、重放、公共字段及回滚。

- [x] 后端设计（`design-backend.md`）：crate 选型与版本、架构（进程/并发/事务/错误/配置/观测/worker）、模块树、数据层逐表判定。结论见 D14–D17。
- [x] 契约定义：`GET /api/v1/openapi.json` 由 `route_inventory::IMPLEMENTED` 生成（101 条入口，`gen-routes.py --check` 保证与 `main.rs` 的 `.route()` 一致）；语义语料落在 `compose/rust/scripts/corpus/`（`cases.json` 36 条关键路径 + `run-corpus.sh`/`run.py`，覆盖认证、账本读取、导入全流程、收据、写集）。
- [x] 分片：`ft-contracts`（DTO/合同）→ `ft-core`（Money/时间/错误/JSON 规范）→ `ft-store`（双端 DDL + 迁移 + schema 版本）→ `ft-import`（解析与身份派生）→ `ft-server` → `ft-cli`，每片自带 `cargo test -p <crate>` 单测；跨片门禁是 `scripts/verify/run-all.sh`（11 支脚本 × SQLite/PostgreSQL 双端）。
- [x] 每片的失败测试清单落到第 6 阶段的门禁脚本：`ws`/`cat`/`inv`/`rel`/`mb`/`fin`/`chain`/`legacy`/`deprecated`/`upload-limits`/`fault` 各覆盖一片，先写断言再补实现；`scripts/corpus` 承担跨面的语义回归。

- [x] 收支读取前置条件。手工记账缺少条目，手工和导入均在提交后匹配关联，相同版本可能读到不同结果。先注入候选写入失败，再验证双库原子提交和收据重放。

## 4. 构建

- [x] 读取工作区成员后再次检查会话和访问权。先在 PostgreSQL 复现登出后仍返回邮箱，两条读取路径共用返回前的授权检查，保持响应字段和管理事务内读取不变。

- [x] 从任一成员接受或忽略固定成员的联合建议。四条流水的回归先因零建议失败。现有收支加载、整组试算和字段冲突检查共用，整组关系、候选和收据同事务提交。

- [x] 显式指定账户用途时分别查询完整收支和投资账户，复用收支目录和 AccountReference。修复前投资列表实测返回 1000 条，含普通现金账户且漏掉末尾投资账户。修复后两类均含停用账户，未指定用途的调用保留原语义。

- [x] 在 ft-core 复用日期、时区、正整数和精确时刻，筛选投资流水并按降序保留一页及后一条。共用现有创建事件的正式类型集合。HTTP、CLI 与三端尚未切换。

- [x] 限制投资流水详情返回的来源信息和资金关系。复现内部标记被返回、缺少来源摘要和待确认关系外露。已按允许字段输出来源摘要，保留整数原文，只列当前有效关系。

- [x] 从已有推荐对象的单条建议中改选备选流水。先复现从固定端读取不到建议，再验证保留推荐、改选、拒绝和原子提交。有额外候选证明时，旧接口不可直接采用原推荐。

- [x] 从未配对的单条建议选择备选流水。复现有多个候选时无法查看建议。提交前重算选项，按完整资金图绑定确切端点并合并，收据失败整体回滚。

- [x] 处理还没有对侧的单条关联建议。先复现缺少第二条流水时选项为空。保留父流水，区分没有对侧与对侧已失效，禁止凭空确认。忽略只返回原收支，搜索补选复用现有原子提交。

- [x] 读取已保存流水的时区偏移。单测与关联建议预览复现 ledger_time_invalid 和 500。统一支持整小时和分钟偏移以及无偏移 UTC。

- [x] 解除已确认的流水关联。复现无选项、独立存档金额干扰拆分和非代表成员差异丢失。按完整决定组试算并在提交时重验，恢复手填值时只读公共字段，金额按流水重算。

- [x] 在单条关联建议中选择其他流水。先复现现有组合请求返回 400，按原类型处理一条拒绝和一条主动选择。保留原对侧、预览全部结果，在同一事务写两个决定和一张收据。

- [x] 从详情处理单条关联建议。先复现有建议却返回空数组。接受时复用两端完整组和公共信息冲突试算，拒绝时按双方独立收支返回所有预览项。提交复查建议标识、成员、修订和财务条件，原位更新决定及证明，沿用操作键和事务。

- [x] 主动添加一条关联。先复现新增被拒，再用浏览器复现空选择进入弹窗时的 400。只读查看不能提交。选择现金部分后按完整组试算、处理公共信息冲突，提交时复验再一次发布。建议处理和移除仍待迁移。

- [x] 从详情搜索导入流水。旧实现对两条等额支出返回空列表。Rust 现在在同一读事务筛选，按两端现金部分和已确认关联组验证，按可选流水分页，返回前复验会话。沿用既有三端查询，不涉及写入、CLI 或客户端页面。

- [x] 草稿修改金额后刷新退款标记。先复现建行退款金额从 11 改为 -11 后两个退款标记仍存在，改为预览和提交按有效原文和最终金额计算。仅金额和类型变化只更新标记，不重写来源原文。

- [x] 首次导入保存账单的支付和退款信息。先用微信消费与退款复现 relation_metadata 为空，在资金扫描和去重后通过 spawn_blocking 生成每笔来源信息，计入计划体积。SQLite 和 PostgreSQL 均与原文一次写入。

- [x] 采用账单原文并更新来源说明。现有样本先复现特殊空格和分期数字差异，新增双库样本先复现对象原文无采用动作。ft-import 共用备注提取，服务端按最终金额和本方身份计算来源说明。流水、说明与事项在同一事务提交。

- [x] 区分明确清空账单原文与缺少更新。先复现已有明确清空标记时仍不能采用。详情、预览和提交共用判定，保留原有本方身份、手动填写的内容和其他事项。原文和解释纳入计划校验。

- [x] 采用账单中的公共字段。由详情无动作的失败断言起步，独立流水按每份更新验证，再合并、应用人工保护和显式编辑。明确返回差异和需要确认的影响，临时计划容量计入差异。

- [x] 按事项保留当前信息。先用两条同码更新复现没有可选动作，再接入详情、维护计划、确认、草稿补录和转正式。只处理事项时不改收支或流水，不改变已有关系。

- [x] 补齐草稿资金字段和支付项。直接保存及两类维护计划复用合法值验证、支付项归属与关联保护。只同步明确修改，支持新增、移除和交换序号；同一事务保留原文、支付项身份、问题与操作收据。

- [x] 合并正式收支公共编辑保留原对象与成员独立值。按当前成员加载交易图，使用与账本相同的投影。恢复原始备注时验证展示来源，提交重算预览依赖。

- [x] 手工转账支持整笔修改两端与公共字段。预览保存两端的版本与预计写入内容，提交时重验关系、流水、支付项和账户，同步更新收据。

- [x] cash show 用单次服务端读取取得成员、关联、退款与资金调拨依据。CLI 缺命令和关联另一端错误保留分类均先有失败回归。无 Compose 调用或 UI 修改。

- [x] 从临时 record 写入切换到 add 记账和 record ID 查询。原命令回归先失败，真实代理复现提交后断开和收据不可得。三端共享响应可选账本版本，无 UI 或交互改动。

- [x] cash list、summary 共用分页请求。真实 CLI 先复现 unknown_command，新增按已失效分类续页的版本优先级回归也从失败转绿。仅共享 DTO 新增可选字段，Web、Android、iOS 默认不传，无界面和交互变化。

- [x] 服务端按当前工作区代表流水的组成顺序返回已知账户，三端沿用账户列和预览分隔方式。单账户、金额与状态不变，未改 CLI。

- [x] 按 shared/time-semantics 修正 Rust 在线导入预览与详情的发生时间。整秒和微秒统一使用账本的 UTC 偏移，数据库和 CLI 格式不变。

- [x] 批量删除先复现接口 501、CLI 缺命令、删除后全量刷新、分页残留和调拨关联失效流水。三端共用现有弹窗与列表刷新，服务端校验成员和关联、同一事务清理并发布新版本。

- [x] 分类 CLI 对照原命令和序列化器恢复六项分类操作及 cash categorize。复现命令缺失、清空说明返回空字符串、参数错误缺少 JSON。删除必须明确确认并携带两种版本及笔数，冲突时不自动重发。JSON 输出版本为十进制字符串，说明清空返回 null。

- [x] 收支单笔与批量分类从双库 400 assignments 和真实 Ktor 触发旧刷新开始，切换为显式选择、工作区锁、集合校验与一次发布。已保护且未变化的分类重复应用不推进版本。单成员同步拆分恢复值。双库每次只改一批，SQLite 物化选中的补丁集合。PostgreSQL 删除影响先按分类筛选条目，避免无统计信息时对全部成员反复扫描。

- [x] 在线删除分类复现两库公共分类漏计及三端共享旧名称确认。影响查询按流水去重，写事务校验版本和笔数，清空来源、收支、拆分恢复值中的分类并保留人工保护。三端共用原确认框，过期时关闭并刷新目录。

- [x] 按 D17 用 ft-server worker 隔离 PDF、XLS 和 XLSX，保留来源位置、原始行与本方卡号。PDFium 随镜像分发，启动和就绪探测检查可加载性。未扩展 CLI 命令及业务输出。

- [x] 分类创建、编辑和排序按工作区检查目录版本，写入与读取返回一致的名称路径。三端共享仓库保留写权限校验，成功后页面重读目录，不下载账本快照。沿用原有编辑窗口和反馈组件，刷新失败保留目录，提供刷新动作。CLI、DDL 不变。

- [x] 在线预览单笔详情，Rust 返回当前预计保存项的原始行、分摊和整笔引用。三端按列表项读取，只读，正式入口未切换。

- [x] 在线预览月度汇总由 Rust 按显示时区汇总全批去重后流水，三端共享调用只验证和读取。页面未切换。

- [x] 在线预览分页固定账户显示名称、时间倒序索引和筛选索引。处理明细仅含重复和跳过行，分页游标绑定预览和筛选。未接页面。

- [x] 在线计划按来源引用冻结选择，复用现有去重和发布。返回正式、草稿及处理笔数。支持清空选择、缺账户和资金方式不能识别的草稿，CLI 不能直接确认在线预览。页面待完整流程可用再切换。

- [x] 内存暂存按原清理间隔分页释放，读取仍严格检查到期。保留数据库中的批次状态、流水和收据。

- [x] 内存暂存按私有 JSON 实际字节计数，单份 25 MiB、会话 128 MiB、本地总量 256 MiB。预览按原工作区和身份重新加写锁，校验账本版本后更新批次。文件与预览在事务内共用版本发布逻辑。

- [x] 币种需求复用按用户、工作区和批次读取的入口。拒绝已关闭或过期批次，读取错误不再当作空账户。

- [x] 取消在线导入使用当前会话加锁，取消与确认只有一个能成功。生成 Kotlin 调用，保留原入口。

- [x] 在线导入文件变更按工作区和批次加锁，解析前比较已有摘要，提交前检查当前修订及有效期，并在同一事务准备文件结果。移除最后文件后保留原会话。

- [x] Rust 导入准备信息使用结构 6 的稳定会话及修订号，CLI 和三端共用账户建议。共享操作已生成，界面未切换。

- [x] 账户修改、删除和批量补齐币种独立命令及按键收据，保留旧入口。
- [x] 手工转账与普通收支共用条目和收据写入。双端共享操作键及转账标识，关联失败回滚全部写入。
- [x] 账户显式币种、普通记账和按键查收据已实现。沿用 Compose 操作键与账户头，生成 Kotlin 请求和回执，保留 CLI 和原批量调用。
- [x] CSV、工作簿和工行 PDF 保存行级原文。支付方向和公共备注不改写原文，暂存限制覆盖所有文件，确认与流水同事务。旧流水不补造原文。
- [x] 目录删除和排序复用工作区事务，投资事件检查账户归属，资金决定缺值拒绝。
- [x] 账户、分类新建和更新、投资事件新增与备注、资金关联创建与决定均采用工作区写事务并发布一次。
- [x] 关联决定在写事务检查角色、两端、修订和组范围。采纳使用确认后的投影合并条目，保留独立值；拒绝不改条目。两种决定都推进账本版本。仅支持单条决定。
- [x] 手工记账与导入确认在锁内复查权限、重放、保存条目和完整独立值、生成关联候选、提交版本与收据。仅覆盖两条创建路径，关联决策和收支投影读取仍需后续验证。

### 4.1 已完成的基础验证（本次立项前的实验代码，未入库）

- [x] Rust 导入链路等价实现：解析（csv/xlsx/xls）→ 规范化 → 身份派生 → 关系匹配 → 计划 → 写集 → 结论哈希。
- [x] 字节级比对脚本与语料（对比真实 POST 的写集）。
- [x] 同代码双语 demo 与分阶段计时。

### 4.2 Rust 服务端骨架（进行中，代码在 `compose/rust/`）

已落地（G0/G2 起点，SQLite 上已端到端验证）：

- [x] workspace 与 crate 骨架：`ft-contracts` / `ft-core` / `ft-store` / `ft-server` / `ft-cli`。
- [x] 权威 DDL：`compose/rust/schema/{sqlite,postgresql}.sql`，26 张业务表 + `ft_schema_version`；迁移幂等，历史库拒绝启动。
- [x] `ft-core`：`Money`（`rust_decimal`，保留负零，28 位精度上限）、`LedgerTime`（UTC 微秒 + Asia/Shanghai）、规范 JSON 与 SHA-256 摘要；12 个单测。
- [x] `ft-server` 认证：注册/登录/登出/会话，argon2id，令牌仅存 SHA-256 摘要。
- [x] `ft-server` 工作区：列表/创建/选择（活动工作区）。
- [x] 读路径：`/ledger/version` 与 `/ledger/pages`；11 个分区全部实现（`ledger::sections` 描述每个分区的表、游标列与列类型，列在 SQL 里 `CAST(... AS TEXT)`，两个方言共用同一套解码，数字/布尔按文本回解）。实测：数字 id 与文本 id（`cash_categories`、`cash_entries`）两种游标都能翻页，`ledger_seq` 不符返回 409，文本 id 分区不再误按 i64 解析。
- [x] 未移植入口统一 `501 not_migrated`，不静默 404。
- [x] 能力面路由（除写集剩余集合）：读路径 11 分区、认证与工作区、成员与邀请、账户与分类写路径、现金记录、导入全链、关系匹配与决策、投资事件、同步游标、融资关系（`POST/GET /api/v1/investment-funding-relations` + `POST .../{id}/decision`，按现金流水 `row_revision` 校验，不符 409）、组合聚合（`GET /api/v1/portfolio/summary`，SQL 侧 `GROUP BY 月×币种×记录类型`，金额统一成 Money 规范文本）、助手（`GET/POST /api/v1/ledger-assistant/inference`，未配置 `FT_ASSISTANT_BASE_URL` 时按 Kotlin 行为返回 503 `assistant_unavailable`）。
- [x] 写集集合：`transactions`（含组件）、`entries`（含 members）、`source_bindings`、`relations`、`relation_groups`、`statement_account_mappings`、`source_empty_pages`、`deleted_transactions` 全部落地；`entry_split_choices`/`entry_dependencies` 只做字段校验（端侧合成提示，无表效果）；`issues`/`resolved_issues`/`issue_resolutions` 仍未移植，非空即 422 `write_set_scope_unsupported`。口径与偏离见 `design.md` §5.1「弃用写集入口的关系集合」。双端实测：`scripts/verify/deprecated.py` 26 条断言（SQLite 与 PostgreSQL 18 各 0 失败），覆盖关系/分组/映射/空页/软删写入、关系可读、同键重放、修订号不符 409、引用不可达 410。

后段条目保留为待办：


- [x] `ft-server` 骨架：axum + `sqlx`（any/sqlite/postgres）按 URL 选择方言。
- [x] Schema 自举：以现有两套 DDL 为起点执行初始化，幂等可重跑；允许在迁移中调整命名、外键与索引（D7），不保留迁移序号与旧库打开义务。
- [x] 认证：注册/登录/会话/登出，argon2id（参数可配置，不保留旧 PHC 校验分支，D8），令牌摘要 SHA-256。
- [x] 工作区：创建/列表/当前/切换/成员与邀请。`GET/POST /auth/workspaces/{id}/members`、`DELETE .../members/{user_id}`、`POST .../invitations`、`POST /auth/invitations/{token}/accept`；管理员校验、自移除 409、重复接受 409、过期 410、邀请 token 只回一次（库存 SHA-256）。两端实测一致。
- [x] 账户与分类写路径：`PATCH /api/v1/accounts/{id}`（改名/停用，revision 递增）、`POST /api/v1/cash-categories`、`PATCH /api/v1/cash-categories/{id}`（路径按父子 ID 保存、父分类改名保留整棵子树的 ID 和流水引用，删除有子分类的分类仍返回 409、空 patch 400）；导入确认时把来源→账户写入 `statement_account_mappings`（按来源 upsert、revision 递增）。两端实测一致。
- [x] 关系匹配与关系落表：`relation.rs` 的判定器在导入确认与手工记一笔之后各跑一次，规则为 `transfer_pair`（转账类、金额绝对值相同、对方相同、间隔 ≤ 3 天）与 `refund_offset`（消费/收入、其余条件同、间隔 ≤ 30 天）；命中先落 `draft` 关系 + 两条 `valid` 候选，`POST /api/v1/cash-relations/{id}/decision` 的 `adopt`/`reject` 转 `confirmed`/`ignored` 并把候选置 `stale`。两端实测：退款配对 `refund_offset|confirmed|expense|refund|28`、转账配对 `transfer_pair|ignored|p2p_out|p2p_in|500`，候选 4 条全 `stale`。
- [x] 顺带修掉两处口径缺陷：账单金额符号原先没吃「收/支」列（支出被记成正数，导致 `record_type` 与关系统统错），现按收支列定符号；`cash-records` 的 `record_subtype` 按 `record_type` 推出规范值（`transfer_out` → `ordinary_transfer` 等），不再一律 `not_applicable` 触发 CHECK。
- [x] 写集应用（最小路径）：`POST /api/v1/cash-records` 单事务写入 `cash_transactions` + `workspaces.ledger_seq` 递增 + 收据；幂等键必填，同键同摘要重放、同键异摘要 409。SQLite 实测：create→seq=1→重放同收据→409/400→分页可读出（金额 `-12.3`、币种 `CNY`）。
- [x] 写集应用（完整）：`legacy_write.rs` 覆盖账户/分类（改、删、排序）、流水（软删、草稿、命令）、转账与转账命令、变更计划（建/提交/resolve）、关系别名、投影分类、成员与工作区；关系写入由匹配器与 `POST /relations/aliases` 落地（`transaction_relations` + `cash_relation_candidates` + `cash_investment_funding_relations`），修订校验在 `plans/{id}/commit`（409 `mutation_plan_ledger_stale`）与 `relations` 决策（`funding_revision_mismatch`）上实测；分录/组成项/成员已在导入确认路径落地（每条记录写 `cash_transactions` + `cash_entries` + `cash_transaction_components`（ordinal 0）+ `cash_entry_members`，同一事务内完成；SQLite 与 PG 实测 2/2/2/2）。
- [x] 收据读取：`GET /api/v1/cash-mutations/receipts/{id}` 返回 `request_digest` + `result_summary`；跨工作区 404、同工作区他人 403（实测 byid 正常、缺失 id 404）；按原键重放 `cash::replay` 已实测。
- [x] `ft-parsers`/`ft-import` 解析层：CSV（微信/支付宝）与 XLSX/XLS（calamine，`dates` feature → `as_datetime`）共用 `tabular` 表头定位与列对位；`identity::derive` 派生稳定身份；5 个单测通过（含 `tests/xlsx_fixture.rs` 四项断言：表头定位、列对位、金额规范化、occurred_at）。
- [x] 导入批次与暂存（memory）：`POST /api/v1/cash-import/batches`、`POST .../files`、`GET .../{id}`；`cash_import_batches` 表（双端 DDL，PG 空库 28 表），D11 的 `FT_IMPORT_STAGING_*` 语义；实测 create→upload(2 行微信 CSV)→get 返回 `source_type=wechat, row_count=2, staged_rows=2`。
- [x] 导入批次。GET /sources 列来源建议，POST /preview 选择账户并冻结计划，GET /review 翻看预计保存的流水，GET /processing 展示来源行的处理结果。POST /confirm 校验预览 ID 和账本版本，同一事务保存流水、分录、组成项、有效映射和收据。HTTP /mapping 保留给已有调用方。
- [x] 弃用入口实现：`POST /api/v1/cash-import/write-set` + `GET .../status` + `GET .../receipt`，`GET /api/v1/diagnostics/deprecated-usage` 按调用方 × 小时窗计数；未知字段 422 `write_set_field_unsupported`（契约比对拒绝新增能力），未移植集合 422 `write_set_scope_unsupported`，`base_ledger_seq` 不符 409。两端实测：submit → 收据 → 同键重放 `replayed:true` → 状态/收据可读，usage 计数为 2。移植范围与偏离见 `design.md` §5.1；**删除计划与 Compose 迁移绑定，列入第 7 阶段收尾**。
- [x] `scripts/gen-routes.py --check` 识别 104 条已实现路由，旧清单的 69 条均有对应入口。业务合同需单独验证，不以路由计数判断可切换。

- [x] 导入确认版本保护。复现错误版本仍写入两条流水，补充失败回归并修复两种数据库及 CLI。

- [x] 已提交批次保护。临时库复现再次上传返回 200，状态从 committed 回退到 uploaded。按 import/cash-import-session 的关闭规则，先测拒绝上传、重复确认和原键重放，再修复双库并发保护。未提交批次的多文件合并由 CLI 端到端测试覆盖。

- [x] 单文件不可变预览。CLI 在预览前选择账户，preview 只读、review 翻页、confirm 按 ID 确认，run 一步导入。批次内容变更后旧 ID 被拒绝，不做旧数据兼容。
- [x] 来源分组库。保留表头本方来源与交易卡号，按作用域和资金账户分组，区分银行卡、钱包和非资金优惠。微信未知支付方式标记 funding_unrecognized，工行借记卡只取交易表之前的本方卡号。
- [x] 接入服务端准备、账户建议、CLI 和按组入账。用户决定 prepare 接受多个文件，按来源引用重复传 --map。缺一组整批停止，禁止生成预览、草稿和账务写入。使用 --preparation-id，缺映射返回结构化缺失列表；账户齐全但缺分摊金额时保留一条草稿。预览和确认共用冻结计划，仅对实际保存的流水分页，整组排除固定财务字段冲突。

- [x] CLI 返回改选账户和处理明细。覆盖改选失败保留原计划、部分改选、旧 ID 失效、确认后拒绝、两种 ID 交叉使用零写入、重复与冲突明细独立分页。

- [x] A 类工作区鉴权。先复现旧会话越权、跨工作区误写和到期后仍可读取。补齐 CLI 本地选择、业务入口和管理写事务的范围校验，精确匹配删除名称，失败时回滚清理，成功后返回会话。Web、Android、iOS 共享的服务端受影响，无页面改动。
- [x] 创建、选择、接受邀请在同一事务内激活并返回会话。预览只返回有效邀请的工作区名与权限。保留已有成员角色及最后一位管理员，CLI 创建不再发送第二次选择，原命令输出不变。
- [x] 通过 compose-online-client 共用身份合同，服务端路由、CLI、Compose 注册、登录、读取会话和退出由 Rust 定义生成。验证范围及尚未通过的全量测试见该变更第 6 阶段。
- [ ] 工作区操作及其余业务的客户端生成和切换仍在 compose-online-client 中推进。

### 4.3 客户端

- [x] `ft-cli` 使用 clap、reqwest 与 tokio。身份和工作区选择保存在 `~/.config/ft/cli.json`（可用 FT_CLI_STATE 覆盖）。收支用 cash add 记账，cash record ID 只读。
- [x] `ft-cli` 导入主流程与 Compose 三步对应。prepare 选择文件，preview 选择对应账户并返回预计流水，confirm 确认并返回收据。review 仅分页，status 查批次，processing 查来源行处理结果，run 可直接导入。

- [x] `ft-cli`：其余命令面补齐——`investment import|portfolio|refresh|events`、`sync run`、`assistant policy|infer`（未配置 `FT_ASSISTANT_BASE_URL` 时按服务端语义返回 503 `assistant_unavailable`）。`ft-contracts` 目前是手写 DTO 而非代码生成，CLI 只做传输与 JSON 呈现；写集入口**不**在 CLI 暴露（弃用中，Compose 迁移后删除）。实测（SQLite + 真实服务端）：`investment import` 返回 `inserted:1, ledger_seq:1`，`investment portfolio|refresh|events` 读回同一事件，`sync run` 返回 `applied:1` 且内层收据 `inserted:1, ledger_seq:2`，`assistant infer` 显式 503。
- [x] Compose 客户端：本变更不改动代码（D1），端侧导入路径在弃用窗口内保持可用且冻结。
- [x] 旧链路（弃用）维护：窗口内可用，未知字段 422 `write_set_field_unsupported`、未移植集合 422 `write_set_scope_unsupported`；用量按「调用方 × 小时窗」计数并经 `GET /api/v1/diagnostics/deprecated-usage` 读出（`deprecated.py` 断言计数覆盖全部调用、按窗口分组）。
- [x] 收尾动作登记：Compose 迁移到在线优先后**删除旧写集入口代码**（路由、校验入口、DTO、语料、测试）并同步主规格；Compose 迁移本身另立变更，本变更只交付其依赖的云端链路。登记位置：本节第 5 阶段本条 + 第 7 阶段归档条目，`deprecated.py` 的 (d) 断言守住这条登记不丢失。

## 5. 审查

- [x] 成员读取独立 5a 安全、产品与工程审查，5b 防劣化与契约复核无阻断。错误响应同时检查不含 members 和 items。无 UI 改动。

- [x] 联合建议 5a 独立复核产品、工程、授权、原子性、DX 和范围，修复修订上限仍能预览的问题。5b 防劣化、契约与 Compose 消费检查发现失效建议会进入空方案弹窗。当前仅列出可整组处理的有效方案，两个问题均补回归并通过独立复审。无 UI 组件改动。

- [x] 账户用途查询的独立 5a 产品、工程、权限与最终差异审查及 5b 契约审查通过。复用原账户目录和现有界面。已按建议补用途与 active=true 同传的回归，指定用途时不隐藏停用账户。未指定用途仍保留原 active 过滤。CLI 账户列表不经过该接口。

- [x] 投资流水分页领域规则的 5a 产品、工程与最终差异审查和 5b 契约审查均发现 Serde 会将相同字段组成的数组读成游标。复现并改为显式要求顶层为对象，数组返回 invalid_cursor，独立复审通过。无 UI 修改。

- [x] 投资详情的 5a 产品、工程、安全和最终差异审查发现读取中途切换工作区仍返回旧数据。用 PostgreSQL 表锁复现，改为在同一读取快照和返回前验证会话、成员与工作区。5b 契约审查要求的非空摘要、精度、失效和删除关系均已补真实 HTTP 用例。独立复审通过。专项脚本还验证真实库名、空库及服务端工作区。无 UI 变化。

- [x] 已有推荐对象的多选。独立 5a 发现旧接口拒绝受候选总数影响，已将总数条件限于采用。5b 契约审查发现合法原推荐排在第 21 位时被截断，已优先保留原推荐。分别复现、修复并通过复审。检查了权限、完整结果、回滚与最终差异。三端沿用现有选择页和协议，无新增组件。

- [x] 未配对建议选择的 5a 工程、产品、安全及最终差异与 5b 契约独立复审通过。修复未选中流水详情带有已确认关联、同一流水多个等额付款选项无法区分。双端单项付款才走直接备选，其他沿用按账户金额搜索，测试验证了两个 40 元选中第二个。

- [x] 单端建议独立 5a 产品、工程、权限及最终差异审查与 5b 契约审查通过。补齐出现候选或加入决定组时拒绝旧预览的回归，功能地图区分单端与双端拒绝效果。未改 UI。

- [x] 时间解析的独立 5a 与 5b 契约复审通过。按审查发现修复换算到 UTC 后越过 1 至 9999 年的写入风险，新增跨年往返和非法偏移、非法多字节输入回归。检查了共享解析对会话、投资、导入、收支写入和旧写集的影响。

- [x] 解除关联的独立 5a 工程、产品、权限和最终差异审查及 5b 契约复审通过。已修复只展示代表流水差异却写入全体、继承备注丢失其他手填字段的问题。复审覆盖部分拆分再拆和跨收支解除。未覆盖超大关联组及拆后剩余关系非法的专项夹具。Compose 仍未按 member_refs 标明同字段差异各自对应的流水，界面暂缓。

- [x] 单条建议改选的独立审查。5a 范围、工程、安全、DX 及最终差异发现目标已有多备选时可能停用整组。已复现并在搜索、建议、试算和提交排除端点外备选，5a、5b 复审无剩余后端阻断。5b 契约检查另发现 Compose 详情重读后丢失已选现金部分摘要，归入 compose-online-client，未在后端代填候选。

- [x] 单条关联建议。5a 独立产品、工程、DX、安全和差异审查发现拒绝时遗漏另一个收支且收据混用流水与收支计数。已返回两端完整预览、校验两端关系及事项修订、分开计数。5b 契约审查发现缺失锚点仍能接受，已在预览前校验对应流水和现金部分。无客户端实现变更，核查现有 Compose 请求和冲突处理。两项独立复审无剩余阻断。

- [x] 主动添加关联的独立审查。5a 覆盖范围、实现、权限、错误、兼容和差异，修复数组冒充对象、账号与属性联动清空、误加人工标记及待处理计数。5b 契约审查发现搜索可选而提交拒绝的必要关系组，已统一过滤。复审无阻断。本步复用现有交互，未改客户端组件。

- [x] 关联搜索独立 5a 复核范围、工程、资金占用、安全、分页、调用方和暂存差异。已修复旧接口支持的日期时间在新接口返回 422，复审通过。5b 契约审查无阻断，未改 UI，复用专项不适用。按建议补齐同组、资金占用、万笔和读中撤权测试，撤权改为观察来源查询后触发。

- [x] 草稿金额和退款标记经 5a 产品、工程、安全、DX、差异及 5b 契约独立复核，未发现阻断。补测历史草稿同时改金额并转正式。无 UI 实现或交互变动，不触发 UI 复用审查。

- [x] 首次导入来源信息 5a 产品、工程、安全、DX 和最终差异均已复审，5b 检查契约及外部暴露，无阻断。已按建议将来源提取移出异步工作线程，避免为重复行处理原文，增加工行 PDF 真实入账测试。仅服务端写入，Web、Android、iOS 展示、共享接口和 CLI 出入参未改，UI 复用审查和客户端构建不适用。未覆盖的重复导入更新另行推进。

- [x] 采用账单原文并更新来源说明。5a 产品、工程、DX、安全和差异检查发现数组可能误当空字段、上标数字可能误作十进制。5b 契约检查发现未保护的超长备注仍能点击采用。已先复现再修正，读取与计划共用来源解析和派生备注校验，外部格式不变。两项独立复审均通过。无 UI 代码，不触发 UI 复用检查。自动识别更新与合并收支不在本步。

- [x] 区分明确清空账单原文与缺少更新。独立 5a 检查身份、权限和事务，补字段内 null 的用例。5b 查出多选时先派生空备注会和另一项的备注冲突，已用 422 复现，改为合并后派生。两种选择顺序均通过，独立复审无阻断。复用原有操作和文案，无界面代码变化。

- [x] 采用账单中的公共字段。5a 发现只改账号会拆散来源账号和属性，5b 发现部分人工保护与来源清空组合时会拒绝预览，显式修改也缺差异。双库复现后改为先合并完整来源再应用手动输入，保护时保留合法组合，补充差异。独立工程、产品、权限与契约复审通过。原 Compose 对保留值的展示遗漏在 compose-online-client 修复，独立验证。

- [x] 按事项保留当前信息。独立 5a 复核范围、工程、权限、契约、回滚及差异，发现预览误用了收据计数键和成员动作不一致。已用失败断言复现，按原合同区分 resolve_issue 与 resolved_issues，共用 update_draft 计算。5b 契约与 5a 复审均无阻断。复用现有 Compose 操作，无 UI 代码改动。合并收支从退款成员处理已做接口验证，未走该成员的浏览器操作。

- [x] 草稿资金 5a 工程、产品、安全、差异和 5b 契约独立复审通过。修正缺项同码不同字段时原因过期、单账户联动绕过关联保护，以及空路径分摊问题在只改备注时重复提示。仅有候选或投资关联也受保护。Android、Web、iOS 请求格式不变，无界面修改。

- [x] 合并收支 5a 与 5b 独立复审通过。修正从非待处理成员修改时待处理流水数误用整笔状态。补充部分退款与双端收据回归。复核来源保护、权限、事务、过期和成员范围，沿用 edit_entry 与既有 UI，无新命令。

- [x] 手工转账 5a、5b 独立复审通过。修正了预览净额与统计资格、同账户换汇重复展示、仅改转入方时缺少双端明细，以及无可信规则时误开放财务编辑。检查产品与工程边界、权限、输入、过期、回滚、契约及差异。未新增 CLI 或 UI。

- [x] 手工转账类型与关系依据。5a 产品、工程、安全、DX、最终差异和 5b 契约独立复核未见阻断。按建议排除无关的分类函数可见性改动，增加 lend 同币种普通转账验证。旧删除用例只取自身创建的两组，保留数量及影响范围断言。

- [x] 单账户手工收支。5a 产品、财务、安全、DX、工程和最终差异与 5b 契约独立检查均发现单账户支付项可能接受位置数组。已把对象和数量校验提前到共用路径，并增加位置数组、同值对象、不推进版本及不写入验证。两项独立复审通过。

- [x] 编辑独立正式收支公共属性。5a 审查范围、财务、工程、DX、安全与最终差异，发现遗漏待处理关联及无变化收据状态。已按关联两端生成待处理原因，无变化返回 no_changes。5b 契约复核发现还原备注请求缺少来源凭据，已复用详情算法验证并覆盖来源变化。两项独立复审均通过。本步不改界面，不涉及合并或财务字段。

- [x] 保存分摊时的事项。5a 与 5b codebase-degradation-review、contract-design-review 发现再次清空金额未恢复问题。已补 new_attention 计划、成员详情、确认写入与二次补齐回归，独立复审无阻断。页面提示由 Compose 变更单独验收。

- [x] 独立草稿转正式。5a 增补换账户、同时分摊并转正式成功回归。5b codebase-degradation-review、contract-design-review 发现空字段对象和 JSON null 误判为未决来源，修复后保留对候选和实际来源内容的阻断。两项复审通过，无 UI 实现改动。

- [x] 直接保存与单笔记账。5a 范围、权限、原键重放与最终差异复审通过，已增加收据 ID 校验和详情已删或不可读回归。5b codebase-degradation-review、contract-design-review 发现按位置传数组会绕过对象契约。已在直接保存、分摊项和单笔记账拒绝，独立复审无剩余阻断。无 UI 改动。

- [x] 独立草稿保存。5a 复核产品范围、写锁、权限、幂等、DX 和差异。5b 执行 codebase-degradation-review、contract-design-review，无 UI 改动。两者发现公开 ID 不符合恢复指针格式、三种修订可能溢出、预览失败和计划失效后预留未释放。已修复并独立复审，无剩余阻断。直接 PATCH、转正式及跨成员编辑另验。

- [x] 独立 5a、5b 发现隐藏零元条目无法按 ID 查看、未找到错误码和无组件关联另一端的分类问题。已修复并重审，确认权限与调拨依据白名单，无剩余阻断。

- [x] 记账与流水详情 5a、5b 独立审查修复非规范账户误选、收据 ID 空白、问题和候选多余字段、分类测试旧写法，复审无阻断。签名明确的 HTTP 重放和事务故障测试保留在单独入口。

- [x] 收支列表和汇总的独立 5a 产品、工程、DX 与安全审查修复入口清单和终端控制字符，5b 合同审查修复失效分类遮蔽版本过期问题。复审无阻断。无 UI 修改。

- [x] 组合支付显示已完成独立 5a、5b。修复严格解码的两处旧样例，补漏字段拒绝及重复和部分缺失账户断言。复审无阻断。Web、Android、iOS 共享 DTO、映射和显示逻辑，无新控件、资源或布局。

- [x] 时间显示修复经独立 5a、5b 复核。发生时间沿用账本格式，原始时间不变，无新增权限、存储或 UI 契约，未发现阻断。

- [x] 收支删除独立 5a 产品、工程、安全、DX、设计和最终差异，5b 契约与 UI 复用。已修复删除成功后重读失败仍显示被删行和旧汇总，确认后立即清空，沿用已有骨架、网络异常和重试。按原有布局和 Hallmark 复查选择、弹窗、重试、空态，无新增视觉元素。补足每轮 200 条流水、审计身份和同源再导入。复审无阻断。

- [x] 分类 CLI 独立 5a 产品、工程、安全、DX 和最终 diff，5b 防劣化与契约评审。修复跨服务携带令牌、重定向、结果未知、可空字段缺失、错误码过滤、重复选择和帮助输出，复查无阻断。入口生成覆盖六个分类动作与归类。未改 UI，不涉及组件复用。

- [x] 收支分类设置与清除经 5a 产品、工程、权限、回滚、设计及最终范围复核和 5b 契约与 UI 复用检查。补充 D10 整数口径、失效成员、根和身份错位、Web 清除回归。Hallmark audit 发现完整路径重复末项，已按 ID 处理，保留同名上级。文字、术语、两行操作后的交互和视觉复查及独立增量复审通过。

- [x] 在线分类删除独立 5a 覆盖产品、工程、安全、交互、接口与范围，修复刷新成功后仍要求刷新的提示。5b 契约和 UI 复用发现已有其他分类时可能改写人工保护，已保留当前分类并把失效保护写成 JSON null，双库反例通过。两项静态复审无阻断。Hallmark audit 检查原弹窗、短提示和重选，复用现有组件、间距和操作颜色，文字及术语无新增问题，未做设备焦点验证。

- [x] D17 独立 5a 和 5b 复审通过。已修复无并发上限和旧查询串进入 HTTP 调试日志的问题。上传和独立解析在读取前共用 4 个名额，就绪探测独享 1 个，过载 503，读取限时 60 秒。日志只含请求方法和模板路径。未切换页面，无 UI 改动。

- [x] 分类在线维护独立 5a、5b 复审通过。修复相邻排序缺失、新建默认顺序、目录冲突后重试死循环和已保存但刷新失败时的重复提交与焦点风险。三端共享同一目录状态，读取失败时保留列表或编辑草稿，只允许刷新。复用 StateMessage、InlineError、现有刷新和网络错误文案。

- [x] 父分类改名复审。独立 5a 和 5b 均发现按名称存储路径会拒绝单字顶级分类。修复后复审通过。按工作区和父子 ID 修正旧路径，已有正确 ID 路径保持修订，分类及账本版本原子发布。无 UI 改动。

- [x] 在线预览单笔详情，独立 5a、5b 发现同计划另一文件可能被误认，新增反例先失败，保留列表文件引用后整项校验，复审通过。

- [x] 在线预览月度汇总独立 5a、5b 发现银行利息与手续费漏算和 Kotlin 缺 currencies 时误用空列表。已提取单笔收支规则、复用严格解码并补回归，复审无阻断。

- [x] 在线预览分页独立 5a、5b 无阻断。已补无效空尾页 Kotlin 反例、同秒排序及已有重复流水测试，拒绝空尾游标。未覆盖后续月度汇总、详情及关联。

- [x] 在线预览账户选择 5a 发现未识别微信支付会阻止整批预览，已允许单独或混合为草稿并补零金额和 Kotlin 反例。5b 补充同一订单不同账户冲突及全部选择后 CLI 确认被拒，复审通过。未改 UI。

- [ ] 5a、5b 指出四并发重算时单纯等待不能提供规格要求的处理中响应。排队语义待用户决定，单独保留，未进入当前交付。后台清理无阻断。

- [x] 内存暂存 5a、5b 独立审查发现数据库拒绝更新可能继续占用新版本容量。改为条件更新后再暂存，明确提交拒绝释放新键，提交不明保留两个版本。SQLite 延迟约束及双连接读锁阻塞提交回归覆盖，独立复审通过。不影响页面。

- [x] 取消在线导入 5a 和 5b 独立复核无阻断，补同工作区其他成员拒绝、空会话重复取消。旧批次币种需求读取缺少用户过滤，已修复并通过独立 5a 和 5b 复审。无页面变动。

- [x] 文件操作独立 5a、5b 复审通过。重复的加密文件先按摘要判断，无需再次解析。CLI 替换请求在读正文前捕获原暂存键，写锁内复查。移除及原上传限制请求体。Axum 0.8.9 启用 multipart，cargo tree --locked -i multer 确认仅经 Axum 引入锁定的 multer 3.1.0。共享请求只新增移除，正式页面和本地存储未改变。

- [x] Rust 导入准备信息独立 5a、5b 复审通过。并发上传替换暂存后重新鉴权读取，避免仍有效的会话误报已过期。上次选择不作为当前建议。

- [x] 账户修改独立 5a、5b 复审通过。已补 PostgreSQL 行锁、别名、账单映射与同步游标删除保护。批量请求先检查原始字节、项数、字段、账户与键唯一性，逐项独立提交。

- [x] 账户创建独立 5a 和 5b 复审通过。账户重名和输入不合法已返回客户端能识别的错误码与未提交状态。CLI 保留原参数和响应。
- [x] 转账及共用写入 5a、5b 独立复核通过，无阻断。补测转账响应中断后恢复及按原键查收据。
- [x] 单笔普通记账 5a 和 5b 独立复审通过。已补 PG 账户与分类行锁、账号类型及时间上下界校验、按会话读取、账户失效固定失败收据、异常结果留存和 Kotlin 实际收发。无 UI 外观和 CLI 契约变更。
- [x] 原文独立工程及契约复审通过。修复了行内银行名被误判页眉、工作簿大数饱和及整批内存放大，补测追加失败后还能预览原批次。没有新 CLI 参数、返回字段或 UI。旧版本无有效订单号的重导身份未验证，PDF 只能保存已识别字段。
- [x] 目录边界独立 5a、5b 复审通过。阻止删除历史单独值引用，提示只统计未删除流水。新增和修改分类以及排序入口共同拒绝超出 i32 的排序值。完整命令及幂等回执待页面切换。
- [x] 上述事务及版本独立 5a、5b 未见新增阻断。后续须补账户归属、旧路径删除与排序、资金决定的状态和输入检查。
- [x] 关联决定独立 5a、5b 复审通过。修正手工外部配对、固定修订 1 和拆开联合组的问题。旧手工候选不允许通过单条接口决定，按无旧数据前提不做存量清理。真实导入确认与手工回滚分别在候选和条目成员处注入失败。
- [x] 手工记账和导入确认独立 5a、5b 复审通过。解决锁外过期检查、成功后依赖暂存、PG 账户停用竞态、独立值缺字段和数组类型错误。失败分支断言具体错误码。无 CLI 参数、UI、数据库结构变化。

- [x] 工作区 5a 独立工程、安全、产品与差异复审。请求体读取后缺少事务内验证、解析文件绕过角色、空选择 CLI 状态误写均已修正。5b 独立契约复审确认路径成员写入、未选工作区、跨源组合头三个阻断已解除。复审修复邀请角色缺失时误授编辑权限、同日排序精度、等锁后会话或邀请过期及 SQLite 过期夹具时间格式问题。两项独立复审均无剩余阻断。未改 UI。

5a 独立产品、工程、财务和最终差异复核，以及 5b 的 codebase-degradation-review 和 contract-design-review 已覆盖多文件、账户映射、命令、预览和确认。高风险项包括替换文件后原准备 ID 失效、无卡号银行文件隔离、组合支付误关联、预计流水与实际保存不一致。服务端在锁内校验暂存键，替换时轮换 ID，按文件摘要隔离缺少稳定标识的银行来源，关系匹配双向限定正式单账户流水，翻页与双库确认共用完整预览计划。中风险项包括按组成账户筛选、明细缺少账户、同值映射推进修订，均已修复。无效 append 拒绝，冲突恢复提示覆盖多来源。独立复审未发现上述范围内剩余阻断。

5a 和 5b 复审确认已解决两种 ID 混用、处理明细忽略币种及性能场景引用旧命令的问题。首次预览要求 uploaded，返回改选要求 reviewed，组成项比较币种与十进制金额。本步未实现已有流水的来源字段更新。Web、Android、iOS 及 Compose 共享层本步无代码或界面改动，未触发 UI 专项、浏览器、Gradle 和设备验证。

- [x] 5a 范围与工程审查（四条自查，证据为脚本 + 断言数）：**① 财务语义等价**——`ft-core::money` 用 `rust_decimal`（28 位有效数字）统一解析/规范化，`ft-import` 的 9 条单测断言金额规范化（`¥28.00` → `-28`）与列对位，`legacy.py` 113 条断言里覆盖账户余额、`ledger_seq`、收据摘要、金额文本（`-12.3`、`-1000`），`corpus` 116 条断言固定字段集合与空值语义；金额求和在 `finance::portfolio_summary` 改到 Rust 侧用 `Decimal` 相加（见偏离 5 修正），SQL 不再做浮点求和。**② 事务与幂等**——`cash.rs`/`import.rs`/`write_set.rs` 的写路径都是单事务内「事实表 → `ledger_seq` 递增 → 收据」；`fault.py` 13 条断言双端覆盖 TTL 过期 410、核对页版本 409、同键同摘要重放、同键异摘要 409、基线过期 409 且版本未推进；`deprecated.py` 26 条断言覆盖写集重放与关系集合的幂等；`corpus` 断言 `mutation_idempotency_conflict`/`mutation_idempotency_key_required`。**③ 错误码**——服务端共 106 个稳定 code，`corpus` 15 条断言直接钉住错误码（如 `ledger_section_unknown`、`ledger_version_mismatch`、`receipt_access_denied`、`write_set_field_unsupported`），`legacy.py`/`deprecated.py`/`fault.py` 另有 30 余条错误码断言；未移植入口统一 501 `not_migrated`。**④ 双后端差异集中度**——服务端 257 处 SQL 字面量中 33 条是同一语句的双端写法，62 处 `Db::Sqlite`/`Db::Postgres` 分支、13 对 `*_sqlite`/`*_postgres` 辅助函数；差异点集中在三处已知坑（`RETURNING id::bigint`、boolean 绑定/应用层过滤、文本写 timestamptz/json/numeric 的显式 cast），均由双端门禁覆盖（22 组全绿）。
- [x] 5b 代码库防劣化检查（`compose/rust` 专项）：**重复 SQL 构造**——257 个字面量 / 213 条去重语句，其中 33 条是 `?N` 与 `$N`（含 cast 标记）的双写法，集中在 `import.rs`(7)、`auth.rs`(6)、`members.rs`(5)、`legacy_write.rs`(4)。结论：占比 15%，且已有 `legacy.rs::rewrite_postgres`（`?{ts}`/`?{json}`/`?{num}` 标记）作为收敛机制；**动作**：把该改写器上移到 `ft-store::dialect`，让这 33 条与 13 对辅助函数各留一份实现（预计 213 → 约 180 条语句、删掉 13 对函数），作为后续独立重构提交，本轮不做（跨 12 个文件的行为无关改写，收益是维护面而非功能）。**双端 match 复制**——62 处 `match &state.db`，一半两支只差占位符/cast，另一半是真实差异（`RETURNING` cast、boolean、聚合）。结论：不引入 sqlx 之上的通用执行器（需要 trait object 抽象，成本远大于收益）；只在写路径引入 `Tx` 包装收敛事务内重复。**`legacy.rs`/`legacy_write.rs` 拆分必要性**——874 / 1082 行，按「年代」而非「能力面」组织；`legacy_write.rs` 承载弃用写集入口，Compose 迁移后整块删除，**拆分无收益**，维持现状；`legacy.rs` 的读路径是长期资产，建议拆成 `legacy/{read,portfolio,parse}.rs`，随下一次触点做。**本轮直接修掉的劣化**：4 个 dead-code 告警清零（删除失效的 `decode_summary`、暂存条目的 `source_type` 字段与读取方法、`Principal.role` 字段及其每请求一次的多余 `workspaces_of` 查询）；`FT_PAGE_MAX_BYTES` 从「解析但不用」改为真正生效（分页载荷超限 413 `page_too_large`）；暂存过期条目在批次创建时顺手 `sweep()`；`ft-core` 去掉未使用的 `thiserror` 依赖。

## 6. 测试与 QA（验收门禁）

- [x] 2026-12-17 23:00 CST，HEAD 和基线 460ae35a3，隔离 Rust 快照通过 cargo build --locked、cargo test --workspace --locked、路由和 150 项入口清单。SQLite run-all.sh、PostgreSQL 18 测试库 corpus 131、fault 118、cli-e2e 87、legacy 119、双库会话过期与预检通过。workspace-matrix.py 真实 PostgreSQL 阻塞两个入口查询后登出，均拒绝返回列表。两库各 20 次，成员读取 p95 为 SQLite 1.16 ms、PostgreSQL 3.29 ms。Web Chromium 1440×1050 http://127.0.0.1:29745 另用带提示调试的客户端走通管理页成员读取、改名和删除，提示仍在单独排查。本步无共享、Web 或原生端源码修改。

- [x] 2026-12-17 22:20 CST，HEAD 和比较基线 d5a7d916f。联合建议独立暂存快照通过 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 87、legacy 119 及双库会话过期和工作区预检。双库 associations.py、cash-page.py 通过，消费 75 元退款 30 元四条流水合成支出 45 元，覆盖整组忽略、候选过期、修订耗尽、收据回滚与重放，万笔搜索及撤权通过。Chromium 1440×1050 http://127.0.0.1:29745 注册登录后从详情打开合成的两条关联，预览期间仍为草稿，提交后均确认，刷新只剩一笔收支。请求和控制台无异常，截图在仓库外 link-choose.png、link-alt-review.png。三端使用现有建议合同，未修改 Web、Native 或共享源码，无需重编原生端。

- [x] 2026-12-17 22:05 CST，HEAD 与比较基线 f6511bd5e。账户用途查询的独立索引 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 87、legacy 119、双库会话过期、跨域、cash-page.py 和 investment-evidence.py 通过。1004 个收支账户逐项等于目录，2 个投资账户均可见。Chromium 1440×1050 在 http://127.0.0.1:29745 登录后打开投资流水，选择停用的证券账户，列表请求携带对应 ID，账户选择无网络或控制台错误。截图 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/investment-choices.png。流水本身的响应缺少 data_version，页面显示加载错误，未计为列表验收通过。Web、Android、iOS 沿用现有选择器，未改共享层和原生代码。

- [x] 2026-12-17 21:59 CST，HEAD 与比较基线 302caa0f3。投资流水筛选先因缺少 Rust 模块失败，cargo test --locked -p ft-core --test investment_page 最终 7 组通过。2371 笔乱序事件跨不同页大小读取与完整排序逐笔一致。独立索引 cargo build --locked、cargo test --workspace --locked、清单检查、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 87、legacy 119 及双库会话过期和跨域通过。最后仅调整未接 HTTP 的游标解码，已重跑构建与全部 Rust 测试。未宣称双库已接入新分页。Web、Android、iOS 未改动。

- [x] 2026-12-17 21:50 CST，HEAD 与比较基线 21dd61407，投资详情独立索引验证。cargo build --locked、cargo test --workspace --locked、入口与路由清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 87、legacy 119 项及双库会话过期和跨域通过。双库运行 python3 scripts/verify/investment-evidence.py，实测 38 位整数、来源过滤、已删除和已失效关系。PostgreSQL 读取期间切换账本从 200 修正为 403。现有 CLI 无详情入口，使用 HTTP。Web、Android、iOS 共享层没有改动，本步未接在线列表，不涉及页面冒烟或原生构建。

- [x] 2026-12-17 21:39 CST，HEAD 与比较基线 08b5930ad，独立索引验证已有推荐对象的改选。cargo build --locked、cargo test --workspace --locked、入口及路由检查、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 87、legacy 115 项、双库 cash-page.py、associations.py、会话过期与跨域通过。Chromium 1440×1050 访问 http://127.0.0.1:29745，登录后从详情把原推荐改为第二条，预览未写入，确认后刷新保留两笔收支及正确关系，未见控制台或请求错误。Web、Android、iOS 沿用现有共享代码，本步仅 Rust 变化，未重跑原生编译及设备。

- [x] 未配对建议选择，2026-12-17 21:22 CST，HEAD 和基线 bd16beac8。隔离暂存区 cargo build --locked、cargo test --workspace --locked、路由及入口生成检查、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 各专用 _test 库 corpus 131、fault 118、cli-e2e 87、legacy 115 断言通过。双库 cash-page.py（含 PDF）、associations.py、会话过期及预检通过。Chromium 1440×1050 http://127.0.0.1:29745 注册登录、真实 CLI 导入三笔同额消费，预置两个备选，选中第二笔、预览、确认、刷新，检查实际入库端点和剩余两笔收支。无控制台与网络错误，截图在仓库外 link-alt*.png。三端沿用既有选择入口，未改客户端，不涉及原生构建或设备交互。

- [x] 单端建议，2026-12-17 21:09 CST，HEAD 和基线 89005fb86。隔离暂存区 cargo build --locked、cargo test --workspace --locked、路由与入口检查、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 87、legacy 115 断言通过。双库会话过期、预检、cash-page.py（含 PDF）和 associations.py 通过。Chromium 1440×1050 http://127.0.0.1:29745 注册登录、CLI 导入、预置未绑定对侧的建议，在详情查看建议、直接搜索、补选、预览、确认后刷新为一笔。无控制台和网络错误，截图在仓库外 link-open*.png。三端沿用共用页面与既有请求，未改客户端，未跑原生构建及设备。

- [x] 时间偏移，2026-12-17 21:03 CST，HEAD 和基线 7578a16fd。独立暂存区构建通过 cargo build --locked、cargo test --workspace --locked、路由和入口生成检查。SQLite scripts/verify/run-all.sh 通过，PostgreSQL 18 各专用 _test 库 corpus 131、fault 118、cli-e2e 87、legacy 115 条断言通过。双库会话过期和预检、cash-page.py（含 PDF）、associations.py 通过，带 +08:00 的消费可预览、确认、重放及解除。未纳入工作树的关联发现变更。三端均读取服务端结果，页面、客户端与协议格式无变化，无前端构建或设备验证。

- [x] 解除关联，2026-12-17 20:40 CST，HEAD 和基线 a336ced7b。隔离暂存区的 cargo build --locked、cargo test --workspace --locked、路由与入口生成检查、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 87、legacy 115 断言通过。双库 cash-page.py（含 PDF）、associations.py、会话过期与预检通过。万笔搜索五次最大 388.22 / 241.48 ms。Chromium 1440×1050 http://127.0.0.1:29745 注册登录、真实 CLI 导入、关联后取消解除、重开、切换保留与恢复、保存后刷新得到两笔原备注，控制台及网络无异常，截图在仓库外 link-remove-*.png。三端共用已有接口，未改 Compose 及原生构建，未跑设备。

- [x] 单条建议改选，2026-12-17 20:09 CST，HEAD 与比较基线 14a2357f1。隔离暂存区 gen-routes.py 和 gen-entrypoints.py --check、cargo build --locked、cargo test --workspace --locked（91）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库显式 FT_TEST_POSTGRES_URL 的 corpus 131、fault 118、CLI 87、legacy 115、双库 session-expiry、cash-page.py（FT_TEST_PDF=1）与 associations.py 通过。覆盖多备选保护、改选原组合、冲突、过期、回滚和重放，万笔搜索各五次最大 389 ms。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、建工作区、ft-cli 导入微信测试账单，SQL 设置账户币种，退款建议改选、返回备选、重新搜索、确认，原 28 元支出保留，48 元消费抵扣后为 20 元。另测合成的双账户消费，提交指向选中现金部分但预览缺少组成摘要，待共享层修正。仓库外 link-rp-*.png 和 link-multi-review.png。无网络或控制台异常。三端共用维护计划，本步未改共享层及原生代码，未重跑原生编译或设备测试。

- [x] 从详情处理单条关联建议，2026-12-17 19:57 CST，HEAD 与比较基线 06c41be33。暂存区单独检出，gen-routes.py 和 gen-entrypoints.py --check、cargo build --locked、cargo test --workspace --locked（91）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库显式 FT_TEST_POSTGRES_URL 的 corpus 131、fault 118、CLI 87、legacy 115 通过。双库 session-expiry、cash-page.py（FT_TEST_PDF=1）、associations.py 通过。涵盖权限、两端失效、缺失锚点、拒绝多项、清空冲突、失败回滚、真实 ft-cli 导入转账的同键并发确认。万笔搜索各五次最大 402 ms。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、建工作区，用 ft-cli 导入微信测试账单（SQL 设置账户币种），从退款打开详情，分别接受和拒绝。预览为净额 0 或分开的 ±28 元，确认后分别保留一笔或两笔收支，控制台与网络无异常。仓库外截图 link-sg*.png。Web、Android、iOS 共用现有维护计划和分项读取流程，未改共享层或原生代码，未重跑原生构建及设备测试。

- [x] 主动添加关联，2026-12-17 19:43 CST，HEAD 与比较基线 1fb9550ed。隔离暂存区 gen-routes.py 和 gen-entrypoints.py --check、cargo build --locked、cargo test --workspace --locked（91）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 显式 FT_TEST_POSTGRES_URL 指向专用 _test 库的 corpus 131、fault 118、CLI 87、legacy 115 通过。双库 session-expiry、cash-page.py、associations.py 通过，覆盖撤权、过期、失败回滚、并发重放、跨币转账、退款、公共字段和历史保留，万笔五次搜索最大 207 ms。Web 执行 :webApp:wasmJsBrowserDistribution 后在 Chromium 1440×1050 访问 http://127.0.0.1:29745，注册、创建工作区，ft-cli 导入合成账单（SQL 补账户币种及冲突样本），详情搜索、选择、预览、确认、重新打开，两笔同笔支付仅计一次，冲突时可清空备注。link-choose.png、link-review.png、link-saved.png、link-conflict.png、link-choice.png、link-chosen.png、link-reopened.png 在仓库外。冲突确认后画布已回详情，语义树仍曾保留弹窗节点，刷新后正常。配套构建无控制台或请求错误。另测带未提交 import_receipt_id 的 Web 混用本步服务，首页返回 400，不支持混部。三端共用在线接口，本步未改共享客户端或原生代码，未重跑原生编译、设备 QA。

- [x] 关联搜索，2026-12-17 19:18 CST，HEAD 与暂存比较基线 9536a935f。隔离索引 cargo build --locked、cargo test --workspace --locked（91 项）、gen-routes.py 和 gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 及双库 session-expiry.py 均通过。双库 cash-page.py 验证共用读取，associations.py 验证筛选、完整组、资金占用、精度、游标和隔离。FT_ASSOCIATION_PERF_LOG 开启时读来源后切换工作区均拒绝返回，万笔调试构建各五次搜索最大 204.44 和 192.23 ms，仍需读取工作区流水与关系，观察大账本耗时。两份真实响应经 FT_KOTLIN_CLIENT_CONTRACT_DIR 执行 ./gradlew :shared:testAndroidHostTest --tests "*KotlinAssociationResponseIntegrationTest" 均通过。Web、Android、iOS 使用相同的只读契约，本步未改 UI，页面交互随关联提交验证。两项 change 严格校验及 git diff --check 通过。

- [x] 2026-12-17 18:57 CST，草稿退款标记，HEAD 和比较基线 0fae02bd3。隔离暂存内容执行生成器 routes 和 entrypoints 检查、cargo build --locked、cargo test --workspace --locked 91 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 项及双库会话、跨域通过。双库 FT_TEST_PDF=1 cash-page.py 全流程通过，覆盖金额方向、清空、仅改类型、原文和金额同改、保护、失效计划及失败回滚。补充历史草稿转正式后在隔离暂存内容复跑双库草稿段通过。Web、Android 和 iOS 继续使用同一响应，无客户端改动，本步不触发客户端构建或浏览器校验。

- [x] 2026-12-17 18:50 CST，首次导入来源信息，HEAD 及比较基线 aa6027a8b。隔离暂存内容运行生成器 routes、entrypoints 校验，cargo build --locked、cargo test --workspace --locked 91 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 项及双库会话过期和跨域通过。双库 FT_TEST_PDF=1 cash-page.py 经 ft import run 检查微信、支付宝、工行 PDF 及建行的身份、支付方式、退款标记和收据脱敏。工作树 ft-server 编译通过。本机 SQLite 调试版两个异步线程、4 份各 3000 行支付宝账单并发预览，全重复及全不重复的最慢预览分别为 290 和 665 ms，同期探测 ledger/version 最慢 44.2 ms，非生产承诺。

- [x] 2026-12-17 18:37 CST，采用账单原文并更新来源说明，HEAD 和比较基线 0afc921a2。隔离暂存内容运行 cargo build --locked、cargo test --workspace --locked（90 项，含 2208 组来源样本）、路由和入口生成检查、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 项通过。双库会话过期、跨域、cash-page.py 含 PDFium、格式非法、超长和手填备注、冲突、精确数字、幂等、回滚、过期计划均通过。工作树 Chromium 1440×1050 在 http://127.0.0.1:29743 实测已有更新直接采用、手填保护、取消和再提交，两例通过，截图位于本机临时目录 tmp.gEq7ci3vpJ/fx-results，无网络错误，只有 Wasm memory 弃用提示。Web、Android 和 iOS 均未修改客户端或展示合同，本步不涉及原生构建。

- [x] 区分明确清空账单原文与缺少更新。2026-12-17 18:21 CST，HEAD 和比较基线 0e39506bf。隔离暂存树 gen-routes、gen-entrypoints、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、故障 118、CLI 87、旧合同 115、会话过期与 CORS 通过。两库 cash-page.py 含 PDF、千条分页、内容变化、预览顺序、重放和故障回滚通过。工作树 Chromium 1440×1050 http://127.0.0.1:29743/ 合成已存在原文和清空事项，打开、采用、自动清空和手填备注保护、取消与再确认通过。106 个响应无失败，控制台仅既有 Wasm memory 弃用提示。两项 change strict 和差异检查通过。

- [x] 采用账单中的公共字段。2026-12-17 18:08 CST，HEAD 和比较基线 d0e5c5923。隔离暂存树 gen-routes、gen-entrypoints、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、故障 118、CLI 87、旧合同 115、两库 cash-page.py 含 PDF、会话过期及 CORS 通过。覆盖同一字段冲突、明确清空、对方账号、已删除分类、资金字段拒绝、转正式、重放、回滚与千条分页。工作树 Chromium 1440×1050 http://127.0.0.1:29743/ 合成两笔来源更新，普通备注直接采用，手填备注先显示差异，取消后重新确认，数据库值及收据正确。110 个响应无失败，仅既有 Wasm memory 弃用提示。确认区截图 ap-results/compose-keep.e2e.ts-账单更新操作true/confirm.png 留在本机临时目录，后续客户端改动单独验证。两项 change strict 和 git diff --check 通过。

- [x] 按事项保留当前信息。2026-12-17 17:52 CST，HEAD 与比较基线 f33a0355b。隔离暂存树 gen-routes、gen-entrypoints、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、故障 118、CLI 87、旧合同 115、双库 cash-page.py 含 PDF、会话过期及 CORS 通过。验证多事项、合并成员、权限、过期、回滚、重放、转正式与 1010 条分页。工作树 Chromium 1440×1050 http://127.0.0.1:29743/ 创建流水并植入合成更新，打开详情、处理、保留当前信息，计划和提交均 200，原备注和修订不变，51 个响应无失败，仅 Wasm memory 弃用提示。两项 change strict、差异检查通过。

- [x] 2026-12-17 17:38 CST，HEAD 与比较基线 389278934，草稿资金暂存快照。先复现有效金额返回 422、关联金额改动误放行及重复新增缺项。生成路由及入口 --check、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、CLI 87、legacy 115、双库会话过期与 CORS、双库 cash-page.py 含 PDF 通过。1010 行列表最大 71.45 / 43.40 ms。验证重排、移除、新增、跨流水引用、隐式同步、字段级问题清除、明确转正式与插入故障回滚。工作树 Chromium 1440×1050、http://127.0.0.1:29743/ 走通在线导入、填齐分摊保存、再次清空、确认新增事项及转正式。trace 178 个请求无失败，3 次 Wasm memory 弃用提示，无页面异常。两个 change --strict、git diff --check 通过。

- [x] 2026-12-17 17:21 CST，HEAD 与比较基线 388b09362，合并收支暂存快照。修复前从退款端预览 409，成员意外增加时提交 500，非问题端提交误报 1 条待处理流水。修复后 SQLite 和真实 PostgreSQL 18 page_test 的 cash-page.py（含 PDF、全额和部分退款、来源备注、人工清空、陈旧成员与关系、双端收据、1010 行列表最大 35.23 / 35.95 ms）通过。生成路由及入口 --check、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、CLI 87、legacy 115、双库会话过期与 CORS、两个 change --strict、git diff --check 通过。

- [x] 2026-12-17 17:04 CST，HEAD 与比较基线 6e1d700f1，手工转账暂存快照。生成路由和入口 --check、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、CLI 87、legacy 115、双库 CORS 与会话过期、双库 cash-page.py（含 PDF、1010 行、双端编辑、单端变更、换汇、还款、角色撤销、并发、关系写入故障与回滚）通过。列表最大 31.60 / 39.18 ms。两项 active change 严格校验与差异检查通过。

- [x] 2026-12-17 16:43 CST，HEAD 与基线 be6473d33。原还款类型断言失败。暂存副本 cargo build --locked、cargo test --workspace --locked、gen-routes.py / gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、真实 PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 通过。双库 cash-page.py 含五组转账、规则、统计、回滚、重放和批量删除，会话过期及跨域预检均通过。Chromium 1100×950 转账重启恢复通过。

- [x] 2026-12-17 16:28 CST，HEAD 与基线 92a1d630a。单账户手工收支的有效修改原返回 field_not_editable，过细时间与数组输入又曾被接受。修复后暂存区独立副本 cargo build --locked、cargo test --workspace --locked、gen-routes.py / gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh 通过，PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 通过。双库 cash-page.py、会话过期与跨域预检通过。用 ft cash add 建立手工收支，验证改金额、账户、时间、币种与类型，ft cash record 和跨月汇总一致。工作树 Chromium 390×844 实测原操作收据恢复，端侧测试归属 compose-online-client。

- [x] 2026-12-17 16:16 CST，基线与 HEAD 97c5464ea。编辑独立正式收支的 edit_entry 和还原原备注请求先返回 400，关联端点状态断言失败，修复后暂存区独立副本 cargo build --locked、cargo test --workspace --locked（88 通过）、gen-routes.py / gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh 通过。真实 PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115 通过。双库 cash-page.py（含 PDF、版本、来源、权限、重放、回滚、关联、余额）、会话过期与跨域预检通过。工作树 Ktor ActualDraftTest 通过双库公共备注及收据恢复。Web 单独验证。

- [x] 2026-12-17 15:57 CST，HEAD 与基线 27ce900a5。Rust 暂存区隔离 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115、双库会话过期、CORS、cash-page.py 通过。缺项未清理、再清空未恢复两例先失败，修复后实连双库 ActualDraftTest 以及 Chromium 工作树端到端清空再补齐通过。两份变更 openspec validate --strict、git diff --check 通过。

- [x] 2026-12-17 15:37 CST，HEAD 与基线 c2d4c95ab。暂存区隔离 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115、会话过期与 CORS、双库 cash-page.py 通过。由 400 到转正式成功，覆盖账户失效、相抵分摊、来源、写入失败回滚、原键重试、身份保留和汇总只增加一次。工作树 ActualDraftTest 经 :shared:testAndroidHostTest --rerun 实连双库通过。Chromium 1440×1050 在 http://127.0.0.1:29743 工作树在线导入两笔，选账户、预览、提交、查看待处理，实际拆分 40 和 60、保存草稿再确认保存，待确认标记消失，未触发旧写集。截图 saved-draft.png、finalized.png 在临时 final-results。保存后转正式前仍显示缺少金额，另修。两份变更 openspec validate --strict、git diff --check 通过。

- [x] 2026-12-17 15:21 CST，HEAD 与基线 d5db4933d。隔离暂存区 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PG18 专库 corpus 131、fault 118、cli-e2e 87、legacy 115、双库会话过期、CORS、cash-page.py 通过。两库先复现正式流水转草稿和数组写入均返回 200，再验证拒绝、角色、修订、原键并发、注入结果写入失败、重读已删除或暂不可读。工作树 ActualDraftTest 临时 :shared:testAndroidHostTest --rerun 实连两库通过。两份变更 openspec validate --strict、git diff --check 通过。三端继续共用原请求，未改界面或 CLI。

- [x] 2026-12-17 15:06 CST，HEAD 与基线 b6e7fead9。隔离暂存区 cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 87、legacy 116、双库会话过期与 CORS、cash-page.py 通过。保存预览原返回 400，版本触顶原为 SQLite 200 和 PG 503，现三类版本均拒绝且无收据。验证并发原键、失效账户修订、回滚、角色、来源和实存分摊。工作树临时 ActualDraftTest 经 :shared:testAndroidHostTest --rerun 实连双库，ScopedCashMaintenanceRecoveryStore 原失败，现可重载指针、查询、提交并重读。两份变更 openspec validate --strict、git diff --check 通过。只改 Rust，三端共用同一请求，无客户端 UI 改动。

- [x] 2026-12-17 14:42 CST，基线 472932fe3。隔离暂存区 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 各 _test 库运行 corpus 131、fault 118、cli-e2e 87、legacy 116 项通过。两库 cash-page.py 与 session-expiry.py 通过。覆盖跨工作区、隐藏项、关联端点分类、退款时间线、资金调拨证据裁剪。无前端改动。

- [x] 2026-12-17 14:31 CST，基线 c0cf10d18，隔离暂存区 cargo build --locked、cargo test --workspace --locked、gen-identity.py --check、gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 各 _test 库 corpus 131、fault 118、cli-e2e 87、legacy 116 项通过。两库 cash-page.py、cash-atomic.py 及 session-expiry.py 通过，截断写响应、返回空白收据、查不到结果时均仅一次提交一次查询。Gradle business-contracts、client-operations 的 jvmTest、compileKotlinIosArm64、iosSimulatorArm64Test 与 shared:compileKotlinWasmJs、shared:testAndroidHostTest（CashPage、CashLedger、ApiContractsTest）通过。无 UI 改动。

- [x] 2026-12-17 14:12 CST，基线 0a064388f，隔离暂存区。cargo build --locked、cargo test --workspace --locked（88 项）、gen-identity.py --check、gen-entrypoints.py --check（144 个入口）及 SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 专用 _test 库运行 run-corpus.sh、fault.sh、cli-e2e.sh、legacy.sh（131、118、90、116 项）和两库 session-expiry.py 通过。Gradle 运行 business-contracts 和 client-operations 的 jvmTest、compileKotlinIosArm64、iosSimulatorArm64Test 及 shared:compileKotlinWasmJs、shared:testAndroidHostTest（CashPage、CashLedger、ApiContractsTest）通过。未改界面，不涉及浏览器交互。

- [x] 2026-12-17 13:46 CST，以 5c8c5fffb 为基线，组合账户与在线导入接线在工作树联测。Chromium 1440×1050，127.0.0.1:29743，compose-core-ui-workflows.e2e.ts 的两条在线导入流程通过。账本行展示“余额、花呗”、本地 1 月 1 日 00:01、草稿待补充和 -100 CNY，清除待确认后显示两笔。截图 tmp.gEq7ci3vpJ/import-demo/pending.png。预期的目录中断外未见业务请求错误，控制台有 Kotlin Wasm memory 访问弃用提示。沿用现有账户列与文案，Hallmark audit 范围内无新增 critical 或 major。

- [x] 组合支付账户，2026-12-17 13:44 CST，HEAD 与比较基线 5c8c5fffb。cash-page.py 在 SQLite 和 PostgreSQL 18 page_test 先复现 component_accounts 缺失，修复后隔离暂存内容两库通过。隔离验证 gen-identity.py --check、cargo build --locked、cargo test --workspace --locked（86 项）、SQLite run-all.sh、PostgreSQL corpus / fault / cli-e2e / legacy（131 / 118 / 89 / 116）、会话过期与跨域检查通过。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest（42 项）与 client-operations:jvmTest（49 项）通过。共享 iOS 应用仍受构建目标限制。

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

- [x] 父分类改名验证（2026-12-17 10:17 CST，HEAD 和基线 f96ae9068，独立暂存副本）。SQLite 和 PostgreSQL 18 page_test 先复现父级改名 409 和单字 503。修复后 scripts/verify/cash-page.py 验证三级路径、已有流水、目录与筛选、单字创建与改名、旧路径修正、同名冲突、禁止删除及回滚。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立测试库 corpus/fault/cli-e2e/legacy 131/118/89/116 项及双库 session-expiry.py 通过。CLI 没有独立的分类维护命令，使用 HTTP 验证，未改 Compose。

- [x] 在线预览单笔详情，2026-12-17 07:38 CST，HEAD 与基线 cc834e891。cash-page.py 从 501 到两库通过，客户端错分摊、错行与错文件反例通过。临时 ActualUploadTest 实连 SQLite 和 PostgreSQL 18，读取第二页单笔来源后取消。共享 Wasm 编译及相关 Android Host 测试，领域与契约及客户端操作 JVM 测试，契约和客户端操作 iOS 编译及模拟器测试通过。Rust cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 专用库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库过期与 CORS、三个生成器 --check 通过。无页面改动。

- [x] 2026-12-17 07:25 CST 在线预览月度汇总（HEAD 和基线 2a35eb44a）。cash-page.py 两库从 501、银行收支为空到通过，覆盖退款、转账、重复、筛选和跨时区。OnlineCashLedgerTest 错时区和缺币种明细从失败到通过，临时 ActualUploadTest 实连双库通过。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库过期与 CORS、三个生成器 --check 均通过。共享 Wasm 编译和受影响 Android Host 测试、领域与契约及客户端操作 JVM 测试、契约与客户端操作 iOS 编译和模拟器测试通过。未改 UI，无需页面冒烟。

- [x] 2026-12-17 07:16 CST 在线预览分页（HEAD 与基线 5ad959ff9）。cash-page.py 从 501 到双库通过，Kotlin OnlineCashLedgerTest 错页、错状态、空尾页反例从失败到通过。临时 ActualUploadTest 用 Android Host Ktor 连接两库真实服务，重复提交相同两行文件，预览两笔、明细两笔，按游标翻页后取消。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库会话过期和 CORS 通过。三个生成器 --check、共享 Wasm 编译、相关 Android Host、领域与契约及客户端操作 JVM 测试、契约与客户端操作 iOS 编译和模拟器测试通过。

- [x] 2026-12-17 07:09 CST 在线预览账户选择（HEAD 与基线 9ff2feb30）。双库 cash-page.py 从 501 到通过，覆盖来源乱序、清空账户、币种不足、旧修订、重选、并发生成、同订单去重或冲突、未识别支付和 CLI 隔离。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库会话过期和 CORS 通过。gen-identity、gen-routes、gen-entrypoints --check 通过。Gradle 共享 Wasm 编译、相关 Android Host 测试、领域和契约与客户端操作 JVM 测试、契约和客户端操作 iOS 编译与模拟器测试通过。5a 与 5b 独立复审无遗留阻断。

- [x] 2026-12-17 06:57 CST 内存清理（HEAD 与基线 45758f8f4）。零间隔启动从错误接受到拒绝，独立进程验证两个配置的 0、负数、非数字六种无效值均拒绝。后台回收测试验证无新请求、多页清理和保留未过期内容。排队改动分离后 cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库会话过期和 CORS 通过。

- [x] 2026-12-17 06:51 CST 内存暂存（HEAD 与基线 6c87dbaef）。双库 cash-page.py 以 13 MiB 单字段复现解析结果超限仍写入的问题，修复后 422 且保留修订 4 和旧预览。cargo test --locked -p ft-server import::staging 共 6 项通过，含并发预算、双连接冲突与延迟约束。会话与全局边界用小预算覆盖，未实测进程峰值。双库 cash-atomic.py（上传限制 1024）、cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）、双库会话过期和 CORS 通过。

- [x] 2026-12-17 06:42 CST 币种需求隔离（HEAD 与基线 d4e654e57）。SQLite 和 PostgreSQL 18 page_test 运行 cash-page.py，另一编辑者从 200 修复为 404，覆盖请求体和查询参数、本人正常访问、过期和已取消会话。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）和双库会话过期、CORS 通过。无前端改动。

- [x] 2026-12-17 06:40 CST 取消在线导入（HEAD 与基线 3d0c52058）。双库 cash-page.py 从 501 到通过，含重复、过期、空会话、同工作区其他成员、旧预览、提交竞争。Kotlin OnlineCashLedgerTest 拒绝错会话与未关闭响应从失败到通过。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）和双库会话过期、CORS 通过。gen-identity、gen-routes、gen-entrypoints --check 通过。Gradle 共享 Wasm 编译及相关 Android Host 测试、领域和契约与客户端操作 JVM 测试、契约和客户端操作 iOS 编译与模拟器测试通过。

- [x] 2026-12-17 06:29 CST 在线文件操作（HEAD 与比较基线 41ec5a37c）。`cargo build --locked`、`cargo test --workspace --locked`、SQLite `scripts/verify/run-all.sh` 和 PostgreSQL 18 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）通过。双库会话过期、CORS、`cash-page.py`、1024 字节限制下 `cash-atomic.py` 通过。覆盖并发追加和覆盖、重复内容、过期版本、权限、超限、保留映射及旧预览失效。生成器 gen-identity、gen-routes、gen-entrypoints 的 --check 通过。Gradle 共享 Wasm 编译、Android 相关测试、领域及契约与客户端操作 JVM 测试、契约和客户端操作 iOS 编译与模拟器测试通过。已检查 multer 依赖树，环境缺 cargo-audit，未做依赖漏洞扫描。尚未用真实加密 PDF 验证免密码重试，页面未切换。

- [x] 2026-12-17 06:15 CST，基线与 HEAD e464f0632。Rust 导入准备信息最初双库 501，客户端错误会话测试先失败。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库语料 131、故障 118、CLI 89、旧入口 116、双库会话过期与跨域预检通过。两库版本 5 均拒绝启动且无版本变化。并发修正后双库重跑 cash-page.py 通过，覆盖两文件、历史映射、上次选择、并发读、缺失与过期，不保证连续两次换版的时序。Gradle shared:compileKotlinWasmJs、相关 Android 测试、业务域与操作及契约 JVM 测试、契约与操作 iOS 编译及模拟器测试、临时 CashLiveTest 解码双库响应通过。界面未切换，未计入 Web 完整导入验收。

- [x] 2026-12-17 06:05 CST，HEAD 与基线 746bc3b49。账户修改双字段修订重复递增、外部并发改名被覆盖、批量补齐币种返回 400 和误允许删除带来源映射的账户均先复现。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、专用 PostgreSQL 18 语料 131、故障 118、CLI 89、旧入口 116、双库会话过期和工作区预检通过。大小限制前移后重跑双库 scripts/verify/cash-page.py 通过，覆盖三类独立引用、修订冲突、删除重试、畸形尾项、并发写与两个成功账户各自重放。三项生成器 --check 和两项 change --strict 通过。

- [x] 2026-12-17 05:51 CST，HEAD 与基线 9130d6740。建账户按键重试最初并发失败，重名提示合同也曾双库失败。修复后 cargo build --locked、cargo test --workspace --locked、scripts/verify/run-all.sh、三项生成器 --check 均通过。SQLite 和专用 PostgreSQL 18 测试库运行 cash-page.py 覆盖四次并发、改名后重放、只读拒绝与校验错误。PostgreSQL 语料、故障、CLI、旧入口分别 131、118、89、116 项断言通过，双库会话过期与跨域预检通过。
- [x] 2026-12-17 05:38 CST，HEAD 与基线 53a391332。原转账返回缺少 from_account_id。修复后 cargo build --locked、cargo test --workspace --locked、生成检查、SQLite scripts/verify/run-all.sh、PG18 专用 *_test 的 corpus、fault、cli、legacy（131、118、89、116）及两库 session-expiry.py 和 cash-page.py 通过。含同币种、同账户换汇、并发重放、改动作、关系失败回滚、关闭零额过滤后展示一笔及月度汇总不变。Gradle shared:compileKotlinWasmJs、shared:testAndroidHostTest 相关会话和现金测试、领域与合同及操作 jvmTest、合同与操作 compileKotlinIosArm64 及 iosSimulatorArm64Test 通过。shared iOS 缺 26.2 平台。含待决存储的 Chromium 29743 实测转账，29761 在保存后拦截响应、刷新和重开，原键查收据仅一次提交，除预期注入外无阻断。正式恢复验收归 compose-online-client。OpenSpec 严格校验与差异检查通过。
- [x] 2026-12-17 05:29 CST，HEAD 与基线 7790ffac4。单笔记账先复现丢弃指定币种、强制批量、缺账号类型、未标记手动字段和未知回执误判。修复后 cargo build --locked、cargo test --workspace --locked（77）、三项生成检查、SQLite scripts/verify/run-all.sh、专用 PG18 *_test 的 corpus、fault、cli、legacy（131、118、89、116）及双库 session-expiry.py 和 cash-page.py 通过。并发四次只写一笔，精确保存 38 位，省略与清空标记区分，停用后恢复原拒绝仍有效，工作区及只读限制生效。Gradle 共享 Wasm 编译、Android 会话及记账等相关测试，领域、合同和操作模块 JVM、后两者 iOS 设备编译及模拟器测试通过。shared iOS 仍缺 26.2 平台。含待决会话存储的工作树在 Chromium 29743、29761 通过响应丢失后按原键查询，正式恢复验收归 compose-online-client。OpenSpec 严格校验与差异检查通过。
- [x] 2026-12-17 04:40 CST，HEAD 与基线 472c7609f。原文为空、重名列、微信空格、行内银行名、超大数值及累计超限先失败后修复。cargo test --workspace --locked、cargo build、SQLite run-all.sh、PostgreSQL 18 独立测试库 131/118/89/116、cash-page.py、FT_IMPORT_MAX_UPLOAD_BYTES=1024 下 cash-atomic.py 双库通过。测试覆盖真实 CLI、重复列整批拒绝、追加失败保留预览、原文逐条对应、字段隔离、回滚与重放。未改客户端，无页面冒烟。
- [x] 2026-12-17 03:49 CST，HEAD 和基线 026b9f050。双库 cash-page.py 分类排序后版本及已删除流水计数先失败后通过，覆盖启用和投资使用中的账户、无效账户、资金缺决定、分类历史引用和越界。SQLite / PostgreSQL 18 page_test 1010 行各十次最大 30.39 / 32.28 ms。cargo build --locked、cargo test --workspace --locked 74 项、SQLite run-all.sh、双库 corpus/fault/cli/legacy 各 131/118/89/116 项、会话过期及跨域预检、OpenSpec、入口清单和差异检查均通过。未改三端页面。
- [x] 2026-12-17 03:44 CST，基线和 HEAD 3c4632cf0。双库 cash-page.py 先失败于账户写入未推进版本。原 corpus 4 项和 legacy 1 项假定建账户或分类不发版本，按事实事务计数更新后通过。SQLite、PostgreSQL 18 独立 _test 库 cash-page.py、cash-atomic.py 覆盖失败回滚、两字段一次发布、旧标识、投资备注和银证两端。1010 行各十次最大 40.76/33.5 ms。cargo build --locked、cargo test --workspace --locked 74 项、SQLite run-all.sh、双库 corpus/fault/cli/legacy 131/118/89/114 项、会话过期及跨域预检、OpenSpec、生成路由和差异检查通过。未改客户端。
- [x] 2026-12-17 03:40 CST，基线和 HEAD f0724a1b9。拒绝后旧分页仍成功、采纳后 500、过期和必要组误采纳均先失败。SQLite 与 PostgreSQL 18 独立 page_test、atomic_test 上 cash-page.py 和 cash-atomic.py 验证真实 CLI 导入、查询、HTTP 决定、手工排除、修订 3 候选、六次并发同决定仅推进一次、反向拒绝、备注冲突与保留、合并故障回滚、转账金额、旧页失效。1010 行查询各 10 次最大 50.52、57.61 ms。Rust build 和 test --workspace --locked 74 项、SQLite run-all.sh、双库 corpus/fault/cli/legacy 各 131/118/89/114 断言、会话过期及跨域预检通过。两项变更严格校验、入口生成及差异检查通过。无客户端代码或界面变化。
- [x] 2026-12-17 03:06 CST，验证基线与 HEAD 为 `8d10f6317`。独立 SQLite 及 PostgreSQL 18 atomic_test，`python3 scripts/verify/cash-atomic.py <本地服务> <SQLite 文件或 pg>`，显式 FT_TEST_POSTGRES_URL。初次故障后两库流水和收据各从 1 到 2，版本误增且没有条目。修复后，候选写入异常全部回滚，手工和导入各 6 路同键并发只有一次提交，原收据可在暂存过期后重放。双库独立值、跨操作冲突、100-continue 后撤销权限通过。PG 等待账户锁时预览过期或账户停用均拒绝且零写入。工作区矩阵鉴权和删除各 20 组通过，删除 p95 17.48 / 86.73 ms。
- [x] Rust `cargo build --locked`、`cargo test --workspace --locked` 61 项和 SQLite `scripts/verify/run-all.sh` 通过。显式独立 PG 18 各 _test 库与 SQLite corpus、fault、cli-e2e、legacy 分别通过 131、118、89、114 条断言。两库会话到期、跨源预检、日志检查、OpenSpec 严格校验和差异检查通过。

- [x] 工作区验证基线与测试时 HEAD 为 `a7edf26de`，2026-12-17 02:27 CST。compose/rust 执行 `cargo build --locked`、`cargo test --workspace --locked`（46 项）、`scripts/verify/run-all.sh` 通过。SQLite 与 PostgreSQL 18 独立 `_test` 库显式设置 FT_TEST_POSTGRES_URL，分别运行 corpus、fault、cli-e2e、legacy，131、96、89、114 条断言均通过。会话与邀请新增断言修复前失败 14 条，同一邀请 6 次并发有 3 次成功。修复后两个不同账号争用也只有一个加入。错误邀请参数修复前误发 5 次，修复后全部拒绝。session-expiry.py 两库实等 61 秒后均拒绝会话，浏览器组合头预检通过。workspace-matrix.py 两库末步外键失败后 1000 会话、50 账户、1000 流水与邀请全部保留，两次预热后 20 组删除 p95 分别 18.30、76.56 ms。登录 p95 254.87、255.98 ms，其他非注册操作均低于 10 ms（不含删除）。PostgreSQL 等锁期间会话到期时返回 401，邀请未被消费。两项生成脚本 --check、OpenSpec 严格校验及 git diff --check 通过。命令见 compose/rust/scripts/verify/README.md。

多文件预览（2026-12-16 17:02 CST，HEAD 与比较基线 d26b4b639，工作树差异）。失败用例先复现旧命令无法准备、替换文件仍可使用原 ID、跨文件重复与账本已有流水出现在预览。compose/rust 下 `cargo build --locked`、`cargo test --workspace --locked`（46 项）、SQLite `bash scripts/verify/run-all.sh` 通过。独立 PostgreSQL 18 容器显式设置 FT_TEST_POSTGRES_URL，分别使用 corpus_test、fault_test、cli_test、slice_test、full_test 运行 `scripts/corpus/run-corpus.sh` 与 `scripts/verify/{fault,cli-e2e,real-slice,full-bills}.sh`，与 SQLite 分别通过 131、48、85、39、36 条断言。两库同一来源不同订单重复保存后两条 funding_group_v1 映射修订仍为 1，日志载荷检查无泄漏。`scripts/gen-routes.py --check`、`scripts/gen-entrypoints.py --check`、主规格与 change 严格校验、`git diff --check` 通过。

- [x] 语义语料重放：新实现对固定语料的响应满足语义不变量（字段、空值、分页、错误分类、幂等），覆盖认证、账本读取、导入全流程、收据；与旧实现的差异逐条对照 `design.md` §5.1 偏离清单。实现：`compose/rust/scripts/corpus/{cases.json,run.py,run-corpus.sh}`（14 个 bootstrap + 36 个 case、154 条断言），SQLite 与 PostgreSQL 各跑一遍失败 0 条。
- [x] 写集语义门禁：同一输入必须产出相同写集内容与结论哈希（键顺序稳定），覆盖 3 文件/1,000 行与 19 文件/14,424 行；与 Kotlin 侧的字节对比作为语义 oracle 运行，不通过时先判定是缺陷还是已登记偏离。实现：`compose/rust/scripts/gate/write-set-gate.sh`（两规模各跑两次确定性导入 + 双端摘要比对）。实测 small digest `abc964f7…` / large `67bc336a…`，SQLite 与 PostgreSQL 完全相同。已登记偏离：Kotlin 字节 oracle 因写集收口到服务端且客户端产物含随机 batch_id 不可重放，改由事实摘要 + 语料重放取证，理由见 `scripts/gate/README.md`。
- [x] 差分模糊：随机生成的账单 fixture 双实现对比，字段级比对规范化结果与计划。实现：`scripts/gate/gen-fuzz.py`（seed 20231210 生成 24 个 fixture，覆盖微信/支付宝真实表头 × csv/xlsx × 日期与金额变体 × 收支符号 × 逗号引号换行备注）+ `scripts/gate/fuzz.py`（独立 Python oracle：表头定位、列对位、金额规范化、收支符号、身份摘要），字段级差异可定位到行与字段。实测 SQLite 与 PostgreSQL 各 474 条断言全部一致；过程中抓出并修掉一个真实缺陷：支付宝来源检测认「商户订单号」，真实表头是「交易订单号/商家订单号」，已按 Kotlin 契约修正并补单测。
- [x] CLI 端到端覆盖准备后移走文件、缺映射零写入、错误参数、分页去重、冲突排除、草稿空金额、正式组成项金额与账户、重复导入、旧 ID 拒绝和收据重放。

- [x] **与改造前 CLI 的结果对照**：`compose/rust/scripts/e2e/legacy-parity/run-legacy-parity.sh` 在 HEAD worktree 上构建并运行Kotlin/JS CLI 与旧后端，让旧 CLI 导入同一批脱敏账单，再与 Rust CLI 逐条比对 `(UTC 时间, 金额, 交易对方, 备注)`；产物 `report.json`。实测：旧 188 行 / 新 188 行，**`(时间, 金额)` 差异 0**，177 行完全一致，11 行（全部建行 XLS）只在文本字段上不同——旧口径 `counterparty` 取「交易地点/附言」去渠道前缀、`note` 取附言原文；新口径取「对方账号与户名」整列与摘要。`references/ccb-debit-xls-format.md` 未固定该推导规则，故按「保留新口径 + 容忍记录」处理（`compare.py --strict` 可要求逐字一致）。- [x] 真实切片门禁（脱敏真实账单）：`compose/rust/scripts/gate/real-slice-gate.sh`（已接进 `run-all.sh`，双端各 24 条断言）只用 `ft-cli` 打后端。语料 `scripts/gate/fixtures-real/` 由 `make-fixtures-real.py` 从真实切片生成：**只脱敏身份字段**（账户/卡号/邮箱/订单号/对方假名），`交易对方`/`备注`/`金额`/`日期` 保持原值，因此关系配对按真实语义触发；同一笔交易在多份文件里假名不一致时按订单号对齐（`aliases.json`），否则跨文件去重与配对都会失效。实测暴露并修掉四处真实缺陷：支付宝 CSV 是 GB18030（未解码导致整个来源认不出）、建行 XLS 无 CCB 分支且日期是 `YYYYMMDD`、`occurred_at` 未做本地→UTC 转换（两端绝对时刻不一致且比 oracle 晚 8 小时）、备注取错列（微信应取「商品」、支付宝应取「商品说明」，不得回退「备注」）。另有 `real-vs-desensitized.py` 做「真实数据 vs 脱敏数据」对照，见下一条（已扩成 14 份全量 + 多轮乱序 + 双端）。
- [x] 14 份脱敏表格账单共 8,690 行，去重并排除固定字段冲突后保存 7,896 笔，微信 3,549、支付宝 3,395、建行 952，159 组关系配对。生成器按单文件订单号和时间、金额独立判定冲突。同编号付款和退款两行均跳过。工行借记卡历史脱敏样本缺文件头，先验证拒绝，再用带合成卡号的临时副本检查原流水。

- [x] 脱敏前后等价差分。`scripts/gate/real-vs-desensitized.py` 使用 seed 20261214 在 SQLite 与独立 PostgreSQL 18 各跑 4 轮乱序，保留待分摊空金额。以临时封装指向手动准备的独立 _test 库和显式 FT_TEST_POSTGRES_URL，避免操作共享容器。每轮原始与脱敏数据均保存 7,896 笔，事实、分录、组成项、关系、版本与收据一致。
- [x] 双后端矩阵（基础路径）：SQLite 与 PostgreSQL 18 各跑完整导入 + 手工写记录 + 收据 + 分页 + 同键重放，库从空库初始化。PG 侧曾暴露 3 处 SQLite 发现不了的差异，均已修：`INT4` 不能解码成 `i64`（`rows::get_i64` 加 `i32` 回退、`SELECT id::bigint` / `RETURNING id::bigint`）、`active` 是 `boolean`（新增 `rows::get_bool`）、收据 INSERT 的 PG 分支漏了 `plan_id` 列。
- [x] **DDL 改动必跑双端**（本轮已按此执行：28 表在空 PG 18 库建出，且同一串请求在两端都通过）：`compose/rust/schema/{sqlite,postgresql}.sql` 任一处改动，除 `cargo test -p ft-store` 外必须对空 PG 库执行 `psql -v ON_ERROR_STOP=1 -f postgresql.sql` 并断言 27 张表——SQLite 允许前向引用与宽松默认值，翻译规则不足以发现 PG 的建表顺序、`boolean` 默认值与类型差异（本轮已踩到 3 处）。
- [x] 幂等与故障由 `scripts/verify/fault.sh` 覆盖暂存过期、并发替换、并发同键重放、事务中断、账户查询和组合支付不误配退款。


- [x] 上传安全：解压比、行数、字节数上限；zip/xls bomb 拒绝。实现：`FT_IMPORT_MAX_UPLOAD_BYTES`（默认 64MB，超限 413 `import_file_too_large`）、`FT_IMPORT_MAX_ROWS`（默认 100000，超限 422 `import_rows_too_large`）、`ft_import::xlsx_source::guard_archive`（只读 zip 中央目录声明体积：解压总量 >64MB 或压缩比 >200 且 >1MB 即 400 `import_archive_bomb`，4 个单测覆盖）。取证：`scripts/verify/{upload-limits.sh,upload-limits.py}` 双端各 4 条断言全过，炸弹载荷 3KB 声明 3MB。
- [x] `cargo build --release --locked` 和 `scripts/perf/cli-bench.py`，双库各 9 个场景，5 次预热、30 次采样，延迟及 RSS 均在原预算内。含 1,000 笔重复与 1,000 笔新增的批次，processing 首屏 p95 为 6.2 / 6.9 ms，review 首屏为 5.1 / 9.1 ms。
- [x] `scripts/gen-routes.py --check` 和 `scripts/gen-entrypoints.py --check` 通过，118 个性能清单入口与源码一致。路由已登记不代表业务语义完整。
- [x] 隐私：暂存加密、TTL 删除、日志不含载荷的检查。现状与取证：暂存只有 memory 后端（进程内，不落盘；`FT_IMPORT_STAGING_BACKEND=r2` 时启动即拒绝，等对象存储接入再实现加密），TTL 默认 1800s 上限 1800s，`Staging::rows/row_count` 过期即删、`sweep` 定期清理；`fault.sh` 断言服务端日志中不出现账单金额、对方、备注（最近一次双端均为 0 处泄露）。
- [x] 弃用门禁：(a) 旧入口在窗口内可完成一次真实写集提交并返回收据；(b) 旧入口不接受新增字段（契约比对）；(c) 每次调用产生可读的用量计数；(d) 删除动作已在任务与规格中登记，等待 Compose 迁移触发。实现与取证：`compose/rust/scripts/verify/{deprecated.sh,deprecated.py}`（已纳入 `run-all.sh`）。双端各 16 条断言全过：`POST /cash-import/write-set` 返回 `succeeded` + 收据，同键重放 `replayed:true` 且收据 id 一致，收据 `request_digest` 64 位 + `result_summary` 可读；顶层新字段与 changes 新集合 422 `write_set_field_unsupported`，集合外非空 422 `write_set_scope_unsupported`；`GET /api/v1/diagnostics/deprecated-usage` 按调用方 × 小时窗读出 5 次调用；tasks.md 中的删除登记断言通过。

## 7. 发布

- [x] 成员读取更新总览与模块地图，沿用现有权限规则，无需新增规范。命令和部署不变。回退时保留响应前的会话复验以防旧请求泄露成员。其余流程未完成，不归档。

- [x] 联合建议同步总览与收支功能地图。既有规格覆盖整组决定，无新通用规则。调用、配置与部署方式不变。回退后只读已保存的联合结果，待处理联合建议保留。多套联合方案和单独忽略失效组尚未迁移，不归档。

- [x] 已更新账户、投资功能地图和总览。账户用途与旧筛选合同一致，未改 CLI、配置、术语或表结构，无新增通用规则。回退不修改数据，需观察账户混列与截断。投资流水与持仓仍需接入，未归档。

- [x] 本步投资分页属于内部领域实现，功能地图保持列表未接通状态。README、命令、协议、配置与术语不变。既有投资查询约定已覆盖，无新通用规则。可直接回退，无数据变更，未归档。

- [x] 投资详情已更新功能地图、总览与设计。既有来源摘要和权限要求已覆盖，无新通用规则。README、CLI、配置、术语和表结构不变。回退必须保留来源和权限过滤。Compose 列表和详情仍需接通，暂不归档。

- [x] 已有推荐对象的多选已更新功能地图、总览及设计。README、命令、配置、部署及术语不变，原有单选和拒绝规则已覆盖，无新增通用规则。回退服务后已确认关系可读，未决选择需重开。联合建议和其他业务仍待迁移，暂不归档。

- [x] 未配对建议选择已同步两处功能地图。沿用现有术语、CLI、配置和用户决定，不调整预览页面或新增通用规则。回退后已确认关系可读，新备选需重开。已绑定对侧的多备选与联合建议未完成，不归档。

- [x] 单端建议已同步功能地图。无新增术语、CLI 命令、配置或通用规则。回退保留现有决定，旧服务无法继续处理单端建议。自动匹配和联合建议未完成，暂不归档。

- [x] 时间解析恢复既有时间边界，无新增功能、术语、外部参数或通用规则，功能地图、README、CLI 示例无需修改。无数据迁移，回退服务后带时区的旧记录可能无法读取。整体变更未归档。

- [x] 解除关联已同步功能地图与设计。沿用现有账本规则，不增加通用规则、CLI 参数或存储迁移。README 和词表无需调整。可回退服务并重新预览。其他关联工作未完成，暂不归档。

- [x] 单条建议改选已同步功能地图及总览，沿用已确认的完整关系处理和恢复规则，无新增通用规则、配置、命令或术语，README 与 CLI 参考无需修改。回退时保留原收据，观察多备选过滤与双结果。其余关系和客户端仍在迁移，不归档或发布。

- [x] 单条关联建议已同步功能地图及总览。沿用关联主规格，未新增通用规则、命令、配置、术语或迁移，README 与 CLI 参考无需修改。回退后原决定可读，未提交计划重新打开。观察失效建议和收据重放。多备选、联合建议、改选和拆分仍待迁移，未归档或发布。

- [x] 主动添加关联已同步功能地图和总览。沿用主规格对人工信息的保护，无新增通用规则或术语。README、CLI、配置和数据库结构不变。回退需配套客户端和服务端，观察预览冲突及提交后详情刷新。其余流程未完成，暂不归档或发布。

- [x] 关联搜索同步功能地图和总览。无新术语、配置、迁移或 CLI 变化，README 和命令示例不变。沿用既有关系资格规则，无新增通用规则。可回退服务版本，旧版不能返回可选组合。详情新增关联写入仍待迁移。

- [x] 草稿退款标记已同步功能地图。旧来源规则适用，无新增通用决定、参数、配置、表或示例。版本回退可继续读写原字段，旧版对已修改金额的草稿可能保留失效提示。

- [x] 首次导入来源信息已更新功能地图。使用既有表列，无新增配置、外部字段、操作步骤或术语。回退服务端版本不会移除已保存的来源信息。既有来源保护规则适用，无新通用规则。

- [x] 已有独立流水替换原文的范围已同步功能地图。未调整 CLI、配置、数据库结构、部署及对外请求，README 与使用示例无须调整。按既有来源保护要求实现，无新增通用决策。可回退服务端版本，已提交的原文保留。自动识别仍未接入，不代表完成迁移。

- [x] 区分明确清空账单原文与缺少更新。更新功能地图，沿用来源业务规格。无新通用规则、CLI、配置或迁移。服务可回退，已清空的原文不写入收据且不能通过回退程序找回。替换非空原文另行实现。

- [x] 采用账单中的公共字段。同步总览及收支功能地图。只沿用已有业务约束，无新增 CLI、配置、术语或通用规则。可回退服务，已保存字段保留。真实导入产生更新、原文和合并来源更新仍在迁移。

- [x] 按事项保留当前信息。同步总览和收支功能地图，沿用现有业务规则。没有新增 CLI、配置、表结构或通用规范。可回退服务版本，已处理事项随账本提交，不恢复已移除的来源正文。自动生成更新和采用账单内容仍待完成。

- [x] 草稿资金规则沿用账本主规格，保留用户要求的统一列表标签。已同步功能地图，既有 README、术语、CLI、配置及部署方式不变。涉及既有关联的支付项不自动解除。回退需重新预览未提交计划，观察账户失效和约束冲突。

- [x] 合并收支已同步功能地图，沿用账本现有规格与术语，不改 CLI、配置、部署、操作入口或通用规范。服务回退后未提交计划需重新预览，观察版本冲突和待处理计数。

- [x] 手工转账已同步总览与账本功能地图，沿用现有主规格、术语及接口，无 CLI、配置、数据迁移或通用规则变化。回退服务后需重新预览未提交的计划，关注版本冲突与收据重放。未部署。

- [x] 手工转账的分类和规则标识沿用原业务合同，已更新总览和账本地图，无新用户规则、CLI 或存储配置。回退服务不改已保存事实，观察转账两端金额、类型和月度收支。未发布。

- [x] 单账户手工收支沿用既有主规格和维护计划，不改变 CLI、配置或表结构，无新通用规则。已更新两处功能地图。服务回退后重新预览未提交编辑，观察账户变化拒绝及事务失败。未发布。

- [x] 独立收支公共字段沿用主规格和 Compose 的原有请求，无新增 CLI、用户规则、配置或迁移。两处功能地图已标明范围。回退服务时重新预览未提交计划，观察 entry_changed 与 record_changed。未发布。

- [x] 用户决定列表标签保持原样，详情仅说明当前原因，业务规则记录在 Compose 变更。功能地图同步服务端行为，无新增 CLI 或配置，回退时保留已保存的事项与收据。

- [x] 独立草稿转正式沿用主规格，未新增通用规则。README、功能地图已更新，不改 CLI、部署配置或词表。观察账户变化和未解决来源导致的拒绝。回退服务时保留正式流水及其收据。

- [x] 用户选择只保留单笔记账和有版本的直接保存。临时数组已删除，属该接口决策，无需新增通用规则。已更新 README、功能地图和入口清单，词表与部署配置不变。观察拒绝的旧请求和重试，回退时禁止恢复绕过修订的数组入口。

- [x] 功能地图标明独立草稿保存范围。保持既有 Compose 指针、接口、词表及原有分摊草稿规则，无新增通用规范。无 CLI 或部署配置改动。发布前关注暂存容量与过期，回退本步时保留已写入的流水及永久收据。

- [x] 收支详情已同步 README、技能与功能地图。服务先于 CLI 升级，回退顺序相反，无数据迁移。按 ID 查看收支和查流水的区别保留在业务规格。

- [x] README、功能地图和技能已切换记账示例，回退时先退 CLI。原进程恢复只适用于 cash add，不扩大到其他业务。账户创建仍不支持指定币种，记账验证使用已配置币种的账户。

- [x] 列表与月度汇总已更新 CLI 示例、功能地图与技能。删除离线元数据是在线收支命令的业务约定，保留在本变更，不新增通用规则。按服务端、CLI 顺序升级，回退顺序相反。

- [x] 组合支付保留已知账户与空分摊，遵循既有主规格，不引入额外规则。已检查功能地图、词表、接口及运行说明，无新命令和配置。先升级服务端再升级客户端，回退逆序执行。

- [x] 发生时间遵循已有主规格，无需新规则、示例或配置。回退只涉及预览响应格式和断言，无历史值迁移。

- [x] 收支删除已更新命令、技能、功能地图与验证说明。用户确认沿用命令、版本、确认方式和 JSON，保留在业务合同内。无新通用规则或表迁移。观察冲突与结果未知，回退代码不恢复已删除流水。未部署。

- [x] 分类 CLI 已同步操作说明、技能、功能地图及入口清单。用户指定原命令、版本和 JSON，仅适用于本业务，未新增通用规则。观察工作区冲突与结果未知，不自动重试。回退本步代码无需改表，未部署。

- [x] 收支分类设置与清除已更新功能地图和 D10。延用现有选中对象与原子更新规则，无新通用规范。回退需停用写入口，保留公共分类及独立恢复值，关注大账本时延。分类 CLI 按用户决定独立验证。

- [x] 分类删除按主规格恢复既有行为，延续用户保留分类归属的决定，未提炼额外规则。同步功能地图和双库性能验证说明。无 CLI、配置或数据结构变动。回退成对恢复调用和处理器，保留已提交的清空。关注大账本删除延迟，未部署。

- [x] D17 沿用已确认的隔离与随包分发决定，仅适用于本项目账单处理，无需新通用规范。更新安装、CI、镜像、功能地图和测试说明。直接部署时分发 ft-server、libpdfium 和许可文件，CLI 与服务应同步升级。回退使用同版本整包，观察 worker_busy、worker_timeout 和 pdfium_unavailable。未执行外部部署。

- [x] 分类改名沿用主规格，用户决定只约束分类 ID、流水归属和路径，无需新通用规则。已同步两个功能地图及设计，CLI、词表和服务配置未变。旧 HTTP 调用方须提交目录版本。回退须成对恢复服务与共享客户端，保留父分类改名能力。

- [x] 父分类改名沿用收支分类管理主规格，用户明确保留全部分类 ID 和流水归属，无需新增通用规范。已同步功能地图和两个变更的对应记录。README、词表、CLI 无此限制或新概念。无 DDL、部署和页面改动，回退应用时须保留按 ID 维护路径的修复，避免旧版再次写入名称路径。
- [x] 转账已同步收支地图、总览及 Compose README。沿用现有双端与操作重试规则。未部署，回退需同时还原两端合同与调用，保留账务与收据。
- [x] 普通记账同步 Compose README、收支地图和总览。操作重试及精确金额沿用现有规则，不新增通用规则。无表结构变更，回退时一起恢复双端与合同，已提交的账务和收据需保留。未部署。
- [x] 账单原文沿用主规格与已有保真规则，已更新 CLI 说明和功能地图。无表结构变更，回退二进制后已有原文保留，新写入将丢失原文。
- [x] 目录入口遵循现行账户停用、范围和排序规则。无新增术语、用户决定、CLI 或页面，功能地图与操作文档无需调整。回退需停止复用旧版本。
- [x] 目录及资金版本更新恢复 ledger-snapshot-sync 一次事务推进一次的约定。无入口、字段、术语、页面或通用规则变化，README 和功能地图沿用。回退后须禁止复用分页结果。
- [x] 关联决定更新功能地图。恢复既有业务规则，无新增 CLI 参数、术语或通用规则。回退时一并回退写入与读取，不能让旧决定逻辑继续写入已合并条目。联合建议仍需完整流程。

- [x] 工作区鉴权已同步 CLI 用法、功能地图和验证说明。无新增通用规则，沿用工作区规格。旧错误期限令牌需重新登录；未部署，回退二进制不能恢复已删除数据，不应重新开放旧版越权入口。

已同步主规格与 delta、compose/README.md、CLI 技能、功能地图和测试文档。根 README 无本步导入示例，版本 5 空库配置无变化。用户选择按来源先选账户、缺映射整批停止、已映射未分摊只存该笔草稿、预览只列即将保存的流水。多来源准备 ID、改选预览 ID 和处理明细命令是本次委托决定的接口。以上约束适用于现金导入，保留在业务规格，未扩展为通用规则。回退需配套恢复 CLI 和服务端，重新准备暂存文件，不自动清库。观察重复、冲突和草稿数。Compose 在线切换和旧写集退役仍待完成，不归档、不发布。

- [x] 归档本变更前同步 delta 到主规格：5 个 delta 已合入主规格（`import/cash-import-session`、`import/local-import-pipeline`、`shared/client-operations`、`shared/kotlin-backend-parity`、`shared/ledger-cli`），其中 12 条要求新增/替换，4 条被取代的旧要求在 delta 里以 `## REMOVED Requirements` 登记后从主规格删除（CLI 端侧解析与端侧核对计算、`--no-wait` 持久受理、Kotlin 接口承载客户端操作）；新增「入口清单替代旧 ABI 清单并登记旧入口下线计划」一条。`openspec validate --all` 42 项全通过。
- [x] 部署更新：Rust 二进制替换 API 进程（静态站与前端产物不变）；`Dockerfile`、`render.yaml`、`compose.yaml`、Caddy 路由同步。实现：`compose/rust/Dockerfile`（多阶段：`rust:1-bookworm` 构建 `ft-server` + `ft-cli`，运行时 `debian:bookworm-slim`、非 root、`/healthz` 健康检查）与 `.dockerignore`；`compose.yaml` 的 `api` 改为 `context: ./compose/rust`、`FT_BIND`、curl 探 `/healthz`；`render.yaml` 指同一 Dockerfile、`healthCheckPath: /healthz`；根 `Dockerfile`（Kotlin 构建）删除。实测：`docker build` 3m11s 通过；单容器 `/healthz` `/readyz` 200（schema_version 3）；`docker compose -p ft-rust-check up -d db api` 后 api healthy，旧 HTTP 记账入口返回收据和 `ledger_seq=1`；新增 `FT_WEB_ORIGIN` CORS 与 `/health` 别名。
- [x] 文档收尾：`docs/shared/product-coding-rules.md`、`DOMAIN_GLOSSARY.md` 按新技术栈校正；`ui-design-rules` 不改（前端未动）。已完成：`compose/README.md`（服务端/CLI 段与性能门禁段改写为 Rust）、`docs/deployment/local-docker-postgres.md`（api 图标与空库基线说明）、`compose/rust/scripts/perf/README.md`。待改（仍指已删除路径，属历史或待重写正文）：`docs/README.md`、`docs/feature-map.md`、`docs/shared/feature-map.md`、`docs/shared/kotlin-backend-migration.md`、`docs/cash-ledger/cash-ledger.md`、`docs/cash-ledger/feature-map.md`、`docs/import/cash-import-flow.md`、`docs/import/cash-import-fixtures.md`、`docs/import/cash-import-redesign-contracts.md`、`docs/investment/investment-management-architecture.md`、`references/*.md`（微信/建行/工行账单格式参考）、`.agents/skills/{statement-source-onboarding,investment-statement-importer-onboarding,openspec-apply-change}/SKILL.md`。另：`scripts/generate_cash_import_fixtures.py` 的 xls/xlsx 分支随 POI 下线改为明确报错，表格 fixture 需 Rust 侧生成器补齐。 **本轮已改**：`docs/README.md`、`docs/feature-map.md`、`docs/shared/feature-map.md`、`docs/shared/kotlin-backend-migration.md`（开头加「Kotlin 后端与 CLI 已删除」历史说明）、`docs/cash-ledger/cash-ledger.md`、`docs/cash-ledger/feature-map.md`、`docs/import/cash-import-flow.md`、`docs/import/cash-import-fixtures.md`、`docs/import/feature-map.md`、`docs/import/cash-import-redesign-contracts.md`、`docs/investment/investment-management-architecture.md`（表头标历史、实现链接改 Rust）、`references/` 5 份（`wechat-neutral-txns`、`ccb-debit-xls-format`、`icbc-statement-format`、`payment-statement-direction-audit`、`statement-row-handling`）、`.agents/skills` 3 份（`statement-source-onboarding`、`investment-statement-importer-onboarding`、`openspec-apply-change`）。`scripts/generate_cash_import_fixtures.py` 补齐 XLSX 生成（纯 Python zipfile + inlineStr，已用 `ft-import` 解析验证：`wechat` / 1 行 / `-28` / `星巴克`），XLS（BIFF8）显式报错并写明替代路径。
- [x] 旧代码处置：删除 Kotlin **后端与 CLI** 模块；`business-domain`、`client-operations`、`shared`、`cashImportWorker` 保留给 Compose 且冻结，随其迁移变更一并删除。已删除（`git rm`，可从历史追溯）：`compose/backend/`、`compose/cli/`、根 `Dockerfile`、`scripts/fixtures/CashFixtureWorkbook.java`、`compose/client-operations/perf/` 的 Node 采集器（只留 `budgets.json`）、7 个依赖 `:backend`/`:cli` 的 workflow（`cash-offline-cost-diagnostic`、`cash-page-cost-diagnostic`、`cash-read-encoding-diagnostic`、`chunked-ledger-snapshot`、`ledger-cli`、`installed-cli-comment`、`installed-cli-fork-report`）。资产搬迁：`cash-import-slice` → `client-operations/src/jvmTest/resources/`、`ledger-snapshot-parity.json` → `shared/src/jvmTest/resources/`、20 个 oracle JSON → `business-domain/src/commonTest/resources/oracles/`（`scripts/export_common_projection_vectors.py --kind all --check` 通过）。`compose/settings.gradle.kts` 去掉 `:backend`/`:cli`/`:client-operations-perf`。验证：`./gradlew --offline -q projects` 解析 7 个模块、`:client-operations:jvmTest` BUILD SUCCESSFUL、`cargo test --workspace` 全绿、`scripts/verify/run-all.sh` 11 支全通过、`gen-routes.py --check` 一致（旧入口基线冻结在 `scripts/declared-routes.json`）。前置已完成：`backend/src/test/resources/cash-import-slice` 搬到 `client-operations/src/jvmTest/resources/`、`ledger-snapshot-parity.json` 搬到 `shared/src/jvmTest/resources/`，两处 `build.gradle.kts` 改为模块内路径（`./gradlew --offline -q projects` 解析通过）。剩余依赖：根 `Dockerfile` 与 `compose.yaml` 的 `api` 服务仍构建 `:backend:installDist`，7 个 workflow（`pr-checks`、`client-operations-performance`、`ledger-cli`、`chunked-ledger-snapshot`、`cash-page-cost-diagnostic`、`cash-read-encoding-diagnostic`、`cash-offline-cost-diagnostic`）依赖 `:backend` / `:cli` —— 需先把镜像与这些作业切到 Rust 二进制（`ft-server` / `ft-cli`）再删模块，否则仓库不自洽。
- [x] 归档时登记两项后续动作：**① Compose 在线优先迁移**——把 Compose 的端侧导入解析/匹配改为调用服务端批次链路，完成后删除 `cashImportWorker` 冻结能力；**② 旧写集入口代码删除**——删除 `POST /api/v1/cash-import/write-set` 及其状态/收据读取、`write_set.rs` 的校验入口与 DTO、`scripts/corpus` 里的写集语料、`scripts/verify/deprecated.*`，并同步主规格的「入口清单替代旧 ABI 清单并登记旧入口下线计划」；触发条件是 ① 完成，不是额外的审批窗口。两者都已写入 `design.md` 与主规格，归档不依赖口头约定。
- [x] 既有库处置（D7）：本地与预发库按丢弃处理——清空后以空库初始化，不导出、不写迁移脚本；Rust 服务端遇历史库必须明确拒绝。 实测：造一个 `ft_schema_version=2` 的 SQLite 旧库启动 `ft-server`，进程直接以 `storage_schema_mismatch` 退出，不做就地修补。
