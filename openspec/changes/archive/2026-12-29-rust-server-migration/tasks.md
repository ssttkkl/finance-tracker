## 合并主分支系统配置

- [x] 1–3. A 类。主分支 #132 添加的 Kotlin 配置服务与 Rust 替换范围重叠，涉及实例权限、持久化和模型密钥。保留原界面与三协议，按用户决定用不可变用户 ID 授权。先覆盖会话合同、独立路由、未授权请求、并发更新、密钥清除及各协议流。
- [x] 4. 已接入 Rust 实例配置、SQLite 和 PostgreSQL 结构版本 8、三种上游模型协议和 v3 助手。客户端复用 #132 的运维面板。无工作区的管理员可直接进入 /admin，普通用户保留工作区选择。共享会话和路由影响三端，面板入口仅在 Web。
- [x] 5. 独立工程、安全、契约和 UI 复用复审无剩余阻断。修复会话切换后面板状态残留、错误的工作区路由、会话字段丢失。请求发出后退出再送达正文的写入由 200 改为 401，事务内复验原会话。容量不足仅停用自动压缩。复用面板、导航和表单，不新增视觉组件。
- [x] 6. 2026-12-29 18:44 CST，合并前 HEAD `6c7e27180`，比较基线 `199065fe9`。合并树执行 `cargo test --workspace --locked --offline` 247 通过、1 忽略。构建 ft-server 和 ft-cli，身份、入口和路由生成检查通过。`scripts/verify/run-all.sh --pg` 在 SQLite 和本机 PostgreSQL 18 专用测试库通过。`scripts/verify/assistant.py` 使用隔离测试证书与本机 HTTPS 模型，OpenAI、Anthropic、Gemini 的连接、列出模型、流式回复和工具调用通过。未请求真实模型。
- [x] 6. Gradle 的 business-contracts、client-operations JVM 测试、shared 非投资 Android 主机测试、androidApp assembleDebug、iOS Arm64 编译和模拟器单测、Web 分发构建通过。未做真机交互。Node 测试 45 通过。Chromium 在 http://127.0.0.1:54568 使用 390、768 和 1440 宽度验证登录、管理权限、工作区、收支和导入。36 例中 35 通过，分类排序在刷新后一次未进入分类区，原用例在端口 58860 单独重跑两次均通过。失败注入包含目录读取中断。运维面板三例通过，截图存于本机临时目录 admWeb 对应的 test-results。
- [x] 7. 按用户确认同步主规格与配置示例，移除邮箱授权和旧模型环境配置。新库启动前核实 FT_ADMIN_USER_IDS 与 FT_CONFIG_SECRET。上线前观察权限拒绝、会话失效与配置解密错误。回退时配套恢复旧服务和对应数据库，不修改版本号。本次决定仅适用于系统管理员与运维配置，无新增通用规则。投资和真实 R2 不计入验收，未部署。

# 任务

## 分类写入只接受具名对象

- [x] 1–3. C 类。分类创建、修改和排序把 JSON 直接反序列化为结构体，可能按位置接受数组。按现行具名请求和禁止兼容分支的要求，双库先验证位置数组和重复字段不得写入，再复用已有对象检查。保持原命令、删除、权限、分类名称、父级及排序语义。
- [x] 4. SQLite 和 PostgreSQL 18 均复现位置数组成功创建分类，HTTP 200。复用 request_object 后三处均拒绝数组与重名字段。业务层只接收编辑和排序参数，移除 HTTP 提取器与重复错误映射。
- [x] 5. 独立 5a、5b 复核通过。保留省略上级与显式清空的差异。按审查意见补三个接口的请求超限回归，统一返回 413 和 payload_too_large。现有 CLI、Web、Android、iOS 均提交具名对象，无界面及共享层改动。
- [x] 6. 2026-12-29 17:44 +08，HEAD 和比较基线 d8dd16e5d 加本步。隔离副本 cargo build --offline --locked -p ft-server -p ft-cli 及 cargo test --workspace --offline --locked 通过 246 项，忽略投资测试 1 项。SQLite 和 PostgreSQL 18 专用 _test 库各通过 cat.sh、fault.sh 153 项和启用分类性能检查的 cash-page.py，日志载荷泄露 0。千分类目录均 5 次查询，P95 为 21.85 和 21.26 ms。百笔分类均 6 次，P95 为 8.85 和 9.18 ms。万笔删除影响均 4 次，P95 为 18.48 和 50.01 ms。万笔删除均 9 次，P95 为 127.77 和 568.98 ms。场景 RSS 增量最大 6736 KiB。受影响文件 rustfmt、入口清单和 git diff --check 通过。
- [x] 7. 同步在途规格、功能地图和验证说明。沿用具名输入规则，无新术语、客户端参数、数据库变化或通用规范。可单独回退服务端，回退会恢复位置数组误写风险。未归档、未部署。

## 终端确认分类和删除结果

- [x] 1–3. B 类。按主规格 shared/ledger-cli 的批量维护与分类目录要求，检查终端是否报告实际结果。先用独立响应服务向真实 CLI 返回未删除、错版本、错对象与不合理计数，覆盖只读和写入。保留原命令、JSON、权限、目录及账本版本规则，不改业务计算、HTTP 写入和三端界面。
- [x] 4. 真实终端收到 deleted=false 时仍以成功退出。分类和删除改为验证具名对象、对应目标、计数和版本，查询和写入区分错误。重复设置同一分类且没有实际变更时允许原版本。目录检查路径和父级，其他查询移除无用的写入参数。
- [x] 5. 独立 5a、5b 复审通过。修复控制字符能改变终端显示、409 携带矛盾提交标记或重名字段仍被当作明确拒绝、查询异常成功状态返回错误码不符的问题。增加孤立分类和父路径不一致回归，文本复用已有转义函数，JSON 保留原值。工作区和分类维护共用拒绝判断。未改 UI、三端、存储和服务端。
- [x] 6. 2026-12-29 17:37 +08，HEAD 和基线 a9adf8876 加本步。隔离副本 cargo build -p ft-cli --offline --locked 通过，scripts/verify/run-all.sh --pg 两库 26 组通过。复审后最终代码重跑 SQLite 和 PostgreSQL 18 独立 _test 库的 cat.sh、cli-e2e.sh，分类专项及两库各 160 条 CLI 断言通过。cargo test -p ft-cli --locked --offline 14 项通过，cargo clippy -p ft-cli --all-targets --locked --offline -- -D warnings、受影响文件 rustfmt、git diff --check 通过。
- [x] 7. 同步命令说明、技能、功能地图和错误场景。沿用如实反馈写入状态和原文保真的要求，不新增术语和通用规则。可单独回退终端，不重放写入。未归档、未部署。

## 工作区命令的写入结果与会话保护

- [x] 1–3. B 类。按在线工作区和写入安全要求，先模拟创建、改名和删除成功后断线，验证只发送一次、保留原会话、旧选择不误写及主动刷新。检查矛盾响应和本机会话损坏。仅修改终端和验证，不变更服务端、三端界面及投资。
- [x] 4. 真实 CLI 复现提交成功后断线只报网络异常，登录覆盖损坏文件。工作区写入共用一条发送路径。发不出去、明确拒绝和结果未知分别反馈。只用请求和返回内容相符的会话更新本机。读取和锁内保存都验证会话。
- [x] 5. 独立 5a 工程、安全与范围审查及 5b 契约复审通过。补齐会话必填字段、退出状态与令牌依赖校验，防止空对象或缺字段覆盖原文件。409 响应正文损坏或标明结果未知时不当作拒绝。覆盖成员角色、移除、邀请创建和接受中断，以及旧选择写入被拒绝。仅终端，Web、Android、iOS 与共享客户端未变，无 UI 或存储变更。
- [x] 6. 2026-12-29 17:25 +08，HEAD 与比较基线 8b2dad1fe 加本步。隔离副本 cargo build、test -p ft-cli --offline --locked 通过 14 项，cargo clippy -p ft-cli --all-targets --offline --locked -- -D warnings、受影响文件 rustfmt、git diff --check 通过。scripts/verify/run-all.sh --pg 双库 26 组通过，复审修正后重跑 scripts/verify/cli-e2e.sh，SQLite 和 PostgreSQL 18 专用 online_test 各 160 条通过、存储错误 0。试用包隔离 HOME 启动，验证注册、创建、改名、删除、回到原工作区后建账户和退出。
- [x] 7. 同步在线 CLI 规格、功能地图、命令说明和技能。沿用结果未知时不重发的写入原则，无新术语或通用规则。仅需回退 CLI，丢失的邀请令牌无法补查。未归档、未部署。

## 批次导入只返回一种收据

- [x] 1–3. B 类。按 ledger-cli 的原操作恢复和导入主规格的原收据要求，检查首次确认、按键重放、并发确认及结果未知后查询。CLI 契约决定已委托。统一为首次确认的业务对象，删除终端对两种包装和内部摘要的解释。数据库结构和已存摘要不变。保留旧决定的权限与批次边界，排除投资和 Compose 按计划确认协议。
- [x] 4. SQLite 六次并发确认复现三种响应结构，重放和按键、按编号查询均与首次不同。服务端统一用原汇总生成一张收据，终端删除两种包装的解析和计数转换。只在收到不明确响应时按原键查一次。数据库仍保存原汇总。
- [x] 5. 独立 5a、5b 复审通过。最初按汇总内的 batch_id 判断来源，字段缺失导致重试返回 409、查询可能返回内部包装。改按操作类型、计划和上下文摘要区分。两库覆盖批次字段缺失、批次错误、计数矛盾和草稿过多，三种入口均返回 storage_decode_failed。恢复原汇总后再次查回相同结果，账本版本不变。Web、Android、iOS 的在线确认继续使用原会话与计划，未改 UI。
- [x] 6. 2026-12-29 17:09 +08，HEAD 和比较基线 3df752289 加本步。隔离副本 cargo build --offline --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked --offline 通过，246 项通过、忽略 1 项投资测试。scripts/verify/run-all.sh --pg 双库共 26 组通过，SQLite 和 PostgreSQL 18 专用 _test 库各 150 条故障断言、156 条 CLI 断言。两库 cash-atomic.py、associations.py、cash-page.py 通过。scripts/gate/real-vs-desensitized.py 本机原始账单只读，种子 20261214，两库各一轮。14 份账单，原始与当次脱敏各 7,897 行、198 组关联、15 张收据、版本 18，事实、关联、收据与版本轨迹一致。临时库与映射已清理。固定脱敏样本单独回归，各 7,897 行、167 组关联。390×844 Chromium 在 http://127.0.0.1:29888 配合 CLI 同键重试和按键查询，六字段一致，确认关联后重启保留金额。截图 rc-web.owjw07，控制台有 Wasm 弃用提示。rustfmt、git diff --check、openspec validate --all --strict 通过，服务端 clippy -D warnings 仍有 4 项既有投资警告。
- [x] 7. 已同步 CLI 规格、功能地图、命令说明、技能、测试说明和比对工具。沿用确认必须返回原收据的既有要求，无新通用规则或术语。服务端、CLI 和脚本配套回退，账本无需迁移。未归档、未部署。

## 注册、登录、创建工作区与确认导入的请求格式

- [x] 1–3. C 类。核查身份合同及终端批次确认。Serde 具名结构体可能接受按字段顺序传值的数组。用 fault.py 向四个真实入口发送数组，检查会话、工作区和账本版本，随后用正常对象提交。仅恢复现有对象合同，保留缺省凭据、请求大小限制与幂等确认。
- [x] 4. SQLite 先复现。按字段顺序提交数组，注册和登录均发出令牌，创建工作区改变了当前会话。用空数组确认导入，版本从 3 变成 4。四个入口复用对象检查，工作区改名和删除移除重复检查。超出正文上限统一返回 413，确认空对象的正常流程保持不变。
- [x] 5. 5a 和 5b 独立复核通过。按建议在工作区专项补数据库行数和同邮箱正常注册，覆盖未创建用户、会话、工作区及未切换工作区。Web、Android、iOS 和 CLI 身份请求已按字段名提交，CLI 传空对象确认，三端按计划确认走独立接口，无客户端实现或展示变化。
- [x] 6. 2026-12-29 16:53 +08，HEAD 和基线 81de4e578 加本步。隔离副本 cargo build --offline --locked -p ft-server -p ft-cli、cargo test --workspace --locked --offline 通过，246 项通过，忽略 1 项投资测试。scripts/verify/run-all.sh --pg 在 SQLite 和 PostgreSQL 18 专用 _test 库共 26 组通过，fault.py 各 146 条断言通过，包括无效确认不写入、同键六次并发只生成一份收据。两库 workspace-matrix.py 和 cash-atomic.py 通过。390×844 Chromium 访问 http://127.0.0.1:29888，CLI 注册、建工作区和确认导入后用浏览器处理关联，重启后保留结果。截图 shape-web.j9BXZV，控制台有 Wasm 弃用提示。rustfmt、openspec validate --all --strict 和 git diff --check 通过。全服务 clippy -D warnings 仍有 4 项既有投资警告。
- [x] 7. 同步认证、工作区、导入和总览及两个 delta。沿用具名请求合同，无新增通用规则、命令、术语、表结构或配置。回退服务会恢复位置数组误写风险，不重放已提交请求。未部署，迁移未归档。

## 同日多笔消费的同笔支付建议

- [x] 1–3. B 类。按 transaction-relations 的同笔支付证据和同分候选要求，用实际终端导入同额消费，验证商户和支付凭证是否优先于行顺序。检查确认或拒绝后其余建议和原始流水。限定为新导入的待确认建议，不改变自动确认或引入整套配对操作。
- [x] 4. SQLite 先复现微信有餐厅和书店各 33 元、银行只有书店，按先后顺序推荐餐厅。分别按同类凭证和非空商户建立索引，使用同卡和凭证冲突检查。保留原候选数、未命中时的稳定顺序和两端的原始流水。
- [x] 5. 5a、5b 独立复审通过。按审查意见改为从固定银行端读取一对多候选，补充先导入银行账单、不同商户名按凭证对应、接受一条并拒绝另一条、全部拒绝后交叉重选并保存。无新合同、数据库或界面改动。Web、Android、iOS 与 CLI 共用服务端建议，未改客户端计算和展示。
- [x] 6. 2026-12-29 16:43 +08，HEAD 和比较基线 f8c446999 加本步。隔离工作区 cargo build --offline --locked -p ft-server -p ft-cli、cargo test --workspace --locked --offline 通过，246 项通过，投资忽略 1 项。scripts/verify/run-all.sh --pg 在 SQLite 和 PostgreSQL 18 专用 _test 库共 26 组通过，两库各 7,897 条脱敏流水和 167 组关联，SQLite 逐组比对上版两端标识、状态、类型和抵扣金额均相同。两库 cash-atomic.py、associations.py、cash-page.py 通过。同商家 500 笔分别 258 和 347 毫秒。Chromium 390×844 访问 http://127.0.0.1:29888，同批导入两笔平台消费和一笔银行消费，终端确认首项是同商户，浏览器从银行侧打开两个备选并确认首项，重启后金额仍为 -28 元。截图 merch-web.9a1FdR，控制台有 Wasm 弃用提示。rustfmt、openspec validate --all --strict 和 git diff --check 通过。全服务 clippy -D warnings 仍有 4 项既有投资警告。
- [x] 7. 同步功能地图与当前边界。用户要求多候选仅建议，沿用已有业务规格。无新术语、通用规则、命令或部署配置。切换服务时重新生成未确认预览，回退恢复原推荐顺序，不更改已有决定。多对多整套方案和暂停的付款组成预览未改。迁移未归档，未部署。

## 同分流水的关联建议顺序

- [x] 1–3. B 类。按 transaction-relations 的“虚拟事实与实际事实使用同一稳定顺序”，检查同分转入、转出及普通退款、同笔支付建议。通过 ft 交换来源文件行序，在空工作区和已有历史流水的工作区比较按业务标识配对的结果。保留账号优先级、时间窗口、原订单证据和用户决定。
- [x] 4. SQLite 先复现两组转账、两组退款的同分建议随行序变动。匹配按规范时间、渠道、业务行标识排序。登记账号和非空同名只沿用原来的优先级。普通退款统一从退款端选择，按最近时间分配消费。至少一端属于本批，保留原订单优先与同笔支付的占用。
- [x] 5. 独立 5a、5b 复审通过。全量对比发现同额同商户多笔消费的时间优先级偏差，保留脱敏样本既有预期。按 5a 建议补两笔消费、两笔退款先退后付的失败用例，统一分配顺序，正序、逆序、先付、先退按业务标识匹配一致。两渠道各两笔同分消费仍只建议。无新接口、存储和客户端计算，Web、Android、iOS 与终端共用服务端结果。多对多整套方案选择不在本次改动范围。
- [x] 6. 2026-12-29 16:30 +08，HEAD 与基线 e3a2c655d。隔离副本 cargo build --offline --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked --offline 通过，246 项通过、投资测试忽略 1 项。scripts/verify/run-all.sh --pg 在 SQLite 和 PostgreSQL 18 临时 _test 库共 26 组通过。两库脱敏账单各 7,897 笔流水、167 组关联，SQLite 逐组比较基线的两端业务标识、类型、状态和抵扣金额全部一致。两库 cash-atomic.py、associations.py、cash-page.py 通过，同商家 500 笔测试分别 276 和 350 毫秒。390×844 Chromium 访问 http://127.0.0.1:29888，终端和浏览器均列出两个备选，选择第二笔后保存并重启，仍为 -28 元。截图 sorted-web.FoD8uO，控制台有 Wasm 弃用提示。rustfmt、bash -n、openspec validate --all --strict 及 git diff --check 通过。全服务 clippy -D warnings 仍有 4 项既有投资警告。
- [x] 7. 同步两级功能地图与设计。沿用交易关系稳定顺序要求，无新增通用规则、术语、命令、配置或表结构。已确认和已拒绝的关系不重算，切换服务需重新预览未提交批次。回退服务会恢复旧的建议顺序。未部署，迁移未归档。

## 终端读取收支修改项目

- [x] 1–3. B 类。终端有修改预览和提交，但没有逐项读取建议的命令。沿用已授权的 CLI 契约决定，在 cash plan 增加只读 --item，保持已有计划摘要、提交与候选查询不变。用 rel.sh 先复现需要额外调用 HTTP 的缺口，再验证纯 CLI 操作、工作区、错误、版本与最终结果。
- [x] 4. rel.sh 先复现 --item 参数被拒绝。读取计划详情时沿用工作区和计划 ID 校验，限制项目编号为正整数，只发 GET。提交命令单独复用计划引用，不能传 --item。
- [x] 5. 5a 独立审查发现账单更新和草稿合并返回的 entry 被拒绝。先用该详情复现失败，支持可选 entry，并补两种真实响应的比对。5b 契约审查补充提交后再查原计划的拒绝断言。两项复审通过。覆盖工作区不匹配、项目错位、标识精度、原文和多备选。无三端实现及 UI 改动。
- [x] 6. 2026-12-29 16:04 +08，HEAD 和基线 82b1cb95b。隔离副本 cargo build --locked --offline -p ft-cli、cargo test --workspace --offline --locked 246 项通过，投资测试忽略 1 项。cargo clippy -p ft-cli --all-targets --offline --locked -- -D warnings、rustfmt、gen-entrypoints.py 与 gen-routes.py --check、openspec validate --all --strict、git diff --check 通过。SQLite、PostgreSQL 18 临时 _test 库分别通过 scripts/verify/rel.sh、associations.py 和 cash-page.py。终端获取建议、保留 20 个备选、接受退款与忽略转账。解压本机候选包，在 390×844 Chromium 访问 http://127.0.0.1:29888，终端与 Web 对同一笔消费均给出两个备选。选择第二笔后合并，重启仍为 -28 元。截图 v10-test.QU7Q8P，控制台仅 Wasm 弃用提示。
- [x] 7. 同步 CLI delta、README、操作技能和两级功能地图。沿用主规格的预览与提交区分，无新增通用规则、词表、配置或存储变化。回退终端会失去逐项查询，不影响账本和服务端。未部署，迁移未归档。

## 移除逐条决定现金关联的入口

- [x] 1–3. B 类。按 cash-ledger-browser 的“公开现金写入不能绕过统一合同”，移除逐条决定现金关联的旧入口。正式三端和终端已使用计划。先验证旧请求不再写入，再通过修改计划验证接受、拒绝、权限、候选失效、回滚和并发重放。确认生成的接口清单和预算一致，不调整投资接口或存储。
- [x] 4. SQLite 先复现无计划、版本和操作键的旧请求确认 28 元退款。删除路由、独立事务和生成清单中的入口。旧地址按未注册路径拒绝，保留批次内决定、流水修改计划和投资资金关联。通过真实 CLI 预览和提交，另用 HTTP 读取建议标识，验证原子性及并发重放。
- [x] 5. 独立 5a 与 5b 契约复核无阻断。移除设计中的旧入口说明。确认服务端和 SDK 入口清单同步、操作权限和候选版本复验、故障回滚、调用者无旧依赖。CLI 读取计划项目详情另补。无界面和跨端请求变化。
- [x] 6. 2026-12-29 15:56 +08，HEAD 与基线 b42dfb9ba。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli、cargo test --locked --offline --workspace 通过，245 项成功、投资测试忽略 1 项。scripts/verify/run-all.sh --pg 在 SQLite 和 PostgreSQL 18 临时 _test 库共 26 组通过。另跑双库 cash-atomic.py、associations.py、cash-page.py 通过。gen-routes.py 与 gen-entrypoints.py --check 通过，110 条 HTTP、53 条终端入口。变更文件 rustfmt、openspec validate --all --strict、git diff --check 通过。全服务 clippy -D warnings 仍受投资模块原有 4 项警告影响。
- [x] 7. 同步功能地图、路由与预算，正式命令和 API 示例、词表、配置和存储不变。沿用公开写入主规格，无新增规范。回退旧服务将重新暴露单条直接写入，须先封闭该路径。未部署，迁移未归档。

## 记账、转账和收支修改的请求字段

- [x] 1–3. B 类。按输入和写入安全要求，验证 HTTP 单笔记账、转账、直接保存草稿、修改预览、确认以及查询原操作的 JSON 字段唯一性。覆盖转义后相同的键、嵌套对象和数组、重复版本号、收据和账本版本。沿用当前错误码和 CLI 编辑输入约束，保留省略与显式空值、原文金额、合法操作键重试和客户端流程。投资不在范围内。
- [x] 4. HTTP 实测先有 11 项断言失败，重复金额仍写入两笔收支和一笔转账，账本版本与收据均有变化。将 CLI 输入检查移入 ft-contracts，用同一次遍历构造字段对象。真实命令按生成类型校验，保留原摘要输入，删除服务端只针对 commands 键的判断。
- [x] 5. 独立 5a 补测完整记账正文夹带 commands 及浮点金额。5b 发现旧数组请求缺账户时错误码回退，补断言复现后改为先解析命令再检查账户头。两项复审通过。检查转义字段、嵌套数组、单项作用域、幂等与错误内容，不记录请求正文。三端沿用当前 JSON，无 UI 和客户端实现变化。CLI 未引入业务计算依赖。
- [x] 6. 2026-12-29 15:42 +08，HEAD 与比较基线 ed1956834。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli 通过，cargo test --workspace --locked --offline 245 通过、1 项投资忽略。scripts/verify/run-all.sh --pg 在 SQLite 与 PostgreSQL 18 共 26 组通过，legacy.py 各 258 条断言通过。另跑两库 cash-atomic.py、associations.py、cash-page.py 通过。Chromium 访问 http://127.0.0.1:29888/，390×844 首笔记账建户并修改金额，1440×1050 修改转账两端，1100×950 转账中断后冷启动，3 项通过。截图 command-web.4FumHI/results，编辑提交后按测试注入 503，使用原操作键查回原收据，控制台有 Wasm 弃用提示。rustfmt 检查变更文件、openspec validate --all --strict、git diff --check 通过。cargo clippy -p ft-server -p ft-contracts -p ft-cli --all-targets --locked --offline -- -D warnings 仍有投资相关 4 项既有警告。
- [x] 7. 更新两级功能地图与设计。命令参数、接口示例、术语、配置和存储不变，输入边界沿用产品编码规范，不新增通用规则。回退旧服务会重新允许有歧义的输入，需停止相关写入。未部署，迁移未归档。

## 分批导入的唯一性

- [x] 1–3. B 类。按 transaction-relations 复核实际出现次数。已拒绝或已有决定的流水不能再次参与原匹配，也不能从同日消费与双向原订单唯一性判断中消失。先以实际 CLI 分批导入复现误合并和误抵扣，再验证保留旧决定、同账户同币种作用域、不同金额及确认回放。沿用现有建议、命令和展示，不重算旧账或恢复投资。
- [x] 4. 先以 ft import preview、confirm 和 run 复现同日同额消费在拒绝后被误合并、不同金额的同号订单被误抵扣，以及已确认退款未参加反向检查。历史扫描把出现次数与可选资格分开，原订单在真实发生时间窗口双向判断。以流水 ID 区分不同记录，既有决定只计证据。预览和提交共同校验本批来源，暂存版本为 24。
- [x] 5. 独立 5a 发现同批更新已拒绝流水时会把旧流水从历史计数中排除。先复现该备注更新生效而新订单仍被误抵扣，再改为只排除本批实际匹配的流水，历史证据读取更新后的内容。5a 和 5b 复审通过。核实工作区、来源范围、剩余额度、已有决定、确认回放、暂存失效和双库 SQL。Web 和原生端均沿用服务端决定及原有展示，客户端代码无变化。
- [x] 6. 2026-12-29 15:27 +08，HEAD 与基线 eb603dcc6。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli 通过，cargo test --workspace --locked --offline 243 通过、1 项投资忽略。SQLite 和 PostgreSQL 18 的 scripts/verify/associations.py、cash-page.py 通过。SQLite 开发包已有 600 组抵扣时，另预览 60 行三次耗时 391 至 393 毫秒，历史首、中、末页同号订单均保留建议。Chromium 1440×1100 访问 http://127.0.0.1:29888/，CLI 拒绝建议后更新旧备注并导入同号订单，验证新退款需确认。浏览器打开银行流水改选第二笔消费并保存，CLI 显示六笔独立收支。截图 occ-web.K4jn3h，控制台有 Wasm 弃用提示，无网络错误。变更文件 rustfmt、openspec validate --all --strict、git diff --check 通过。cargo clippy -p ft-server --all-targets --locked --offline -- -D warnings 仍有投资相关 4 项警告。
- [x] 7. 对齐设计、基线与两级功能地图。已有主规格和用户选择均要求唯一证据，未增加术语、跨模块规则、配置或 CLI 参数，无需调整 README 和命令示例。旧账不重算，切换版本后重新预览。回退旧服务会重新引入误合并风险，需暂停相关导入。未部署，整体变更未归档。

## 同笔支付的一对多备选

- [x] 1–3. B 类。按 transaction-relations 的合法候选和多方案要求，检查同一账户同日等额消费在银行或平台只有一笔时的备选。以实际导入、反向导入、改选、重试和拒绝验证。沿用单条建议的选择契约，不处理多对多分组和联合备选，不改投资及多项付款界面。
- [x] 4. 先用 ft 导入一条银行消费和两条平台消费，复现详情没有备选。保存有效备选和固定端，入账时重新校验。反向导入后拒绝整组原返回 409，已改为结束全部有效备选。确认仍需明确选择。CLI 在导入时明确决定只处理预览所列的原推荐。
- [x] 5. 独立 5a 发现直接添加第二个候选会留下原建议。失败测试复现普通请求返回 200。按关联 ID 保护已配对建议的每个有效组合，搜索和试算双向拦截，仅释放当前选择。未配对的多项付款仍可搜索。独立 5a、5b 复审通过，覆盖财务边界、CLI 明确接受与忽略、候选版本、工作区和重放。继续使用既有候选表、详情契约和三端组件，无客户端代码变更。
- [x] 6. 2026-12-29 15:11 +08，HEAD 与比较基线 3ee1171f5。隔离副本排除其他在途改动。cargo build --offline --locked -p ft-cli -p ft-server 通过，cargo test --workspace --locked --offline 243 通过、1 项投资忽略。SQLite、PostgreSQL 18 都通过 scripts/verify/associations.py 和 cash-page.py。Chromium 1440×1100 访问 http://127.0.0.1:29888/，注册后通过 CLI 同批导入三笔 28 元消费，从银行侧选择第二笔微信消费、预览并确认，CLI 剩两笔各 28 元。截图 alt-web.k4l28s，网络无异常，控制台有 Wasm 弃用提示。rustfmt 检查变更文件、openspec validate --all --strict 和 git diff --check 通过。cargo clippy -p ft-server --all-targets --locked --offline -- -D warnings 仍有 4 项投资代码警告。
- [x] 7. 已更新设计、两级功能地图和基线。选择和拒绝沿用已有业务规则，无新术语、CLI 参数或通用规范，README 与配置无需改动。回退服务后须重建未提交预览。已入账建议保留，旧服务不能完整保护额外备选。两侧都有多笔时的整套改选未覆盖，整体迁移未归档。

## 从同笔支付的任一端查看建议

- [x] 1–3. C 类。平台和银行的消费同属一笔支付时，两端都可查看单条建议。试算从当前流水开始，原建议按存储顺序校验，需先用实际 CLI 导入检查两侧的接受资格、预览净额、保存、解除和拒绝。保持转账与退款的方向校验、多项付款展示和投资范围不变。
- [x] 4. 实际导入先复现银行端只能拒绝，平台端可接受。对已有单条建议按原关联顺序试算，保留当前详情的版本校验和手动关联顺序。
- [x] 5. 独立 5a 和 5b 复核通过。检查两侧入口、原关系顺序、回放和失效保护。沿用详情契约和组件，无新增 UI 或阻断项。
- [x] 6. 2026-12-29 14:59 +08，HEAD 与比较基线 7c3e27782。隔离副本运行 cargo test --workspace --locked --offline，243 通过、1 项投资忽略。SQLite 和 PostgreSQL 18 的 scripts/verify/associations.py 通过，覆盖双向入口、净额、重试、解除和拒绝。Chromium 1440×1100 访问 http://127.0.0.1:29888/，注册后用 ft 导入两条 28 元消费，从银行侧预览并确认，CLI 只列一笔支出 28 元。截图 dfr-web.IMEh1j，网络无异常，控制台有 Wasm 弃用提示。无客户端代码变动。rustfmt、openspec validate --all --strict 和 git diff --check 通过。cargo clippy -p ft-server --all-targets --locked --offline -- -D warnings 仍受投资相关 4 处既有警告影响。
- [x] 7. 更新两级功能地图。现有同笔支付规则已覆盖，命令、接口、词表、部署和通用规范无需修改。可独立回退本次试算调整，无存储迁移。整体迁移未归档。

## 账户列表与单项读取

- [x] 1–3. C 类。未指定 view 时，服务端按列试读不同类型、吞掉币种解析错误，可能把存储异常显示成账户没有币种。按现有账户合同保留正常响应、排序、数量上限、启用筛选和工作区边界。先用双库支持的无效币种结构复现，再让账户模块直接读取有类型的字段。投资行为、数据库结构及三端交互不变。
- [x] 4. 先复现币种是对象时仍返回 200 和错误结构。移除账户查询对通用行转 JSON 及逐列猜测类型的依赖，账户模块使用参数化查询和同一组类型读取列表与单项，结束前复查会话及工作区。无效结构返回 storage_decode_failed。
- [x] 5. 独立 5a 工程和安全、5b 契约复核通过。补测空币种、启用筛选及恢复正常值。SQLite EXPLAIN QUERY PLAN 确认按单项主键查找，避免可空条件扫描工作区。列表保留排序与原数量限制。无客户端界面或写入行为变化。
- [x] 6. 2026-12-29 14:48 +08，HEAD 和基线 b2915c701 加本步，隔离副本排除未提交投资和多项付款界面。cargo build --offline --locked -p ft-cli -p ft-server、cargo test --workspace --offline --locked（243 通过，投资专库 1 忽略），SQLite 和 PostgreSQL 18 专用 online_test 的 scripts/verify/legacy.py（各 234 项）、cash-page.py（含 PDF、账户 CLI、PostgreSQL 撤销权限）通过。account.rs 与 main.rs 的 rustfmt、gen-identity.py 和 gen-routes.py --check、OpenSpec 严格校验与 git diff --check 通过。legacy.rs 仅删除账户读取并修正模块说明，现存投资格式偏差与全目标严格 Clippy 的投资 4 项不在本步处理。
- [x] 7. 更新账户与总览功能地图及读取设计。现有接口不新增参数、术语、配置或通用规则，无需改动 CLI 示例及 README。回退替换服务即可，不迁移数据。不涉及发布与投资开发。

## 认证和操作键请求头唯一性

