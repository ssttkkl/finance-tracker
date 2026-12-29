# shared/kotlin-backend-parity Specification

## Purpose

定义 Rust 服务端的入口、存储、安全与解析隔离合同。能力 ID 沿用原名称，具体接入范围见[规格总览](../../README.md)。

## Requirements
### Requirement: 后端运行时保持全部现有合同

后端运行时 MUST 为 Rust（axum + sqlx），并 MUST 覆盖现有能力的完整能力面：认证、工作区、账本读取、在线导入批次、确认与收据、同步与助手等既有入口的路径与业务语义。响应形态（字段命名、错误码文本、分页游标）由 Rust 侧定义，允许与 Kotlin 实现不同，偏离 MUST 登记在 `design.md` 的接口偏离清单。

由于产品未发布（D13），运行时更换 MUST NOT 承担兼容义务：不保留旧客户端解析细节、不保留打开 Kotlin 历史数据库的能力、不保留旧密码哈希与令牌格式、不做客户端版本协商。在用的客户端（Rust CLI、Compose）与服务端在同一变更族内适配，向后兼容不是验收项。

账本分区读取 MUST 在同一只读事务内校验工作区、账本版本、游标并读取当前页，响应前再次检查会话。分页游标 MUST 绑定工作区、版本、分区和末行标识。选择下一页与排序 MUST 使用相同的数据类型。整份快照和离线增量流不再提供。

数据库 MUST 显式选择 PostgreSQL 或 SQLite，遵守[运行时数据库](../runtime-database/spec.md)的初始化、版本校验和 Render 启动迁移范围，禁止静默回退或双写。

必须保留的是财务与存储不变量：工作区隔离、角色、来源证据、修订冲突、TTL/CAS、永久幂等收据、审计与完整组合同，任一入口不得因运行时更换而弱化。

普通账户创建、更新和删除 MUST 同时指定工作区及操作键，更新和删除 MUST 检查账户修订。不得通过省略字段或借用投资账户操作绕开校验。

未移植入口 MUST 以可识别状态返回并在清单中登记，且不得以代理旧后端或局部实现宣称全量迁移完成。

#### Scenario: 分类写入需要具名字段

- **WHEN** 请求新建、编辑或排序收支分类，以数组按位置传参，或在同一对象中重复传入字段
- **THEN** 服务端 MUST 返回 400 和 payload_invalid，保留原目录、目录版本和账本版本

#### Scenario: 运行环境使用正式存活探测路径

- **WHEN** CI 或局域网反向代理探测 Rust 服务是否存活
- **THEN** 调用方 MUST 使用 `/healthz`，Rust 服务 MUST NOT 为 `/health` 保留成功响应
- **AND** 检查依赖是否就绪时 MUST 使用 `/readyz`

#### Scenario: 现金流水必须明确记录来源

- **WHEN** 在 SQLite 或 PostgreSQL 保存现金流水
- **THEN** 写入方 MUST 明确标记账单导入、手工记账或手工转账，数据库 MUST 拒绝缺失或不支持的来源
- **AND** 只有导入流水才能作为账单关联的候选，不能根据手工流水的编号推断账单来源

#### Scenario: 同一写入重复携带操作键

- **WHEN** 使用 `Idempotency-Key` 请求头标识操作的写入请求重复携带该请求头，即使值相同
- **THEN** 服务端 MUST 在写入前返回 400，不执行命令、不生成收据、不推进账本版本

#### Scenario: 按原操作键恢复收据

- **WHEN** 用户在原工作区通过 `GET /api/v1/cash-mutations/receipts/by-key?key=...` 查询记账收据
- **THEN** 服务端 MUST 只按一个完整的原操作键查询当前用户的收据。重复参数、别名、无效键返回 400，路径传键不能读取收据。合法键里经过编码的保留字符不改变键值

#### Scenario: 查询账户时切换工作区

