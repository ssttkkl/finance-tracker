# 运行时数据库

## Purpose

定义 Finance Tracker 在 PostgreSQL 与 SQLite 上运行时必须保持的数据库选择、账务一致性、事务、安全和错误合同。

## Requirements

### Requirement: 显式选择唯一运行时数据库

系统 MUST 只通过显式数据库 URL 选择 PostgreSQL 或文件型 SQLite，且一个进程只能使用一个运行时数据库。系统 MUST NOT 自动探测、静默回退、双写或把 CSV、JSON、YAML、Git 文件当作运行时账本。服务端 MUST 通过 `FT_DATABASE_URL` 选择数据库。

#### Scenario: 使用 PostgreSQL
- **WHEN** 数据库 URL 指向可用且已达到当前 schema 版本的 PostgreSQL 数据库
- **THEN** 服务端 MUST 只在该数据库中读写当前工作区，Web 通过服务端访问账本

#### Scenario: 使用 SQLite
- **WHEN** 数据库 URL 指向允许初始化的空 SQLite 文件或版本校验通过的 SQLite 文件
- **THEN** 同一组用户操作 MUST 使用该文件完成，且不得尝试连接 PostgreSQL

#### Scenario: 缺少或非法配置
- **WHEN** 数据库 URL 缺失、格式非法、数据库不可用或 schema 版本不受支持
- **THEN** 系统 MUST 失败关闭并返回可操作的脱敏错误，且不得创建其他事实源作为回退

### Requirement: 双后端保持账务和审计等价
相同工作区和相同有效输入在 PostgreSQL 与 SQLite 上 MUST 产生等价的账户、现金流水、投资事件、交易关系、投影和查询结果。金额、数量、汇率和成本 MUST 使用精确十进制语义，数据库选择不得改变币种、精度、幂等、来源追踪或逻辑删除结果。

#### Scenario: 比较确定性业务结果
- **WHEN** 在两个后端执行同一组确定性账户、导入、关系和查询操作
- **THEN** 两个后端 MUST 依[账本记录身份规则](../ledger-records/spec.md)比较来源、记录数量、精确金额及关联结果，不以跨库生成的代理键是否相同判定业务是否等价

#### Scenario: 拒绝非法十进制值
- **WHEN** 直接记账请求的金额为非有限值、超过支持范围或小数部分有 19 位且末位非零
- **THEN** 两个后端 MUST 在提交前拒绝该操作，且不得发布部分结果

### Requirement: 写入和派生发布保持事务原子性
所有写入、批量导入、关系决定和投影发布 MUST 在明确的事务边界内完成。异常、业务拒绝、锁等待超时或来源校验失败 MUST NOT 发布部分账本记录、部分关系或不可配套的投影版本。

#### Scenario: 导入中途失败
- **WHEN** 最终确认事务内，一项计划写入在提交前重验失败。解析时已隔离的异常行不在该写入集合内
- **THEN** 数据库 MUST 不包含该事务产生的新流水、关系或成功收据，已独立保存的账户不受影响

#### Scenario: 投影发布竞争
- **WHEN** 投影构建期间源账本或已确认关系发生变化
- **THEN** 系统 MUST 拒绝发布过期结果或重新构建，不得把混合版本暴露给使用者

### Requirement: 工作区和数据库错误保持隔离
系统 MUST 在两个后端实施相同的工作区必填、存在性和隔离合同。连接配置、错误和日志 MUST 使用脱敏摘要；SQLite 新建文件及辅助文件 MUST 使用仅所有者可访问的权限，并启用外键约束和有界锁等待。

#### Scenario: 跨工作区访问
- **WHEN** 请求尝试读取或修改不属于当前工作区的账户或账本记录
- **THEN** 两个后端 MUST 拒绝访问，且不得泄露目标对象是否存在

#### Scenario: SQLite 锁竞争
- **WHEN** SQLite 写锁在约定的有界等待时间内无法获得
- **THEN** 系统 MUST 返回稳定的可重试错误，且不得静默丢失写入

### Requirement: 空库初始化与已有库版本检查

Rust 服务端 MUST 在监听前检查显式指定的数据库。SQLite 检查非系统表，PostgreSQL 检查 public 中的普通表。当前结构版本为 9。仅当 `RENDER=true` 且使用 PostgreSQL 时，服务端 MUST 自动执行从已有 Rust 版本到当前版本的完整升级链。首次切换 Kotlin 服务使用独立空库，MUST NOT 就地转换 Kotlin 库。

#### Scenario: 空库首次启动

- **WHEN** 库中没有版本表，也没有其他业务表
- **THEN** 服务端 MUST 在同一事务内初始化当前结构并写入一条 `ft_schema_version` 记录，失败时回滚并停止启动

#### Scenario: 已有库重启

- **WHEN** 唯一版本记录等于当前版本
- **THEN** 服务端 MUST 复用已有库，不重复建表或改写版本时间

#### Scenario: Render 上已有版本 7 的 Rust PostgreSQL

- **WHEN** Render 启动连接到结构完整的 Rust 版本 7 专用 PostgreSQL
- **THEN** 服务端 MUST 增加实例设置表并将版本推进到 8，再升级到 9，保留所有已有账本、权限和版本以外的业务数据
- **AND** 并发启动 MUST 在同一数据库上串行判定版本，后到者不得重复执行迁移

#### Scenario: 迁移失败

- **WHEN** 升级过程中遇到锁超时、结构冲突、SQL 或版本写入失败
- **THEN** 服务端 MUST 回滚整次事务并在监听前停止，日志只包含脱敏诊断。排除故障后可以从原版本重试

#### Scenario: 其他环境只接受当前版本

- **WHEN** 使用 SQLite，或 PostgreSQL 服务进程未设置 `RENDER=true`，且已有库版本与当前版本不符
- **THEN** 服务端 MUST 拒绝启动，不改变已有结构和数据

#### Scenario: 已有库不能识别

- **WHEN** 非空库没有版本表、版本记录缺失或不唯一、版本超前、没有完整升级链，或待升级库缺少必要的业务表
- **THEN** 服务端 MUST 拒绝启动，不降级、不重建、不切换数据库

#### Scenario: Render 上已有版本 8 的 Rust PostgreSQL
- **WHEN** 版本 8 结构完整
- **THEN** 服务端 MUST 为工作区成员添加默认开启的导入自动配对字段和初始值为 1 的独立版本字段并升级到版本 9，保留原数据