- [x] 1–3. C 类。认证与财务写入只取第一个请求头，重复值可能让请求归属和收据查询产生歧义。按既有会话、工作区隔离及单一操作键合同，用真实 HTTP 分别发出同值和异值的重复请求头，检查返回、账户、账本版本和收据。保留单值格式、查询编码、CLI 和三端请求方式，不扩展投资。
- [x] 4. HTTP 复现重复 Authorization 或 Idempotency-Key 的同值和异值请求都创建账户并写入收据。统一读取单值请求头，重复时分别沿用 401 和 400。工作区头原本已拒绝重复，仍返回 403。
- [x] 5. 5a 独立安全、工程和范围复核，5b 契约复核通过。检查混合大小写、凭据不回显、账户与版本不变、两个操作键都查不到收据，以及单值正常写入和重放。无 UI 调整。只约束服务端收到的独立字段，保持合法单值的字符与编码规则。
- [x] 6. 2026-12-29 14:40 +08，HEAD 和基线 8887b65c0 加本步，隔离副本排除在途投资与多项付款展示。cargo build --offline --locked -p ft-cli -p ft-server、cargo test --locked --offline --workspace（243 通过，投资专库 1 忽略）。SQLite、PostgreSQL 18 专用 online_test 分别运行 scripts/verify/legacy.py（各 234 项）、workspace-matrix.py 和 category-cli.py 通过。变更文件 rustfmt、gen-identity.py 和 gen-routes.py --check、OpenSpec 严格校验、git diff --check 通过。严格 Clippy 仍有投资范围原有 4 项告警。
- [x] 7. 已更新认证及总览功能地图和在途规格。无新命令、配置、术语、表结构或通用规则。回退可整体替换服务。未部署，生产代理对同名字段的处理留作上线前验证。

## 分批补齐未决定的退款建议

- [x] 1–3. B 类。前批待确认的退款已占用额度，但跨渠道匹配只读取已确认关系。按完整建议规则，补齐对侧后验证同卡、商户或凭证、金额和唯一性。仅将仍有效的独立规则建议加入整组，不代替用户接受或修改既有决定。CLI 先验证银行和平台两种顺序，再检查原消费已合并时的退款额度和旧建议。保持当前 UI、公共协议、原收据及投资范围不变。
- [x] 4. 先复现两条旧建议未成组。查询待确认的独立退款，保留原编号，收齐全部有效抵扣并校验后再入组。旧决定保持不变，旧建议不参与本批自动确认。已合并消费只预留一次额度。暂存格式 22，未提交的预览需重新生成。
- [x] 5. 独立 5a 工程及财务复核和 5b 契约复核通过。修复候选失效和修订号无法继续写入时仍被分组的问题。检查原建议编号、两端修订、旧分组、拒绝、失败回滚、本批全部接受时的净额与按收据查询的待确认数。Web、Android、iOS 沿用原有详情和整组决定，无界面、公共字段或命令改动。
- [x] 6. 2026-12-29 14:36 +08，HEAD 和比较基线 47581ffd1，加本步账单实现，隔离副本排除暂停的投资及多项付款界面。cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --offline --locked（243 通过，投资专库 1 忽略）、SQLite 和 PostgreSQL 18 专用 online_test 上的 scripts/verify/associations.py、cash-page.py（含 PDF）通过。变更文件 rustfmt、gen-identity.py 和 gen-routes.py --check、OpenSpec 严格校验与 git diff --check 通过。ft-server 严格 Clippy 仍限原有投资 4 项。
- [x] 6. 临时 HOME 下 Chromium 1440×1100 访问 http://127.0.0.1:29888/ 注册建账。CLI 分批导入银行和微信各三条流水，浏览器滚动详情、整组预览并确认，净支出 50 元。第七版解压后反序再测，重启后 CLI 复查一致。截图 dfr-web.LpX6GZ、dfr-web.13Edzp。无网络错误，控制台有 Wasm 弃用提示。
- [x] 7. 已同步基线、功能地图、CLI 指引和在途规格。沿用已有业务决定和术语，无需增加通用规范、配置和 README 入口。未改表结构，回退需替换服务并重建预览，已提交的账目和决定保留。未部署。

## 导入后整组处理跨渠道退款