- **WHEN** 用户查询账户列表、单个账户或账户余额
- **THEN** 服务端 MUST 在读取完成后复验会话及当前工作区，无权继续访问时不得返回原账户。若结果含可编辑或可删除权限，读取期间写权限发生变化时 MUST 拒绝过时结果
- **AND** 查询明确提供的 `view` 为空、重复或不属于该入口支持的用途时，服务端 MUST 返回 400 `invalid_filter`

#### Scenario: 读取收据明细

- **WHEN** 原操作者在原工作区按收据 ID 读取 `rows` 或 `relations`
- **THEN** 服务端 MUST 分别按结果 ID 升序返回流水或关联明细，使用 `after` 和 `limit` 翻页，结果 ID 与游标为十进制字符串。读取结束时 MUST 复验会话和当前工作区
- **AND** 服务端 MUST NOT 通过旧单数路径、任意结果类型或附加路径段返回明细

#### Scenario: 客户端按新契约调用

- **WHEN** Rust CLI 或已适配的 Compose 客户端调用已移植能力
- **THEN** Rust 后端 MUST 返回契约定义的响应与数据库结果
- **AND** 未移植入口 MUST 返回可识别的不可用状态，不得转发到旧实现

#### Scenario: 未适配的旧客户端调用

- **WHEN** 仍按历史响应形态解析的客户端调用已变更形态的接口
- **THEN** 服务端 MUST NOT 为其保留兼容层或双形态响应
- **AND** 该客户端 MUST 在自身变更内适配

#### Scenario: 初始化数据库

- **WHEN** Rust 后端对空库启动
- **THEN** 它 MUST 幂等完成 schema 初始化，重复执行不报错
- **AND** 它 MUST NOT 打开或迁移历史 Kotlin 库

#### Scenario: 提交响应丢失

- **WHEN** 一次提交已经成功但客户端未收到响应
- **THEN** 原幂等键核实 MUST 返回原成功收据，且不得重复财务写入

### Requirement: 保留存储与安全不变量

Rust 后端 MUST 保持事务边界：一次写集应用 MUST 在单事务内完成事实写入、账本版本递增、快照缓存失效与收据写入，任一步失败整笔回滚。

两种数据库的方言差异 MUST 集中在存储层，领域层不得感知；金额 MUST 以精确十进制处理，不得经由浮点。

认证 MUST 使用 argon2id 并经配置定参；会话令牌摘要 MUST 使用 SHA-256；一次口令校验不得因历史格式兼容而分叉。

#### Scenario: 写集中途失败

- **WHEN** 写集应用在任一表写入失败
- **THEN** 事务 MUST 整体回滚，`ledger_seq` 不前进，且不留下半成品事实

#### Scenario: 双后端等价

- **WHEN** 同一导入在 SQLite 与 PostgreSQL 上执行
- **THEN** 财务结果、收据摘要与分页结果 MUST 等价，差异仅限数据库实现细节

#### Scenario: 用旧库文件启动

- **WHEN** 以历史 Kotlin 实现创建的数据库文件启动服务
- **THEN** 服务端 MUST 明确拒绝或要求空库重建，不得尝试就地迁移
### Requirement: PDF 解码故障与服务进程隔离

Rust 后端 MUST 通过 PDFium 在每次新建的独立工作进程中解码 PDF，限制服务级同时解析数量、单次堆内存、总执行时间和输入输出规模；密码不得进入参数、环境、日志或持久文件。失败或超限 MUST 丢弃全部结果并释放进程及准入名额。文件／网络沙箱本轮暂缓，不得将进程隔离声明为操作系统权限隔离。CSV 读取合同不因此改变。

#### Scenario: 某租户提交难以解析的 PDF
- **WHEN** PDF 工作进程超时、耗尽堆内存、异常退出或返回不完整结果
- **THEN** 宿主 MUST 终止该次解析并返回可识别错误，不返回部分账单，不遗留占用名额，也不终止服务进程

