## MODIFIED Requirements

### Requirement: 客户端操作按各自运行时的生成契约调用

客户端业务操作 MUST 通过由服务端契约生成的类型与调用层访问。契约由 Rust 侧统一定义，Rust CLI 使用其生成的 Rust 类型，Compose 客户端按同一契约生成 Kotlin 类型；两侧 MUST 来自同一份契约定义，不得各自手写字段口径。由于产品未发布（D13），接口无需保持历史形态：跨端一致性由同一次生成保证，而不是由兼容层保证。

客户端的计算职责按目标形态统一，不按客户端分叉：

- 任何客户端 MUST NOT 承担导入的解析、账户映射、关系匹配或计划/写集计算，这些一律由服务端完成；
- Rust CLI MUST 只做传输、只读缓存与渲染；
- Compose 正式现金导入 MUST 使用服务端批次和计划，演示使用独立合成数据。

#### Scenario: 契约变更后未重新生成

- **WHEN** 契约字段变更而任一客户端类型未重新生成
- **THEN** 该客户端构建 MUST 失败，不得以运行时字段缺失的形式暴露

#### Scenario: Rust CLI 尝试本地计算计划

- **WHEN** 需要在 CLI 本地得出导入计划或写集
- **THEN** 该能力 MUST 不存在于 CLI，调用 MUST 走服务端

#### Scenario: Compose 被要求新增端侧导入规则

- **WHEN** 需要在 Compose 客户端新增一种导入解析或匹配规则
- **THEN** 该需求 MUST 在服务端链路实现，端侧实现 MUST NOT 扩展

### Requirement: 宿主能力按客户端类型约束

Rust CLI 和 Compose 的在线账本操作 MUST 使用服务端返回的业务结果。客户端可保存会话、任务引用和写入恢复材料，不得以这些材料授予离线写入权限。

#### Scenario: CLI 断网读取账本

- **WHEN** 读取依赖服务端计算的账本
- **THEN** CLI MUST 报告连接失败，不返回本地推算结果

#### Scenario: Compose 正式导入断网

- **WHEN** 使用者无法连接服务端
- **THEN** 客户端 MUST 提示网络异常，不转入本地解析或自行生成写集
