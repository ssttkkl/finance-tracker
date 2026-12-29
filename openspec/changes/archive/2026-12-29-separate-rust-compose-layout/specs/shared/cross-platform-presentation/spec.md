## MODIFIED Requirements

### Requirement: Compose Web is the Web source of truth for current Native parity

当前 Web 产品目标 MUST 指 `compose/webApp` 和共享 Compose 页面；Compose Web 的启动、预览和浏览器 QA 工具 MUST 位于 `qa/web/`。第一阶段涉及的 Native 页面 MUST 以 Compose Web 已验证行为作为事实源；同一任务的用户可见文案、信息区域顺序、主要操作、加载/空/错误/成功状态和业务结果 MUST 与 Compose Web `compact` 的合同一致。平台渲染器可以使用不同的控件，但不得以实现差异改变产品语义。

#### Scenario: Compare a first-phase screen

- **WHEN** 使用者在 Compose Web `compact` 和 Android 或 iOS Native 打开认证、工作区、收支账本、手工记账、凭证或账单导入中的同一页面
- **THEN** 两端 MUST 展示相同的页面标题、核心区域顺序、主要操作、状态语义和服务端结果
- **AND** 允许的控件差异 MUST 只影响交互表面，不得改变字段含义、确认时机或结果