#### Scenario: 多租户同时请求解析
- **WHEN** 服务已经达到 PDF 并发上限
- **THEN** 新请求 MUST 在启动进程之前明确失败，不创建无界进程或无界等待队列；先前请求结束后名额可供后续请求使用

#### Scenario: 加密 PDF 和后续请求
- **WHEN** 使用者提交加密 PDF，随后另一个请求开始解析
- **THEN** 缺密码、错误密码和成功保持可区分；后续请求 MUST 使用全新工作进程，不复用前次密码或解析对象

### Requirement: Rust 服务启动与探测

容器 MUST 运行 `ft-server`。监听地址由 `FT_BIND` 指定，程序默认 `127.0.0.1:8080`，容器默认 `0.0.0.0:8080`。启动须通过[数据库检查](../runtime-database/spec.md)及[导入暂存配置检查](../../import/cash-import-session/spec.md)。

#### Scenario: 区分存活与就绪

- **WHEN** 运维者查询 `/healthz` 与 `/readyz`
- **THEN** 前者 MUST 返回进程存活状态 `ok`。后者必须先检查数据库连接和解析进程，成功才返回 `ready` 和当前结构版本

#### Scenario: 解析输入和时限

- **WHEN** 服务端向工作进程提交 PDF
- **THEN** PDF MUST 不超过 64 MiB，密码不得含空字符或超过 1,024 个字符。解析时限 `FT_PARSE_TIMEOUT_MS` 默认为 60,000 毫秒，可设 1 至 60,000 毫秒。超时返回 503 和 `worker_timeout`

#### Scenario: PostgreSQL 连接安全参数
- **WHEN** 显式 PostgreSQL URL 携带 `sslmode` 或 `channel_binding`
- **THEN** 后端 MUST 保留合法参数的加密、证书校验和通道绑定语义；缺省时沿用驱动默认值，不静默移除、忽略或降低已指定要求

#### Scenario: 非法连接参数
- **WHEN** URL 包含未知、重复、空值或非法连接参数，或不可解析的编码
- **THEN** 后端 MUST 在连接前以安全的 `storage.config` 拒绝启动，不记录连接串、用户名、密码或原始参数正文；SQLite 不接受这些 PostgreSQL 参数

### Requirement: 入口清单替代旧 ABI 清单并登记旧入口下线计划

服务端 MUST 维护一份可机读的入口清单，逐条列出方法、路径与实现状态；该清单 MUST 与源码里的路由注册保持一致（CI 用 `scripts/gen-routes.py --check` 校验），并 MUST 作为替代 Kotlin 时期 ABI 清单的权威来源。`GET /api/v1/openapi.json` MUST 由这份清单生成，不得手工维护第二份。

旧后端声明过但业务上不再需要的入口 MUST 显式标记为弃用并给出下线条件，不得静默保留；弃用入口在窗口内 MUST 维持原有校验（未知字段与未移植集合拒绝），用量 MUST 可按调用方与时间窗读出，作为下线判断依据。

#### Scenario: 清单与源码不一致

- **WHEN** 新增或改动路由后没有重新生成清单
- **THEN** `scripts/gen-routes.py --check` MUST 失败并指出差异条目

#### Scenario: 收支写入使用正式事务

- **WHEN** 调用单流水删除、无账户上下文的旧转账、转账数组或缺少编辑意图的计划接口
- **THEN** 服务端 MUST 拒绝请求，不生成计划、流水和收据，也不推进账本版本。接口清单 MUST 不再列出单流水删除与旧转账
- **AND** 投资同步请求含普通转账时 MUST 在执行前整批拒绝，纯投资请求沿用投资合同

#### Scenario: 在线导入不再接受旧写集请求

- **WHEN** 读取路由清单或查询 API 文档
- **THEN** MUST 不再列出旧写集提交、状态、收据和过渡用量接口
- **AND** 在线确认、结果查询及其他业务的收据 MUST 仍可使用
