# 运行时数据库

## Purpose

定义 Finance Tracker 在 PostgreSQL 与 SQLite 上运行时必须保持的数据库选择、账务一致性、事务、安全和错误合同。

## Requirements

### Requirement: 显式选择唯一运行时数据库

系统 MUST 只通过显式数据库 URL 选择 PostgreSQL 或文件型 SQLite，且一个进程只能使用一个运行时数据库。系统 MUST NOT 自动探测、静默回退、双写或把 CSV、JSON、YAML、Git 文件当作运行时账本。生产入口 MUST 由 Kotlin 后端提供，不再要求 Python 运行时或 Alembic。

#### Scenario: 使用 PostgreSQL
- **WHEN** 数据库 URL 指向可用且已达到当前 schema 版本的 PostgreSQL 数据库
- **THEN** Web 和 Application Service MUST 只在该数据库中读写当前工作区

#### Scenario: 使用 SQLite
- **WHEN** 数据库 URL 指向可用的 SQLite 文件
- **THEN** 同一组用户操作 MUST 使用该文件完成，且不得尝试连接 PostgreSQL

#### Scenario: 缺少或非法配置
- **WHEN** 数据库 URL 缺失、格式非法、数据库不可用或 schema 版本不受支持
- **THEN** 系统 MUST 失败关闭并返回可操作的脱敏错误，且不得创建其他事实源作为回退

### Requirement: 双后端保持账务和审计等价
相同工作区和相同有效输入在 PostgreSQL 与 SQLite 上 MUST 产生等价的账户、现金流水、投资事件、交易关系、投影和查询结果。金额、数量、汇率和成本 MUST 使用精确十进制语义，数据库选择不得改变币种、精度、幂等、来源追踪或逻辑删除结果。

#### Scenario: 比较确定性业务结果
- **WHEN** 在两个后端执行同一组确定性账户、导入、关系和查询操作
- **THEN** 除数据库内部代理键外，规范化业务结果 MUST 完全一致

#### Scenario: 拒绝非法十进制值
- **WHEN** 输入包含非有限值、超过支持范围或超过 18 位小数的账务数值
- **THEN** 两个后端 MUST 在提交前拒绝该操作，且不得发布部分结果

### Requirement: 写入和派生发布保持事务原子性
所有写入、批量导入、关系决定和投影发布 MUST 在明确的事务边界内完成。异常、业务拒绝、锁等待超时或来源校验失败 MUST NOT 发布部分账本记录、部分关系或不可配套的投影版本。

#### Scenario: 导入中途失败
- **WHEN** 一个导入批次中的任一业务行在正式提交前验证失败
- **THEN** 数据库 MUST 不包含该批次产生的任何新账本记录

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

### Requirement: Kotlin 管理 schema 初始化和版本门禁

Kotlin 后端 MUST 初始化空库并校验现有库。Render 上的 PostgreSQL 启动入口 MUST 在监听端口前应用已登记的向前迁移，使数据库达到已登记的最新版本。当前登记路径为 `20261104_54` → `20261127_55` → `20261129_56`。普通启动 MUST 保留仅校验和空库初始化的逻辑。任何入口 MUST NOT 自动降级、重建现有库或切换数据库。

#### Scenario: 空数据库首次启动

- **WHEN** 后端连接到空的 PostgreSQL 或 SQLite 数据库
- **THEN** 后端 MUST 在单一事务中将 PostgreSQL 初始化到已登记的最新版本，或将 SQLite 初始化到 `20261127_55`，并开始提供 HTTP 服务

#### Scenario: Render 启动升级已知旧版本

- **WHEN** Render 上的后端连接到结构完整且位于登记路径上的 PostgreSQL 旧版数据库
- **THEN** 后端 MUST 在同一事务内按顺序执行剩余迁移、校验版本、必需表、账本变更记录函数和已启用的触发器并提交，之后才能监听 HTTP 端口
- **AND** 迁移 MUST 保留已有账本事实、收据与版本序列

#### Scenario: 并发启动及后续重启

- **WHEN** 多个 Render 实例连接同一 PostgreSQL 库，或同一实例再次启动
- **THEN** 实例 MUST 串行判断和执行迁移，并在取得锁后基于当前版本判断是否需要写入
- **AND** 已达登记的最新版本且通过同样的结构校验时 MUST 直接启动，不重复执行迁移

#### Scenario: 以后登记的向前迁移

- **WHEN** 新镜像在既有 PostgreSQL 迁移路径末尾登记了一个连续的新版本
- **THEN** Render MUST 从已有版本自动执行新的待处理步骤，空 PostgreSQL 也 MUST 到达该新版本
- **AND** 相同启动入口 MUST 根据登记判断待执行步骤，无需新增部署配置

#### Scenario: 普通启动

- **WHEN** 非 Render 启动的后端连接到已有 PostgreSQL，或任一入口连接到已有 SQLite
- **THEN** 后端 MUST 仅校验数据库。PostgreSQL 可以接受结构完整且运行时兼容的已登记版本，SQLite 可以接受结构完整的 55

#### Scenario: 不支持的版本或残缺结构

- **WHEN** 数据库版本未知、较新或缺少必要版本记录或结构，或普通启动连接已知但不兼容的旧版本
- **THEN** 后端 MUST 停止启动，记录脱敏错误，保持原数据库内容

#### Scenario: 建库或迁移失败

- **WHEN** 建库或自动迁移在事务提交前失败
- **THEN** 后端 MUST 回滚整次事务，保留原版本和结构，并停止启动

#### Scenario: 显式升级已验证的 PostgreSQL 旧数据库

- **WHEN** 运维者对已备份且结构完整且位于登记路径上的 PostgreSQL 旧版数据库运行对应的显式升级命令
- **THEN** 后端 MUST 在一个事务内推进一个已登记版本并保留账本事实、收据和版本序列
- **AND** 遇到未知版本或残缺结构 MUST 停止并保持原数据库内容
