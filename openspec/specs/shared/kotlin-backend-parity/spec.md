# shared/kotlin-backend-parity Specification

## Purpose
定义 Kotlin 后端与当前后端在 HTTP、后台任务、数据库和安全方面的兼容验收边界，使运行时更换不改变既有客户端的任务流程、财务结果、身份权限和故障恢复方式，也不把局部移植当作全量完成。
## Requirements
### Requirement: 后端运行时保持全部现有合同

后端运行时 MUST 为 Rust（axum + sqlx），并 MUST 覆盖现有能力的完整能力面：认证、工作区、账本读取、写集提交与收据、导入批次链路、同步与助手等既有入口的路径与业务语义。响应形态（字段命名、错误码文本、分页游标）由 Rust 侧定义，允许与 Kotlin 实现不同，偏离 MUST 登记在 `design.md` 的接口偏离清单。

由于产品未发布（D13），运行时更换 MUST NOT 承担兼容义务：不保留旧客户端解析细节、不保留打开历史数据库的能力、不保留旧密码哈希与令牌格式、不做客户端版本协商。在用的客户端（Rust CLI、Compose）与服务端在同一变更族内适配，向后兼容不是验收项。

数据库 MUST 显式选择 PostgreSQL 或 SQLite，双后端不得自动升级真实数据库、静默回退或双写；现有表结构作为建模起点并按精简后结构初始化（删去影子状态表与迁移序号表），允许调整命名、外键与索引，初始化 MUST 幂等。

必须保留的是财务与存储不变量：工作区隔离、角色、来源证据、修订冲突、TTL/CAS、永久幂等收据、审计与完整组合同，任一入口不得因运行时更换而弱化。

未移植入口 MUST 以可识别状态返回并在清单中登记，且不得以代理旧后端或局部实现宣称全量迁移完成。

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

Kotlin 后端 MUST 通过 PDFBox 在每次新建的独立 JVM 中解码 PDF，限制服务级同时解析数量、单次堆内存、总执行时间和输入输出规模；密码不得进入参数、环境、日志或持久文件。失败或超限 MUST 丢弃全部结果并释放进程及准入名额。文件／网络沙箱本轮暂缓，不得将进程隔离声明为操作系统权限隔离。CSV 读取合同不因此改变。

#### Scenario: 某租户提交难以解析的 PDF
- **WHEN** PDF 工作进程超时、耗尽堆内存、异常退出或返回不完整结果
- **THEN** 宿主 MUST 终止该次解析并返回可识别错误，不返回部分账单，不遗留占用名额，也不终止服务进程

#### Scenario: 多租户同时请求解析
- **WHEN** 服务已经达到 PDF 并发上限
- **THEN** 新请求 MUST 在启动进程之前明确失败，不创建无界进程或无界等待队列；先前请求结束后名额可供后续请求使用

#### Scenario: 加密 PDF 和后续请求
- **WHEN** 使用者提交加密 PDF，随后另一个请求开始解析
- **THEN** 缺密码、错误密码和成功保持可区分；后续请求 MUST 使用全新工作进程，不复用前次密码或解析对象

### Requirement: Kotlin 是唯一生产入口

系统 MUST 以 Kotlin 后端作为唯一生产运行时，并从仓库移除对 Python 后端、Alembic 和 Python 后端测试的启动、验证及部署依赖。后端 MUST 接受平台提供的端口与可配置绑定地址，使用显式数据库 URL 和 Web origin，并提供无需业务数据的健康检查；缺少必需配置时 MUST 失败关闭。

#### Scenario: Render 启动
- **WHEN** Render 通过环境变量提供端口、数据库 URL 和 Web origin
- **THEN** Kotlin 后端 MUST 绑定公开地址、完成 schema 校验并接受现有客户端请求

#### Scenario: 健康检查
- **WHEN** 平台请求健康检查路径
- **THEN** 后端 MUST 在不读取业务数据的情况下返回成功

#### Scenario: 缺少必需配置
- **WHEN** 数据库 URL、端口或 Web origin 缺失或非法
- **THEN** 后端 MUST 拒绝启动，不自动探测数据库或回退到其他事实源

#### Scenario: 仓库不再需要 Python
- **WHEN** 开发者在干净检出中构建、测试或部署后端
- **THEN** 流程 MUST 只使用 Kotlin、JVM、Node 与 Compose 工具链，不要求 Python、Alembic 或 Python 后端测试

#### Scenario: 默认后端门禁独立运行
- **WHEN** 开发者或 CI 在干净检出中执行默认 Kotlin 后端测试
- **THEN** 系统 MUST 执行全部自包含测试，并使用显式 `_test` PostgreSQL 配置完成 schema 双后端验证，不依赖已删除的 Python 导出器或仓库外历史迁移夹具

#### Scenario: 显式执行历史迁移证据
- **WHEN** 开发者选择执行依赖外部夹具的历史迁移证据测试
- **THEN** 系统 MUST 提供独立的显式任务并保留原断言；缺少必需夹具时 MUST 报告失败或未完成，不得冒称默认测试已执行这些历史证据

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

#### Scenario: 判断弃用入口是否可删除

- **WHEN** 需要决定旧写集入口能否下线
- **THEN** MUST 以「Compose 迁移到在线优先完成」为唯一触发条件，并 MUST 用用量计数确认窗口内已无调用
- **AND** 删除 MUST 同时移除路由、校验入口、DTO、语料与测试，并同步本规格