- [x] 1–3. B 类。消费还未合并，两边退款都能明确对应，但任一端选了稍后处理时，导入只保存了单侧建议。按交易关联主规格为完整方案保留一组建议。先验证同批与分批的实际 CLI 预览、已有决定、详情接受、拒绝、解除及重放。保持来源校验、单笔操作、已有收据、三端交互和投资范围不变。
- [x] 4. 实际 CLI 先复现只能找到单条建议。完整方案尚未全部接受时复用现有整组建议，仅纳入尚未决定的抵扣和同笔支付。明确拒绝一侧时不生成整组建议。保留已有的独立抵扣。
- [x] 5. 独立 5a 工程及财务复核、5b 契约复核通过。补测拒绝和延期混用时只有一个独立建议、同批及分批的待确认收支笔数和处理后清零。Web、Android、iOS 共用原有固定成员建议，未新增界面或协议。前一批仍待确认的建议见[分批导入](#分批补齐未决定的退款建议)。
- [x] 6. 2026-12-29 14:23 +08，HEAD 与比较基线 3afb7aa74 加本次账单改动，隔离副本排除暂停的投资及多项付款界面。cargo build --offline --locked -p ft-server -p ft-cli、cargo test --workspace --offline --locked（243 通过，投资专库 1 忽略），SQLite 和 PostgreSQL 18 专用 online_test 的 scripts/verify/associations.py、cash-page.py（含 PDF）通过。覆盖先后导入、部分与全部延期、接受、拒绝、解除、失败回滚及收据重放。变更 Rust 文件 rustfmt、gen-identity.py 与 gen-routes.py --check 通过。ft-server 全目标严格 Clippy 仍有投资代码 4 项既有告警。
- [x] 6. 解压第六版本机试用包，临时 HOME 启动。Chromium 1440×1100 在 http://127.0.0.1:29888/ 注册、建账，随包 CLI 导入两份账单，浏览器从退款详情查看六条流水、预览和确认。CLI 确认只剩一笔净支出 50 元，重启后复查一致。截图 dfr-web.4Uyhgy。无网络错误，控制台有 Wasm 弃用提示。包与解压目录一致。暂存副本运行 python3 -B compose/rust/scripts/gate/test_statement_diff.py 15 项、openspec validate --all --strict 43 项、29 个文档链接与锚点、git diff --check 及暂存检查通过。
- [x] 7. 同步导入与收支功能地图、总览、基线、CLI 说明与 delta。用户确认部分退款、同笔消费和双渠道全额退款三处展示。沿用现有术语与业务规则，无需新增通用规范、README 配置或数据库迁移。回退需整体替换服务与客户端，重新生成预览。已入账决定和收据保留。未部署，真桶联调留在上线前。

## 已合并消费收到双渠道退款

- [x] 1–3. B 类。依据交易关联主规格，已确认的同笔消费只能使用一份退款额度。若两个渠道后来分别提供同一笔退款，应先验证各自原订单及两份退款证据，再按一笔实际退款计算。先跑实际 CLI，覆盖双侧一起到达、先后到达、超过半额、全额、凭证矛盾、推迟决定、重放和解除。保留消费关联，不从金额单独认定重复，不改变原订单门槛、投资范围或三端交互。
- [x] 4. CLI 复现 100 元消费重复扣除两份 30 元退款后只剩 40 元。按已合并消费识别对应退款，预览和剩余额度按同笔退款折叠，确认事务复验。已确认的消费不入新组。尚未决定的抵扣和退款之间的同笔支付作为联合建议交给详情，按完整关系组解除。暂存版本 21。
- [x] 5. 5a 工程和 5b 契约独立复审核查来源、历史占用、投影、决定、收据、撤销和两端调用。修复已抵扣后无法继续退款、历史对侧有多笔同额退款却任选一笔合并的问题。先复现后补双向回归，重审通过。Web、Android 和 iOS 使用既有联合建议及解除入口，交互和展示结构不变。
- [x] 6. 2026-12-29 14:11 +08，HEAD 与基线 3afb7aa74，隔离副本包含在途账单，排除暂停的投资改动。cargo build --offline --locked -p ft-server -p ft-cli 通过，cargo test --workspace --offline --locked 243 项通过，忽略 1 项投资专库。SQLite、显式 PostgreSQL 18 online_test 分别通过 scripts/verify/associations.py（含 12 组消费已合并的 CLI 验证）和 cash-page.py。变更文件 rustfmt、身份与路由生成检查、OpenSpec 严格校验 43 项、git diff --check 通过。严格 clippy 仍有投资代码原有 4 项。
- [x] 6. 第五版本机解压启动，Chromium 1440×1100 在 http://127.0.0.1:29888/ 注册、建账、导入、查看退款建议和确认结果，证据 release5.rySfu7/test.YSVEw2。字体加载成功，无请求或控制台错误，Wasm 有弃用警告。重启登录后运行随包 ft，分三批得到净支出 50 元，再导入银行与微信各记一笔的 40 元退款，确认、重放和列表验证只余 10 元。SQLite 检查 16 条流水和 17 条关联，含 6 条已确认同笔支付。本机压缩包与解压目录一致。
- [x] 7. 同步导入和收支地图、总览、CLI 说明、现状及在途规格。仅落实已有退款和唯一证据规则，未引入新术语或通用决策。随用户确认的关联预览一起交付。没有新配置和表结构。回退时服务与客户端一起替换，未提交的预览重新生成，保留已有决定和收据。

## 银行与平台记录同一订单的多笔退款

- [x] 1–3. 沿用已确认的同卡、唯一候选、商户或凭证证据和退款逐笔决定。按主规格修正同一消费的多笔退款无法共同折叠的问题。B 类，涉及导入规划、暂存和事务，复用收据、投影和移除能力。先用真实 CLI 验证两边顺序相反、金额不同的退款，再覆盖分批、同额歧义、部分接受、失败回滚及整组解除。Web、Android、iOS 仍逐项展示未接受的建议，不改交互。保留既有决定，不扩展投资或自动接受规则。
- [x] 4. 在实际 CLI 复现六条流水没有跨渠道关联。按消费收齐既有和新增的抵扣，再逐项验证日期、金额和证据。部分退款只给建议。按完整图计算净额，付款和全部退款的同笔支付关系同组写入、同组解除。新暂存版本 20，旧预览重新生成。
- [x] 5. 独立 5a 和 5b 工程与契约复审通过。修复仅补退款时未读取对侧历史消费、无法合并旧抵扣及本次补齐项、首项按金额排序造成分页漏报三处问题。每项均先用实际 CLI 复现，确认金额和引用、收据、失败回滚及解除后的原抵扣。无新增 UI，沿用已演示的三端建议。消费已合并后新增的退款见[后续抵扣](#已合并消费收到双渠道退款)。消费尚未合并时见[整组处理](#导入后整组处理跨渠道退款)。
- [x] 6. 2026-12-29 13:58 +08，HEAD 与基线 3afb7aa74，叠加在途账单实现，隔离副本排除暂停的投资改动。cargo build --offline --locked -p ft-server -p ft-cli 和 cargo test --workspace --offline --locked 通过，243 项通过，投资专库 1 项忽略。SQLite、PostgreSQL 18 显式 online_test 分别运行 scripts/verify 下 associations.py、cash-page.py、legacy.py（各 213 项）、category-cli.py 通过。覆盖同批、两种先后顺序、分三批、金额相同无法确认、金额不符、只接受部分、按一条翻页、事务失败、重放和整组解除。变更 Rust 文件 rustfmt、gen-identity.py 与 gen-routes.py --check、OpenSpec 严格校验 43 项、链接与 git diff --check 通过。ft-server 全目标严格 clippy 仍报投资代码原有 4 项。
- [x] 6. 本机第四版解压并用临时 HOME 启动。Chromium 1440×1100 在 http://127.0.0.1:29888/ 注册、建账、预览两条退款建议、分别入账并核实收据。字体 200，无请求或控制台错误，有 Wasm 弃用警告。证据 release4.ywtLI1/test.U02YQr。重启并登录，随包 ft 分三批补齐六条流水，预览和实际净支出均为 50，重放取原收据。SQLite 测试账本共 14 条流水和 14 条关联，含 5 条已确认同笔支付。包内容与本机副本比对一致，未部署。
- [x] 7. CLI 指引、功能地图、现状和在途规格已同步。无新增入口、部署配置、术语或通用规则。与已演示的关联预览共用关系合同和暂存，随已确认的展示一起交付。回退时整体替换服务与客户端，重新预览，已入账流水和已确认的关联不重算。

## 普通账户写入拒绝重复字段

- [x] 1–3. C 类。创建、修改和删除先解码成 JSON 值时，同名字段只保留最后一个。重复的币种、修订号或修改项可能绕过无效值和并发检查。先验证 HTTP 拒绝、账户与版本不变、没有收据，再用原文校验现有合同，复验正常重放。保持 CLI、三端、投资功能和数据结构不变。
- [x] 4. 新回归先出现 10 项失败，应拒绝的请求让账本版本由 14 变为 16。创建、修改和删除改从 JSON 原文读取具名字段，修改保留显式空值检查。合法请求的摘要和重放规则不变。
- [x] 5. 独立工程与契约复核通过。检查普通与投资账户分派、空值、位置数组、重复字段、校验时机、收据和最终差异。无阻断，三端无界面变动。
- [x] 6. 2026-12-29 13:40 +08，HEAD 与基线 78b2be715，隔离验证本步。cargo build 和 cargo test --offline --locked -p ft-server -p ft-cli 通过，43 个测试通过。SQLite 和 PostgreSQL 18 专用 online_test 各通过 scripts/verify/legacy.py 的 213 项断言及 category-cli.py。gen-identity.py、gen-routes.py 的 --check、OpenSpec 严格校验 43 项和 git diff --check 通过。ft-server 的 clippy --all-targets -- -D warnings 仍报投资模块原有 4 项，恢复投资开发时处理。
- [x] 7. 无新增命令、页面、配置或术语，现有说明和功能地图仍适用。重复字段沿用既有输入要求，无新通用规则。可独立回退服务端代码，无数据迁移。本步未纳入本机第三版试用包。

## 工行借记卡脱敏表格

- [x] 1–3. C 类。生成器遗漏文件卡号，只有固定文件名和目录触发测试脚本修补。用新目录复现，生成时统一写入虚构卡号，门禁直接使用表格。保留缺卡号拒绝用例，检查交易区不变及脚本能在任意目录运行。不改解析规则、接口或客户端。
- [x] 4. 新目录用 run_real_slice.py 复现 import_source_account_invalid，表头测试先失败。生成器写入测试卡号，移除按目录和文件名改写工作簿的分支，独立构造缺卡号表格验证拒绝。
- [x] 5. 独立 5a 检查生成器、负例、门禁和文档，无阻断。测试数据和脚本调整，不触发业务契约或 UI 专项。
- [x] 6. 2026-12-29 13:31 CST，比较基线与 HEAD 5e1bef34a。在独立副本 cargo build --offline --locked -p ft-server -p ft-cli，通过 python3 -B scripts/gate/test_statement_diff.py（13 项）、make-fixtures-real.py 临时目录再生成和 audit-corpus.py 隐私自检。两份交易区各 18 行逐格一致，expected.json 不变。run_real_slice.py 在 SQLite 和 PostgreSQL 18 独立测试库均导入 377 笔，38 项断言全部通过，已显式设置 FT_TEST_POSTGRES_URL。在途账单副本另跑 15 项及同一双库切片通过。
- [x] 7. 更新脚本说明。无行为、入口、术语或通用规范变化，产品文档不需修改。回退时生成器、两份表格和验收脚本一起恢复。

## 银行流水按有效交易编号去重

- [x] 1–3. C 类。银行用商户单号去重会漏掉同一订单的退款。按表头只取一列时，首列为空且另一列有交易编号，交易对方变化后重传会多记一笔。按来源身份主规格补回归。限定银行表格，不改变平台身份和字段合同。
- [x] 4. 先复现退款预览为空及改名重传新增一笔，再改为逐行读取首个有效交易编号。仅有商户单号时按原无编号流程处理，不引入历史数据兼容。
- [x] 5. 独立复核来源、金额、权限、事务、查询范围、复杂度和回归。修正按表头选列漏掉备用编号的问题，空白和占位符均已验证。5b 契约检查通过。未改客户端、接口和交互。
- [x] 6. 2026-12-22 15:57 CST，HEAD 与基线 5d65eb661 加本步，隔离构建。cargo build -p ft-server -p ft-cli --locked --offline、cargo test -p ft-import --locked --offline 73 项、ft-import 全目标严格 clippy 通过。SQLite 和 PostgreSQL 18 专用临时库运行 scripts/verify/associations.py，实际 CLI 确认退款保留、改名重传与原件重传无新增。变更文件 rustfmt、OpenSpec 严格校验和 diff 检查通过。
- [x] 7. 同步主规格、在途导入规格及功能地图。仅落实可靠流水身份约束，无新增通用规则。无表结构与配置改动，回退服务须重新预览，保留已写入数据。

## 全额抵扣预览按收支展示

- [x] 1–3. 思考、计划与拆分。B 类。按收支账本主规格修复已抵扣预览仍分两项的问题，保持双方金额、收据、CLI 和写入不变。先用跨月退款和原路退回复现，再检查分页、计数、跨批和待确认两种显示。
- [x] 4. 构建。先复现跨月预览显示两项、合并后无法编辑第二条和单侧编辑后原文备注缺失。服务端复用收支投影，在分月与分页前合并。来源和预计展示分开，明细与收据仍按流水取值。
- [x] 5. 独立工程和产品复核、5b 契约及 UI 复用复核。修正原文引用编辑后备注、客户端构造缺字段和待确认项可接受净额的问题，复审通过。Hallmark 实图复核无阻断，无新组件或文案。
- [x] 6. 2026-12-22 15:20 CST，HEAD 和基线 a557d3e6f 加暂存，隔离副本。cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline 242 通过，投资专库 1 忽略。gen-identity.py --check、变更文件 rustfmt、OpenSpec --all --strict、diff 检查通过，clippy 仍限暂停投资的四处。SQLite 和 PostgreSQL 18 临时专库 scripts/verify/{associations,cash-page}.py 通过。三端共用请求、金额和原文，Gradle :shared:compileKotlinJs、:shared:compileKotlinWasmJs、:webApp:wasmJsBrowserDistribution、非投资 Android Host 909、三个业务模块 JVM 56、:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 872 通过，沿用本地 SQLCipher 互操作和 18.3 模拟器运行时，无设备交互。Chromium 1440×1100，http://127.0.0.1:29888 登录、选文件及账户、查看详情和原文、提交。net-browser.HI20B6 一项 0 CNY、两条原文、零待办，normal-browser.Av1aVm 普通建议两笔待确认。仅 Wasm 访问弃用提示。
- [x] 7. 用户确认列表及原文展示。已同步总览和模块地图，主规格与客户端 delta 已有该要求，不改 CLI、配置及通用规范。服务与客户端一起回退，重新生成预览，已入账流水不变。

## 消费原订单和微信原路退回

- [x] 1. 思考。B 类。沿用单笔精确等额关系的合并、复验及原子提交，调整默认决定和三端读取。原先强订单只给建议，微信转账退回完全未匹配，Compose 仅接受待确认详情。跨渠道同笔支付单独处理。
- [x] 2. 计划。用户选择原订单唯一且来源、金额和关系都有效时自动抵扣，其余消费只建议。微信个人转账及红包退回需唯一的原交易编号，不允许按名称或金额猜测。保留普通转账的待确认行为和手填冲突保护。
- [x] 3. 拆分。先用实际 CLI 和共享读取测试复现，再做两端唯一性、跨月、来源、明确改选、回放及失效验证。保留现有预览、详情及结果页。
- [x] 4. 构建。复现原订单只给建议、原路退回未关联、跨昵称同号误抵扣及双新手填冲突漏检。匹配时先双向检查唯一性，再检查来源、时间、完整关系图和手填值。收据沿用实际决定。脱敏工具分别替换支付宝原单前缀和完整编号，临时生成、审计和清理映射。
- [x] 5. 审查。独立 5a 按产品和工程规范复核范围、金额、权限、事务、复杂度、回放、测试与敏感数据。阻断项为昵称误判唯一和计划内手填值漏检，均已补回归并重审通过。审计脚本缺失时停止生成。5b 契约与 UI 复用复核见[客户端](../2026-12-29-compose-online-client/tasks.md#已抵扣的导入关联)。净额合并展示单独验证。
- [x] 6. 验证。2026-12-22 15:05 CST，HEAD 和基线 4d0d1b044 加本步暂存，隔离副本。cargo build --locked --offline -p ft-server -p ft-cli，cargo test --workspace --locked --offline 242 通过，投资专用 1 忽略。SQLite、PostgreSQL 18 临时专库执行 scripts/verify/{associations,cash-page}.py（含 CLI、跨月、PDF、分页、重放、回滚），scripts/verify/run-all.sh --pg 共 26 组通过。14 份固定脱敏样本 7897 行，新增两组红包退回均已按原始列检查，167 组关联全部命中。test_statement_diff.py 12 通过，real-vs-desensitized.py 仓库外临时目录 1 20261214 --pg，两库各 1 轮、14 份本机只读账单与重新生成的样本两侧各 7897 行、168 组关联、15 张收据、版本 18，逐项一致，临时数据已清理。固定样本未保留支付宝原单前缀。OpenSpec --all --strict 43 通过，变更文件 rustfmt 和 diff 检查通过。全工作区 clippy -D warnings 仍有暂停的投资代码 4 处，见 cash/investment.rs、finance.rs、legacy.rs。
- [x] 7. 收尾。同步主规格、导入 delta、基线、功能地图、CLI 和测试说明。原订单唯一及微信原路退回为业务规则，无新增通用规则或部署配置。应用与服务一起回退并重新预览，不重写已保存决定。检查关联数和收据回放，不部署。

## 跨金额检查原订单唯一性

- [x] 1–3. C 类财务修复。按交易关联规格的唯一性与剩余额度要求，先用实际 CLI 复现同一商户单号有另一笔不同金额消费或退款时的误抵扣，再改订单索引。检查同批、跨批、不同账户、转账退回与性能。部分退款的建议另行验证。
- [x] 4. CLI 先复现同单多笔消费时仍有一条自动确认。按账户、币种和退回类型归集候选，双向按编号和时间检查唯一性，等额独立验证。同批和跨批都排除误抵扣。
- [x] 5. 独立 5a 复核财务风险、工程边界、索引、来源和时间窗口。修复独立提交不依赖的在途同笔支付扫描遗漏，并在相应步骤补回归。独立五文件差异无阻断。仅调整内部发现逻辑，无契约或 UI 变化，5b 不适用。
- [x] 6. 2026-12-22 16:44 CST，HEAD 与基线 68c2af010 加本步，在隔离副本执行 cargo build --locked --offline -p ft-server -p ft-cli、cargo test --offline --locked -p ft-server relation:: 三项，scripts/verify/associations.py 通过 SQLite 和 PostgreSQL 18 专用测试库。覆盖真实 CLI 确认、收支与重复关系、同号不同账户和退回边界。500 笔同商户同向约 238、313 ms。独立差异及含在途改动的双库回归均通过。变更文件 rustfmt、OpenSpec 与 git diff --check 通过。
- [x] 7. 沿用交易关联主规格的唯一性要求，功能地图、README、CLI、配置和词表无需改动，未新增通用规则。回退服务时重做未确认预览，不改既有账本。

## 已合并消费的后续退款

- [x] 1–3. B 类。交易关联主规格要求两端共用一次支出和全部订单证据。现有匹配跳过已有同笔支付的部分退款，消费任一端已有退款后，还可能丢失另一端的订单证据。先用 CLI 复现已有同笔支付后分批退款、待确认和超额，再按完整消费事件复用剩余额度。两端各有一组部分退款时，先用银行与平台的来源单号分别匹配，再验证两组都接受后只抵扣一次，检查反序到达、证据缺失、超额、回滚和重传。不改变转账、投资、客户端交互和线上数据。
- [x] 4. 真实 CLI 先复现银行先退漏建议、同一退款扣两次、双侧超额和新增退款仍合并历史组。服务端以消费事件共用额度，按已确认的退款镜像去重。各自只有一条退款且都接受时验证四条流水的净额。多笔退款按[逐笔唯一证据](#银行与平台记录同一订单的多笔退款)验证。
- [x] 5. 独立 5a 财务与工程审查、5b 契约复核。已修复镜像退款重复占额、双侧各用全额、银行首笔退款漏掉和混合批次抢占。复审无阻断。三端共享原待确认列表，明确接受为 CLI 现有操作，不新增客户端字段、UI 或交互。无数据库迁移。
- [x] 6. 2026-12-29 13:28 CST，HEAD 与基线 5e1bef34a 加前述在途账单改动及本步。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline（243 通过，投资专库 1 忽略）、scripts/verify/associations.py、cash-page.py 含 PDF、bash scripts/verify/run-all.sh --pg（26 组，含 7897 笔和 167 条关联）通过。SQLite、PostgreSQL 18 online_test 使用相同用例，显式设置 FT_TEST_POSTGRES_URL。严格 Clippy 仍有投资范围的 4 项。验证分批失败回滚、重传、重复确认、解除合并和超额。解压第三版本机包后在 Chromium 1440×1100 访问 http://127.0.0.1:29888/，注册、建账、预览并保存 3 笔，重启用 CLI 登录并连续导入三份合成账单。89 元消费与 13 元退款两边分别明确接受后净支出均为 76 元，后退 10 元显示 66 元。CLI 试算、提交与回放一致。无 HTTP 错误，仅 Wasm 弃用提示。
- [x] 7. 同步在途规格、现状边界、功能地图和 CLI 说明。词表、README 和配置不变。业务决定只适用于同笔支付，没有新通用规则。随已确认的账单展示一起交付。回退时服务与客户端一起替换，重建未确认预览，保留已确认决定。

## 同一订单的多笔部分退款

- [x] 1–3. B 类。消费与退款跨金额已能查原订单，但多笔部分退款没有候选，单值关联还会丢失多笔决定。按交易关联主规格补齐部分退款建议，统一 CLI 与在线详情多项合同。先写真实导入、部分接受、整组金额、历史占用、冲突及重放测试，再改规划和保存。同批和跨批均要验证部分退款不改变同日同额消费的唯一性。脱敏样本的独立预期按来源订单及实际退款金额计算，验证待确认状态和总额上限。跨渠道合并部分退款另行检查。
- [x] 4. 同订单多次退款逐笔建议。CLI 试算所有已接受项的净额，确认按实际退款金额写入。在线详情共用 relations 列表，已入账成员批量加载。未接受的建议不折叠。
- [x] 5. 5a 独立财务和工程复核。修复跨批待确认退款漏选、超额组错误回落到同商户、更新退款时重复占用额度、同日同额消费靠部分退款消除歧义的问题。脱敏样本预期按来源订单列独立计算，修复异名排序和超额回落，再审无阻断。5b 契约和 UI 复用检查通过，按引用批量加载成员，客户端一次索引。Hallmark 与独立设计复核无阻断，保留现有关联建议列表。
- [x] 6. 2026-12-29 13:10 CST，比较基线 7d02c69ee 加暂存树 66741c4a4 和本步账单文件。隔离副本排除暂停的投资和多项付款界面。HEAD 5e1bef34a 只改 Web 预加载，已重建分发包并重跑启动和导入。实测如下。
  - 先复现缺少 relations、跨批丢失建议、更新报错及同额误合并。cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline（243 通过，投资专库 1 忽略）、scripts/verify/associations.py 和 cash-page.py（含 PDF）、bash scripts/verify/run-all.sh --pg（26 组）通过。SQLite 与专用 PostgreSQL 18 online_test 显式设置 FT_TEST_POSTGRES_URL。严格 Clippy 尚余暂停投资范围的 4 处既有问题。
  - python3 -B scripts/gate/test_statement_diff.py 14 项通过。小切片 377 笔的 5 条关联中 2 条为同单部分退款，复算与预期一致。全量脱敏样本重算保持 167 条关联、183 个候选。python3 rust/scripts/gen-identity.py --check、openspec validate --all --strict（43 项）和 git diff --check 通过。
  - Gradle :client-operations:jvmTest 35 项、:shared:testAndroidHostTest 导入相关 86 项、:shared:compileKotlinIosArm64、:shared:iosSimulatorArm64Test 872 项和 :webApp:wasmJsBrowserDistribution 通过。原生设备交互不在本次范围。
  - Chromium 1440×1100 在 http://127.0.0.1:29778/ 注册、建账、导入、从退款和消费分别打开预览再确认。partial-browser.JVcrEI 和 partial-browser.Mg8gut 下的 selected.png、saved.png 展示支出 100 元和两笔退款 30、20 元分别入账，3 笔收支待确认关联。解压本机第二版，在 http://127.0.0.1:29888/ 复测，CLI 注册、重启登录、3 笔流水与 2 条建议保留，字体 200，无请求错误，控制台仅有 Wasm 弃用提示。
- [x] 7. 用户确认保留预览和待确认笔数。已同步 CLI 使用说明、功能地图和在途规格。沿用词表和现有命令，README 无需改动。回退须一起恢复客户端、服务端与暂存版本并重新预览。本轮规则仅适用于账单退款，不增加通用规则。跨渠道合并范围见[后续退款](#已合并消费的后续退款)。上线前保留 R2 真桶联调。

## 跨渠道的两组全额退款

- [x] 1–3. B 类。按交易关联主规格修复导入仅能处理单对关系的缺口。分别从银行、平台开始，覆盖同批、分批、待确认、手填冲突、金额和证据不足、重复导入、整组回滚。复用已有关系图、合并与收据，不新增表。
- [x] 4. 实际 CLI 先复现两组全退未合并、原消费后到漏判及同笔支付重复占用。Rust 在预览和写入时检查两组决定、证据和最终净额，事务内同时建立两条同笔支付关系，收据记录实际决定。已合并的消费仍可抵扣退款。
- [x] 5. 独立 5a 复核财务、权限、扫描、事务、工程边界及失败回放。已排除被占用端点，修正反序漏判，复审无阻断。5b 契约和客户端复核见[合并详情](../2026-12-29-compose-online-client/tasks.md#合并已入账的全额退款)。无新增表或外部写入。
- [x] 6. 2026-12-22 16:33 CST，HEAD 与比较基线 68c2af010 加两步工作树差异，在隔离副本验证，排除暂停中的投资及多付款项修改。cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline 243 通过，忽略的投资专库测试在 PostgreSQL 单独通过。scripts/verify/run-all.sh --pg 26 组通过。SQLite 与 PostgreSQL 18 临时专库的 associations.py 和 cash-page.py 验证先后及同批导入、手填冲突、第二条同笔支付写入中断、原计划重试、整组移除保留两组退款、净额与回放。500 笔同商户同向约 234 和 458 ms。scripts/gate/real-vs-desensitized.py 本机只读对比 14 份账单，种子 20261214。两库真实和脱敏结果各 7897 行、168 条关联、15 份收据、版本 18，无差异，临时数据已清理。变更文件 rustfmt、git diff --check 和 openspec validate --all --strict 43 项通过。严格 clippy 仍有暂停投资的四处问题。
- [x] 7. 主规格、导入 delta、基线、功能地图和 CLI 说明已同步。README 无新增命令或配置，沿用词表的同笔支付和关联流水。规则仅适用于本业务。部分退款合并范围见[后续退款](#已合并消费的后续退款)。回退时同步替换服务与客户端，重新生成预览，保留已确认的关系。用户确认保留两渠道的合并展示。

## 同笔支付确认后收到退款

- [x] 1–3. B 类。已确认的同笔支付两端都被独立流水过滤条件排除。按主规格，后到退款必须读取已确认消费的双方证据。先用 CLI 验证编号对应的退款、仅银行商户匹配的建议、多次退款竞争和已抵扣后的防重，再查两库汇总。暂不生成需要同时新增多条关系的联合方案。
- [x] 4. 真实 CLI 先复现原订单退款未抵扣及银行商户单号未给建议。Rust 按组共享额度，原订单优先。银行凭证限同渠道和同本方账号的建议。回归覆盖不同商户、已抵扣后重复退回、同批跨两端争用和 0 元筛选。
- [x] 5. 独立 5a 工程、范围和 5b 契约复核通过。已修正缺银行订单证据及每笔查询扫描工作区关系的问题。SQLite EXPLAIN QUERY PLAN 确认命中 ix_cash_relation_primary、ix_cash_relation_secondary。复用事务和完整投影校验。没有新增界面或字段。
- [x] 6. 2026-12-22 16:00 CST，HEAD 68c2af010 与同笔支付预览一起验证，比较基线 5d65eb661。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline 243 通过，投资专库 1 忽略。SQLite 和 PostgreSQL 18 专用测试库 scripts/verify/run-all.sh --pg 26 组、cash-page.py 和 associations.py 通过。单独提交银行编号调整后重建并重跑双库关联，500 笔同商户同向约 223、391 ms。16:01 CST，scripts/gate/real-vs-desensitized.py 在本机两库以种子 20261214 各对比一轮 14 份原始与脱敏账单。两侧均为 7897 行、168 条关联、15 份收据，账本版本 18。汇总及逐项对比无差异，临时库、账单副本和映射已清理。变更文件 rustfmt、diff 和 OpenSpec 严格校验通过。全仓严格 clippy 仍有投资代码四处。Chromium 同笔支付导入重跑，mirror-browser.C9Q8cO 四张截图与首次演示一致。
- [x] 7. 已同步功能地图和基线。共同消费只抵扣一次为现有业务要求，不新增通用规范。回退服务保留原关系。需要同时新增多条关系的整组导入仍未完成。

## 同笔支付在平台与银行重复出现

- [x] 1. 思考。2026-12-22 14:33 CST，HEAD 和基线 0968bba93。SQLite 与 PostgreSQL 18 专用临时库分别按两种顺序运行 ft import run，再用 ft cash summary --timezone Asia/Shanghai --json 查询。同一张卡的微信和建行账单各有茶馆 28 元消费，时间相同。第一份导入后支出 28 元，第二份导入后支出 56 元。两笔均为正式，未生成同笔支付关联。现有 associations.py 的 seed_joint 直接构造建议，只能验证其后的操作。
- [x] 2. 计划。用户确定同卡、同日、同币种、等额、双方唯一时还需商户相同或有相同支付凭证才自动合并，两端保留原始流水。没有充分证据时只给建议。B 类，先覆盖独立的银行与平台消费，不改已确认关系。
- [x] 3. 拆分。先用实际 CLI 复现两种顺序和同批预览，验证手填冲突、证据不足、账户和日期边界、确认、重新导入、收据和汇总。已有关联的消费和退款须按最终关系图检查，单独验证。
- [x] 4. 构建。先复现两批导入后支出翻倍、预览无法读取同笔支付、矛盾的凭证列仍然自动合并。Rust 按同卡证据和唯一性生成并重算关联。三端读取同一结果，校验金额、账户与币种。CLI 仍按原始流水列出关联。
- [x] 5. 独立产品和工程复核覆盖范围、数据、事务、权限、复杂度及回放。修正仅凭内部账户判同卡、平台及银行重名凭证列冲突被忽略、客户端接受错误净额的问题，复审通过。5b 契约和 UI 复用通过，Hallmark 实图与设计复核无阻断。结果按流水计数，原有“新增收支记录”容易理解为两笔支出，建议单独评估结果文案。
- [x] 6. 2026-12-22 15:41 CST，HEAD 与基线 5d65eb661 加本步暂存，隔离副本。cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline 243 通过，投资专库 1 忽略。scripts/verify/run-all.sh --pg 共 26 组通过，SQLite、PostgreSQL 18 专用临时库 associations.py、cash-page.py 通过，500 笔同商户同向约 231、307 ms。变更文件 rustfmt 与 diff 检查通过。全仓严格 clippy 仍限暂停投资的四处。Gradle :shared:compileKotlinJs、:shared:compileKotlinWasmJs、:webApp:wasmJsBrowserDistribution、非投资 Android Host 909、三模块 JVM 56、:shared:compileKotlinIosArm64 和 :shared:iosSimulatorArm64Test 872 通过，沿用本地 SQLCipher 互操作和 18.3 运行时，无设备交互。Chromium 1440×1100 在 http://127.0.0.1:29888 登录、上传微信和建行、选同一账户、打开详情、展开原文、提交。mirror-browser.Wnf8vo 和 y6zNBF 的 list、selected、second、saved 一致，支出只计 28 元，原文两条，无待确认关联。仅 Wasm 访问弃用提示。
- [x] 7. 已同步主规格、导入 delta、功能地图、CLI 和当前限制。同卡及商户或凭证条件限此业务，不新增通用规范。服务与客户端一起回退并重新预览，保留已确认关系。用户确认保留只计一次的展示。

## 支付平台退款优先使用原订单

- [x] 1. 思考。B 类。收支关联主规格要求订单证据优先。同商户、同额有多笔消费时，导入按时间选出的最近消费可能与退款单的原订单不符。
- [x] 2. 计划。仅调整已有单笔等额退款建议的优先级。来源范围与交易去重分开。保留账户、币种、交易类型、时间和金额检查，保持分别入账和手动确认。多次部分退款、多套联合方案及转账退回不在本步。
- [x] 3. 拆分。用 CLI 验证同额竞争、同批和跨批、来源分离及占位值，再检查预览与保存、两种存储和大量同商户消费。
- [x] 4. 构建。CLI 先复现微信跨批退款指向更晚的另一单。按来源、平台和订单正反向查找唯一对应，原账单更新保留来源范围。预览和确认共用发现逻辑，不改变已保存的决定。
- [x] 5. 审查。独立 5a 发现支付宝多分隔符可放大内存，改为索引实际消费编号，每个保留两个位置。5b 契约审查发现支付宝未知来源可跨文件匹配，双文件复现后关闭该优先级。补双向歧义和 1,000 笔各含 500 个分隔符测试。两项复审通过。无新公开字段或 UI 改动。
- [x] 6. 验证。2026-12-22 14:29 CST，HEAD 和基线 26191af66 加暂存文件，隔离副本排除其他在途改动。cargo build --locked --offline、cargo test --workspace --locked --offline 242 项及显式 PostgreSQL 测试 1 项通过。专用 PostgreSQL 18 和 SQLite 运行 scripts/verify/run-all.sh --pg 26 组 1390 条断言、associations.py 和 FT_TEST_PDF=1 的 cash-page.py 通过。包含 CLI 同批跨批、空值、异源、普通前缀、两种分隔符和多候选。500 笔同商户消费各耗时约 303 和 305 毫秒。双库 FT_PAGE_FIXTURES 的 Android 主机 908 项通过。改动文件 rustfmt、OpenSpec 严格校验 43 项及 git diff --check 通过。严格 Clippy 仍有 4 个已知投资问题，见 Rust 账单代码与静态检查。
- [x] 7. 收尾。更新总览和收支功能地图。本步只影响 Rust 建议优先级，三端仍读取同一结果，无交互、接口、配置和用语变化，不重复页面演示和设备检查。沿用原订单优先的业务规格，无新通用规则。回退时重新预览，不重算已保存关系。自动抵扣见[消费原订单和微信原路退回](#消费原订单和微信原路退回)。

## Rust 部署探测与同版本备份

- [x] 1. 思考。B 类。CI 和局域网代理依赖兼容路径 /health，启动规格使用 /healthz 和 /readyz。部署文档还要求恢复后运行仅适用于旧增量日志表的脚本，Rust 空库没有这些表。
- [x] 2. 计划。按既定的无兼容要求移除后端别名，同步 CI、本地 Nginx、入口清单和部署说明。Web 预览工具独立检查自己的静态站，不改变其行为。只验证同版本合成备份，不迁移历史库，不操作真实账本、生产实例或第三方。
- [x] 3. 拆分。先验证旧别名仍成功，复现旧 SQL 在 Rust 测试库失败，再检查正式探测、代理和备份恢复。
- [x] 4. 构建。旧服务对 /health 返回成功，Rust 库恢复后执行旧 SQL 缺少 alembic_version，Nginx 去掉别名后还会返回首页 200。改用正式探测路径，删除旧 SQL，代理明确拒绝未公开的探测。
- [x] 5. 审查。独立 5a 工程、安全和 5b 契约复核通过。保留独立 Web 预览进程的自检，隔离恢复后检查会话与成员权限再开放入口。无用户界面改动。
- [x] 6. 验证。2026-12-22 13:52 CST，HEAD 和基线 3be4cda9b。cargo build 和 cargo test --locked --offline -p ft-server 29 项、web-origins.py、gen-routes.py --check、gen-entrypoints.py --check（111 个 HTTP、53 个 CLI）、rustfmt 改动文件、OpenSpec 全部严格校验 43 项和 git diff --check 通过。SQLite 与 PostgreSQL 18 的服务存活和就绪通过，旧路径不再成功。专用临时库 pg_dump、pg_restore 后登录和 ft cash list --json 读回合成收支。docker compose --env-file .env.example config --quiet 通过，断网 Nginx 1.27 容器对模拟上游实测 /healthz 返回 200 和预期 JSON，/health 及 /readyz 返回 404。
- [x] 7. 收尾。同步部署和开发说明、生成清单与运维验证命令，沿用现有无兼容决定。无页面、业务术语或通用规则变化。未部署或接触生产数据。回退需同步服务、CI 和代理配置，旧离线恢复脚本不能用于 Rust 库。

## Rust 账单代码与静态检查

- [x] 1. 思考。B 类内部整理。严格 Clippy 在生成路由和账单代码失败，rustfmt 会拆分路由声明，旧脚本按行提取后漏报。投资功能和在途市场数据改动不在范围内。
- [x] 2. 计划。保留 HTTP 和 CLI 的输入输出、路由、金额精度及字符串流水标识。按用途整理账单更新与金额组成的参数，减少位置参数和重复转换。生成代码和清单应与实际调用一致。
- [x] 3. 拆分。先用静态检查和多行路由反例复现，再验证生成清单、关联建议、导入、CLI 和双库回归。
- [x] 4. 构建。按字段读取批次，归组已有流水和付款信息，预览保留字符串 ID。收支子命令使用同一分支分发。路由生成显式指定处理函数所在模块。格式化非投资代码，清单生成包含格式化。
- [x] 5. 审查。独立 5a 工程、范围和 5b 防劣化、契约检查通过。多行、链式、模块路径和参数空格的路由反例先失败后通过。命令、字段、路由、数据库及跨端行为不变，无 UI 影响。
- [x] 6. 验证。2026-12-22 13:46 CST，HEAD 和比较基线 1c84e0477。隔离副本 cargo build --locked --offline -p ft-server -p ft-cli、cargo test --workspace --locked --offline 241 项通过，默认忽略的 PostgreSQL 存储用例另用独立库执行通过。scripts/verify/run-all.sh --pg 双库各 13 组及 cash-page.py（含加密 PDF）、cash-atomic.py、associations.py、workspace-matrix.py 双库通过。万笔分类影响和删除 P95 分别为 SQLite 18.49 和 131.92 毫秒、PostgreSQL 114.24 和 615.02 毫秒。gen-routes.py --check、gen-entrypoints.py --check、OpenSpec 全部严格校验 43 项及 git diff --check 通过。
- [x] 6. 全仓检查。`cargo fmt --all -- --check` 和 `cargo clippy --workspace --all-targets --locked --offline -- -D warnings` 通过。投资代码只处理格式和静态检查，不变更业务行为。
- [x] 7. 收尾。检查 README、命令和功能地图，现有接口、术语和操作步骤不变，无新规范。可整组回退源码、清单与生成器，未部署或归档。

## CLI 导入保留显式选择的账户

- [x] 1. 思考。C 类。CLI 检查预览、映射和状态是否指向同一批次，却没有检查每个显式选择的账户是否与请求一致。三份响应一致时仍可能确认到其他账户。
- [x] 2. 计划。依据 statement-import 显式选择优先及 ledger-cli 无效预览停止的要求，检查单来源账户与逐组选择。未指定的来源继续由服务端匹配，客户端不计算导入计划。沿用 import_preview_invalid。
- [x] 3. 拆分。用正式 CLI 和临时库模拟预览请求中的账户被替换，验证生成预览、一步导入和返回改选。覆盖单来源及多来源，检查未发确认且账本版本不变。
- [x] 4. 构建。原 CLI 的四个错配回归均失败，单来源和多来源 run 仍发确认，测试代理已拦截。保留预览请求，在直接或排队返回的最终页面检查单来源账户或逐组选择。单来源允许用 s1 指定，其他未指定的来源继续沿用服务端选择。
- [x] 5. 审查。独立 5a 工程、范围、写入风险与 5b 防劣化、契约复核通过。补充 202 轮询后遗漏 s2 的回归，确认正常单来源映射与部分改选不受影响。无 UI、原生、服务端或持久化改动。
- [x] 6. 验证。2026-12-22 13:13 CST，HEAD 与比较基线 f74216f27。隔离副本 cargo build --offline --locked -p ft-cli -p ft-server、cargo test --offline --locked -p ft-cli -p ft-contracts 16 项、scripts/e2e/cli-e2e.sh 本地 SQLite 156 项全部通过，存储错误为零。rustfmt --edition 2021 --config skip_children=true --check crates/ft-cli/src/import.rs、openspec validate --all --strict 43 项和 git diff --check 通过。只变更 CLI 请求校验，不重复存储矩阵。
- [x] 7. 收尾。补齐 ledger-cli 在途规格、Compose README 及导入功能地图。沿用已确认的显式选择优先规则，无新术语、开关、命令或通用规范。可单独回退 CLI，遇到无效预览应重新准备文件。未部署或归档迁移。

## 本次导入的待关联收支

- [x] 1. 思考。B 类。待确认总数不能区分关联建议、流水草稿与延后更新。范围限已有收据下的收支查询，不改写入、成员权限、CLI 或投资。
- [x] 2. 计划。按导入收据和当前账本快照筛选，分页前对每笔收支判断是否有成员涉及未确认关联，不统计其他待办和本次范围外的收支。
- [x] 3. 拆分。先复现缺少字段，再验证单页一条、已处理建议、无关草稿、延后更新及关联另一端为已有消费。
- [x] 4. 构建。生成 CashPage 合同，服务端在当前查询内返回 pending_relation_count。共享客户端的严格校验和展示见 compose-online-client。
- [x] 5. 审查。独立 5a 与 5b 复核权限、快照、接口、分页及去重。补混合测试。沿用原查询的收据归属和读取结束时的授权复查，不新增查询或存储。
- [x] 6. 验证。2026-12-22 10:00 CST，HEAD d2967f8bd，基线 39ac8a259，已比对隔离副本与最终暂存代码一致。cargo build --locked -p ft-server -p ft-cli，cargo test --workspace --locked 241 通过、忽略 1。gen-identity.py --check 通过。FT_TEST_PDF=1 的 cash-page.py 及 cli-e2e.sh 在 SQLite 和显式 PostgreSQL 18 测试库通过，CLI 各 150 项。并行构建时 PostgreSQL 万笔分类删除 P95 1038 毫秒超过 1000 毫秒门槛，单独复测 648 毫秒通过。计数测试先因缺失字段失败，最终双库通过。
- [x] 7. 收尾。只更新账本查询合同及相应规格。当前业务决策不推广到其他待确认原因。服务端先于三端更新，回退顺序相反，原收据不动。无新配置或命令，未部署。

## 批量分类和删除的成员读取

- [x] 1. 思考。C 类。万笔账本批量分类出现 3708.96 ms 的 P95，超过 500 ms 的既有门禁。分类和收支删除共用成员读取，仅读取流水是否存在且未删除。
- [x] 2. 计划。按工作区和流水 ID 判断有效性，保留无效成员并交由原完整性校验拒绝整组。不改事务、版本、SQL 次数预算、接口或索引。
- [x] 3. 拆分。用同一查询在尚无统计信息及更新统计信息的专用库对照执行计划，补充已删成员对删除预览和确认的回归，再跑双库实际命令与性能预算。
- [x] 4. 构建。PostgreSQL 18 专用库以 10000 个收支、13500 条流水、100 个目标收支执行 EXPLAIN ANALYZE。无统计数据时旧查询按连接条件丢弃 1009900 组，目标 200 行。把左连接改为按工作区、流水 ID 和删除标记判断 EXISTS。未分析、分析收支和再分析成员三种条件下，通用和定制计划均保留 200 行，没有上述额外配对。新库通用计划本地用时 24.985 降至 1.780 ms。
- [x] 5. 审查。独立 5a 工程、财务、产品与 5b 契约复核未见阻断。分类对已删除成员已有 409 回归，补充成组转账的删除预览与确认均拒绝，验证仍有效的成员与账本版本不变。无 UI 变化。
- [x] 6. 验证。2026-12-22 09:08 CST，HEAD 与基线 56977d9f9 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，暂停投资忽略 1 项。SQLite 和 PostgreSQL 18 专用测试库均通过 FT_TEST_PDF=1 的 scripts/verify/cash-page.py 和 category-cli.py。万笔账本批量分类 100 笔均为 6 条 SQL，P95 分别为 9.37、9.11 ms，RSS 增量 0、16 KiB。批量删除 100 笔均为 15 条 SQL，P95 分别为 9.62、14.33 ms，RSS 增量 16、0 KiB。openspec validate --all --strict 43 项和 git diff --check 通过。
- [x] 7. 收尾。性能预算、主规格、客户端、命令示例和功能地图不变。沿用当前整组操作要求，无新增通用规则。可按提交回退，无数据迁移，未发布。

## 等待读取期间编辑权限改变

- [x] 1. 思考。C 类。流水详情及导入预览的汇总与详情会按快照角色返回可编辑字段、可选动作或能否提交，读取结束时只检查能否继续访问。
- [x] 2. 计划。沿用账户查询的权限变化冲突。只检查决定响应的读写能力，不因管理员和编辑者互换而拒绝。写入仍单独验证权限。
- [x] 3. 拆分。在 PostgreSQL 取到快照后切换成员角色，覆盖权限收回、授予和编辑能力不变的情况。检查双库只读与可编辑响应。
- [x] 4. 构建。PostgreSQL 在手工流水读取期间把当前用户改为只读，原实现返回 200 和编辑信息。将账户的复验移到 WorkspaceAccess，与流水和导入读取共用。原写入鉴权不变。
- [x] 5. 审查。独立 5a 工程、安全、产品及 5b 契约审查发现并发测试会同时修改其他成员。双成员场景复现，按会话用户和工作区限制角色变更与恢复，复审通过。无 UI 调整。
- [x] 6. 验证。2026-12-22 09:03 CST，HEAD 与基线 f4e011927 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked 通过 241 项，暂停投资忽略 1 项。SQLite、PostgreSQL 18 专用库通过 FT_TEST_PDF=1 的 scripts/verify/cash-page.py、fault.sh 136 项、scripts/e2e/cli-e2e.sh 150 项。PostgreSQL 覆盖编辑转只读、只读转编辑、编辑权限不变。并行运行时批量分类 P95 3708.96 ms 超出 500 ms，单独重跑 6.11 ms。成员查询的性能波动单独处理。OpenSpec 全量严格校验 43 项及 git diff --check 通过。
- [x] 6. 账单对比。schema 7 在本机只读运行 scripts/gate/real-vs-desensitized.py，种子 20261214，两库各一轮。14 份账单，原始和脱敏各 7897 行、165 条关联、15 张收据、账本版本 18。事实、关系、收据结构和版本轨迹一致，临时对比数据库和目录已删除。
- [x] 7. 收尾。文档、功能地图、CLI、术语及界面无需调整，沿用当前权限规则。可整体回退提交，无持久化变更，未发布。

## 收支查询期间切换工作区

- [x] 1. 思考。B 类。收支目录、分类、删除影响、收支依据和编辑预览在同一读事务内取得一致结果，等待期间切换工作区可能继续返回原数据，涉及账单隐私。
- [x] 2. 计划。按工作区隔离要求复用返回前的读权限检查。保持原快照、字段、正常权限、写入及确认条件，不改变客户端和投资流程。
- [x] 3. 拆分。先在专用 PostgreSQL 库锁住实际读取的业务表，切换会话后检查所有入口。再修正读取，复查双库、性能和客户端调用。
- [x] 4. 构建。PostgreSQL 锁住账户表，读取开始后清空当前工作区，修复前目录仍返回 200 和账户。复用收支分页的权限复验，账户引用及关联搜索也改用同一方法。
- [x] 5. 审查。独立 5a 工程、安全、产品和差异复核及 5b 契约复核覆盖九个读取入口，未发现阻断。读事务已结束才复验，沿用已有错误，保留正常结果和写入边界。无 UI 修改。
- [x] 6. 验证。2026-12-22 08:53 CST，HEAD 与基线 aa7b6fb7c 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，暂停范围的投资 PostgreSQL 忽略 1 项。SQLite 及 PostgreSQL 18 专用测试库通过 scripts/verify 下 FT_TEST_PDF=1 的 cash-page.py、category-cli.py、associations.py、workspace-matrix.py、legacy.sh 202 项、fault.sh 136 项，以及 scripts/e2e/cli-e2e.sh 150 项、scripts/corpus/run-corpus.sh 122 项。PostgreSQL 九个竞争场景均返回 403。openspec validate --all --strict 43 项及 git diff --check 通过。
- [x] 6. 性能。SQLite、PostgreSQL 的千节点目录均为 5 条查询，P95 分别为 25.90、27.59 ms，RSS 增量 6640、7040 KiB。万笔分类删除影响均为 4 条查询，P95 分别为 18.33、86.36 ms，RSS 增量均为 0 KiB。
- [x] 7. 收尾。复核主规格、功能地图、客户端及 CLI，用法和界面不变，沿用工作区隔离原则，无需新增通用规则。无需数据迁移，可整体回退本次提交。未发布。

## 工作区资料读取

- [x] 1. 思考。B 类。三端和 CLI 使用会话与成员合同。独立的两个 GET 只剩测试调用，其中当前工作区查询分两次读名称和成员数，无法保证来自同一时刻。会话读取也可能在加载工作区期间失效。
- [x] 2. 计划。工作区列表及当前选项从会话获取，当前工作区和成员从成员合同获取。移除重复查询并复验会话，不改工作区写入、成员管理、会话格式、CLI 或界面。
- [x] 3. 拆分。先测旧 GET 与退出期间的会话读取。保留未选择工作区、成员移除、改名、删除及无权修改的结果检查。
- [x] 4. 构建。两个 GET 及接口清单先出现 4 项失败，PostgreSQL 在查询期间退出后仍返回会话。移除旧 GET 及模拟响应，会话资料来自同一查询，返回前重新读取令牌对应用户的会话有效期。
- [x] 5. 审查。独立 5a 产品、工程、安全及差异复核与 5b 契约检查。修正跨快照拼接工作区角色和取得快照后仍可能返回已退出会话的问题。在临时 PostgreSQL 测试库中使用视图和事务锁复现读取旧快照，增加降权、移除、等待过期与退出测试。复审未见剩余阻断。无产品 UI 改动，组件专项不适用。
- [x] 6. 验证。2026-12-22 08:42 CST，HEAD 与基线 e25c21d76 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，投资 PostgreSQL 测试按暂停范围忽略 1 项。SQLite 和专用 PostgreSQL 18 测试库各通过 scripts/verify/workspace-matrix.py、legacy.sh 202、fault.sh 136、scripts/e2e/cli-e2e.sh 150、scripts/corpus/run-corpus.sh 122 和 FT_TEST_PDF=1 的 cash-page.py。身份合同、路由和入口生成检查通过，112 条 HTTP、53 条 CLI。openspec validate --all --strict 43 项及 git diff --check 通过。
- [x] 6. 浏览器。初次预览因旧演示进程占用服务端口作废。在隔离端口复查新进程后，Chromium 151 访问 http://127.0.0.1:29828，390 和 768 宽等视口通过注册、首次工作区中英文预填、访问失败重试、工作区切换退出、管理改名和月度汇总共 7 项。收支走真实 Rust 与临时 SQLite，管理交互使用暂存的模拟响应。复用含待确认注册与导入界面的生产 Wasm，tsc --noEmit 通过。
- [x] 7. 收尾。接口清单、性能预算、认证规格和模拟响应同步。用户操作、功能地图、词表、正式客户端及 CLI 用法不变，无需新增通用规则。无存储迁移，按提交整体回退。未发布。

## 账户查询权限与用途

- [x] 1. 思考。B 类。普通账户详情读取了初始权限，等待账户数据后可能仍返回原工作区的账户或过时的编辑权限。未指定用途的列表和单项读取也缺少返回前复验。按 ID 指定未知用途会退回默认查询，重复参数会互相覆盖。
- [x] 2. 计划。所有账户查询返回前复验会话与工作区。返回操作能力时复验写权限，沿用余额详情的冲突处理。列表与详情拒绝重复、空或未知用途，保留已定义的默认查询和投资用途。不改写入规则、存储、CLI 参数或页面。
- [x] 3. 拆分。双库验证查询边界，PostgreSQL 在等待账户读取时撤去当前工作区或改变角色。检查现有账户修改和收据回放。
- [x] 4. 构建。PostgreSQL 等待账户锁时清除当前工作区，原实现仍以 200 返回账户和可编辑权限。SQLite 对错误 view 也返回 200。补齐返回前的权限复验和用途校验，账户读取和余额复用 CashAccountView，补币种与删除使用结构化字段，保留原收据内容。
- [x] 5. 审查。独立 5a 产品、权限、工程及差异复核和 5b 契约检查发现清单仍用原处理器名，重新生成并复审通过。正式查询的字段和收据未变。无 UI 改动，组件专项不适用。投资账户列表共用查询入口，未追加投资业务场景。
- [x] 6. 验证。2026-12-22 08:20 CST，HEAD 与基线 8cc1e2471 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，暂停的投资 PostgreSQL 测试忽略 1 项。SQLite、专用 PostgreSQL 18 测试库各通过 FT_TEST_PDF=1 的 scripts/verify/cash-page.py、workspace-matrix.py、legacy.sh 198、fault.sh 136、scripts/e2e/cli-e2e.sh 150 和 scripts/corpus/run-corpus.sh 122 项。PostgreSQL 在账户读取等待时切换工作区返回 403，写权限变化返回 409。gen-routes.py --check、gen-entrypoints.py --check、openspec validate --all --strict 43 项和 git diff --check 通过。
- [x] 7. 收尾。同步账户查询设计、规格和性能入口清单。会话隔离沿用已有规范，功能地图、词表、CLI 命令及成功示例不变。服务提交可整体回退，无库结构或部署改动。

## 仅保留分页的收据明细

- [x] 1. 思考。B 类。正式收据按 ID、原操作键或分页结果读取。D12 的通配入口仍接受旧类型、任意后缀和未生效的分页参数，返回至多 500 项。三端和 CLI 已不需要这条路径。
- [x] 2. 计划。移除通配读取和独立 SQL。保留原操作键、收据 ID、流水和关联明细，保留原操作者权限及读取结束时复验会话。在线导入结果、账户收据、投资和数据库结构不变。
- [x] 3. 拆分。先使用有效收据复现旧入口并验证正式分页。更新入口清单、权限回归和读锁等待测试。
- [x] 4. 构建。SQLite 先复现 9 项失败。含无效 limit、任意结果类型及多余路径段的旧请求均返回 200。删除通配和未分页查询，注册 rows 与 relations，按路径传操作键随通配退出，未注册路径统一返回 501。
- [x] 5. 审查。独立 5a 产品、工程、权限及差异复核和 5b 契约检查无阻断。两类结果共用原操作者校验和返回前的会话复验。旧路径传键从 404 改为 501，正式端按查询参数传键。无 UI，组件审查不适用。
- [x] 6. 验证。2026-12-22 08:12 CST，HEAD 与基线 8d55d1423 加本步。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，暂停的投资 PostgreSQL 测试忽略 1 项。SQLite、专用 PostgreSQL 18 测试库各通过 scripts/verify/legacy.sh 198、fault.sh 136、scripts/e2e/cli-e2e.sh 150、scripts/corpus/run-corpus.sh 122 项，日志无测试载荷。FT_TEST_PDF=1 的 cash-page.py 双库通过，含分页、越权、性能及 PostgreSQL 两类读取等待期间切换工作区。gen-routes.py --check、gen-entrypoints.py --check 通过，HTTP 114、CLI 53，历史必需入口 59 项无遗漏。openspec validate --all --strict 43 项和 git diff --check 通过。
- [x] 7. 收尾。清单、性能预算及主规格与变更规格同步。用户已明确移除兼容链路，无需新增通用规范。页面、CLI、词表、功能地图和操作文档无旧明细调用需改。按提交回退，无数据库变更。未发布。

## 流水来源必须明确

- [x] 1. 思考。按 D7 和 D13 清理旧库兼容。所有正式写入都提供来源，缺省值却让来源不明的记录参与导入关联。按 B 级处理，影响两种数据库结构和收支读取，不迁移旧库，不改变投资业务和客户端接口。
- [x] 2. 计划。只允许账单导入、手工记账和手工转账。工作区内缺少来源账户的合法账单草稿仍属导入，与缺少记录来源不同。
- [x] 3. 拆分。先测试省略来源及显式旧值，再检查关联搜索、建议、草稿、退款、收支投影和工作区删除。
- [x] 4. 构建。先在双库复现省略来源和旧写集收据仍能写入，建表测试复现旧确认队列。修正来源约束、候选选择、草稿与收支投影，移除旧确认表、索引和工作区清理引用。
- [x] 5. 审查。独立 5a 和 5b 契约复审核实写入、账单证据、工作区隔离、重放与回退。已修正来源说明和缺省值，万笔搜索数据改用有效账单编号。复审无服务端阻断。此步不改客户端交互或线上 API，Compose 旧来源判断与 Web 夹具另行清理。
- [x] 6. 验证。2026-12-22 07:16 CST，HEAD 与基线 a82c5a8d7。隔离副本 cargo build --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked，241 通过，投资 PostgreSQL 1 项忽略。SQLite、PostgreSQL 18 专库显式设置 FT_TEST_POSTGRES_URL。两库版本 6 均拒绝启动并保留原值。版本 7 的 scripts/verify/associations.py、workspace-matrix.py、FT_TEST_PDF=1 cash-page.py、legacy.sh 189、fault.sh 136、CLI 150、语料 122 均通过。万笔搜索五次最大 381 和 241 毫秒，切换工作区后拒绝旧请求。故障日志无载荷。OpenSpec 43 项、链接和 diff 检查通过。
- [x] 7. 收尾。同步数据库说明、导入合同和版本。页面、功能地图、术语和命令不变。按用户不留旧链路和确认后查原收据的决定执行，已由 D7、D12、D13 和导入合同覆盖，无新增通用规则。回退用配套服务和库，未操作现有数据库或真实 R2。

## 批次上传参数校验

- [x] 1. 思考。C 类。批次上传用映射接收查询串，重复的 append 会互相覆盖，误用替换时可能清空其他文件。文件引用、格式和修改时间也会影响结果。正式 CLI 发送固定扩展名和明确的追加标志。
- [x] 2. 计划。按上传失败不能改变原批次和预览的规格，单值参数只能提供一次。复用工作区权限、原始文件扩展名判断及现有错误码。保留正常追加、替换与已知引用重试，不改客户端。
- [x] 3. 拆分。先验证重复或未知参数被拒绝，原预览保持可读，后续可按同一 ID 继续。检查授权、密码、并发及两种数据库。
- [x] 4. 构建。先复现重复追加标志、格式或来源引用，拼错参数及缺少文件名均返回 200 且原预览不可读。重复密码及修改时间请求头也未拒绝。用单一类型解析批次请求，复用单值请求头校验，先验证参数再打开文件。明确替换、正常追加与重试不变。
- [x] 5. 审查。独立 5a 和 5b 复核权限、契约、正式调用方和隐私，未发现阻断。补齐同一工作区上传、跨工作区及重复工作区参数回归。三端走独立 multipart 路径，本次未改 UI、客户端及投资。
- [x] 6. 验证。2026-12-22 06:50 CST，HEAD 与基线 7f560174a 加本步。cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过，241 项通过，暂停的投资 PostgreSQL 测试忽略 1 项。SQLite 和专用 PostgreSQL 18 测试库分别通过 legacy.sh 189 项、fault.sh 136 项、cli-e2e.sh 150 项、run-corpus.sh 122 项及 FT_TEST_PDF=1 的 cash-page.py。拒绝后原预览仍可读。SQLite upload-limits.sh 4 项和 parse-worker.py 通过，含密码、重复请求头与并发限额。gen-routes.py --check、gen-entrypoints.py --check、online-client.py、openspec validate --all --strict 和 git diff --check 通过。
- [x] 7. 收尾。批次上传要求已写入[导入接口](../../../../docs/import/cash-import-flow.md#api)。沿用原输入和安全原则，无新通用规则。页面、词表、CLI 命令及功能地图不变。回退无数据迁移，须保留无效请求不覆盖原文件的保护。未发布。

## 独立解析与上传的异常行

- [x] 1. 思考。B 类。cash-import-session 要求单独调用 PDF 和表格解析时只返回文档，不读写业务账本。三端和 CLI 正式导入用上传入口。独立解析把所有行当作有效行返回，与异常行只跳过的决定冲突。
- [x] 2. 计划。保留两个独立解析入口，仅返回规范行及安全提示。按统一 RowIssue 判定，不按渠道添加规则。两条链路继续复用 D17 隔离、密码及资源预算，不变更暂存、入账和界面。
- [x] 3. 拆分。混合账单先验证异常行不进入 rows，正常行列对齐且不含卡号和原文。验证独立请求不创建会话或改变账本，正式上传和预览保留同一条有效行。检查双库、密码及并发。
- [x] 4. 构建。混合表格先复现独立解析返回 2 行、含异常交易对方且无提示，导入预览只有 1 行。按统一问题代码跳过异常行，独立请求只返回有效字段。先复现工作表第 12、13 行显示为 3、4 及 CLI 来源缺失时记录序号错误，再让独立提示、预览、处理明细、缺来源行及诊断共用定位逻辑。文件去重仍用相对位置。
- [x] 5. 审查。独立 5a、5b 确认独立解析属于主规格要求的能力，保留 HTTP 合同，移入导入模块。复核工作表偏移、PDF 解析顺序、原始数据隔离、密码、工作区权限及并发准入。复审无阻断。未改 UI 或三端代码。
- [x] 6. 验证。2026-12-22 06:43 CST，HEAD 和基线 e902fd4fa 加本步。cargo build --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked 通过，241 项通过，暂停的投资 PostgreSQL 测试忽略 1 项。SQLite 和专用 PostgreSQL 18 测试库各通过 legacy.sh 189 项、fault.sh 123 项、cli-e2e.sh 150 项、run-corpus.sh 122 项和 FT_TEST_PDF=1 的 cash-page.py。SQLite upload-limits.sh 4 项和 parse-worker.py 通过，含合成加密文件、无密码及错密码重试、无新增批次和流水、四个上传占满后两个独立接口和上传都拒绝、探测正常、日志无原文及密码。Chromium 151，1440×1050，http://127.0.0.1:29658/ 进入导入，微信同单号的异常行跳过、自动补币种、预览及重开明细通过，仅 Wasm 内存访问弃用提示。gen-routes.py --check、gen-entrypoints.py --check、online-client.py、openspec validate --all --strict 和 git diff --check 通过。
- [x] 7. 收尾。已同步主规格与迁移 delta、导入说明、入口和预算清单。CLI 行号按用户委托采用原工作表行和 CSV 记录序号，PDF 只表示解析顺序。页面流程、功能地图、词表及命令用法未改变。异常行跳过属于账单决定，不新增通用规范。回退仅涉及响应，无数据库迁移。未发布。

## 补币种只接受账户命令

- [x] 1. 思考。B 类。旧批次读取与补币种共用一个 POST。只要正文含 items，旧查询参数就会被忽略，可能把读取误作账户修改。三端及 CLI 写入只提交 items，来源币种已通过导入上下文读取。
- [x] 2. 计划。按用户不留兼容逻辑的决定与现有账户规格，移除按批次读取的分支及单独统计。只接受与工作区请求头一致的 workspace_id 查询参数，拒绝多余字段及位置数组。独立补币种、版本、操作键和收据不变。
- [x] 3. 拆分。用混合请求验证账户内容和版本不变。将同工作区其他成员、过期和取消边界移到正式上下文，把暂存币种检查移到实际读取结果。复核双库与线上调用方。
- [x] 4. 构建。先在 SQLite 复现批次参数夹带补币种指令返回 200、CNY 账户新增 USD 且版本从 1 变成 2。去掉旧查询及单独统计，由工作区校验和账户命令处理。来源币种读取使用导入上下文。
- [x] 5. 审查。独立 5a 和 5b 覆盖权限、兼容分支、收据、请求结构和文档。复现位置数组可写入后，限制外层及各项均为对象，从原始请求解码以拒绝重复字段。浏览器验证发现三端附加 workspace_id，保留与工作区请求头一致的值，拒绝不同、重复或夹带批次的参数。复审通过，回归覆盖成功项、原键重放及失败时无版本变更和收据。无 UI 修改。
- [x] 6. 验证。2026-12-22 06:25 CST，HEAD 和比较基线 2327570f0 加本步。cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过，241 项通过，投资 PostgreSQL 一项按范围忽略。SQLite 和专用 PostgreSQL 18 测试库各通过 scripts/verify/legacy.sh 178 项、fault.sh 123 项、scripts/e2e/cli-e2e.sh 149 项、scripts/corpus/run-corpus.sh 122 项、FT_TEST_PDF=1 下的 scripts/verify/cash-page.py。覆盖用户隔离、取消、过期、并发切换、格式错误不写、部分成功、原键重放及实际账单导入流程。Chromium 151，1440×1050，http://127.0.0.1:29658/ 中打开导入，微信同单号有效消费补 CNY、无方向行跳过、模拟 202 后重开处理明细通过。工作区请求头与查询一致。刷新中图标请求被浏览器取消，重载后返回 200，仅见 Wasm 内存访问弃用提示。未改三端代码。gen-routes.py --check、gen-entrypoints.py --check、online-client.py、openspec validate --all --strict、git diff --check 通过。
- [x] 7. 收尾。同步服务端使用说明、导入合同和性能清单。用户已确认独立账户修改及清除旧逻辑，适用范围为导入补币种。功能地图、词表、CLI 及通用规范不变。无数据迁移，若需回退须保留误写防护，已提交的补币种与导入相互独立。真实 R2 留作上线前检查。

## 账本筛选选项

- [x] 1. 思考。B 类。旧 options 只供旧客户端使用，查询单独截断账户和分类，Web 测试还返回另一套结构。线上三端已用 catalog 与 page，CLI 无调用。
- [x] 2. 计划。删除未使用的旧选项请求和配套假数据。保留现行目录、分页、账户、分类和投资合同，不变更数据。
- [x] 3. 拆分。用旧请求退出、在线目录和筛选币种断言驱动，复核路由、调用方及双库。
- [x] 4. 构建。SQLite 先复现旧请求仍返回 200，其他 163 项通过。删除路由、两段查询和 Web 旧测试响应，重新生成入口和性能清单。
- [x] 5. 审查。独立 5a、5b 检查产品范围、调用方、契约和退役标记。未发现生产依赖及阻断项。三端都在使用正式接口，界面和原生代码无变化。
- [x] 6. 验证。2026-12-22 06:11 CST，HEAD 与基线 efbf1ffca 加本步。cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过，241 项通过，忽略暂停范围内的投资 PostgreSQL 一项。SQLite 和专用 PostgreSQL 18 测试库各通过 legacy.sh 164 项、fault.sh 123 项、cli-e2e.sh 149 项和 run-corpus.sh 122 项。gen-routes.py --check、gen-entrypoints.py --check、online-client.py 和 openspec validate --all --strict、git diff --check 通过。现有 113 条 HTTP 和 53 条 CLI。Chromium 151，1440×1050，http://127.0.0.1:29658/ 进入工作区，首笔记账新建账户、保存中断查收据和修改转账两端通过。目录使用带工作区的 GET，无旧 options 请求，只有模拟 503 和 Wasm 内存访问弃用提示。原生沿用上一步编译及测试范围，无新增运行时代码。
- [x] 7. 收尾。目录与筛选沿用已确认的在线合同，不新增通用规范。功能地图、词表、CLI 和操作说明无需更新。清单随提交回退，无数据迁移。未归档或发布。

## 清除旧流水查询

- [x] 1. 思考。B 类。按 design-backend §6 约定，写集窗口已结束，仍有两条 queries 别名和两条旧流水读取。旧列表收到错误的账户过滤值时会退回整个工作区。旧详情分三次查询，结构与 Compose 测试中的手写响应不符。正式 CLI 和三端使用在线查询。
- [x] 2. 计划。移除四条 GET、未调用的 Kotlin 请求和旧测试夹具，冻结路由基线标记退出。保留账户、关联候选、直接草稿、记账和投资写入。仅清理失效入口，不改用户操作和账本数据。
- [x] 3. 拆分。先验证旧路由不返回数据、正式请求绑定工作区及大标识，迁移账户筛选组合支付、流水组成和金额断言，再删除实现，复核诊断和入口清单。
- [x] 4. 构建。SQLite 上先复现四条旧 GET 全部返回 200，Android 的详情测试也收到 GET。移除请求和旧查询实现，改用真实的在线响应结构。旧集合路径保留投资 POST，GET 返回 405，其余三条未注册 GET 返回 501。正式查询的非法账户值返回 400。
- [x] 5. 审查。独立复核 5a 和 5b，覆盖工作区隔离、接口调用方、标识精度、读写边界、测试替身和文档。四条 GET 均无正式调用方，未发现阻断项。无 UI 改动，组件审查不适用。
- [x] 6. 验证。2026-12-22 06:07 CST，HEAD 和比较基线 024588195 加本步。cargo build --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked 通过，241 项通过，投资 PostgreSQL 一项按暂停范围忽略。SQLite 与专用 PostgreSQL 18 测试库分别通过 scripts/verify/legacy.sh 161 项、fault.sh 123 项、scripts/e2e/cli-e2e.sh 149 项及 scripts/corpus/run-corpus.sh 122 项。gen-routes.py --check 和 gen-entrypoints.py --check 通过，114 条 HTTP 与 53 条 CLI，61 条历史必需入口无遗漏。三端检查见[客户端验证](../2026-12-29-compose-online-client/tasks.md#清除旧流水查询)。openspec validate --all --strict、git diff --check 通过。
- [x] 7. 收尾。同步导入合同、入口清单、性能预算及两端设计。总览、账本功能地图、词表和 CLI 文档仍符合现有在线入口，投资历史架构记录保留。执行已确认的清理决定，无新增通用规则。按提交整体回退，无数据迁移。未发布，迁移仍在进行。

## 先识别账单渠道再解析

- [x] 1. 思考。B 类，恢复 statement-import 的快速格式探测。现有 PDF 合并所有页后判断渠道，CSV 构建整份行列副本，工作簿忽略工作表读取错误并优先采用首个来源。误把其他渠道当成当前渠道会影响导入。仅调整识别和失败传递，不改记账规则、账户选择或界面。
- [x] 2. 计划。隔离进程先验证文件和预算，表格读有界表头，PDF 读首页，唯一匹配后完整解析。保留密码、损坏和超限错误。对多个渠道不按顺序取第一个。同步 Compose 错误合同并使旧暂存失效。
- [x] 3. 拆分。覆盖后页标志、无匹配、来源冲突、工作簿和文件重试，再检查 CLI、三端和临时存储。
- [x] 4. 构建。失败测试复现第二页才有渠道标志的 PDF 被接受、CSV 第 1025 行才出现表头仍被识别、多个渠道按顺序选取、旧 XLS 在识别前读到损坏记录、XLSX 接受错误结束标签及客户端拒绝规格错误码。改用受限探测、单一渠道解析与整份校验。渠道错误为 import_channel_unrecognized，缺少已识别渠道必需列仍为 import_parse_failed。暂存版本升为 13。
- [x] 5. 审查。独立 5a 范围、工程、安全及 5b 防劣化和契约复审通过。首次实现对正文单独判断编码导致 GB18030 的“雪”改变，缩进表头被当成重复空列，工作簿含图表时可能拒绝，旧 XLS 的首行数值不能结束表头探测。逐项先红后绿，恢复整份编码、按表头固定列位置、忽略图表页、按有坐标的单元格分行。增加 BIFF 共享字符串跨记录及字节上限测试。cfb、quick-xml 和 zip 使用已有锁定版本。无新增 UI、交互和文案，复用已有重选动作。
- [x] 6. 验证。2026-12-22 05:48 CST，HEAD 和基线 0593b0dbd 加本步。在隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 241 项，投资 1 项忽略。parse-worker.py 验证 PDFium 首页、两页、密码、行数上限、隔离进程、HTTP 和 CLI，SQLite upload-limits.sh 4 项通过。SQLite 和 PostgreSQL 18 专用测试库分别通过 cash-page.py、cli-e2e.sh 149 条、run-corpus.sh 122 条、full-bills.sh 36 条。命令行同时覆盖单文件缺必要列和混合渠道失败，两者都不入账。
  - 本机只读 real-vs-desensitized.py，14 份账单，种子 20261214，两库各一轮。每轮两侧各 7897 行、165 条关联、账本版本 18、15 张收据，事实、关联、收据结构和版本轨迹一致。原文件与映射未复制到测试工作树，临时库已清理。
  - :client-operations:jvmTest 31 项、:shared:testAndroidHostTest 排除投资专用集后 878 项通过，复用双库样本。:shared:compileKotlinJs、:shared:compileKotlinWasmJs、:webApp:wasmJsBrowserDistribution、online-client.py 通过。iOS 临时直连同版 SQLCipher，:shared:compileKotlinIosArm64、:shared:compileKotlinIosSimulatorArm64 和 :shared:iosSimulatorArm64Test 的 OnlineImportFilesTest 39 项通过。标准构建仍需安装 iOS 26.2 目标，未做设备 QA。
  - Chromium 151，1440 × 1050，访问 http://127.0.0.1:29658/w/{id}/cash-import，连接临时 Rust 服务，注册、创建工作区和账户，上传无法识别的 CSV，响应和页面均可重选，移除后文件按钮恢复。截图位于隔离副本 qa/web/channel-reselect.png。无业务控制台错误，忽略既有 Wasm 弃用提示。openspec validate --all --strict 43 项及 git diff --check 通过。
- [x] 7. 收尾。核对命令、配置、词表和规格，更新 Compose 说明及导入功能地图。按既有自动识别和错误处理规则恢复，未新增通用约定。旧 XLS 共享字符串索引超出受限读取范围时可能无法识别，需导出标准格式。回退须同步服务端和三端，未完成导入重新选文件，已入账数据不转换。真实 R2 仍按用户要求留待上线前联调。

## 成员列表只返回一份

- [x] 1. 思考。B 类。查询成员和修改角色时，身份合同让 Rust 复制一遍成员列表，客户端还要展开两份列表并逐项比较。成员邮箱、权限和本人信息重复传输。主规格要求维护成员、识别本人及校验工作区，没有第二套成员数据。沿用户不保留旧格式的决定清理重复字段。
- [x] 2. 计划。两个读取入口和角色响应共用 members，删除 items 及比较。CLI 输出、URL、写入权限、事务、最后一名管理员和用户界面不变。服务端、CLI、三端同时更新，不做双读。
- [x] 3. 拆分。先验证 Rust 响应字段集合和客户端只收到 members 时的处理，再同步身份合同、服务端、三端和测试夹具。
- [x] 4. 构建。SQLite 首次返回多余的 items，WorkspaceAccessTest 两例因客户端要求第二份列表失败。删除重复字段，重新生成共享身份合同，更新 HTTP 和浏览器样本。增加只返回 items 时拒绝响应的客户端回归。
- [x] 5. 审查。独立 5a 工程、范围、安全、DX 和 5b 防劣化与契约评审通过。保留成员唯一、本人、目标角色和工作区校验。已采纳仅旧字段的反例，未改页面、操作或文案，UI 复用与演示不适用。
- [x] 6. 验证。2026-12-22 05:23 CST，HEAD 和基线 4f2df3a09 加本步。cargo test --locked --workspace 通过 232，投资 1 忽略。SQLite 和独立 PostgreSQL 18 测试库分别运行 workspace-matrix.py、web-origins.py、cli-e2e.sh、run-corpus.sh、legacy.sh，后三者各 149、122、158 条通过。成员查询 20 轮 p95 分别 3.66 和 13.54 ms。gen-identity.py --check、online-client.py、openspec validate --all --strict 43 项及 git diff --check 通过。
  - 在工作树副本执行 :client-operations:jvmTest 31 项，:shared:testAndroidHostTest 传 FT_PAGE_FIXTURES 复用本机双库响应，排除投资专用集后 877 项。:shared:compileKotlinJs、:shared:compileKotlinWasmJs 和 :webApp:wasmJsBrowserDistribution 通过。Chromium 151 访问 http://127.0.0.1:29658/w/workspace-1/workspace-management，1440 × 950，使用接口样本完成取消移除、确认移除及生成邀请、防重复提交和角色展示，无 HTTP 或请求错误，控制台两条 wasmExports.memory 弃用提示。
  - iOS 在临时副本直连同版 SQLCipher，:shared:compileKotlinIosArm64、:shared:compileKotlinIosSimulatorArm64 通过，:shared:iosSimulatorArm64Test 运行 SessionCacheRepositoryTest、AccessViewModelTest 57 项通过。标准工程待补 iOS 26.2 构建目标后复跑，未测真机。
- [x] 7. 收尾。同步两份设计及身份合同。README、命令、词表和功能地图无独立第二份成员列表说明，产品操作和权限未变。不新增通用规范。服务端、CLI 和三端须一起发布或一起回退。无数据库变更，未部署。

## 普通账户命令中断后的收据

- [x] 1. 思考。B 类。普通账户创建和补币种用操作键写入，却把连接中断、响应残缺直接报作失败，使用者无法区分已经保存和未提交。沿用已授权的 CLI 契约决定和可恢复写入规则。
- [x] 2. 计划。复用已有按键读收据的入口，普通建户通过请求头传键，补币种通过唯一请求项传键。只查一次，不重发、不落地请求。成功 JSON 保持原状。服务端、Compose、投资账户和跨进程恢复不在本步。
- [x] 3. 拆分。真实 CLI 经本地代理验证断开、残缺、凭据矛盾、查回失败、明确拒绝、只写一次和原输出，回归共用收据逻辑的收支命令。
- [x] 4. 构建。真实 CLI 在建户保存但响应残缺时只发出 POST，未查询收据。抽出收支和账户共用的发送与原键读取流程，成功时保留各自 JSON，未知时返回操作 ID，不重发。补币种沿用逐项拒绝和账户修订，重放结果也验证账户内容及币种顺序。
- [x] 5. 审查。独立 5a、5b 契约审查发现批量和单项包装层的提交凭据可能与账户矛盾。用代理复现后改为按原键读取，复审无阻断。保留未认证、工作区冲突及明确拒绝的错误输出。无数据库、服务端或页面改动，不涉及 UI 复用。
- [x] 6. 验证。2026-12-22 05:12 CST，HEAD 与基线 0e56dd92d。隔离构建 cargo build --locked -p ft-cli，cargo test --locked -p ft-cli -p ft-contracts 16 项、cargo test --workspace --locked 232 项通过，忽略投资专库一项。scripts/e2e/cli-e2e.sh 在 SQLite、真实 PostgreSQL 18 cli_json_test 各通过 149 条。截断、断开、冲突、查不到和错误收据逐一检查只有一次 POST 和一次同键 GET，版本只增一次。明确拒绝不查收据。cargo build --release --locked -p ft-cli 临时安装 ft，实际建户及 1200 行导入分页回归通过。
- [x] 7. 收尾。更新功能地图、README 和 CLI 技能。删除设计中已失效的普通账户旧写法。遵循既定的写入安全和收据原则，无需新增通用规范。单独回退 CLI 时保留已提交账户和收据，不能自动重发结果未知的操作。

## 导入操作键冲突

- [x] 1. 思考。C 类。SQLite 和 PostgreSQL 的 cash-atomic.py 都复现用已提交操作键确认另一批次时，CLI 把明确的 mutation_idempotency_conflict 误报成结果未知。服务端已在写入前读到原收据，但未返回这次请求未提交的证据。
- [x] 2. 计划。只对写锁内读取到不同导入请求的原收据返回 not_committed。不改变数据库写失败、收据读取失败、提交中断和无法验证响应的处理。保留同批次过期后查回原收据。
- [x] 3. 拆分。先用原命令和 HTTP 检查拒绝码、提交状态及零新增，再验证原收据重放和断网恢复。
- [x] 4. 构建。HTTP 复现 409 缺 commit_state。仅在批次确认读取原收据后，由其他操作或批次占用的键返回 not_committed。CLI 使用已有的明确拒绝处理，数据库提交失败和原键恢复保持不变。
- [x] 5. 审查。独立 5a 和 5b 发现在查询已提交计划时误用另一操作键也会给出未提交。双键交叉查询复现后缩小到批次确认。在线 resolve 只报告冲突，两份收据各自可查。相同批次摘要异常仍按原规则处理。复审无阻断，无 UI 或原生接口变更。
- [x] 6. 验证。2026-12-22 05:03 CST，HEAD 和比较基线 dd32bb001。cargo build --locked -p ft-server、cargo test --workspace --locked 232 通过，忽略投资专库一项。SQLite、显式 FT_TEST_POSTGRES_URL 的 PostgreSQL 18 专用 _test 库均通过 cash-atomic.py、cash-page.py、workspace-matrix.py、cli-e2e.sh 148 条和 run-corpus.sh 121 条。web-origins.py 通过。临时 PostgreSQL 实例已停止，未连接外部服务。
- [x] 7. 收尾。更新设计与 README。沿用原操作键和收据规则，命令参数、功能地图、术语与配置无变化，不增通用规范。回退仅影响明确拒绝的报告，保留账本和收据。

## 导入会话和收支分类场景

- [x] 1. 思考。C 类测试补充。按 8937a3963 的主规格检查普通追加、独立账户、转账短窗口和删除影响。现有测试分别覆盖部分条件，分类用两笔独立收支，短窗口使用同名样本。
- [x] 2. 计划。复用 cash-page.py 的双库数据和真实 ft-cli 操作，分别验证引用重试、越界修订、取消导入、不同名的转账及合并收支。仅补验收，未授权的删除契约变化不纳入。
- [x] 3. 拆分。检查修订不变、确认前无关系写入、账户与币种仍可查询、分类影响按流水去重且清除已删引用。
- [x] 4. 构建。扩展 cash-page.py 验证不同交易对方恰好 72 小时和超过 1 秒的差异、同引用修改时间变化、修订 0 和超前请求、取消后独立账户及币种。用消费和退款的真实合并收支验证分类影响为 2，已删除流水也清除引用。首轮满足预期，未改业务实现。
- [x] 5. 审查。独立 5a 检查测试数据、隔离与实际断言，无阻断。保留同一引用未提供时间后改填时间的错误码与完整会话断言。5b 为测试补充，不改契约或页面。只验证服务端取消，Compose 主动撤销另有 ImportAccountViewModelTest。
- [x] 6. 验证。2026-12-22 04:55 CST，HEAD 与基线 58006c8db。沿用该提交已构建的 ft-server 与 ft-cli，脚本同步后用两套空库运行 scripts/verify/cash-page.py，SQLite 和显式 FT_TEST_POSTGRES_URL 的 PostgreSQL 18 receipt_route_test 全部通过，临时实例已停止。未调用外部服务。
- [x] 7. 收尾。现有主规格已覆盖，未改命令、界面、配置、术语或产品规则，功能地图和使用说明无需变化。可单独回退测试。

## CLI 导入请求和失败结果

- [x] 1. 思考。B 类。导入的错误处理分散在 HTTP、确认和主程序。部分错误没有 JSON，缺映射时只输出详情，脚本无法按稳定错误码判断如何继续。读命令也没有沿用预览 ID 校验。
- [x] 2. 计划。按 shared/ledger-cli 的自动化要求在命令边界输出一次。保留缺映射、缺币种时的顶层字段、原操作未知结果和非 JSON 用法。先验证请求目标和预览引用，不把无效服务端响应继续用于下一请求。服务端只调整暂存预览与对外响应，不改客户端页面、账本和投资。
- [x] 3. 拆分。真实 CLI 驱动缺参数、文件、非法 ID、缺映射和币种、旧版本、容量拒绝、异常预览和原键恢复。检查退出状态、零重复输出和失败不入账。
- [x] 4. 构建。真实 CLI 复现缺少参数时没有 JSON、缺少必填位置参数时没有名称、预览或首传被换成另一有效批次后仍发出确认、账户不一致和嵌套调试信息透出。将导入与错误处理从入口拆出。首传校验创建 ID，后续允许追加换 ID。一步导入比对临时预览的输入 ID、映射、状态与行数。错误字段按结构输出。上传与状态不再返回暂存对象键。
- [x] 5. 审查。独立 5a 和 5b 复核写入归属、错误隐私、契约和回归。以上串批、错误详情与参数缺口、旧语料要求暴露暂存键均已修复并复审通过。确认未知仍查原操作一次。无 UI、原生、投资或长期存储结构改动。
- [x] 6. 验证。2026-12-22 04:47 CST，HEAD 与比较基线 1481b70cd。隔离构建 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 232，忽略投资专用 PostgreSQL 一项。SQLite、真实 PostgreSQL 18 专用 _test 库各跑 scripts/e2e/cli-e2e.sh 148 条与 scripts/corpus/run-corpus.sh 121 条，均无失败或存储错误。SQLite cash-page.py 通过。cargo build --release --locked -p ft-cli 安装到临时目录，ft 导入 1200 行版本只增一次，分页 1000 和 200 无重叠。未连接真实 R2，按用户决定留到上线前。
- [x] 7. 收尾。更新 Compose README、CLI 技能、功能地图与变更规格。沿用批次确认和命令自动化要求，无新增通用规则。CLI 与服务端一起回退，暂存格式变更后重新上传，确认结果未知先查原收据。

## CLI 工作区隔离和查询错误

- [x] 1. 思考。C 类。shared/ledger-cli 已要求机器模式的标准输出只含结构化结果或错误。账本、账户创建、补币种与助手策略直接传播字符串错误，可能只有标准错误。已有工作区请求头须继续校验。
- [x] 2. 计划。沿用现有 JSON 错误码，保留成功结果、退出状态和工作区绑定。只修正式非投资 CLI 的相关命令，不改服务端、账户类型和权限规则。
- [x] 3. 拆分。真实 CLI 验证无会话、无工作区、另一进程切换、跨分区游标、恰满页、过期版本和服务端拒绝。
- [x] 4. 构建。真实 ft-cli --json ledger version 未登录时标准输出为空。将身份、账本、账户创建和补币种、助手策略的结果统一到同一输出函数。账本查询复用 ft-contracts 的 PageQuery，服务端行为不变。
- [x] 5. 审查。独立工程、契约和权限复核。发现本地工作区 ID 损坏时请求构造绕过错误输出，增加空值、空白、前导空格和换行用例，统一到请求前校验，复审通过。没有界面或存储变化。
- [x] 6. 验证。2026-12-22 04:31 CST，HEAD 与基线 76582bf38。隔离副本 cargo build --release --locked -p ft-cli，cargo test --locked -p ft-cli -p ft-contracts 16 通过。SQLite cli-e2e.sh 146 条通过。另将发布版安装为临时目录中的 ft，验证未选择工作区、版本字段、整页末尾、旧版本及跨分区游标，1,200 笔一次入账只推进 1 个版本，FT_PAGE_LIMIT=1500 时分 1,000 和 200 两页且无重复。仅 CLI 输出及参数序列化，数据库合同未改。严格校验与 diff 检查通过。
- [x] 7. 收尾。Compose README 补错误码和工作区处理。CLI 手册、功能地图、词表均未新增业务入口或概念。既有契约足够，无新规范。回退只需换回客户端。

## 导入前识别手填公共值冲突

- [x] 1. 思考。B 类。来源更新会重算已有建议，CLI 接受时仅试算金额，两个既有收支的手填值冲突可能到确认时才发现，阻断同批其他流水。按 transaction-relations 的公共值规则保留待确认。
- [x] 2. 计划。复用保存时的手填字段比较，冲突只返回字段名，保留未合并的原计划。接受冲突建议时拒绝改选，可继续确认其余导入。确认时新发生的冲突仍须使事务回滚。
- [x] 3. 拆分。同一笔支付与退款分别手填、更新账单、请求接受、保留原计划确认。覆盖相同值、空值及其他正常流水。
- [x] 4. 构建。cash-page.py 中接受冲突建议原先成功，改为在生成新预览前拒绝。已存收支批量读取，复用合并规则。暂存格式升至 11。
- [x] 5. 审查。独立 5a、5b 与契约复核无阻断。查询按工作区限制，一批一次读取，冲突不返回人工值。关联维护已有账号和属性成对测试，导入覆盖手填备注冲突、清空和同值。无 UI 变更。
- [x] 6. 验证。2026-12-22 04:01 CST，HEAD 与基线 99f6553da。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过，232 通过，忽略 1 项投资。SQLite 和本地 PostgreSQL 18 分别通过 cash-page.py、associations.py，命令行回归 143 条通过。两个变更严格校验与 diff 检查通过。真实 R2 保留为上线前检查。
- [x] 7. 收尾。更新导入规格、功能地图、Compose 说明和 CLI 手册。复用既定公共值规则，无通用规范新增。回退时清理本版临时计划并重新预览，已保存账本无需转换。迁移变更仍在途。

## 保护脱敏账单的来源字段

- [x] 1. 思考。C 类。14 份脱敏文件回归在两库均失败，建行表头的斜杠和银行名与自由文本替换词重合，导致账户识别失败。CLI 把无法识别来源的行也提示为可用映射补齐。
- [x] 2. 计划。只保留明确的银行格式标题和标识字段名，账号仍完全替换。仅修复两份已有脱敏表格的标题及字段名。CLI 按未识别行和缺映射区分提示，保持退出码和 JSON。
- [x] 3. 拆分。先验证字段名破坏和误导提示，再检查表格行值、隐私审计、真实 CLI 与双库全量断言。
- [x] 4. 构建。CLI 提示和固定标题的回归先失败，再修正标签与说明。保留脱敏号，建行两份表格每份只修复标题和账号标签。
- [x] 5. 审查。独立复核脚本、隐私、CLI 契约及二进制差异。953 行交易和原有测试账号均未改动，未发现阻断。没有客户端行为修改。
- [x] 6. 验证。2026-12-22 03:33 CST，HEAD 与基线 21a398984，隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 232 项通过，投资专用库 1 项忽略。scripts/gate/test_statement_diff.py 11 项、scripts/e2e/cli-e2e.sh 143 项通过。scripts/verify/full-bills.sh SQLite 和 PostgreSQL 18 各 36 项通过，隐私审计无命中。授权本机只读 scripts/gate/real-vs-desensitized.py，14 份账单，种子 20261214，两库各一轮。每轮 7897 行、165 条关联、15 张收据，事实、关联、收据结构、版本轨迹无差异。临时库已清理。
- [x] 7. 收尾。修订门禁 README，复核 CLI 导入文档、词表、功能地图和正式契约。沿用来源保真及已有隐私要求，无新增通用规则。回退生成器须同时回退脱敏样本，不能让正式解析器接纳损坏字段。

## 缺少本方账号的银行流水

- [x] 1. 思考。B 类。statement-import 要求账号隔离渠道缺少来源身份时仅绑定文件，非 CLI 留草稿，CLI 有未识别行则整批停止。当前扫描器创建了能映射到任意账户的虚构分组，可能直接入账。
- [x] 2. 计划。按渠道验证本方身份，保留工行借记卡整文件拒绝规则。来源不明沿用已有未识别资金状态，文件摘要和行号隔离绑定，不从对手信息推断。只影响新准备的批次，已有流水不回填，不更改界面。工行信用卡优先使用交易卡号，缺失时只接受表头明确且唯一的本方卡号。暂存快照升级到 10，旧计划到期后重新上传，不接受旧的虚构分组。
- [x] 3. 拆分。先复现扫描错误，再验证混合文件、同文件重试、CLI 拒绝、正式流水与草稿状态以及不同文件相同行。关联测试用 UTC 表示绝对时刻，避免 PostgreSQL 会话时区影响测试输入。
- [x] 4. 构建。无卡号建行账户误分组、信用卡本方卡号未读取两项测试先失败。去掉占位分组，按文件区分来源不明的银行流水。单独选择其他来源不改变这些草稿。
- [x] 5. 审查。独立产品、工程及防劣化契约审查发现旧快照可恢复虚构分组、CLI 重传夹具缺少账号。升级版本并拆分缺来源和已知卡号用例，复审无阻断。测试时间显式用 UTC，避免在上海时区写入 PostgreSQL 时改变交易先后。沿用已有草稿和错误契约，不涉及 UI 实现。
- [x] 6. 验证。2026-12-22 03:22 CST，HEAD 与比较基线 cdd08562e。隔离目录 cargo build --locked -p ft-server -p ft-cli 和 cargo test --workspace --locked 通过 232 项，1 项独立投资库用例忽略。SQLite 及 PostgreSQL 18 的 owner_check_test、owner_transfer_test 分别通过 scripts/verify/cash-page.py 和 associations.py。SQLite scripts/e2e/cli-e2e.sh 143 个断言全过。真实 R2 仍按用户要求留到上线前。
- [x] 7. 收尾。更新 Compose README、总览和导入功能地图，复核术语和命令。遵循现有来源身份要求，不新增通用规范。回退前清理在途计划并重新准备，不恢复旧暂存。观察未识别行和草稿数量。

## 收支查询的时区边界

- [x] 1. 思考。C 类测试补充。time-semantics 的跨月与夏令时边界已有日期计算测试，补充真实 CLI、HTTP 和双库存取。
- [x] 2. 计划。隔离工作区写入合成记录，比较两个时区的标识和汇总，检查首尾及秋季两个同名时刻。不改变产品行为。
- [x] 3. 拆分。运行日期筛选与月度汇总的正反例，偏差先定位再处理。
- [x] 4. 构建。按位置读取首屏取得总数，比较明细与单独查询的汇总。两次 01:30 通过流水 ID 区分。
- [x] 5. 审查。独立复核时间边界、临时会话及末尾新工作区隔离，无阻断。仅增加测试，不改变契约和 UI。
- [x] 6. 验证。2026-12-22 03:12 CST，HEAD 和基线 659f8a60d。隔离目录运行 python3 scripts/verify/cash-page.py，SQLite 和 PostgreSQL 18 的 cli_local_dates_test 全部通过。两项迁移变更严格校验和 diff 检查通过。
- [x] 7. 收尾。核对 time-semantics 和 CLI 用法，无功能、配置及通用规则变化。只覆盖服务与命令行，未模拟浏览器切换时区。可直接撤回测试。

## 导入前明确处理关联建议

- [x] 1. 思考。B 类。transaction-relations 要求 HTTP 或 Agent 在当前建议上决定，确认导入本身不表示接受。复用已验证的单对退款和转账建议，不涉及投资、自动合并、额外的 Compose 步骤或旧计划迁移。
- [x] 2. 计划。用户已授权设计 CLI，沿用 preview，批次 ID 绑定选择和账本版本。选择时只暂存，确认时在导入事务里复用账本的关联校验和合并。
- [x] 3. 拆分。先测明确接受、忽略、撤回至待处理，伪造或重复选择、旧预览、原收据和故障回滚。再接入参数、重算、存储和文档。
- [x] 4. 构建。CLI 先复现缺少决定入口。Rust 在预览计算关联、分页和筛选前绑定候选，确认在事务内按实际成员复验、合并、写收据。在线协议分别传待确认状态和新增正式流水、草稿数量。三端按返回值读取，详情界面单列在 compose-online-client。
- [x] 5. 审查。独立 5a 和 5b 按 codebase-degradation-review 调度 contract-design-review。修复已有流水建议缺少会话约束、HTTP 可接受位置数组和非字符串动作、预览时间缺时区。多组接受共用一次投影，复审无剩余阻断。核对产品、工程、权限、财务、错误反馈和最终差异。手工多备选和投资不在此步范围。
- [x] 6. 验证。2026-12-22 02:47 CST，HEAD 与比较基线 96bd2df5c。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked（230 通过，跳过 1 项投资专项）、scripts/e2e/cli-e2e.sh（142 条断言）、scripts/verify/cash-page.py 在 SQLite 与显式 FT_TEST_POSTGRES_URL 指向的 PostgreSQL 18 pair_groups_test 通过。覆盖 72 小时边界、批量接受、延后、忽略、跨会话和过期拒绝、故障回滚、原收据、计数及同批和已有对侧。python3 -B scripts/gen-identity.py --check、openspec validate --all --strict、git diff --check 通过。共享请求 JVM、Android 主机测试和 JS、Wasm 编译通过。iOS 编译与相关模拟器单测随完整界面验证，未跑原生设备交互。真实 R2 依用户决定留到上线前。
- [x] 7. 收尾。已更新命令技能、功能地图、合同与示例。明确选择仅适用于计划建议，未新增通用规范。服务和共享请求一同更新或回退，切换后重新预览。未部署，保留在途变更。

## 服务端和 Web 构建校验来源

- [x] 1. 思考。C 类。local-docker-deployment 规定允许的来源范围，Rust 只按请求头格式解析，公网 HTTP 和路径错误未阻止启动。
- [x] 2. 计划。复用原 HTTPS、本机和私有 IPv4 显式端口范围。每一项均合法才能启用跨源访问。配置错误在连接数据库前拒绝，不输出原值。无站点配置继续关闭跨源访问。
- [x] 3. 拆分。对照 Web 入口校验与 Rust 启动，检查合法列表、拒绝项、实际响应头与默认配置。
- [x] 4. 构建。先复现公网明文地址未阻止服务启动、无效主机未阻止 Web 构建。服务端配置只解析一次，跨源层直接使用已验证的来源。
- [x] 5. 审查。独立工程、部署、安全和契约复核发现默认端口、大小写、IPv6、非 ASCII 相似字符和数字结尾主机处理不一致。按浏览器标准形式保存允许的来源，补两端对照回归。复审无阻断。无页面、原生或共享请求逻辑改动。
- [x] 6. 验证。2026-12-22 02:02，HEAD 与基线 a03556fe8。隔离副本 cargo build -p ft-server --locked、cargo test --workspace --locked 通过 230 项，投资专用测试忽略。python3 -B scripts/verify/web-origins.py 通过，验证无效配置拒绝启动、未建库、错误日志不回显来源，合法列表与空配置实际请求头正确。Web 构建脚本 unittest 16 项通过。Chrome 1280×800 从 http://localhost:29666 预检并读取 127.0.0.1:29665/healthz 成功，未授权的 127.0.0.1:29666 被浏览器阻止，符合预期。未执行 Linux 生产打包或部署。无存储行为变化。OpenSpec 43 项与 git diff --check 通过。
- [x] 7. 收尾。更新部署与验证说明，修正 Web 部署脚本默认值说明。无功能地图或通用规则变化。上线前检查站点列表，配置错误需纠正后重启。服务与构建脚本可一起回退。

## 导入前规划关联

- [x] 1. 思考。B 类。statement-import、transaction-relations 要求多个文件和当前账本统一规划。现实现只在写入后匹配，预览无法说明会产生的建议。
- [x] 2. 计划。先让服务端和 CLI 使用同一份候选，使用既有发现条件，保持未决定时只写建议。后续再接入在线详情与决定。不得将转账建议自动确认。
- [x] 3. 拆分。先验证 CLI 多文件、既有流水、72 小时边界和确认前无业务写入，再验证原计划提交、重试及候选失效。
- [x] 4. 构建。先复现 CLI 退款预览无建议。共用发现逻辑，暂存端点、版本和配对结果。确认按实际写入事实复验，无决定的关系仍为待确认。
- [x] 5. 审查。独立工程和契约审查发现 CLI 预览与收据行引用不同，失败回归复现，统一沿用会话内行引用。密集转账改按目标账户或币种与精确金额索引。复审无阻断。当前小步未修改 UI。
- [x] 6. 验证。2026-12-22 01:55，HEAD 与基线 b0e20068a，隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 230 项，投资专用库测试忽略。scripts/e2e/cli-e2e.sh 的 SQLite 回归 142 条断言通过。scripts/verify/cash-page.py 在 SQLite 和本机 PostgreSQL frozen_pair_test 均通过，覆盖多文件、更新与退款、已有流水、72 小时与多 1 秒、来源引用、对侧修订改变后的整批回滚。SQLite 调试构建，3,000 笔同时间不同金额的合成转账，经 ft import prepare 后仅测 preview，索引前 1.326 秒，索引后 0.213、0.238 秒。非生产容量结论。OpenSpec 全部 43 项和 git diff --check 通过。
- [x] 7. 收尾。更新 README、CLI 技能与功能地图，沿用既有关联验收。发布或回退须重做本次临时预览，不迁移旧暂存。真实 R2 仍留作上线前检查。
- [x] 单对建议的显式决定、预览投影和确认应用见「导入前明确处理关联建议」。在线详情的待确认建议见 compose-online-client。

## 导入收据的关联结果

- [x] 1. 思考。C 类。导入确认只保留逐行结果，关联查询始终为空。按 statement-import 的待确认退款和跨文件转账场景，收据应区分实际生成的建议和已确认关系。
- [x] 2. 计划。仅记录同一事务新建的关联及提交时状态，按原收据查询。保留已有权限、分页和原键重放。预览规划和接受决定另行实现。
- [x] 3. 拆分。先用 CLI 导入退款和转账，再查原收据及之后的关联决定。
- [x] 4. 构建。先复现导入已生成建议但原收据无关系结果。匹配器返回实际创建的 ID，在同一事务按工作区和 ID 集合保存状态，数量不符时回滚。
- [x] 5. 审查。独立工程与契约复核发现返回流水锚点会产生三端不接受的跳转引用。失败回归复现后只保存关联 ID，通过复审。无 UI 改动。
- [x] 6. 验证。2026-12-22 01:38，HEAD 与基线 6290fd65f。隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 230 项，忽略投资专用库测试。scripts/verify/cash-page.py 在 SQLite 和本机 PostgreSQL rr_final_test 均通过。CLI 实际导入，接受或拒绝建议后原收据仍返回当时的 draft。故障注入确认关系结果写入失败回滚流水、关联、账本版本、收据，客户端未取得收据时返回 result_unknown。:client-operations:jvmTest 通过，覆盖关联标识超出 JS 安全整数范围。OpenSpec 严格校验与 git diff --check 通过。
- [x] 7. 收尾。未改变命令或数据库结构。收据记录提交结果，后续操作不重写历史。回退服务端即可，历史收据不补写。不新增通用规则。整体导入关系规划仍在途。

## 银行跨境汇款分类

- [x] 1. 思考。C 类，cash-record-classification 已要求保留跨境汇款。银行摘要漏掉子类型，外币字样会误判换汇，工行信用卡还会截断摘要。
- [x] 2. 计划。只使用业务摘要，保留方向。明确汇兑和费用仍按各自业务处理。不改金额、收据、匹配规则或历史数据。
- [x] 3. 拆分。先验证建行表格与工行 PDF 的正反例，再检查 CLI 导入和流水详情。
- [x] 4. 构建。先复现普通转账误分类与 PDF 摘要截断。保留完整汇款摘要，费用优先，按明确的货币兑换业务识别换汇。
- [x] 5. 审查。独立工程复核发现信用卡摘要带手续费、购汇等后缀时会把业务词拼进交易对方。新增失败回归后修正并通过复审。无接口、界面或客户端修改。
- [x] 6. 验证。2026-12-22 01:32，HEAD 与基线 310cc53ac，隔离副本 cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 通过 230 项，投资专用库测试忽略。scripts/verify/cash-page.py 在 SQLite 与本机 PostgreSQL remit_final_test 均通过，含 ft import run 后 ft cash record 验证美元、金额、方向及跨境子类型。未读取真实账单。OpenSpec 严格校验和 git diff --check 通过。
- [x] 7. 收尾。复核功能地图与既有分类主规格。恢复原验收，无通用规则或命令变化。可回退解析代码，已导入事实不随版本回退。整体迁移仍在途。

## 助手只支持 v3

- [x] 1. 思考。B 类。服务端目录、三端请求与本地确认卡需要同步收紧。用户明确删除旧格式，保留当前会话、写入授权和原操作收据。
- [x] 2. 计划。以 shared/ledger-assistant 为准。沿用模型配置、流式反馈、上下文预算、现有脚本与权限，不改投资、界面或数据库结构。
- [x] 3. 拆分。先验证旧请求与旧草稿不能进入当前流程，再验证 v3 工具、历史压缩、原卡片恢复和确认写入。
- [x] 4. 构建。先复现旧请求、旧工具、顶层草稿及缺少策略字段仍可继续。服务端统一校验推理和压缩的历史调用与结果，三端只执行 v3，确认卡从当前消息恢复。删除已废弃的展示分支和资源。
- [x] 5. 审查。独立工程、授权与契约审查发现策略字段缺失时默认启用和历史结果缺少对应调用，均已修复并复审。复核 UI 复用范围，现行界面和操作不变。工作区、写入确认和未决收据保持隔离。
- [x] 6. 验证。2026-12-22 01:27，HEAD 与比较基线 8937a3963，隔离副本排除其他在途改动。cargo test --workspace --locked 通过 228 项，投资专用库测试未运行。cargo build -p ft-server --locked 通过。scripts/verify/assistant.py 使用本机 HTTPS 模型替身及仅测试副本信任的证书，验证拒绝旧协议、流式工具调用和工作区隔离。无数据库变更。Gradle :shared:testAndroidHostTest 878 项，:client-operations:jvmTest 30 项，:business-contracts:jvmTest 3 项，JS、Wasm 和 iOS 编译通过。:shared:iosSimulatorArm64Test 助手相关 36 项通过，本机缺少指定 iOS SDK，隔离构建直接链接缓存 SQLCipher。Chrome http://127.0.0.1:29658，1440×1600，助手导航、工具面板、在线查账、单次确认记账与刷新恢复共 3 项通过，无意外请求失败。未联调外部模型或原生设备。openspec validate --all --strict 和 git diff --check 通过。
- [x] 7. 收尾。主规格、变更、README 和功能地图统一为 v3。决策限于助手，不新增通用规范。需同步回退服务端和三端，旧格式不迁移。整体迁移仍在途，未发布。

## 按操作键查收据

- [x] 1. 思考。B 类，终端与三端查询同一收据使用两条路径。重复键经字典合并可能误取其他操作。
- [x] 2. 计划。按 D13 删除旧路径和别名，保留查询参数原值及已有授权边界。无存储和 UI 变化。
- [x] 3. 拆分。先复现重复、别名和旧路径，再统一读取、路由清单与 CLI 断线用例。
- [x] 4. 构建。真实接口先复现 9 处查询差异。终端共用查询参数编码，旧路径退役，更新路由和入口清单。含保留字符的导入键在中断后可找回原结果。
- [x] 5. 审查。独立 5a、5b 工程、财务、授权与契约检查发现请求头可写入含内部制表符的操作键，查询却拒绝。实测记账返回 200、导入确认进入批次校验。改为共用操作键规则，双库验证拒绝、不生成收据且版本不变，最终复审无阻断。无 UI 改动。
- [x] 6. 验证。2026-12-22 00:58 CST，HEAD 和基线 a79d5b25b，隔离在途改动。cargo build --locked -p ft-server -p ft-cli、cargo test --workspace --locked 225 项通过，投资专用 PostgreSQL 1 项忽略。scripts/verify/run-all.sh 通过，含 HTTP 158 和 CLI 142 项，cash-page.py 在 SQLite 与本机 PostgreSQL 18 receipt_final_test 通过。gen-routes.py 和 gen-entrypoints.py --check 通过，OpenSpec 严格校验、链接及 diff 检查通过。
- [x] 7. 收尾。同步功能地图、Compose README、查询规格和 D10。原有操作键术语适用。D13 已明确无兼容要求，无新通用规则。CLI 和服务端成组回退，无数据迁移。与投资有关的未完成项保留，未整体归档或部署。

## 收支命令结果复核

- [x] 1. 思考。B 类，记账、转账、编辑的响应处理有分歧，可能误报已提交或未提交。只调整 CLI，不改变服务端写入。
- [x] 2. 计划。以原操作键读取一次为边界，服务端确认收据才报告成功。沿用用户授予的 CLI 契约决定权，移除空的旧账户字段。
- [x] 3. 任务拆分。真实 CLI 代理先复现冲突与嵌套未知，再验证不重发、操作身份、最终账本和输出。
- [x] 4. 构建。合并收据校验、原键查询和结果未知处理。编辑使用具名字段，不按旧账户结构填充。导入保留批次校验。
- [x] 5. 审查。独立 5a、5b 发现普通 409 不能证明未写入、成功收据与失败原因矛盾。均已改为按键查询，验证查询缺失及两次响应都矛盾时的退出码、键与实际金额。复审无阻断，无 UI 改动。
- [x] 6. 验证。2026-12-22 00:22 CST，HEAD 与比较基线 02f836175，隔离本步改动。cargo build -p ft-cli --locked、cargo test --workspace --locked 225 项、scripts/verify/run-all.sh、SQLite cash-page.py 和 CLI 端到端脚本 142 项通过。投资专用 PostgreSQL 测试未运行。无数据库和存储改动。OpenSpec 全部 43 项严格校验和 git diff --check 通过。
- [x] 7. 收尾。同步账本 CLI 主规格、功能地图与 Compose README。用户确定的进程内查询与无兼容层原则已覆盖，无新增通用规则。回退 CLI 时不重放旧操作，不部署。

## HTTP 请求诊断

- [x] 1. 思考。沿用 A 类迁移，按 shared/deployment-diagnostics 恢复请求关联和错误上报。响应已开始、独立队列任务和进程终止不在请求恢复范围。
- [x] 2. 计划。由服务端生成编号，跨域暴露，路由只记模板。日志和上报仅保留允许字段，使用本机接收端验证。
- [x] 3. 任务拆分。先复现浏览器登录没有请求头、会话预检缺编号、阻塞和嵌套任务无法归属请求、解析服务日志过滤不匹配。
- [x] 4. 构建。生产构建允许栈展开，响应前的 panic 统一返回 500，业务错误沿用原合同。直接处理和等待中的阻塞、异步任务共用诊断上下文。上报队列有界，超时或失败不影响响应。
- [x] 5. 审查。独立 5a、5b 检查安全、工程、契约和差异。修复旧日志过滤使敏感字段测试失效、数据库原始错误泄露、阻塞和预览任务异常漏报，复审无阻断。无 UI 改动，三端业务合同不变。
- [x] 6. 验证。2026-12-22 00:07 CST，HEAD 与基线 6dc850e23。隔离本步内容 cargo build --locked、cargo test --workspace --locked 224 项通过，暂停的投资库 PostgreSQL 测试 1 项未运行。gen-routes.py、gen-entrypoints.py --check、scripts/verify/run-all.sh、parse-worker.py、session-expiry.py 通过。PostgreSQL 18 专用 _test 库 workspace-matrix.py、associations.py、cash-page.py 通过，后者覆盖排队预览，万笔分类删除 P95 528 ms。OpenSpec 43 项及 git diff --check 通过。
- [x] 6. 浏览器。Chrome 390×844，http://127.0.0.1:29658，运行 compose-deployment-diagnostics.e2e.ts，密码错误及成功登录进入账本，401 与 200 的编号、构建版本及服务日志对应，控制台和网络无意外错误。截图 login-rejected.png、ledger.png 留在隔离测试输出。compose-startup-diagnostics.node-test.mjs 六项通过。
- [x] 7. 收尾。更新部署说明、功能地图和实现边界。沿用既有诊断规则，无新增通用规范。回退服务与构建配置时一并还原，观察访问日志和错误事件。仅在本机验证事件投递，正式代理和真实接收端上线前验证。未部署，迁移变更未归档。

## 规格差异修复

- [x] 1. 思考。按 A 类继续迁移。复查八项差异，投资暂停，优先修复导入财务事实、自动建议及访问边界。
- [x] 2. 计划。按主规格区分异常行、缺类型草稿和正式收支，按用户决定限定无账号证据的建议、注册反馈和工作区归属。
- [x] 3. 任务拆分。分类与草稿、账号证据与候选排序、注册及登录、请求诊断分别用失败回归驱动，逐项复核工作树中既有改动。
- [x] 4. 构建。先复现按符号定类、异名与登记账号漏配、指定邮箱取得成员权限、数组登记别名以及预览列表泄露完整账号。修复分类和转账规则，注册与会话同事务，预览列表与详情分离。独立脚本重算脱敏样本，只改变关联对和候选，逐笔复查新增 10 组转账及移除 1 组缺类型退款。部署诊断另验。
- [x] 5. 审查。独立 5a 工程、范围、隐私与 5b 契约复查通过。阻断项包括账号登记数组和列表携带账号，已用反例验证。候选首选被占后从原命中时刻再选，防止重复遍历早期异额流水。登记失败不推进版本。分类影响查询保留工作区隔离、去重和删除过滤。无界面设计变化。
- [x] 6. 验证。2026-12-21 23:58 CST，HEAD 与基线 5904c80c2，隔离本步暂存范围。cargo build --locked、cargo test --workspace --locked 222 项、gen-routes.py 和 gen-entrypoints.py --check、scripts/verify/run-all.sh、OpenSpec 全部 43 项严格校验与 git diff --check 通过。SQLite、PostgreSQL 18 专用 _test 库运行 workspace-matrix.py、associations.py、cash-page.py，覆盖真实 CLI、HTTP、失败回滚和性能。PG 万笔分类删除 P95 超过 1000 ms，改为按收支 ID 集合筛选后，35 轮影响查询 P95 59 ms、删除 606 ms。
- [x] 7. 收尾。同步认证和转账主规格、功能地图。用户确定的注册反馈、工作区权限和建议条件只适用于对应业务，无新增通用规则。回退成组还原客户端合同与服务，不追改账本。观察密集建议和分类延迟，投资暂停，迁移变更保持进行中。

分级：A（完整变更）。七阶段按 AGENTS.md 执行，构建阶段按阶段门禁推进，不设并存迁移期（D6）。

范围提醒（D1/D4/D5）：**前端代码不改**。`shared/presentation`、`cashImportWorker` 不在本变更的改动面内，但目标形态已定为在线优先：Compose 的端侧导入能力**冻结**（不新增格式、不改规则、不放宽校验），其迁移由后续独立变更完成。本变更的构建面是 `ft-*` crate 与部署配置。

D5、D12 以 Rust 在线批次为唯一现金导入链路，客户端退出写集计算后同步移除旧接口。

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
- [x] 由 Rust 统一解析、账户建议、预览和确认（D5）。
- [x] 暂存介质与 TTL 已确认（D11）：沿用既有 `FT_IMPORT_STAGING_*` 配置，`memory`/`r2` 显式选择，TTL 默认 1800 s 且上限 1800 s，清理 30 s/100 条，R2 键位与 CAS 不变。
- [x] 消费者顺序确认：先 Rust CLI 全量切换，Compose 在其迁移变更中接入批次链路；两者都消费同一服务端链路，故本项不阻塞服务端实现。

## 3. 任务拆分

- [x] 关联建议的候选过期时，先证明当前无法整组拒绝，再覆盖拒绝、旧标识与旧预览失效、修订上限、缺失成员和收据失败回滚。按现有 A 类迁移执行双库测试，限定固定成员组，不改变财务合并条件。

- [x] 跨批次同交易号的账单更新。先复现原文变化仍报重复，再测手填保护、固定字段冲突、恢复、延后、原键重放、写入失败回滚和确认计数。沿用 A 类账本和收据风险验证。

- [x] 同批次可靠编号重复时覆盖较新版本在前、在后、时间相同、完全重复和金额冲突。验证原文选择、处理明细、分页、暂存恢复及双库写入。按既定异常行规则同步微信缺单号与未知行业务场景。

- [x] 独立复审在 CLI 性能预热中发现 ft account list --limit 20 已不受支持，实际命令退出码 2。按正式账户列表契约修正场景并运行全部九项，保留现有采样、预算及账本分页限制。

- [x] 普通流水写入只走正式命令。先用双库接口测试覆盖旧入口写消费和单边转账，再收窄投资资金入口，迁移故障、回滚、并发重放及浏览器用例。

- [x] 复现普通账户缺修订、缺操作键仍能改名或删除，覆盖两条 PATCH 路由、空 DELETE、并发冲突、账户创建收据以及投资账户隔离。CLI 和 Compose 走同一写入服务。

- [x] D15 账本读取。删除只返回前 500 笔的整份快照入口，用双库分页、旧版本和会话失效验证替代，PostgreSQL 在读账户时阻塞并插入并发改名，检查返回行和版本一致。

- [x] 认证与导入结果恢复。用大于 2 MiB 的普通 JSON 请求和真实 CLI 断开响应复现，覆盖写入后查原收据、收据不完整、结果未知和同键接续。独立审查及双库验证包含正常大文件上传和登录。

- [x] 本机等价性检查先验证缺失、非本机及非测试库地址会被拒绝，验证差异报告不会输出原文。仅在本机比较 14 份原始和脱敏账单，双库各 4 轮，保留汇总。

- [x] 用户确认所有可定位的账单异常行统一跳过。覆盖混合行、全异常行、文件结构错误、跨格式原因、双库确认、暂存恢复和浏览器处理明细。方向缺失与矛盾沿用同一机制。

- [x] 工行信用卡双币交易合法。先复现 PDF 只取人民币、工作簿优先交易金额及缺列误选，再验证两个结算方向、退款、原文与账户币种要求。沿用 A 类合同、独立审查和双库回归。

- [x] 工行解析测试及生成 PDF 的脚本出现与旧调试记录相同的完整账号。先扫描确认范围，再以合成数据保留双币、千分位、卡号尾号、退款及分页用例。仅清理当前版本，历史清理需另行授权。

- [x] 银行借记原币先用实际 CLI 复现美元记成人民币，再验证解析、缺币拒绝与补币、同额不同币种、账户余额、无编号重传、双库和在线合同。

- [x] 无编号银行账单按主规格验证 2→3 次的完整与未知范围、可变名称交叉、同批多文件、重传、草稿候选与处理后再导入，使用真实 CLI、在线合同和双库。

- [x] 建行无交易编号的同文件重复消费。CLI 实测两笔各 28 元只预览和保存 1 笔。先补 CLI 和在线计划回归，检查两笔均出现、单项选择互不影响、重传不新增、跨卡不合并。跨文件范围不确定的处理另验。

- [x] 入口盘点由 Rust HTTP 和 CLI 源码生成。对照 routes.implemented 与 budgets.json，覆盖同一路径串联的多个方法。去除旧 ABI 和已删除操作的绑定清单，保留 CLI 测量基线。

- [x] 执行 D12。Compose 共享会话、Web Worker、KMP 旧导入计划退出后，清除旧写集路由、请求与结果类型、原本机恢复分支及语料，保留在线会话提交后按原操作查询。先验证新门禁失败，验证双库写入边界、入口清单与在线导入。

- [x] 手工转账按原命令返回操作 ID 与收据。按用户决定补齐同币种额外到账金额及跨币种缺到账金额的零写入验证。

- [x] 收支维护。先验缺少 edit、plan、candidates、commit，再验证编辑与主动添加关联、版本过期、计划查询和提交后重读。

- [x] 按用户决定统一恢复非投资 CLI 的原命令与业务 JSON，遵循已确定的例外。先覆盖双密码输入、私有会话、显式工作区冲突、成员管理、邀请预览与接受，再接入账户详情、转账及编辑关联。

- [x] 按用户决定恢复账本助手。以旧 Kotlin 后端、现有 Compose 会话及工具合同为基准，测试未配置、错误配置、上下文、分段输出、工具、授权边界和流中断。仅用合成账本及本地模拟模型。

- [x] 预览并发回归先占满四个名额，验证两端排队、原会话权限、任务失效和最终结果。Web、Android、iOS 共用轮询实现，沿用现有处理中状态，CLI 不新增操作。

- [x] 确认只暂存解析结果、逐行原文、摘要和会话所需信息。验证 CLI 默认和多币种建户、追加保留、预览和确认阻止缺币种入账。

- [x] 对照隔离解析进程和暂存格式。先用缺少方向的微信转账验证暂存输出丢失标记和来源位置，再验证完整往返、隐私边界、行数限制、计量和双库导入。

- [x] 在线预览确认、行决定、文件重试与结果恢复。双库覆盖账户改名、重复和并发提交、跨会话、故障回滚与错误定位。

- [x] 修复紧凑时间漏行并校正随机账单的独立预期。覆盖 CSV、XLSX、混合输入和本地与 UTC 跨年边界。

- [x] 导入时筛选退款和转账建议。CLI 复现普通收入、自由备注、红包、充值、跨账户退款和转账超时误配，验证工行两种转账摘要。

- [x] 跳过缺少方向的微信普通转账并在处理明细解释原因。验证同文件正常行、同一订单、纯异常文件和中性收支不受影响。

- [x] 仅对仍缺报价的美股按顺序调用 Cboe、Nasdaq 和可选的 Finnhub。覆盖来源优先级、时区、价格精度、可选密钥和重定向防护。

- [x] 在分批前合并证券代码别名，迁移证券五分钟收盘价和 Yahoo Chart 备用报价。先验证同一证券多种代码跨账户去重和原值保留，再验证时段、尾部合并、缺失、故障和取消。

- [x] 批量读取加密资产的美元报价。按旧版九个标的建立受限映射，在本地 HTTP 验证批量去重、精度、缺失、重复键、状态码、响应大小与截止时间。与汇率复用请求限制。

- [x] 保留缺少可靠本方账号及流水号的银行账单内每次真实出现。同一文件内两行内容相同也保留两笔，重传同一文件和确认后重导不增加笔数。用 CLI 验证预览、处理明细、入账和重放，并按独立来源行计算脱敏语料预期。

- [x] 将支付宝不计收支的信用借还按资金流出保存。复现正数还款从预览到入账方向错误，覆盖零值、已有负号、精确小数、失败过滤、分摊和来源原文。

- [x] 微信和支付宝分别要求对应的平台交易号列，商户单号不能替代。缺列或重复列拒绝文件，行内缺号、占位符或超长编号只跳过该行。

- [x] 合并来源身份草稿时一并采用所选账单的收支公共信息。双库先复现 merge_into 与 apply_source 无法一起提交，再验证按实例保存、人工保护、固定字段、陈旧计划、失败恢复和同键重试。

- [x] 按估值时刻的 UTC 日期查询并缓存有向汇率。先用本机 HTTP 夹具覆盖跨日、前五天回退、反向币种、精度、缺失缓存、异常输入、响应限长和取消，再与行情调度和逐项估值串联。

- [x] 在同一截止时间内分批获取行情与汇率。先验证快照阶段耗尽预算、同批部分成功、数据源互不等待、并发限制与取消释放，随后接入 ft-core 的持仓估值。外部数据源和 HTTP 后续接入。

- [x] 用 Rust 按账户持仓计算当前估值、报价状态和展示币种金额。使用既有持仓重放结果，先验证归一化去重、现金、报价时间、汇率缺失和十进制精度，再核实隔离失败。实时报价获取、组合汇总、周期表现及接口切换分别验证。

- [x] 验证投资流水在同一读事务内按筛选选页。先在正式表结构复现缺少双库选页入口，再覆盖时间精度、同刻续页、跨工作区、停用账户、字面筛选和版本冲突。CLI 输入输出未定，暂不替换共用路由。

- [x] 合并身份草稿时同时保留指定账单更新的当前信息。验证按实例处理、合并目标唯一、过期和跨流水拒绝、事务失败、重放及预览和收据计数。

- [x] 支付项无法唯一对应时合并身份草稿并保留原分摊。双库验证缺少来源分摊金额和同账户同额多项，没有对应的引用保留在父流水。原财务矛盾、目标状态、问题正文和重复提交均须保护。

- [x] 合并身份草稿时保留其他流水指向双方的关联候选。覆盖草稿和正式目标、唯一支付项及父流水引用、相同证据去重、冲突、关联组变更、重放和回滚。双方直接参加的关联及资金关系仍须另行处理。

- [x] 按账户重放已排序的规范投资事件。对照投资事件模型、投资管理架构与旧 InvestmentProjection，验证本位余额、交易方向及费用、成本释放、快照、币种冲突和精度边界。只做领域计算，不修改 CLI、HTTP 或数据库。

- [x] 按收据 ID 读取正式命令结果并分页查询流水和关联明细。用真实合并收据和追加测试结果对照操作键读取，覆盖分页、访问边界、当前归属和大计数。

- [x] 把记账与转账的跨端验收切到 Rust 单笔命令、失败收据和原键恢复。旧测试依赖已删除 Kotlin 服务、调用无操作键的旧入口而跳过。保留精确金额、成功及拒绝数量和单次提交要求，覆盖不同类型与币种的双向转账。

- [x] 用真实分类目录、改名、排序、批量分类和删除响应验证 Compose。替换因旧服务样本缺失跳过的四项验收，核验提交时的目录修订与删除影响、父分类改名、清除和重复设置。

- [x] 用 Rust 真响应验证账户命令、收支与投资账户列表和三种角色的账本选项。旧测试因缺少已删除服务的样本跳过。验证工作区请求头、请求正文、版本与操作键、收据、选项顺序和角色。正式界面经 cash-ledger/catalog 获取选项，移除无调用方的错误客户端请求，旧服务端兼容端点单独验证。

- [x] 接通同工作区独立身份草稿到已有流水的预览、提交与 Compose 收据。先用实际导入、两个目标状态及手填冲突复现缺失动作，覆盖来源、问题和候选变化、写入失败及同键重放。关联组与组合操作仍需单独验证。

- [x] 验证身份草稿合并前的固定财务事实与支付项对应。先实现独立计算，覆盖金额精度、时刻、账户、币种、粒度、占位项和一对多、多对一歧义。后续接入合并事务及引用迁移。

- [x] 支持来源身份不明确的草稿另存为一笔收支。恢复现有 create_independent 选择，不推断原文身份。验证无绑定、别名、多个问题、当前证据冲突、提交重验、收据恢复，覆盖只确认和同时转正式。

- [x] 验证账单更新保留手填收支备注且来源流水保存账单值。旧 Compose 集成仍依赖已移除的服务样本。重放正式流水无手填、已有手填、人工清空、显式修改四种请求，对照预览的 entry、成员和保存后详情，检查原文、保护标记及收据。

- [x] 恢复在线维护计划按状态翻页。SQLite、PostgreSQL 18 对有效的分摊计划读取 /items 均返回 mutation_plan_not_found。覆盖已替换和已提交的计划、工作区限制、筛选、分页及非法参数，验证转账和草稿。

- [x] 按投资流水身份读取详情、来源摘要和有效银证转账。先复现组合 ID 无法读取、响应与客户端缺字段，再验证双库身份隔离、金额、受限证据、生成代码与三端构建。

- [x] 投资事件批次、版本和收据在同一事务写入。先复现后行失败残留前行、非法金额变空、标的和费用资产丢失，再验证双库并发重试、撤权、写收据失败回滚及原命令。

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

- [x] 来源币种只随本人导入上下文返回。同工作区其他编辑者、过期和关闭的会话不能读取。补币种仅接受 items 命令。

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

- [x] D11 解析结果先复现 r2 启动拒绝，再覆盖配置、条件写、完整性、过期、服务重启与失败恢复。分开记录本地测试与真实存储桶的验证边界。

## 4. 构建

- [x] 失效联合建议先在两库复现无可用操作。分开检查完整性和接受资格，拒绝按当前所有成员生成预览，不再要求先通过合并试算。旧标识、未完整的组和不可递增修订仍不可写。

- [x] 跨批次账单更新先复现 CLI 预览遗漏，按可靠订单、固定财务字段和原文比较生成计划。保护手填与明确清空，默认采用或显式稍后处理。原流水、成员、收支、自动建议和收据在工作区写锁内提交。按原文摘要复用相同待办。先保存变化再计算新增或更新流水的自动建议。

- [x] 按文件归并一个订单的来源版本。原文一致保留一笔，固定金额、时间、类型、账户、组成项或原文字段集合冲突整组跳过。按实际选中的来源行排序并冻结预览。CLI 从已打开的同一文件读取元数据和内容。更新暂存版本，不迁移旧批次。

- [x] CLI 性能采样直接执行 ft account list。账本分页仍使用 --limit 20。

- [x] 收窄 POST /cash-records。回归先复现消费和单边转账把版本从 10 推到 12，复审又复现错误币种及方向写入。正式命令与投资现金流共用事务内账户读取。冒烟、故障、CLI、浏览器和原子性用例均改走正式命令，移除旧成功模拟。

- [x] 普通账户写入统一使用工作区、操作键和收据，更新与删除需要修订。拒绝以数组代替字段，投资写入口只接受投资账户。账户创建 CLI 验证回执及提交值，保留原 JSON 形态。账单差分只比较导入收据。

- [x] D15 账本分区。移除整份快照入口，版本、授权和分页在同一只读事务中读取，按原列排序。游标采用 Base64URL，绑定工作区、版本、分区和末行，响应上限包含游标。

- [x] 普通请求保留 2 MiB 限额。账单上传按独立字节预算处理，密码散列在有并发上限的阻塞线程执行。CLI 导入默认按预览 ID 生成确认键，遇到无效收据或中断只按键查一次，未确定时输出批次和操作键。

- [x] 本机等价性对比使用独立临时库并清理，按原键逐侧比对收据。修复 PostgreSQL 在重叠账单查询超过 60 秒的问题。全量语料生成使用启用 lxml 的 openpyxl，保留单元格首尾及纯空白文本。

- [x] 工行信用卡表格和 PDF 按入账金额和币种记账，保留两组原文。由 Rust 统一校验可定位行，RowIssue 贯穿解析、暂存、计划与处理明细。异常行不进入账户分组、分摊、预览、入账与统计。此前已确认的待分摊、疑似重复等业务草稿保持不变。暂存版本 4 拒绝旧批次。

- [x] 银行借记账单按币别或币种记录原币，原文保留空值和未知币别。无效行仅进入处理明细，不参与分组、账户补币与重复判断。CLI 预览和翻页返回 currency，Compose 继续沿用已有补币流程。暂存版本 3 拒绝沿用固定人民币的旧结果。

- [x] 工行合成测试只调整输入文本和对应断言。信用卡与借记卡的号码、时间、姓名、交易场所、摘要、金额和余额使用合成值，保留两种换算方向与卡号分组。同步替换加密 PDF、退货及原文验证使用的样本。

- [x] 无编号银行流水的跨文件出现次数。建行 CSV 和工作簿解析全量标题、本方卡号、日期、序号与行范围，只有整组内容可比时才按次数补记。已有绑定、草稿原因与候选共用确认事务。原文件、密码不随范围保存。暂存格式 v2，旧预览重新准备。

- [x] 无编号银行账单按文件逐行区分重复次数，映射、预览、选择与保存重用同一顺序。已识别本方的银行流水首次出现沿用原标识，后续相同内容各自保留。无本方依据的文件行和可靠交易编号沿用原规则。Web、Android、iOS 与 CLI 均消费服务端结果，未改界面和参数。

- [x] D12 删除旧写集提交、状态、收据和临时诊断四个接口、Kotlin 写集模型及本地批次恢复。三端共用在线确认与收据恢复。拒绝版本 2 的本地批次引用和其他操作的收据，保留原操作键，不清理设备数据。确认前允许退出，提交后等待结果。HTTP 路由与入口清单共用方法提取，补齐 8 个串联方法，无运行时新增入口。

- [x] 恢复 cash transfer 与原收据。先复现缺命令及小写币种被拒，复用创建收据与账户查询，支持时分输入。同步现金账户模型生成文件，修复 gen-identity.py --check 提示的缺失。

- [x] 终端按原命令读取现金账户目录、单账户分币种余额和可关联的支付项，编辑前预览，按指定版本提交。服务端按正式支付项累加，重复金额字段直接拒绝。先复现列表拒绝工作区、缺少编辑命令、旧输出缺失空字段及不明确的写入结果未查收据。

- [x] 身份与工作区先复现缺少 --password-stdin、旧退出覆盖新登录及同令牌切换后残留，补齐原命令、状态文件锁与原子替换。

- [x] 助手按原配置启用 HTTPS Chat Completions。模型配置不全会拒绝启动，缺省时返回 503。CLI 只查策略。恢复回合日期签名、分段正文、受限工具请求、摘要及明确的模型容量错误。模型密钥仅在服务端。

- [x] 服务进程以共享信号量限制 CLI 和 Compose 同时生成 4 个预览。排队返回 202，客户端保持原登录会话轮询，CLI 只展示最终 JSON。完成后短时保存引用，失败无需消费任务。

- [x] CLI 支持建户时重复传入币种，省略用 CNY。追加时读取当前修订，保留原币种并校验回执。CLI 与 Compose 的预览发布、确认写入均在服务端检查账户及所需币种。客户端对缺币种的提示和操作单独验证。

- [x] R2 通过 object_store 和现有 HTTP 客户端存取解析结果及预览，按数据库引用验证内容。版本与摘要合计 101 字符，符合两库 128 字符上限。未新增数据库迁移。独立版本只做条件创建，过期读取拒绝，旧版本在数据库明确提交后清理。

- [x] 解析结果沿用进程帧的四项行结构。暂存按相同格式计量，避免复制每一行原文。补齐 parse-worker.py 对缺方向标记和私有字段的断言。

- [x] 在线导入共享请求和 Rust 实现。按文件重试，预览支持单行决定、分摊和整笔修改。提交时按原计划校验版本、账户及币种，一次写入流水、结果和收据。未知结果按操作键恢复。按本人收据读取结果及本批待确认。正式入口由客户端变更切换。

- [x] 账单解析按输入精度展开连续日期时间，按统一时区检查日历和时间，异常行保留在处理明细。差分生成器独立计算有效流水身份。

- [x] 只在导入写事务中为有效端点生成单对建议。保留决定与人工关联，不从自由文本猜测交易类型。按来源列检查切片 3 组及全量 159 组。保留工行 12302.04 元“转帐”入账。排除 20000 元银证往返、200 元转账退回与红包、超过 72 小时的 100 元转账。备选另排除无对方与时间倒置，修复 22 组退款类型。

- [x] 从来源分组前排除缺方向的微信普通转账，保留原始金额供处理明细查看。预览、去重、待分类计数和月汇总不含该行。补齐单行、混合文件、同订单和提现对照。

- [x] 先复现 Cboe、Nasdaq 无报价。按美股市场和来源优先级请求，日期、金额无效或证券代码冲突时继续查下一来源。Finnhub 通过敏感头显式注入，可不配置。

- [x] 证券代码在分批前去重，保留账本原文。失败回归覆盖代码别名、主源缺失与超时、备用源最新时刻、来源代码不符和部分成功。行情先按交易日和时段过滤，再合并末尾的五分钟行情。

- [x] CryptoQuotes 沿用 Kotlin 的九个固定 ID，批量查询美元价，保留十进制原文和接收时间。五项本地 HTTP 回归先失败后通过。报价与汇率共用限制重定向、重试、响应大小及重复键的处理。

- [x] 无账号和流水号的银行账单按渠道、文件摘要和来源行位置生成文件内标识。先以真实 CLI 复现三项失败，再对脱敏建行文件按行独立计数复现全量门禁的三处少计。修复后每笔单独保存，相同文件重传不增加流水。

- [x] 复现支付宝不计收支的 100.10 元信用还款及两笔组成金额在预览、确认后均为正数。导入时按还款资金流出规范化，保留原始正数和交易类型。账单中的零元组成项在非零还款时留空待分摊。直接保存和转正式会按来源检查负数分摊。

- [x] 复现微信第二行只有商家订单号、交易单号为 -- 时 prepare、preview 和 run 都成功且 run 实际写入。平台列名、空白、占位值、超长编号与跨渠道错列先失败。CSV、XLS 和 XLSX 共用逐行校验，在过滤状态或金额前拒绝坏行，保留来源原文。

- [x] 身份合并和账单公共信息。两库先复现 merge_into 与 apply_source 组合返回 400。复用来源内容、账户属性及分类校验，将所选公共信息写入目标收支，保留原流水、状态和独立恢复值。不替换原文、金额或分摊。

- [x] 汇率查询先以缺少 FxRates 入口失败。按 UTC 日和有向币种对调度，使用固定 HTTPS 地址，限制响应和缓存大小。原文解码后复用 ft-core 正汇率校验。重复币种先复现错误取后值，改为拒绝整份歧义报价。

- [x] ft-market 在读取持仓前开始计时。先由缺少模块、慢行情耽误汇率的失败用例驱动，按来源分批查询，已完成的报价可以立即启动汇率请求。所有任务随调用释放。

- [x] 持仓估值先复现缺少 valuation 模块。接入持仓重放产物，按非零数量提取所需标的，再收集所需币种对。验证 30 项持仓的规范化去重、数据源未返回、超时、报价过期、同币种盈亏、无汇率和大额精度。仅覆盖单项估值，未接外部请求及列表。

- [x] 投资流水选页先以缺少 ft_store::investment 失败。两种数据库使用相同筛选和游标规则，在既有读事务内流式选取 ID。futures-util 复用锁文件中的版本。未更改 HTTP、CLI 或 UI。

- [x] 草稿合并同时保留多项当前信息。先复现两个决定返回 400。按源流水、实例、类型和修订处理所选项，计划绑定正文和双向候选，原事务一起提交。版本、正文或归属改变时拒绝，未选择的来源更新随目标保留。

- [x] 支付项无法唯一对应时，双库先复现缺一项金额不能选择并入目标。保留目标资金和标识，只有唯一对应的支付项引用才迁移，其他保留为父引用。缺金额或同账户同额多项时保存来源分摊，支持之后保留当前信息。

- [x] 身份草稿合并先以反向关联候选复现 422。只处理未直接参加关联的两笔流水，保留其他流水的关联决定。比较整个决定组和关联候选，移动并停用原建议，按完整证明保留支付项，否则保留父引用。打开仅为有效候选的导入草稿时，空关联查询不允许提交，不再误报 422。

- [x] ft-core 按单账户传入的顺序重放投资事件，复用批量导入子类型集合。先以缺少重放方法复现失败，后以单向负数量和中间成本越界复现两项语义问题。仍未从数据库接入组合或写入，旧临时入口允许负数入金样例，接入前需按正式方向处理。

- [x] 正式收据按 ID 和原键复用同一解码逻辑，写集保留原摘要。rows、relations 按结果 ID 读一页，按当前版本批量找仍有效的收支。双库先复现按 ID 返回的结构与原键不同。Compose 通过原有请求层消费两库响应，覆盖 64 位计数和两种明细跨页。

- [x] 单笔记账及转账测试从失效的 Kotlin 服务采样改为 Rust 实际命令和原键收据。经正式 Compose save、resume 检查操作键、工作区、账户顺序、精确金额、失败收据及刷新版本。未改生产、UI 或跨端契约。

- [x] 分类测试接入两个 Rust 数据库的实际目录、创建、改名、排序、影响查询、确认删除和批量归类。校验请求正文、工作区、提交前目录版本、改名后路径和清空重放。测试侧使用实际客户端的 apiJson 处理现有额外响应字段，未改生产或 UI。

- [x] 账户及账本选项。Android 实测共享读取缺少 view=cash，已修正。三端正式选项共用 cash-ledger/catalog，删除没有调用方的旧客户端读取函数。双库实际响应验证创建、读取、停用、删除、账户列表与三种角色。Web、Android、iOS 共享命令读取受影响，现有在线页面路径和 UI 不变。

- [x] 身份草稿合并。先复现两库只允许另存，以及合并后原文件重传又生成一笔草稿。Rust 接通独立流水候选、原始财务验证、公共字段保护、未决问题与正反向候选转移、原编号别名、收据。保留目标类型和支付项。Compose 现有请求与响应改用双库实际样本。Web、Android、iOS 共享现有界面与请求，未修改客户端生产代码。

- [x] Rust 核心按原始精确金额、币种、账户、时刻和粒度匹配。组成项按双方都有的字段查找，只有双方完整且唯一时提供目标支付项 ID，未知对应不绑定。纯计算未接写入。

- [x] 已有身份草稿复用维护计划另存为一笔收支。后端在详情和提交验证当前绑定、账号、页指纹及活动归属，保留已有别名，按问题实例清除。同次转正式仍验证全部未决问题。未接入首次导入建此类草稿和合并到目标。

- [x] 正式流水独立保存账单提供的备注，收支手填值及清空保留。维护详情分别返回成员与收支，原文超长时沿用已有保护。对方账号与属性仍成组处理。

- [x] 维护计划分页按当前工作区、用户和有效计划读取。首屏 50 项，后续按状态筛选后分页，游标绑定计划和筛选。完整计划保留全部额外影响和提交范围。Compose 用真实关联、转账、换汇与分摊响应验证请求和收据。

- [x] 投资详情。旧 Rust 无法按组合 ID 查找，Compose 接受了其他事件。按 investment.json 生成双端响应和带工作区的调用，保留原来源字段和精确数量，采用已有收支账户类型与银证转账过滤。共享仓库沿用会话范围，Web、Android、iOS 均生效，不改页面、按钮、路由或 CLI。

- [x] 投资批次。原库第二行账户不存在时快照由 (2,7,5) 变成 (3,7,5)，NaN 和合法 38 位数量均被置空。已在工作区写锁内复验、校验交易方向与非负费用、精确解析、逐行插入，再发布账本版本和收据。同步中的投资子项用外层摘要与序号绑定，子项独立提交。

- [x] 读取工作区成员后再次检查会话和访问权。先在 PostgreSQL 复现登出后仍返回邮箱，两条读取路径共用返回前的授权检查，保持响应字段和管理事务内读取不变。

- [x] 从任一成员接受或忽略固定成员的联合建议。四条流水的回归先因零建议失败。现有收支加载、整组试算和字段冲突检查共用，整组关系、候选和收据同事务提交。

- [x] 显式指定账户用途时分别查询完整收支和投资账户，复用收支目录和 AccountReference。修复前投资列表实测返回 1000 条，含普通现金账户且漏掉末尾投资账户。修复后两类均含停用账户，未指定用途的调用保留原语义。

- [x] 在 ft-core 复用日期、时区、正整数和精确时刻，筛选投资流水并按降序保留一页及后一条。共用现有创建事件的正式类型集合。HTTP、CLI 与三端尚未切换。

- [x] 限制投资流水详情返回的来源信息和资金关系。复现内部标记被返回、缺少来源摘要和待确认关系外露。已按允许字段输出来源摘要，保留整数原文，只列当前有效关系。

- [x] 从已有推荐对象的单条建议中改选备选流水。先复现从固定端读取不到建议，再验证保留推荐、改选、拒绝和原子提交。有额外候选时必须指明选项。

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

- [x] 来源币种与当前导入会话一起读取，读取错误不能当作空账户。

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
- [x] 能力面路由（除写集剩余集合）：读路径 11 分区、认证与工作区、成员与邀请、账户与分类写路径、现金记录、导入全链、关系匹配与决策、投资事件、同步游标、融资关系（`POST/GET /api/v1/investment-funding-relations` + `POST .../{id}/decision`，按现金流水 `row_revision` 校验，不符 409）、组合聚合（`GET /api/v1/portfolio/summary`，SQL 侧 `GROUP BY 月×币种×记录类型`，金额统一成 Money 规范文本）、助手（`GET/POST /api/v1/ledger-assistant/inference`，未配置模型时返回 503 `assistant_unavailable`）。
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
- [x] 正式收据按 ID 读取与按操作键读取返回相同内容。跨工作区返回 404，同工作区他人返回 403。
- [x] `ft-parsers`/`ft-import` 解析层：CSV（微信/支付宝）与 XLSX/XLS（calamine，`dates` feature → `as_datetime`）共用 `tabular` 表头定位与列对位；`identity::derive` 派生稳定身份；5 个单测通过（含 `tests/xlsx_fixture.rs` 四项断言：表头定位、列对位、金额规范化、occurred_at）。
- [x] 导入批次与暂存（memory）：`POST /api/v1/cash-import/batches`、`POST .../files`、`GET .../{id}`；`cash_import_batches` 表（双端 DDL，PG 空库 28 表），D11 的 `FT_IMPORT_STAGING_*` 语义；实测 create→upload(2 行微信 CSV)→get 返回 `source_type=wechat, row_count=2, staged_rows=2`。
- [x] 导入批次。GET /sources 列来源建议，POST /preview 选择账户并冻结计划，GET /review 翻看预计保存的流水，GET /processing 展示来源行的处理结果。POST /confirm 校验预览 ID 和账本版本，同一事务保存流水、分录、组成项、有效映射和收据。HTTP /mapping 保留给已有调用方。
- [x] 退役过渡入口。服务端不再注册旧写集、状态、收据或过渡诊断接口。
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
- [x] 工作区、账户、分类、收支、现金导入与助手的非投资客户端接入见 compose-online-client。独立的投资接入及外部环境验证不在本项内。

### 4.3 客户端

- [x] `ft-cli` 使用 clap、reqwest 与 tokio。身份和工作区选择保存在 `~/.config/ft/cli.json`（可用 FT_CLI_STATE 覆盖）。收支用 cash add 记账，cash record ID 只读。
- [x] `ft-cli` 导入主流程与 Compose 三步对应。prepare 选择文件，preview 选择对应账户并返回预计流水，confirm 确认并返回收据。review 仅分页，status 查批次，processing 查来源行处理结果，run 可直接导入。

- [x] ft cash transfer 是终端转账入口。移除 ft sync run、单条流水删除、无版本转账和任意计划直提。按用户决定，投资 HTTP 同步保留投资导入，含普通转账的请求整批拒绝。助手只查策略。
- [x] 三端入口由 compose-online-client 切换，原本地现金导入退出。
- [x] 以开发客户端过渡用量、三端源码检查和 Web 网络请求验证无旧调用。
- [x] 移除旧路由、请求模型、写集语料及专用测试，主规格同步处理。

## 5. 审查

- [x] 5a／5b 独立复核仅限联合建议、双库测试和允许的操作。检查写锁、权限、旧证据、完整成员与回滚，未发现阻断。未改 CLI、表结构及单条建议。

- [x] 5a／5b 独立复核 Rust、CLI、收据恢复和跨端契约。修正按值去重导致不同原文列变化丢失、复用旧修订生成退款建议、重复延后被误拒绝。按用户明确无旧数据的范围，使用空库与配套程序，不兼容旧开发版收据。复审阻断清零。修订上限守卫补充双库失败回滚测试。业务门禁验证仅新增、更新与延后可定位流水，跳过与重复不能新增金额。

- [x] 独立 5a、5b 及契约复核。修复会话重开后序号不足、同一文件重试改写时间、文件内重复行干扰跨文件时间判断。按组缓存原文字段集合并在阻塞线程执行，复审无剩余阻断。仅涉及服务端和上传元数据，UI 无新展示。

- [x] 独立 5a 复核 CLI 契约和预算，账户列表改用正式参数，未更改生产接口或 UI。5b 仅涉及验证脚本，无契约、UI 专项。

- [x] 独立 5a、5b 及契约复审通过。修复保留入口向不支持的币种写入、金额方向错误及旧模拟掩盖客户端回退，核查锁内授权、重放和失败收据。未改 UI、投资事件 API 或存储结构。

- [x] 账户写入独立 5a 和 5b 复审通过。补齐建户和删除的位置数组拒绝、无收据且版本不变、CLI 回执缺失及字段不符、账单混合收据回归。无 UI 变更，Web 测试建户数据同步使用正式合同。

- [x] D15 独立 5a 和 5b 复审通过。修复数字 ID 按文本排序导致跨页漏行、同版本跨工作区误用游标两项阻断，确认正式 Compose 入口不再请求整份快照。

- [x] 身份、上传与导入确认的独立 5a 和 5b 复审通过。修复 multipart 误用 JSON 限额，明确区分首次、重放及查询结果，拦截空白标识、冲突状态、错批次及数组冒充对象。无 UI 变化。

- [x] 收支和同步分模块 5a、5b 独立复核。修复旧删除绕过关联清理、转账缺少组成和收据原子性、无业务写入的计划提交推进版本。位置数组在合法账户头下可绕过对象约束，已补回归并复审。保留正式收据、计划和投资 HTTP，未引入兼容窗口。

- [x] 5a 独立工程、安全和最终差异复核。清理失败重试、拒绝非本机与仓库内路径、错误输出不得含原文、同键收据身份与草稿计数、重复敏感列防漏改均已修复并复审。5b 独立契约审查确认不改产品 CLI，覆盖参数组合、跨侧计数和 CSV 字段换行，无界面改动。

- [x] 独立 5a 与 5b 复审已解除异常方向、无效时间补零、错误金额拼接和 PDF 打印时间误认的阻断。CLI 混合行仍可查处理明细。处理明细沿用用户确认的侧栏与跳过说明，Web 刷新后仍逐行显示原因。完成术语、Hallmark 范围自检、UI 复用和独立设计复核。无剩余本步阻断。

- [x] 工行信用卡结算独立 5a 产品、工程、数据与安全检查，5b 合同及 UI 复用检查。入账币种传递、原文、旧暂存拒绝无遗漏。未增加客户端计算或组件。

- [x] 借记账单独立 5a 指出旧暂存重启后可能误记币种，工行 PDF 未识别币种会丢行。均先复现再修复，重审通过。切片回归逐行比较币种，并在末尾以五个来源的计数字典严格相等防止整组漏导。5b 契约与 UI 复用、Hallmark 范围自检和独立设计审查无阻断，处理明细沿用原侧栏，来源、状态和跳过原因清晰。

- [x] 工行合成测试独立 5a 与 5b 复核了样本、生成器和验证脚本，当前 Rust 树复扫旧样本号码与交易场所零命中。生产契约、页面与存储未改。历史提交中的原内容仍可访问，需另行授权和协调才能改写历史。

- [x] 无编号账单 5a、5b 独立审查发现筛选声明误认全量、同批顺序影响结果、候选混入同文件新草稿、等长交叉和范围持久化受顺序影响。按完整集合比较，保存共同可信区间，先写全部候选再写身份草稿的绑定，复审无阻断。其他强身份仍检查证据占用。CLI 复用已有草稿状态及原因，客户端沿用现有详情，未改 UI。另发现建行原币列被忽略，单独处理。

- [x] 无编号银行流水文件内次数的独立 5a 工程、财务、安全及 5b 防劣化、契约审查未发现阻断。补充在线计划确认、按键查询和 CLI 再导入。按收据的行引用验证每笔状态，避免用展示顺序推断数据库插入顺序。无 UI 复用变更。不同文件范围及来源证据不足时如何处理不在本步验收内。

- [x] D12 独立 5a 产品、工程、安全、DX 与最终差异，5b 防劣化、契约与 UI 复用复审通过。修复收据 ID 正则错误，新增跨实例恢复。修正技能中关于 CSV、XLSX 不上传及旧接口的错误说明。对照主规格同步上传、暂存、等待和恢复场景。Hallmark 自查与独立设计复审确认全屏标题、进度和当前阶段沿用原组件及样式，移除不可用按钮和关联资源，术语搜索无残留。路由生成器仍按单行注册提取，未来改成跨行时需补解析测试。

- [x] 转账小步 5a 与 5b 独立复核通过。币种去首尾空白转大写，收据校验操作类型和对象形状，拒绝重复入账。账户模型 5 个 Kotlin DTO 与源一致。无 UI 变更。

- [x] 账户与编辑小步独立 5a、5b 已复核通过。修复位置数组、空首屏和计数矛盾、成员引用字段缺失、嵌套重复金额、收据不完整及 4xx 明确结果未知却未查原键。转账另行处理。本步无 UI 改动。

- [x] 身份与工作区独立 5a 复查通过。已修复迟到响应覆盖新会话、远程退出失败误报成功和原字段漂移。5b 契约复查通过，按旧字段输出并拒绝嵌套位置数组。无 UI 改动。

- [x] 助手 5a 和 5b 独立复审通过。修正模型等待期间切换工作区后仍下发正文的问题，逐批复验读取权限，清理 CLI 入口清单。检查配置、请求和日志边界、旧能力版本、单个工具请求及客户端授权。真实模型的供应商留存设置未验证。

- [x] 账户币种与暂存范围通过 5a 工程、产品、数据边界及 5b 契约独立审查。修复改选失败后重试参数、回执身份和币种校验、错误码过滤，补测最大修订回执。无 UI 代码变更。

- [x] R2 独立 5a、5b 复审通过。修复查询等待时切换工作区仍返回 200 的问题，五个批次 GET 复查会话与成员，币种 POST 同时复查编辑权限。对象读取和解码至结果释放共用四份许可。四读一写回归表明即时拒绝会阻止正常追加，改为最多等待一秒，专项测试验证释放后继续及超时拒绝。币种查询不再复制整批流水。无 UI 改动。

- [x] 解析结果范围独立 5a 工程、隐私和差异复核及 5b 契约复核均通过。修复原文缺失误报超限的问题，只有缓冲区写满才返回容量错误。无新 UI 和公开字段。

- [x] 在线导入。5a 修复等待账户锁后币种撤销、CLI 接续时恢复异常和等待中切换工作区仍返回旧快照。已复审账本版本变化一律重做预览，已提交命令可重放。5b 修复位置数组绕过具名对象合同，包含确认、账户、行、整笔和分摊。独立复审通过。Web、Android、iOS 共用生成请求，页面和客户端恢复交互随 compose-online-client 单独验收。

- [x] 紧凑时间。独立 5a 与 5b 发现提前判错会丢弃非法日期行，改为保留到预览拒绝，覆盖闰秒和本地转 UTC 后年份越界，复审无剩余阻断。既有错误与客户端流程不变，无 UI 变更。

- [x] 导入建议。独立 5a 和 5b 复审已确认普通红包、群收款和充值误配修复。补“红包退款”退回测试，关联结果按类型、对方、金额与两端时间做多重集合比较。Web、Android、iOS 沿用既有建议读取与处理合同，无 UI 变更。

- [x] 微信转账。独立 5a 复审确认已修复 run 待分类多计，5b 契约复核确认 CLI 和在线页沿用各自跳过状态。已补全在线页及月汇总回归。Web、Android、iOS 共用既有明细响应，未改客户端或交互。

- [x] 独立 5a、5b 工程、安全、契约与最终差异复审通过。复现并修正末级来源返回其他证券时错误采用、短年份导致提前停止回退，增加请求隔离、重定向、缺少密钥和超时测试。未涉及 UI。

- [x] 独立 5a 产品、工程、安全、范围与 5b 契约复审通过。复现港股下午 12 元被上午 10 元替代，按同日任一时段修复，补充时段顺序、午休、下午缺价、65 只证券跨批限时与八并发。见 design §5.1。无 UI 变更。

- [x] 加密资产行情独立工程、安全及契约复审通过。补测单批重复 BTC 与正常 ETH 共存及无关字段重复。重复资产仅该项失败，汇率和单个报价对象继续严格检查。已检查请求不含持仓、账户及授权头。无客户端界面或 CLI 变化。

- [x] 文件内出现次数的独立产品、工程及契约复核通过。git diff --cached --text 检查 expected.json 仅变更一份文件、建行和总数三处计数。保留账户隔离、平台交易号、关系及 CLI 契约。无界面改动。已识别本方账号的跨文件范围与歧义仍需独立迁移。

- [x] 还款独立工程、产品和契约复审通过。补齐商品说明中还款字样误分类、零元组成项、同改父金额和分摊为正数、列名变体造成绕过的回归。账单原文和解析采用相同表头定位，排除带说明的收付款方式列。无新命令、响应字段及 UI，跨端由 Rust 统一处理。

- [x] 独立工程和契约审查覆盖平台识别、批次原子性、错误返回与原文保真。修复错用支付宝列名会把微信文件识别为支付宝的问题，复审无阻断项。无界面、路由或 CLI 参数变化。

- [x] 身份合并独立 5a 及 5b 契约复审通过。复现仅改账号时属性提前丢失、仅源侧保护账号时账单清空导致 422。按原保护继承配套属性，显式改动以最终组合校验。增加保存后手填范围、明确清空、冲突、未选事项、过期计划和回滚断言。无 UI 实现，未做 UI 复用审查。

- [x] 汇率来源独立 5a 与 5b 契约复审通过。先用失败回归复现响应日期可早于查询窗口、临时故障后空表被缓存、断连或正文截断不回查。现按最初估值日限制实际汇率日期，故障后缺失不缓存，传输失败沿用原截止时间回查。未改 UI，未向真实上游发送请求。

- [x] 行情调度独立 5a 与 5b 契约审查通过。覆盖共用截止时间、去重、批量与并发上限、超时后的部分结果及取消。已补测行情与汇率同时取消、汇率部分超时。未改 UI。真实来源仍需验证外部输入、重试与取消。

- [x] 估值 5a 产品、工程、财务、安全和范围审查发现按面值处理非本位法币会漏掉同币种成本。补测试复现 100 港元持仓、成本 80 港元返回空值，统一盈亏计算后返回 20，成本为美元及本位现金仍为空。独立 5a、5b 契约复审通过。无 UI 变更。

- [x] 投资选页独立 5a 工程、产品、安全与 diff 复核及 5b 防劣化检查无阻断。只扫描工作区投资账户的筛选列。每页仍需遍历该工作区的投资事件，接入 HTTP 时须验证连续翻页、快照一致性和返回前授权。无 UI 专项。

- [x] 同时处理草稿合并和账单更新的独立 5a 产品、工程、安全与最终差异复核及 5b 契约复核发现合并会忽略夹带的成员金额补丁。双库复现 200，改为单独或组合合并均拒绝非空成员补丁，增加多个保留决定及混入其他决定的回归，独立复审无剩余阻断。没有 UI 修改。

- [x] 身份合并保留原分摊的独立 5a 产品、工程、写入安全与最终差异复核、5b 防劣化与契约复核均未发现阻断。按建议补充部分唯一、部分不唯一时的候选迁移及实际提交 keep_existing 后目标不变。未修改 UI，组件复用审查不适用。

- [x] 反向关联候选的独立 5a 产品、工程、安全和最终差异复核与 5b 防劣化和契约复核发现证据键序误判、失效的引用挡住转正式。两库复现，改用无损数值结构比较，严格拒绝重复键、超深嵌套及内容不同的碰撞。转正式仅在不改支付项时允许保留失效引用。浏览器实测打开草稿的空关联请求返回 422，已修为只读结果，真实操作仍受原约束。各项复审通过。未改页面或交互，组件复用审查不适用。

- [x] 投资持仓重放的独立 5a 产品、工程、安全及最终差异复核和 5b 防劣化与契约复核发现单向负数量会静默丢失或反向，以及释放成本提前限位。已拒绝规范单向事件的负数量，保留负快照和超额卖出，扣除同侧费用后检查最终持仓，新增失败回归转绿并经独立复审。无 UI。

- [x] 收据读取的独立 5a 产品、工程、安全与最终差异复核，5b 防劣化和契约复核均发现等锁期间切换工作区仍会返回旧结果。PostgreSQL 复现 200 后补读完复验，覆盖按 ID、按键及流水和关联明细。补关联翻页后两项复审通过。没有 UI 改动，组件复用审查不适用。

- [x] 单笔命令测试独立 5a 范围、工程与 5b 契约检查无阻断。GET 采样移除写请求头。保留成功与拒绝覆盖，增加恢复只查原收据的断言，不包含跨进程恢复。

- [x] 分类测试独立 5a 工程、范围和 5b 契约复核均无阻断。四项测试必须读取两库样本，保留旧断言并覆盖改名后的子级路径、批量分类及重复清除。

- [x] 账户读取及目录的独立 5a 范围、工程、权限、最终差异与 5b 契约评审无阻断。采样 GET 去掉无关操作键，写入仍比对实际请求、原操作键和收据。无 UI 改动。

- [x] 身份合并独立 5a 工程、产品、权限及最终差异，5b 防劣化与契约、UI 复用。已修复绑定修订溢出、无法映射的部分分摊、账号属性未配对和新增待处理事项未提示。反向候选沿用旧修订，处理时重读当前版本。补充别名被占用、目标删除后重传与 CLI processing 明细。复审无剩余阻断。

- [x] 合并前计算的独立 5a 范围、工程和差异审查发现不合规币种仍可匹配，已补父流水、支付项币种和 ID 校验并复审通过。5b 仅内部计算，不触发对外契约或界面审查。

- [x] 身份草稿独立 5a 范围、工程、证据、事务安全、最终差异及 5b 契约审查发现筛选值及三个布尔标志可用错误结构。双库复现后补字段检查，复审通过。复用已有三端操作，无页面设计变化。

- [x] 账单备注独立 5a 范围、工程、写入安全和最终差异及 5b 契约审查发现用户填写备注会跳过原文派生。双库复现后改为正式流水单独派生并补手填及清空断言，复审通过。无页面调整。

- [x] 分页独立 5a 产品、工程、权限、差异及 5b 契约审查和复审无阻断。已补同工作区跨用户、待确认非空和首屏 51 项回归。沿用计划详情的到期检查，未另测自然时间到期。未改 UI。

- [x] 投资详情独立 5a 工程、产品、安全、DX 和最终差异、5b 契约复核通过。补充来源与原编号矛盾、账户缺少 active 的拒绝测试，更新 Web 夹具和架构 §8.3。无页面变更，不涉及 UI 复用或演示。列表尚未接通。

- [x] 同步接口保留投资批次的操作键隔离和撤权检查，已删除旧转账写入路径。投资批次不同位置的并发一致性仍由投资范围跟踪。

- [x] 成员读取独立 5a 安全、产品与工程审查，5b 防劣化与契约复核无阻断。错误响应同时检查不含 members 和 items。无 UI 改动。

- [x] 联合建议 5a 独立复核产品、工程、授权、原子性、DX 和范围，修复修订上限仍能预览的问题。5b 防劣化、契约与 Compose 消费检查发现失效建议会进入空方案弹窗。当前仅列出可整组处理的有效方案，两个问题均补回归并通过独立复审。无 UI 组件改动。

- [x] 账户用途查询的独立 5a 产品、工程、权限与最终差异审查及 5b 契约审查通过。复用原账户目录和现有界面。已按建议补用途与 active=true 同传的回归，指定用途时不隐藏停用账户。未指定用途仍保留原 active 过滤。CLI 账户列表不经过该接口。

- [x] 投资流水分页领域规则的 5a 产品、工程与最终差异审查和 5b 契约审查均发现 Serde 会将相同字段组成的数组读成游标。复现并改为显式要求顶层为对象，数组返回 invalid_cursor，独立复审通过。无 UI 修改。

- [x] 投资详情的 5a 产品、工程、安全和最终差异审查发现读取中途切换工作区仍返回旧数据。用 PostgreSQL 表锁复现，改为在同一读取快照和返回前验证会话、成员与工作区。5b 契约审查要求的非空摘要、精度、失效和删除关系均已补真实 HTTP 用例。独立复审通过。专项脚本还验证真实库名、空库及服务端工作区。无 UI 变化。

- [x] 已有推荐对象的多选。独立 5a 验证整条拒绝无需选择备选。5b 契约审查发现合法原推荐排在第 21 位时被截断，已优先保留原推荐。分别复现、修复并通过复审。检查了权限、完整结果、回滚与最终差异。三端沿用现有选择页和协议，无新增组件。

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

- [x] 排队处理通过独立 5a 产品、工程、权限和差异复核，5b 契约复审无阻断。已修复读取暂存失败后任务丢失、错误返回绕过权限检查、请求大小和对象形状缺少限制等问题。前台断连不提前释放计算名额。沿用三端进度条，无新增 UI。

- [x] 内存暂存 5a、5b 独立审查发现数据库拒绝更新可能继续占用新版本容量。改为条件更新后再暂存，明确提交拒绝释放新键，提交不明保留两个版本。SQLite 延迟约束及双连接读锁阻塞提交回归覆盖，独立复审通过。不影响页面。

- [x] 取消在线导入 5a 和 5b 独立复核无阻断，补同工作区其他成员拒绝、空会话重复取消。来源币种读取复用会话权限。无页面变动。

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

- [x] 2026-12-21 22:48 CST，HEAD 与基线 27bb7532e 加暂存改动。隔离索引 cargo build --locked、cargo test --workspace --locked 219 项通过，忽略投资 1 项。路由、入口、SQLite run-all.sh 和 PostgreSQL 18 专用 _test 库 real-slice 39、corpus 121、fault 123、cli-e2e 142、legacy 148、分类与会话过期通过。两库 associations.py 验证四条流水可从任一端整组拒绝，过期证据、旧计划、缺少成员及收据注入失败不部分写入。500 笔同商家同向导入耗时分别为 272 和 757 毫秒。

- [x] 2026-12-21 22:31 CST，HEAD 与基线 37cdc1cb0 加暂存改动，隔离索引验证。cargo build --locked、cargo test --workspace --locked 219 通过，投资专项忽略 1 项。入口 172 条、路由生成、SQLite run-all.sh、PostgreSQL 18 专用 _test 库 real-slice 39、corpus 121、fault 123、cli-e2e 142、legacy 148、分类与会话过期通过。补修订上限后重跑 Rust 测试、两库 cash-page.py、full-bills-gate.sh，均通过。14 份脱敏样本两库各 7897 笔、156 组，36 条断言通过。覆盖更新与同键重放、保留人工值、旧预览拒绝、重复延后、按收据查待处理、退款建议实际采纳、修订溢出整批回滚。真实 R2 依用户决定留到上线前。

- [x] 2026-12-21 21:48 CST，HEAD 和基线 1ea23219e 加暂存改动。先复现第一份文件总是胜出、部分时间相同、单文件重复导致错选。cargo build --locked 和 cargo test --workspace --locked 219 项、scripts/verify/run-all.sh 全部通过。SQLite 与真实 PostgreSQL 18 专库均通过 CLI 140、slice 39、corpus 121、fault 123、legacy 148、分类删除及会话过期，覆盖版本预览、翻页、确认写入和重复行。cash-page.py 双库通过乱序上传、密码重试沿用顺序、缺时间和不同时间的原文选择。最终只修同一文件计时重复，双库 CLI 新增专门回归。R2 用模拟存储验证恢复文件时间和顺序。

- [x] 2026-12-21 21:23 CST，HEAD 与比较基线 67d0d9682。cargo build --release --locked -p ft-server -p ft-cli，随包 PDFium、隔离 SQLite 和 127.0.0.1:29796 运行 scripts/perf/cli-bench.py，每项预热 5 次、采样 30 次。9 项均在预算内，账户列表 p95 为 5.5 ms，峰值内存 9.0 MB。仅为本机 macOS 验证。

- [x] 2026-12-21 20:49 CST，HEAD 与基线 9e5df4ac7 加暂存改动。cargo build、cargo test --workspace --locked 219 项、SQLite scripts/verify/run-all.sh 通过。真实 PG18 专库和 SQLite 均通过 legacy 148、corpus 121、fault 123、cli-e2e 134、real-slice 39、category-cli、会话过期、cash-page、cash-atomic、investment-evidence。清单 119 HTTP 和 53 CLI 相符。Chromium 1440×1050 访问 127.0.0.1:29763，compose-live-demo 注册、建工作区、断网重试、建账户、记账、查看详情通过。没有变更原生客户端实现。

- [x] 2026-12-21 20:23 CST，HEAD 和基线 143ca23ef。隔离暂存 cargo build --locked、cargo test --workspace --locked、ft-cli 12 项、生成器 --check、SQLite run-all.sh、PostgreSQL 18 专用 _test 的 slice 39、corpus 116、fault 123、CLI 134、HTTP 133、分类与删除、双库 session-expiry.py、cash-page.py、investment-evidence.py 均通过。差分脚本单测 10 项、fuzz-gate.sh 24 份 509 项通过。授权本机只读原始与脱敏账单对比，双库各 4 轮 14 份文件，7897 笔、156 个关联、15 张导入收据和版本 18 一致，临时数据已清理。Chromium 1440×1050，127.0.0.1:29763，首笔建户、分类移动、导入切换工作区、上传至待处理、批量分类共 5 项通过。

- [x] 2026-12-21 20:06 CST，HEAD 和比较基线 18e5fb6c5。暂存隔离构建 cargo build --locked、cargo test --workspace --locked、路由和入口 --check 通过。SQLite scripts/verify/run-all.sh，PostgreSQL 18 专用 _test 运行 slice 39、corpus 115、fault 123、CLI 133、HTTP 125、分类与删除均通过。双库会话过期及 workspace-matrix.py 通过，含 PostgreSQL 阻塞读取期间改名与退出。两库 CLI 分页按 5 行翻页与整页比较，覆盖跨位数和跨工作区。

- [x] 2026-12-21 19:58 CST，HEAD 和基线 ca0ae367c。隔离暂存运行 cargo build --locked、cargo test --workspace --locked、两个生成器 --check、SQLite scripts/verify/run-all.sh。PostgreSQL 18 专用 _test 通过 slice 39、corpus 115、fault 123、CLI 130、HTTP 122、分类与删除，双库 workspace-matrix.py 及 session-expiry.py 通过。parse-worker.py 的隔离进程、HTTP 和 CLI 通过。

- [x] 2026-12-21 19:43 CST，基线 0c3947c51，隔离候选源码。旧写入回归先失败 16 条，位置数组另有 2 条失败。cargo build 和 test --workspace --locked 通过 217 项，投资 1 项忽略。gen-routes.py、gen-entrypoints.py --check 通过，120 个 HTTP 操作、53 个终端命令。SQLite scripts/verify/run-all.sh 全过。PostgreSQL 18 显式 _test 库 real-slice 39、corpus 115、fault 120、cli-e2e 117、legacy 122、分类与删除、双库会话到期通过。双库 cash-page.py 含 PDF、investment-evidence.py 通过。

- [x] 2026-12-21 18:02 CST，基线与 HEAD e978c4a2e 加工行信用卡结算与统一异常行处理。方向、无效时间、金额、交易号、PDF 打印时间、工作簿、旧暂存拒绝先红后绿。cargo build --locked、cargo test --workspace --locked 217 通过，投资 PG 忽略 1 项。parse-worker.py 隔离、密码及双币通过。SQLite run-all.sh 与 PG18 显式专用测试库切片 39、语料 115、故障 120、CLI 117、旧入口 119、分类和过期验证通过。双库 cash-page.py 完整通过，6 行混合账单跳过 4 行，保存消费与退款各 1 笔，核实余额与原文。14 份脱敏账单双库各 7897 笔、156 组关联。两份脱敏工行信用卡文件均为同币种，双币使用合成账单。Chromium 127.0.0.1 端口 29763 和 29764，1440×1050、1440×1100、960×900，在线导入 6 项、账户与 Worker 5 项通过，未见阻断性网络或控制台错误。截图 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/credit-errors.png。三端共用现有 DTO、处理明细和账户流程，无 Compose 产品代码变更，本步未重跑原生构建。

- [x] 工行合成测试，2026-12-21 17:02 CST，HEAD 和基线 232a6de3c 加去敏文件。独立导出暂存范围，cargo build --locked、cargo test --workspace --locked 208 通过，忽略投资 PG 1 项。parse-worker.py 隔离解析、加密 PDF、HTTP 和 CLI 均通过。FT_TEST_PDF=1 执行 cash-page.py，SQLite 与显式 FT_TEST_POSTGRES_URL 的 PostgreSQL 18 page_test 全量通过。无前端产品改动。

- [x] 2026-12-21 16:53 CST，基线 232a6de3c 加借记原币。Chromium 127.0.0.1 端口 29763 和 29764，1440×1050、1440×1100 和 960×900。compose-core-ui-workflows 在线导入 5 项、compose-local-import 4 项通过。覆盖美元建行补币、撤销、刷新后缺币行处理明细及微信混合导入。截图 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/bank-unknown.png。未见阻断性网络或控制台错误。三端共用服务端结果与既有处理明细展示，未改 Compose 产品代码或 DTO，无新增原生编译范围。

- [x] 2026-12-21 16:58 CST，HEAD 与基线 232a6de3c 加借记原币和工行去敏。cargo build --locked、cargo test --workspace --locked 211 通过，投资 PostgreSQL 忽略 1。SQLite run-all.sh、PG18 专用测试库真实切片 39、语料 115、故障 120、CLI 118、旧入口 119、分类、过期、双库 cash-page.py 和 parse-worker.py 通过。工行借记两份脱敏表各 16 行人民币、2 行美元。双库 14 份脱敏文件保存 7897 笔、156 组关联。原始文件和真实 R2 未使用。

- [x] 2026-12-21 16:34 CST，HEAD 与基线 a4ca8d162，隔离暂存。ft import run 和 scripts/verify/cash-page.py 双库先复现无范围 2→3 自动补记，修复后 2 正式及 1 草稿，重传 0 新增。SQLite 和 PostgreSQL 18 专用 _test 的完整收支矩阵通过，含 2→4、完整范围、同批正反顺序、交叉名称和混合范围续传、独立保留与在线合并重传。cargo build --locked、cargo test --workspace --locked 208 项通过，忽略 1 项投资专项。run-all、双库 corpus 115、fault 120、cli 118、legacy 119、分类和会话过期通过。full-bills-gate.sh 两库 14 份脱敏账单均 7897 笔 156 组、36 断言通过。176 入口清单、变更严格校验和差异检查通过。未接触原始数据、真实 R2，无客户端改动。

- [x] 2026-12-21 15:53 CST，HEAD 与比较基线 7e3a661cb，隔离暂存。两笔同日、同卡、同商户、无余额的 28 元消费先在 SQLite 与 PostgreSQL 18 的 cash-page.py 复现只预览一笔。修复后两库分别验证选择其中一笔保存草稿、取回收据、原文件重传零新增、另一张卡同样内容保存两笔。cargo build --locked、cargo test --workspace --locked 207 通过，忽略的投资 PostgreSQL 1 项不计入。入口与路由 --check、SQLite run-all.sh、专用 _test 数据库 corpus 115、fault 120、cli-e2e 118、legacy 119、category-cli、两库会话过期通过。full-bills-gate.sh 两库各通过 36 个断言，14 份脱敏账单 8690 行，保存 7897 笔、156 组关联。未读取原始用户资料。仅 Rust 变化，三端依赖的页面协议使用真实服务验证，无 UI 改动。

- [x] D12 三端检查，2026-12-21 15:36 CST，基线 f072aed09。Gradle 关闭旧增量缓存后 business-domain、business-contracts、client-operations 的 jvmTest 共 576，shared Android Host 1010，iosSimulatorArm64Test 962 通过。投资服务集成排除。iOS Arm64 编译和模拟器单测通过，隔离副本直接链接同版 SQLCipher 4.20.0，标准 SwiftPM 打包缺少 Xcode 26.2 目标。Web JS、Wasm 测试编译和开发构建通过。Chromium 127.0.0.1:29763，1440×1050，compose-core-ui-workflows.e2e.ts 在线导入 4 项，覆盖目录重试、切换工作区、微信非法行、版本冲突、草稿和待处理。29764 Worker 与账户 3 项覆盖撤销币种、保存失败原键重试。等待页改动后重跑受影响的主流程，关闭禁用、Esc 留在等待页，入账后主动断开响应，按原操作读到同一收据，刷新仍为 1 笔正式和 1 笔草稿，无再次提交、旧接口或意外控制台错误。用户确认 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/waiting.png。

- [x] 2026-12-21 15:36 CST，HEAD 和基线 f072aed09，隔离暂存树。D12 的四个旧路径、两项恢复回归和等待页取消入口检查先失败，再通过。cargo build --locked、cargo test --workspace --locked 207 通过，投资 PostgreSQL 专项 1 项忽略且未计入。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus、fault、cli-e2e、legacy、category-cli，两库会话过期、cash-page、associations 通过。500 笔同向流水 SQLite 256 ms，PostgreSQL 800 ms，故障检查无载荷泄露。gen-entrypoints.py、gen-routes.py --check 覆盖 122 HTTP、54 CLI。online-client.py 通过。两个 change 与三个受影响主规格严格校验、增量链接和差异检查通过。

- [x] 2026-12-21 14:17 CST，HEAD 和基线 2366f1930。暂存区独立副本 cargo build --locked、cargo test --workspace --locked、gen-routes.py、gen-entrypoints.py --check 172 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 _test 的 corpus 131、fault 118、cli-e2e 118、legacy 119 和 category-cli.py 通过。双库 cash-page.py、session-expiry.py 通过。转账金额保留 18 位小数，跨币种缺到账金额、同币种提供相同或不同到账金额时双方余额与版本不变。compose 中 python3 rust/scripts/gen-identity.py --check 和 ./gradlew --offline :business-contracts:jvmTest :business-contracts:compileKotlinWasmJs :business-contracts:compileKotlinIosArm64 :business-contracts:iosSimulatorArm64Test :business-contracts:testAndroidHostTest 通过。

- [x] 2026-12-21 14:12 CST，基线与 HEAD 1cef969f1。排除转账命令的独立暂存区 cargo build --locked、cargo test --workspace --locked、gen-routes.py 与 gen-entrypoints.py --check 171 项、SQLite scripts/verify/run-all.sh、PostgreSQL 18 的独立 _test 库 corpus 131、fault 118、cli-e2e 117、legacy 119 及 category-cli.py 通过。双库 session-expiry.py、associations.py 通过，500 笔同商家同向测试分别 331 和 848 ms。真实 CLI 确认分摊与草稿、删除与重导、候选支付项、备注提交及断线等五种收据故障只提交一次。

- [x] 2026-12-21 13:44 CST，基线与 HEAD 329157ca4，暂存区独立副本 cargo build --locked、cargo test --workspace --locked、gen-routes.py 与 gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 115、legacy 119 及双库 session-expiry.py 通过。CLI 覆盖两种密码、权限 0600、并发登录、退出失败、成员与匿名预览。

- [x] 2026-12-21 13:17 CST，基线及 HEAD 933686acf 加暂存助手。隔离目录 cargo build --locked、cargo test --workspace --locked、gen-routes.py --check、gen-entrypoints.py --check（156 项）、verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus、fault、cli、legacy、双库会话过期及收支读取回归通过。scripts/verify/assistant.py 29862 配本机 TLS 测试证书及私钥，通过临时副本仅信任专用测试 CA，未改生产信任链。覆盖配置、真实 CLI、策略、上下文、SSE、断流、越权、工具、限长及模型等待时切换工作区。未向外部模型发送请求。

- [x] 2026-12-21 12:19 CST，HEAD 与比较基线 7e8cf932c。隔离暂存区 cargo build --locked、cargo test --workspace --locked、三个生成检查、SQLite run-all.sh、PostgreSQL 18 corpus/fault/cli-e2e/legacy、双库 session-expiry.py、FT_TEST_PDF=1 cash-page.py 通过。PG 以表锁占满四个请求，检查第 5 个 202、跨会话拒绝、重复查询、数组和超限拒绝、CLI 只输出最终 JSON。Compose :client-operations:jvmTest、compileAndroidMain、iosSimulatorArm64Test 和 :webApp:wasmJsBrowserDistribution 通过。Chromium 127.0.0.1:29761 验证目录失败恢复、非法行和导入至待处理。排队分支在 127.0.0.1:29561 用真实预览响应模拟 202，1440×1050 检查任务、工作区、等待进度条截图 preview-queued.png 和重开明细，未见意外请求失败。进度条在 Web 未暴露为 progressbar，按截图检查。未跑设备交互。

- [x] 2026-12-21 12:04 CST，HEAD 与比较基线 72511ce86，暂存区隔离构建。账户币种回归通过 cargo build --locked、cargo test --workspace --locked（199 通过，投资专项不计）、gen-routes.py 与 gen-entrypoints.py --check（156 个入口）、SQLite scripts/verify/run-all.sh 和 PostgreSQL 18 corpus、fault、cli-e2e、legacy（131、118、114、119 条），双库 session-expiry.py 及 FT_TEST_PDF=1 cash-page.py 通过。R2 实桶未联调。

- [x] 2026-12-21 02:31 CST，HEAD 与比较基线 74f491462，隔离暂存。cargo build --locked、cargo test --workspace --locked 198 项通过，投资 PostgreSQL 专项 1 项未运行。路由与入口清单、parse-worker.py、SQLite run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 113、legacy 119、双库 session-expiry.py 和内存模式 FT_TEST_PDF=1 cash-page.py 通过。R2 本地对象模拟覆盖签名请求、条件创建、分页与到期清理、非空预览及读取许可。临时服务端副本仅将 TLS 信任根替换为回环测试证书，HTTPS 模拟下 cli_e2e.py 113 项和双库 FT_TEST_PDF=1 cash-page.py 通过。真实 CLI 在准备、预览和确认后分别重启，7.40 元跳过，18 元写入一次，重放收据 ID 相同。模拟缺失、内容损坏、读写不可用、条件冲突后原准备结果仍可用。调试日志中测试密钥、对象路径、测试文件名和订单号均未命中。 OpenSpec 两个变更严格校验和差异检查通过。新增文档链接有效，旧离线变更和已删除 Web 用例的链接由 Compose 在线变更处理。

- [x] 2026-12-21 02:08 CST，HEAD 与比较基线 9109faa61。隔离暂存内容验证来源位置和跳过依据往返、缺原文与输出超限错误。cargo build --locked、cargo test --workspace --locked 195 项通过，忽略投资 PostgreSQL 专项 1 项。路由和入口清单、parse-worker.py 的加密 PDF 与 HTTP、CLI、SQLite run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 113、legacy 119、双库 session-expiry.py 与 FT_TEST_PDF=1 cash-page.py 通过。

- [x] 2026-12-21 01:11 CST，HEAD 与比较基线 0978217df。隔离暂存 gen-identity.py、gen-routes.py、gen-entrypoints.py --check，cargo build --locked、cargo test --workspace --locked（193）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 113、legacy 119、双库过期及预检通过。FT_TEST_PDF=1 cash-page.py 双库通过，含 CLI 和在线改名冲突、非法数组、切换工作区、故障注入、并发、重放及 501 笔结果分页，单页最长分别 49.31 和 48.17 毫秒。client-operations 的 jvmTest 65 项，compileKotlinIosArm64、compileKotlinIosSimulatorArm64、compileKotlinWasmJs、compileAndroidMain 通过。两项严格校验和 diff 检查通过。

- [x] 2026-12-21 00:40 CST，HEAD 及基线 ff19f45da。隔离索引 cargo build --locked、cargo test --workspace --locked（189）、路由及入口清单、严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh 和 PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 108、legacy 119、切片 39 和全量 36 通过。双库均写入 7897 笔、配对 156 组。双库 cash-page.py、过期与预检、associations.py 通过。500 笔同商家同向导入分别为 331 和 751 毫秒。

- [x] 2026-12-21 00:27 CST，HEAD 与基线 4462811e9。隔离暂存 cargo build --locked、cargo test --workspace --locked（186 项）、路由与入口清单、两项严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 108、legacy 119、双库会话过期和预检通过。双库 cash-page.py 通过。合成样本中只修正另行的支付方式后，ft import confirm 仅写入 7.41 元退款，ft cash summary 一月为空。随机生成门禁另列。

- [x] 2026-12-18 05:24 CST，HEAD 与基线 3b394e03f。隔离暂存 cargo build --locked、cargo test --workspace --locked（186 项）、路由与入口清单、两项严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 103、legacy 119、双库会话过期和预检通过。修复后重跑受影响的全部 Rust 构建与测试。

- [x] 2026-12-18 05:19 CST，HEAD 与基线 617246a57。隔离暂存 cargo build --locked、cargo test --workspace --locked（178 项）、路由与入口清单、两项严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 103、legacy 119、双库会话过期和预检通过。仅行情模块修正分段读取后重跑工作区构建及全部 Rust 测试。

- [x] 2026-12-18 05:09 CST，HEAD 与比较基线 7ad19ccdf。隔离暂存 cargo build --locked、cargo test --workspace --locked（169 项，含 6 项加密资产、11 项汇率及 9 项预算测试）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 103、legacy 119、双库会话过期与跨域预检通过。路由及入口清单、两项严格校验、diff 检查通过。外部来源只在本地 HTTP 服务模拟，不向外传输用户持仓。

- [x] 2026-12-18 05:01 CST，HEAD 与比较基线 c45e6def2。:business-domain:jvmTest 的 CashSourceBatchTest 同文件重放和重叠次数两个用例通过。隔离暂存 cargo build --locked、cargo test --workspace --locked（163 项）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 103、legacy 119、full-bills 36 及双库会话过期和跨域预检通过。双库均保存 7,897 笔和 159 组关系。两项严格校验、路由及入口清单、diff 检查通过。

- [x] 2026-12-18 04:55 CST，HEAD 与比较基线 e69c972fb。还款隔离暂存 cargo build --locked、cargo test --workspace --locked（162 项）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 99、legacy 119、双库 cash-page.py 与会话过期和跨域预检通过。两项严格校验、路由及入口清单、diff 检查通过。未提交的在线手工分摊另以两库验证过零值拒绝，须随预览重算步骤重新验证。

- [x] 2026-12-21 00:53 CST，HEAD 和基线 c17ce18c2。隔离索引 cargo build --locked、cargo test --workspace --locked（191）、路由与入口清单、两项严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 113、legacy 119 与双库过期及预检通过。双库 scripts/gate/fuzz-gate.sh 24 份合成账单各 474 条字段断言通过，SQLite 扩至 120 份、2390 条通过。

- [x] 2026-12-18 04:38 CST，HEAD 与比较基线 e0b4bee05。隔离暂存 cargo build --locked、cargo test --workspace --locked（159 通过，含 5 项平台编号）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 94、legacy 119 和双库会话过期与预检通过。另用 xlwt 生成 XLS，经 CLI 验证双平台 10 例。两项严格校验、入口与路由清单、diff 检查通过。

- [x] 2026-12-18 04:24 CST，HEAD 和比较基线 dec9fbcbc。身份合并独立暂存 cargo build --locked、cargo test --locked --workspace（154 项）、路由与入口检查、两项 OpenSpec 严格校验和 diff 检查通过。SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库会话过期与预检、cash-page.py 通过。用 ft import run 创建合成流水，再以 HTTP 及事务故障测试维护计划、收据、失败回滚与重放。用双库响应在 compose 下执行 :shared:testAndroidHostTest 的 KotlinMaintenancePlanResponseIntegrationTest 和 KotlinReceiptResponseIntegrationTest，共 6 项通过。三端沿用共享请求和响应，无页面或客户端代码改动，不新增浏览器与原生交互验证。

- [x] 2026-12-18 04:08 CST，汇率来源 HEAD 和比较基线 d20c7cb13。隔离暂存 cargo build --locked、cargo test --workspace --locked（154 通过，含汇率 11 项）、cargo clippy --locked -p ft-market --all-targets（仅 time.rs 既有两项警告）通过。本地 HTTP 验证日期、重定向、限流、取消断开、流式限长、4096 项缓存、原币金额和 18 位小数。SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库会话过期及预检通过。复审后的修改仅涉及尚未链接进服务及 CLI 的 ft-market，已重跑工作区构建、测试和 Clippy。入口、路由、两项变更严格校验和 diff 检查通过。

- [x] 2026-12-18 04:02 CST，行情调度 HEAD 与比较基线 c65cd9371。隔离暂存 cargo build --locked、cargo test --workspace --locked（143 通过，含 9 项调度）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 119 和双库会话过期与预检通过。cargo clippy --locked -p ft-market --all-targets 仅 ft-core/time.rs 两项既有警告。两项变更严格校验、入口与路由清单、diff 检查通过。虚拟时钟验证截止时间，未测第三方服务耗时。

- [x] 2026-12-18 03:53 CST，HEAD 与比较基线 3fecaa9cf。隔离暂存 cargo build --locked、cargo test --workspace --locked（134 通过，含 9 项估值）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 119 和双库会话过期与预检通过。额外用 Python Decimal 28 位 HALF_EVEN 和固定种子 106 对 5000 组市值、原币盈亏与汇率乘积做字符串对照，全部一致。cargo clippy --locked -p ft-core --tests 仅 time.rs:124、128 两条已有提示。两项严格校验、入口与路由清单、diff 检查通过。暂未接入存储和三端，双库端到端估值待服务接入后补测。

- [x] 2026-12-18 03:27 CST，HEAD 与比较基线 d2d498c9d。隔离暂存快照 cargo build --locked、cargo test --workspace --locked（125 通过）、SQLite scripts/verify/run-all.sh、PostgreSQL 18 独立 _test 库 corpus 131、fault 118、cli-e2e 89、legacy 119 和双库会话过期及跨域预检均通过。显式 FT_TEST_POSTGRES_URL 运行 cargo test --locked -p ft-store --test investment -- --include-ignored --nocapture，双库均通过，10001 条测试流水调试版首屏选页单次约 50/47 毫秒。路由和命令清单检查、两项变更严格验证及 diff 检查通过。无三端调用变化。

- [x] 2026-12-18 03:17 CST，HEAD 与比较基线 fcc79f214。独立索引 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期及 cash-page.py 通过。合并一次、保留两项更新的预览和收据都计三项，保留流水一笔。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、单独合并、返回详情无请求或控制台错误。组合操作通过双库 HTTP 与 :shared:testAndroidHostTest 维护计划、收据专项验证，Web 没有组合操作入口。Android 全量 1235 项中 1231 通过，未跳过，投资流水和组合四项仍待替换旧服务样本。

- [x] 2026-12-18 03:10 CST，HEAD 和比较基线 1350f2898。保留原分摊的独立索引 cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期、cash-page.py、Android 共享层维护计划与收据专项通过。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、打开分摊缺金额的候选草稿并合并，保留目标 40 元和 60 元两项及来源缺失值，候选改指父流水，只提交一次，无控制台或网络错误。仓库外截图 merge-parent.png。

- [x] 2026-12-18 03:04 CST，HEAD 与比较基线 7ad5c7bf8，反向关联候选独立索引 cargo build --locked、cargo test --workspace --locked、路由与入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期、cash-page.py、associations.py 以及 Android 共享层维护计划和收据专项通过。Chromium 1440×1050 在 http://127.0.0.1:29745 注册、刷新、打开导入草稿、选中已有草稿合并、保存并刷新通过。空关联请求成功，只提交一次，40 元对应候选已改指目标并失效，无控制台或请求错误。截图在仓库外 reverse-merge.png。

- [x] 2026-12-18 02:48 CST，HEAD 和比较基线 ab52a60db。投资持仓独立索引 cargo test --locked -p ft-core --test investment_holdings 11 项、cargo build --locked、cargo test --workspace --locked、路由和入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库跨域和会话过期及 investment-evidence.py 均通过。双库验证包含原投资批次、撤权、版本、回滚和精度，不代表持仓数据源已接入。

- [x] 2026-12-18 02:40 CST，HEAD 与比较基线 bb9762cdd。收据独立索引 cargo build --locked、cargo test --workspace --locked、路由与入口清单、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专用测试库 corpus 131、fault 118、cli-e2e 89、legacy 119、双库会话过期和跨域、cash-page.py 通过。四条 PostgreSQL 等锁撤权返回 403，删除流水不再提供跳转。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --rerun 收据专项通过，全量 1235 项中 1231 通过、无跳过，投资流水一项及投资组合三项仍依赖旧服务，待接 Rust 后重跑。

- [x] 2026-12-18 02:29 CST，HEAD 和比较基线 30cfef71d，独立索引。cash-page.py SQLite、PostgreSQL 18 page_test 各 12 笔普通、66 笔转账成功、2 笔失败收据、21 次请求拒绝。:shared:testAndroidHostTest --rerun 对应两项通过，全量 1235 项通过 1230、投资列表和持仓 4 项失败、收据 1 项跳过。仅改采样与主机测试，不涉及原生和浏览器实现，无需重建。

- [x] 2026-12-18 02:22 CST，HEAD 和比较基线 224a26a95。独立索引 cash-page.py SQLite、PostgreSQL 18 page_test 通过。:shared:testAndroidHostTest --rerun 分类四项通过，全量 1235 项通过 1228、失败 4（投资列表及持仓）、跳过 3（记账、转账与收据）。仅测试数据及 Android 主机测试变化，Web、原生生产代码及共享层无变化，无需重复编译和浏览器验证。

- [x] 2026-12-18 02:19 CST，HEAD 和比较基线 cc21be7b6，独立索引。cash-page.py 在 SQLite 与 PostgreSQL 18 page_test 通过。Android 主机账户、账本选项和相关导入 204 项通过，全量 1235 项通过 1224、失败 4（投资列表及持仓）、跳过 7。生成身份合同检查，三模块 JVM 测试、合同和客户端 iOS 编译及单测、Wasm 生产构建通过。shared 在外部副本沿用本机 SwiftPM 的 SQLCipher 4.20 framework，iosArm64 编译与 iOS 模拟器单测 1106 项通过，缺 iOS 26.2 的默认构建不计通过。Chromium 1440×1050，http://127.0.0.1:29745 注册登录、加载目录、草稿合并和刷新通过，无控制台或请求错误。服务端生产代码无变更。

- [x] 2026-12-18 02:08 CST，HEAD 和比较基线 b16736475，独立索引。cargo build --locked、cargo test --workspace --locked 112 项、clippy --workspace --all-targets（既有警告）、路由及入口清单、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli 89、legacy 119、双库会话过期与工作区预检通过。cash-page.py 两库通过正式与草稿目标、原文件重传、绑定上限、修订过期、候选碰撞、同键重放、写收据失败回滚。Chromium 1440×1050，http://127.0.0.1:29745 注册登录、导入两笔、合成候选、处理此项、并入所选收支、查看新事项、确认、重读目标通过，前后均 12 点，单次提交，无控制台和请求错误，截图 merged-after.png。Android 主机 KotlinMaintenancePlanResponseIntegrationTest 通过，全量 1235 项通过 1221、跳过 10、失败 4（投资列表及持仓仍依赖旧服务）。未改原生实现，未重跑 iOS 和设备。

- [x] 2026-12-18 01:42 CST，HEAD 与基线 e2a54ae0f，独立索引 cargo test --locked -p ft-core --test draft_merge 7 项通过，含 128 种已知字段组合及一万项合成分摊，测试耗时 0.05 秒。cargo build --locked、cargo test --workspace --locked 112 项通过，cargo clippy -p ft-core --locked --test draft_merge 无新增警告，既有 time.rs 两处警告未处理。尚无运行时入口、存储及客户端变动，双库和跨端验证归入合并事务接入。

- [x] 2026-12-18 01:32 CST，HEAD 和基线 2691468f1。独立索引 cargo build --locked、cargo test --workspace --locked 105 项、入口和路由、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119 及会话检查通过。双库 cash-page.py 验证绑定、稳定证据、创建时间、候选、文档冲突、部分清除、写收据故障回滚及重放，草稿不计支出，转正式仅计一次。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 两项通过，全量 1235 项中 1220 通过、5 项合并及投资失败、10 项跳过。Web Chromium 1440×1050，http://127.0.0.1:29745，注册建工作区后 CLI 导入合成草稿，测试库插入身份问题，打开详情、处理此项、另存为一笔收支，请求一次、原 ID 仍是草稿且仅清除身份问题，无控制台或 API 错误。截图 /var/folders/5y/hbb2ddtn1ss6jbvl5f30wyh80000gn/T/tmp.gEq7ci3vpJ/independent-after.png。共享运行代码不变，未运行原生设备交互。

- [x] 2026-12-18 01:17 CST，HEAD 和基线 2118aeccf。独立索引 cargo build --locked、cargo test --workspace --locked 105 项、路由和入口检查、SQLite run-all.sh、PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119 及双库会话检查通过。cash-page.py 双库覆盖自动、手填、已保护、清空、已清空及收据重放。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 的来源更新测试通过，全量 1235 项中 1219 通过、6 项身份和投资失败、10 项跳过。Web 和原生端复用相同 DTO，未改三端实现及交互，无浏览器或设备验证。

- [x] 2026-12-18 01:06 CST，HEAD 与基线 e02af6ebc，独立索引。cargo build --locked、cargo test --workspace --locked 105 项、入口及路由检查、SQLite run-all.sh 和 PostgreSQL 18 专库 corpus 131、fault 118、cli-e2e 89、legacy 119、两库会话过期和预检通过。双库 cash-page.py、associations.py 通过，万笔搜索各五次最高 348 和 254 毫秒。FT_PAGE_FIXTURES 下 :shared:testAndroidHostTest --no-build-cache --rerun 三项通过，全量 1235 项中 1218 通过，7 项来源、身份、投资集成失败，10 项跳过。Web、Android 和 iOS 共用现有请求，未改客户端运行代码和页面，本步不涉及浏览器或设备操作。

- [x] 投资详情 Chromium 1440×1050，http://127.0.0.1:29745 注册、刷新、建账本、CLI 写入交易、点开和关闭两次。列表用测试数据，账户及详情由实际 Rust 服务提供。核实原工作区请求、路径中冒号与斜杠、数量及手续费，控制台和请求无报错。截图 investment-detail-web.png、investment-closed-web.png。390×844 夹具冒烟连续三次通过。未执行原生设备交互。

- [x] 2026-12-18 00:34 CST，HEAD 与基线 b9c5fdeec，投资详情隔离暂存。cargo build --locked、cargo test --workspace --locked、生成模型、路由和入口 --check、SQLite scripts/verify/run-all.sh、PostgreSQL 18 专库 corpus/fault/cli-e2e/legacy（131/118/89/119）、双库会话与 investment-evidence.py 通过。Gradle 离线 business-contracts、business-domain、client-operations JVM 测试，合同与调用 iOS 编译和单测、shared:testAndroidHostTest 相关 117 项、另跑 12 项含 FT_PAGE_FIXTURES 双库实际响应解码、webApp:wasmJsBrowserDistribution 通过。标准 iOS 仍缺 Xcode 26.2 平台，临时副本链接同版 SQLCipher 4.20.0，shared:compileKotlinIosArm64 和 shared:iosSimulatorArm64Test 1106 项通过。Android 扩大到 Cash 相关 448 项有 3 个旧 LocalCashImportRecoveryTest 计数断言失败、2 项跳过，旧版独立 git archive 同样 3 项失败，另查。

- [x] 2026-12-18 00:10 CST，HEAD 与比较基线 be5e7f32f，投资批次独立暂存副本。compose/rust 的 cargo build --locked、cargo test --workspace --locked（104 项）、gen-routes.py 与 gen-entrypoints.py --check、SQLite scripts/verify/run-all.sh 通过。PostgreSQL 18 专库 corpus、fault、cli-e2e、legacy 分别 131、118、89、119 项通过。双库会话过期、跨域及 investment-evidence.py 通过，覆盖 38 位数量、同键并发与冲突、255 字节键、中断后改内容、撤权、收据写入失败、后行失败回滚。真实 ft investment import 验证成功、重试和非法交易。未改三端调用、UI 和构建，无端侧 QA。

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

- [x] 币种读取隔离及写入验证见[补币种只接受账户命令](#补币种只接受账户命令)。2026-12-17 06:42 CST，HEAD 与基线 d4e654e57 的其他验证如下。cargo build --locked、cargo test --workspace --locked、SQLite scripts/verify/run-all.sh、PostgreSQL 专用测试库 corpus、fault、cli-e2e、legacy（131、118、89、116 条）和双库会话过期、CORS 通过。无前端改动。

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
- [x] 批量导入一致性。2026-12-22 13:32 CST，HEAD 和比较基线 c0fc9345a。运行 `compose/rust/scripts/gate/write_set_gate.py --pg`，1,000 行和 14,424 行各在独立 SQLite 库运行两次，在 PostgreSQL 18 运行一次。每次分别得到 3 张和 19 张导入收据，规范化结果摘要分别为 `5c79e716…` 和 `98f80446…`，双库一致。查询失败、导入不完整、服务指向其他库或两库不一致时拒绝通过。收据按操作统计，随机批次标识不比较。移除旧容器管理脚本，按 [验收说明](../../../../compose/rust/scripts/gate/README.md) 运行。
- [x] 差分模糊：随机生成的账单 fixture 双实现对比，字段级比对规范化结果与计划。实现：`scripts/gate/gen-fuzz.py`（seed 20231210 生成 24 个 fixture，覆盖微信/支付宝真实表头 × csv/xlsx × 日期与金额变体 × 收支符号 × 逗号引号换行备注）+ `scripts/gate/fuzz.py`（独立 Python oracle：表头定位、列对位、金额规范化、收支符号、身份摘要），字段级差异可定位到行与字段。实测 SQLite 与 PostgreSQL 各 474 条断言全部一致；过程中抓出并修掉一个真实缺陷：支付宝来源检测认「商户订单号」，真实表头是「交易订单号/商家订单号」，已按 Kotlin 契约修正并补单测。
- [x] CLI 端到端覆盖准备后移走文件、缺映射零写入、错误参数、分页去重、冲突排除、草稿空金额、正式组成项金额与账户、重复导入、旧 ID 拒绝和收据重放。

- [x] **与改造前 CLI 的结果对照**：`compose/rust/scripts/e2e/legacy-parity/run-legacy-parity.sh` 在 HEAD worktree 上构建并运行Kotlin/JS CLI 与旧后端，让旧 CLI 导入同一批脱敏账单，再与 Rust CLI 逐条比对 `(UTC 时间, 金额, 交易对方, 备注)`；产物 `report.json`。实测：旧 188 行 / 新 188 行，**`(时间, 金额)` 差异 0**，177 行完全一致，11 行（全部建行 XLS）只在文本字段上不同——旧口径 `counterparty` 取「交易地点/附言」去渠道前缀、`note` 取附言原文；新口径取「对方账号与户名」整列与摘要。`references/ccb-debit-xls-format.md` 未固定该推导规则，故按「保留新口径 + 容忍记录」处理（`compare.py --strict` 可要求逐字一致）。- [x] 真实切片门禁（脱敏真实账单）：`compose/rust/scripts/gate/real-slice-gate.sh`（已接进 `run-all.sh`，双端各 24 条断言）只用 `ft-cli` 打后端。语料 `scripts/gate/fixtures-real/` 由 `make-fixtures-real.py` 从真实切片生成：**只脱敏身份字段**（账户/卡号/邮箱/订单号/对方假名），`交易对方`/`备注`/`金额`/`日期` 保持原值，因此关系配对按真实语义触发；同一笔交易在多份文件里假名不一致时按订单号对齐（`aliases.json`），否则跨文件去重与配对都会失效。实测暴露并修掉四处真实缺陷：支付宝 CSV 是 GB18030（未解码导致整个来源认不出）、建行 XLS 无 CCB 分支且日期是 `YYYYMMDD`、`occurred_at` 未做本地→UTC 转换（两端绝对时刻不一致且比 oracle 晚 8 小时）、备注取错列（微信应取「商品」、支付宝应取「商品说明」，不得回退「备注」）。另有 `real-vs-desensitized.py` 做「真实数据 vs 脱敏数据」对照，见下一条（已扩成 14 份全量 + 多轮乱序 + 双端）。
- [x] 14 份脱敏表格账单共 8,690 行，去重并排除固定字段冲突后保存 7,897 笔，微信 3,549、支付宝 3,395、建行 953，156 组关系配对。生成器按单文件订单号和时间、金额独立判定冲突。同编号付款和退款两行均跳过。工行借记卡历史脱敏样本缺文件头，先验证拒绝，再用带合成卡号的临时副本检查原流水。

- [x] 2026-12-21 19:42 CST，HEAD 及基线 f31f2a07b，隔离暂存构建。cargo build --locked、cargo test --workspace --locked 通过（217 项，另有投资 1 项忽略）。scripts/gate/test_statement_diff.py 9 项通过。scripts/gate/real-vs-desensitized.py 在本机只读对比 14 份原始及脱敏文件，seed 20261214、SQLite 和 PostgreSQL 18 专用 _test 库各 4 轮。每轮均为 7897 条流水、156 组关联、15 张收据，逐字段差异 0，版本轨迹一致。修复前两处空白不等，修复后 Rust 读回长度一致。audit-corpus.py 通过，临时库和工作目录无遗留。
- [x] 双后端矩阵（基础路径）：SQLite 与 PostgreSQL 18 各跑完整导入 + 手工写记录 + 收据 + 分页 + 同键重放，库从空库初始化。PG 侧曾暴露 3 处 SQLite 发现不了的差异，均已修：`INT4` 不能解码成 `i64`（`rows::get_i64` 加 `i32` 回退、`SELECT id::bigint` / `RETURNING id::bigint`）、`active` 是 `boolean`（新增 `rows::get_bool`）、收据 INSERT 的 PG 分支漏了 `plan_id` 列。
- [x] **DDL 改动必跑双端**（本轮已按此执行：28 表在空 PG 18 库建出，且同一串请求在两端都通过）：`compose/rust/schema/{sqlite,postgresql}.sql` 任一处改动，除 `cargo test -p ft-store` 外必须对空 PG 库执行 `psql -v ON_ERROR_STOP=1 -f postgresql.sql` 并断言 27 张表——SQLite 允许前向引用与宽松默认值，翻译规则不足以发现 PG 的建表顺序、`boolean` 默认值与类型差异（本轮已踩到 3 处）。
- [x] 幂等与故障由 `scripts/verify/fault.sh` 覆盖暂存过期、并发替换、并发同键重放、事务中断、账户查询和组合支付不误配退款。


- [x] 上传安全：解压比、行数、字节数上限；zip/xls bomb 拒绝。实现：`FT_IMPORT_MAX_UPLOAD_BYTES`（默认 64MB，超限 413 `import_file_too_large`）、`FT_IMPORT_MAX_ROWS`（默认 100000，超限 422 `import_rows_too_large`）、`ft_import::xlsx_source::guard_archive`（只读 zip 中央目录声明体积：解压总量 >64MB 或压缩比 >200 且 >1MB 即 400 `import_archive_bomb`，4 个单测覆盖）。取证：`scripts/verify/{upload-limits.sh,upload-limits.py}` 双端各 4 条断言全过，炸弹载荷 3KB 声明 3MB。
- [x] `cargo build --release --locked` 和 `scripts/perf/cli-bench.py`，双库各 9 个场景，5 次预热、30 次采样，延迟及 RSS 均在原预算内。含 1,000 笔重复与 1,000 笔新增的批次，processing 首屏 p95 为 6.2 / 6.9 ms，review 首屏为 5.1 / 9.1 ms。
- [x] `scripts/gen-routes.py --check` 和 `scripts/gen-entrypoints.py --check` 通过，性能清单中的 HTTP 和 CLI 入口与源码一致。路由已登记不代表业务语义完整。
- [ ] R2 真实存储桶未联调。需授权专用测试桶和隔离前缀后检查生产凭据权限、静态加密配置、条件创建、读取、删除及过期清理。按 D11 仅暂存解析结果、逐行原文、摘要及批次信息。
- [x] 退役门禁使用 fault.py 请求四个旧路径，验证不再注册且账本版本不变。

## 7. 发布

- [x] 联合建议沿用已有整组拒绝约定，更新账本和总功能地图。无通用规则、配置或 CLI 变化。服务回退后已拒绝的建议仍保持原决定。未发布。

- [x] 用户确认已有订单的变化预览后默认随导入更新，只有明确稍后处理才留到流水详情。该规则写入导入规格，未扩大为通用规范。核查 CLI 使用说明、流程、功能地图与导入契约。继续现有术语，未改投资。暂存格式 6，回退需成套切换和重新预览，不改生产环境。观察重导更新、重复及延后计数。

- [x] README、导入和总览功能地图、生成合同及场景已更新。时间只用于本次同编号多文件选择，不能覆盖跨批次的账本事实。异常行按已有决策跳过，不增加通用规范。回退需配套服务和客户端，丢弃暂存批次后重开。未发布。

- [x] 核实账户列表和账本分页示例。修正采样参数无需变更命令、预算或通用规则。未发布。

- [x] 仅收窄旧记账入口，保留投资资金进出。收支文档已指向正式命令，性能入口清单已同步，无新增通用规则。无需迁移数据。回退应保持普通写入限制。

- [x] 账户创建及追加币种说明已更新，正式产品功能地图和词表无新增业务对象。合同继续遵循服务端校验、最小写入及明确版本，CLI 决策委托不作为产品通则。回退时同步回退客户端和服务端，避免重新开放无版本写入。

- [x] 账本公开接口文档及入口清单同步。分页不改变页面可用功能和文案，Compose 线上业务使用专用查询。客户端和服务端一起回退，游标失效从首页读取。工作区隔离已有项目约束，不另设规则。

- [x] 更新 compose/README 和 CLI 端到端说明。结果未知时查询原操作遵循既有写入原则，不新增通用规则。回退需要同步恢复 CLI 和服务端，注意手动保存未决操作键。

- [x] 用户确认删除终端同步与旧转账。README、入口清单、终端验收和收支功能地图已同步。投资 HTTP 仅保留原投资用途。适用范围限本业务，未新增通用规则。需回退时同步回退服务和 CLI。

- [x] 原始账单仅用于本机授权对比，未提交原文、映射或临时库。生成和对比依赖见 scripts/gate/README.md。用户决定真实 R2 联调留作上线前检查，不以本机测试代替。无需新增跨业务规则。

- [x] 用户决定可定位的异常行统一跳过并说明原因。该规则适用于现金账单，不扩展至文件结构、资源上限或系统故障。合法双币交易按银行实际入账，保留原始交易信息。已更新导入主规格和变更、流程、功能地图、README、工行及异常行参考，复查词表与 CLI 说明，无新增通用规范。上线前结束旧批次，关注跳过原因分布与多币余额。回退时停用双币导入，既有流水不改写。未部署。

- [x] 用户确认建行缺币行沿用处理明细。借记原币与逐行跳过只适用于对应账单，沿用原有事实保真规范。已同步主规格、变更、功能地图、CLI 说明和命令示例。复查词表与配置，无新概念或配置。上线前需结束旧暂存，回退时停用受影响的外币导入，检查按币种汇总与跳过原因。未部署。

- [x] 工行合成测试不影响客户端、发布配置和业务行为。复查解析、隔离进程、脚本及使用文档，无需更改命令、功能地图和词表。沿用真实财务数据留在仓库外的规则，无需新增规范。回退产品时保留测试去敏。

- [x] 无编号账单按主规格保留原账，只有可靠证据才能补记。功能地图、导入说明、CLI 技能及身份草稿进度已更新。不推广为通用规则。发布前排空旧预览，回退时保留已提交的有效绑定和草稿，暂停新确认直至版本一致。

- [x] 文件内重复次数按现有 statement-import 要求处理，不增加通用规范。已同步导入和总览功能地图。命令、接口字段、词表、配置及库结构无变化，README 和调用示例仍适用。回退不得删除已保存的同内容独立流水。跨文件范围和歧义判断单独处理。

- [x] D12 已同步功能地图、导入指南、暂存配置、技能和接口参考。确认前退出、确认后等待并按原操作查结果只适用于现金导入，沿用现有术语，不扩展为通用规则。README 的上传及暂存配置仍适用。回退需配套恢复原客户端、服务端和清单，不改数据库。未执行生产发布或远端清理，真实 R2 仍未联调。

- [x] 同币种只传一个金额、跨币种指定到账金额属于转账命令约定，已同步使用说明、功能地图与 CLI 规格，不扩展为通用规则。无新表或存储迁移，可回退 CLI。

- [x] 已同步账户、现金账本和总功能地图、Compose README、ft 使用说明。沿用旧业务 JSON 与当前进程查收据的决策，未新增通用规则。无数据迁移，服务端可先上线，需回退时先回退 CLI。

- [x] 身份与工作区同步 Compose README、工作区及总功能地图与 ft 操作指南。两种密码输入和会话 JSON 属 CLI 合同，无新增通用规范。状态文件仍为明文，避免共享。无数据迁移，可回退 CLI 二进制。

- [x] 助手配置、策略命令及客户端用法见 compose/README.md 和功能地图。沿用旧配置并限制 CLI 只查策略是助手专属决定。回退可移除三项模型配置并重启停用推理，观察 503、断流和授权失败，不记录正文或密钥。投资仍在范围外，暂不归档。

- [x] 同步了预览排队规格、路线清单、入口预算及功能地图。CLI 的等待和单次输出是此业务决定，无新增通用规则。单进程重启会丢失排队状态，多实例需固定路由。回退须先停止接收新任务并排空队列，三端请求模板与服务端一起还原。

- [x] 已更新 CLI 技能、Compose 说明、功能地图、D11 和导入契约。币种默认值与暂存范围属于本业务，已有数据最少化原则适用，无需新增通用规则。回滚须同步还原 CLI 和预览校验，不涉及表结构改动。未部署。

- [x] 解析暂存沿用 D11，README、Compose 操作说明、功能地图已注明 R2 变量和未联调范围。原始上传字节暂未留存，不新增通用规则。上线前验证独立前缀的条件写与清理，观察存储不可用、过期和容量拒绝。回退须先停止新建批次并清理或等待到期，未部署或写入外部存储。

- [x] 微信非法转账跳过的决定仅适用于该来源的普通转账，内部格式保留区分依据。沿用现有业务规格，命令、操作说明和功能地图无变化，不新增通用规范。回退本步需让进程内暂存随服务重启清空。

- [x] 在线导入按用户决定将更名等全部版本变化写入现金导入会话 delta。README 与功能地图分开说明接口和页面状态。回退应先停止新确认、保留收据并清空未提交计划，关注确认冲突和恢复失败。客户端业务切换、旧链路删除及排队处理单独验收。

- [x] 紧凑时间修复沿用日期与交易身份合同，无新用户规则。更新功能地图与随机样本说明。无迁移和新依赖。回退前停用连续 14 位时间的文件，避免解析漏行。

- [x] 关联预期按用户决定以实际业务角色为准，沿用已有分类和关联规格，已同步功能地图与脱敏语料说明。未修改已保存建议或引入新规则。回退无需改表，关注同商家密集账单耗时。

- [x] 微信缺方向的行级跳过属于业务决定，已写入导入 delta 和功能地图。无新命令或配置。关注跳过原因和待分类计数，回退前停用此类导入，已写流水不重算。

- [x] 服务接入时再绑定环境变量，当前只使用本地模拟服务，未验证外部服务可用性。无存储、CLI、页面、部署改动或需新增的通用规则，回退随服务。

- [x] 未接生产，无 CLI、界面或发布配置变化，文档只记实现边界。沿用持仓估值现有规则，无新增通用规范。未向真实上游发请求。后续补齐备用源和持仓接入，独立适配器随服务回退。

- [x] 两级功能地图注明行情与估值模块未接入生产持仓读取和刷新。沿用现有业务术语，未引入新配置、命令及通用规则。回退适配器和汇率共用代码无需恢复数据。上线前仍需验证生产来源可用性。

- [x] 文件内重传的行为和数量同步总览、导入功能地图、语料说明、测试生成器与独立预期。沿用业务行规格，无新通用规则。旧测试库的内容散列不能与新位置标识混用，不提供历史数据迁移。回退时使用相同版本的独立测试库。

- [x] 更新总览和导入功能地图，沿用已有支付宝信用还款规格、术语、CLI 和错误合同，无新通用规则。回退本步服务不会改写现有流水，已有导入不自动重算。在线预览手工分摊与整项迁移尚未交付。

- [x] 平台编号要求已写入导入和总功能地图。README、词表、CLI 参数与解析失败合同沿用现有约定。此处沿用导入规格，无需通用规则。可回退本步服务和解析器，整项迁移尚未归档。

- [x] 已更新收支及总功能地图。未新增 CLI、字段、数据库迁移或交互，README、词表和命令示例不变。账号和属性处理沿用原业务规则，不新增通用规则。可随服务回退，旧服务会拒绝组合请求。首次导入创建身份草稿、直接参与关联的流水、资金字段及原文的组合处理仍待迁移，暂不归档。

- [x] 汇率来源已接入内部估值调度，尚未接入正式服务。README、投资架构、词表、功能地图与 CLI 示例仍保持实际开放范围。随服务回退，不迁移数据。上线前仍需验证真实服务的 TLS、响应和耗时。未产生需沉淀的通用规则，待接入完成再归档。

- [x] 行情调度尚未接入线上接口。README、投资架构、词表、功能地图和 CLI 示例保持现有可用范围，未产生通用规则。可随服务回退，无存储变化。待真实来源与上下游接入，变更暂不归档。

- [x] 逐项估值只增加 Rust 领域能力。检查投资架构、功能地图、README、词表及命令示例，不更新可用状态。无新增通用规则，可随服务回退。行情获取、汇总、周期表现、三端接入和 CLI 仍未完成，暂不归档。

- [x] 投资选页仍为内部能力。投资管理架构第 8 节、功能地图及 CLI 说明继续标注实际接入状态。无新增用户规则，无数据变更，可独立回退。路由和全量迁移未完成，暂不归档。

- [x] 草稿合并复用原有组合请求，未加 CLI 参数或 UI。已复核功能地图、命令示例、导入说明和词表，无需改变用户操作文档或新增通用规则。Web 和原生端共享既有请求模型，未改生产客户端，不需原生包及设备验证。回退本步会拒绝组合操作，已提交结果不变。其余在线业务切换和旧链路删除未完成，不归档。

- [x] 本步沿用已有合并和保留当前信息操作，仅调整服务端，Web 与原生端共用已有的待处理事项。未改客户端，无需重建 iOS 包或实机验证。已复核功能地图、导入说明、词表、命令及 README，入口不变，无新通用规则。回退本步代码不撤销已提交的合并。直接参加关联的端点和同次处理其他问题尚未接入，未归档。

- [x] 反向关联候选只影响 Rust 服务端，Web 和两原生端沿用详情与维护请求，无共享生产代码或布局改动。未执行原生设备或 iOS 包。已复核功能地图、词表、README、接口和命令，既有维护行为与入口不变。用户暂缓的多支付项预览未调整，不增加通用规则。回退代码不逆转已完成的合并。直接占用的关系端点与不完整支付项等仍待迁移，暂不归档。

- [x] 持仓计算只在 Rust 领域内可用。复核投资架构、功能地图、README、命令示例和词表，用户操作和对外合同无变化，未调整现状说明。没有新增产品规则或客户端变动，无需浏览器或原生构建。可按提交回退，无表变动。后续需验证双库事件顺序、估值和 Compose 调用，不归档。

- [x] 收据属于现有线上接口修复。复核 docs/import、功能地图、词表、README 和 CLI，用法未变。Web、Android、iOS 共享调用方式不变，仅调整 Rust 和 Android 测试，不影响页面和交互，未重跑浏览器、设备或 iOS 包。无新通用规则，回退本步无需更改存储。投资与其余迁移未完成，暂不归档。

- [x] 记账和转账单笔命令、文案及 CLI 契约无变化，功能地图、词表、README、配置和通用规则无需调整。可独立回退测试。

- [x] 分类用例迁移未改变功能、命令、配置和术语，功能地图与说明仍适用。父分类改名按主规格验证，无需新增规则。可独立回退测试与采样。

- [x] 账户和选项沿用已有契约与功能地图，无新增页面、命令、部署设置、术语或通用规则，README 和引用无需调整。可单独回退客户端提交。旧选项服务端接口仍有独立回归，在清理旧链路前保留。

- [x] 身份合并已更新功能地图和设计。CLI 参数和 JSON、配置、表结构及词表无变化，无需修改 README 或增加通用规则。仅限独立流水，首次导入生成身份草稿、财务补全、同时采用来源和完整关系组仍待接通，不归档。回退时停用合并入口并保留原编号别名查询，勿撤销已提交的账本。

- [x] 支付项匹配计算未接入用户流程，功能地图仍标记未开放，无配置、接口、词表或规则变化。可独立回退本计算模块。

- [x] 已同步功能地图、来源检查设计。沿用既有按钮、参数和收据，无新命令、术语、配置、表和通用规则。回退前停止新操作，旧服务不提供独立选择，已完成的草稿保留。观察来源冲突及旧计划拒绝。

- [x] 已同步功能地图和账单更新设计。未新增界面、命令、配置或通用规则。回退服务后须重开未提交预览，已保存的收支和账单备注保留。观察原文派生、人工清空和保护标记。账单更新页面已获用户确认。

- [x] 已同步功能地图和维护分页设计。既有 HTTP 接口与客户端参数不变，无新术语、CLI、配置、表结构和通用规则。回退服务会使在线列表恢复 404，未提交操作需重新预览。观察失效游标和计划读取错误。整体迁移仍在进行。

- [x] 投资详情已同步投资架构与功能地图，检查词表、README、调用示例与 CLI，无新通用规则。回退需同时撤回服务和客户端并保留隐私过滤。列表、估值及旧依赖尚未完成，暂不归档。

- [x] 投资批次已同步功能地图及导入边界，复查 README、词表、技能与 CLI 示例，未修改命令或成功 JSON。沿用既有写入安全和精确金额规则，无新增通用规范。原始券商文件未接通。升级和回退前停止新同步并等在途操作结束，旧版未完成同步留下的投资子收据可能因摘要变化而冲突，须检查原收据与事件，不可直接换键重发。无表变更。观察冲突和写入失败，迁移整体暂不归档。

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
- [x] 部署配置。Compose 和 Render 均使用 `compose/rust/Dockerfile`，运行 `ft-server`。API、CI 和局域网 Nginx 使用 `/healthz`，依赖检查使用 `/readyz`。Compose 的 Web 来源由同一组主机和端口配置生成。恢复步骤只适用于相同结构版本的 Rust 备份，见[本地部署说明](../../../../docs/deployment/local-docker-postgres.md)。上线前仍需按实际环境检查代理、数据库与 R2。
- [x] 文档收尾：`docs/shared/product-coding-rules.md`、`DOMAIN_GLOSSARY.md` 按新技术栈校正；`ui-design-rules` 不改（前端未动）。已完成：`compose/README.md`（服务端/CLI 段与性能门禁段改写为 Rust）、`docs/deployment/local-docker-postgres.md`（api 图标与空库基线说明）、`compose/rust/scripts/perf/README.md`。待改（仍指已删除路径，属历史或待重写正文）：`docs/README.md`、`docs/feature-map.md`、`docs/shared/feature-map.md`、`docs/shared/kotlin-backend-migration.md`、`docs/cash-ledger/cash-ledger.md`、`docs/cash-ledger/feature-map.md`、`docs/import/cash-import-flow.md`、`docs/import/cash-import-fixtures.md`、`docs/import/cash-import-redesign-contracts.md`、`docs/investment/investment-management-architecture.md`、`references/*.md`（微信/建行/工行账单格式参考）、`.agents/skills/{statement-source-onboarding,investment-statement-importer-onboarding,openspec-apply-change}/SKILL.md`。另：`scripts/generate_cash_import_fixtures.py` 的 xls/xlsx 分支随 POI 下线改为明确报错，表格 fixture 需 Rust 侧生成器补齐。 **本轮已改**：`docs/README.md`、`docs/feature-map.md`、`docs/shared/feature-map.md`、`docs/shared/kotlin-backend-migration.md`（开头加「Kotlin 后端与 CLI 已删除」历史说明）、`docs/cash-ledger/cash-ledger.md`、`docs/cash-ledger/feature-map.md`、`docs/import/cash-import-flow.md`、`docs/import/cash-import-fixtures.md`、`docs/import/feature-map.md`、`docs/import/cash-import-redesign-contracts.md`、`docs/investment/investment-management-architecture.md`（表头标历史、实现链接改 Rust）、`references/` 5 份（`wechat-neutral-txns`、`ccb-debit-xls-format`、`icbc-statement-format`、`payment-statement-direction-audit`、`statement-row-handling`）、`.agents/skills` 3 份（`statement-source-onboarding`、`investment-statement-importer-onboarding`、`openspec-apply-change`）。`scripts/generate_cash_import_fixtures.py` 补齐 XLSX 生成（纯 Python zipfile + inlineStr，已用 `ft-import` 解析验证：`wechat` / 1 行 / `-28` / `星巴克`），XLS（BIFF8）显式报错并写明替代路径。
- [x] Kotlin 服务端、CLI 和依赖它们的工作流已删除。Compose 保留在线操作、表单、助手和投资展示。Rust 继续读取 client-operations 的 cash-import-slice 脱敏样本及 business-domain 的原始对照资源。移除本地计算专用的旧生成脚本和账本快照夹具。
- [x] 现金导入已切到服务端批次，原写集入口与过渡诊断一并移除。投资仍使用的 Worker 不属于本次退役。
- [x] 既有库处置（D7）：本地与预发库按丢弃处理——清空后以空库初始化，不导出、不写迁移脚本；Rust 服务端遇历史库必须明确拒绝。 实测：造一个 `ft_schema_version=2` 的 SQLite 旧库启动 `ft-server`，进程直接以 `storage_schema_mismatch` 退出，不做就地修补。
