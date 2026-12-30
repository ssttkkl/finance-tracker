## MODIFIED Requirements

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
