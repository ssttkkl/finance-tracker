## MODIFIED Requirements

### Requirement: 客户端操作按各自运行时的生成契约调用

客户端业务操作 MUST 通过由服务端契约生成的类型与调用层访问。契约由 Rust 侧统一定义，Rust CLI 使用其生成的 Rust 类型，Compose 客户端按同一契约生成 Kotlin 类型；两侧 MUST 来自同一份契约定义，不得各自手写字段口径。由于产品未发布（D13），接口无需保持历史形态：跨端一致性由同一次生成保证，而不是由兼容层保证。

客户端的计算职责按目标形态统一，不按客户端分叉：

- 任何客户端 MUST NOT 承担导入的解析、账户映射、关系匹配或计划/写集计算，这些一律由服务端完成；
- Rust CLI MUST 只做传输、只读缓存与渲染；
- Compose 客户端在迁移窗口内 MUST 保留既有端侧导入计算以维持可用性，但该能力 MUST 冻结：不得新增来源格式、不得新增或修改导入规则、不得放宽校验；其在线优先改造由后续变更完成。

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

Rust CLI 宿主 MUST 只提供网络传输、只读缓存与凭据存储；Compose 宿主在迁移窗口内 MUST 继续提供其现有平台能力与本地存储，且不得新增导入相关的本地能力。

Rust CLI 在离线时 MUST 明确拒绝依赖服务端计算的操作，不得返回本地推算结果；Compose 客户端在其接入新流程前的离线行为保持不变。

#### Scenario: CLI 断网读取账本

- **WHEN** CLI 在断网状态下读取已缓存账本
- **THEN** 其 MAY 返回只读缓存，并 MUST 标注数据版本与在线要求
- **AND** 缓存 MUST 可整体丢弃而不影响任何财务事实

#### Scenario: Compose 现有离线路由

- **WHEN** Compose 客户端在断网时执行现有导入流程
- **THEN** 其行为 MUST 与本变更前一致，不得因服务端新增批次能力而改变
- **AND** 该行为 MUST 视为过渡态，不得据此扩展端侧能力

## REMOVED Requirements

### Requirement: 客户端业务操作可通过有类型的 Kotlin 接口调用

CLI 已改为 Rust，客户端操作不再由 Kotlin 接口统一承载；由「客户端操作按各自运行时的生成契约调用」取代。
