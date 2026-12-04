## MODIFIED Requirements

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
