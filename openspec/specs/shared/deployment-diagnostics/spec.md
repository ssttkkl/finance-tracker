# shared/deployment-diagnostics Specification

## Purpose
让部署维护者通过同一次请求的编号关联浏览器和服务端证据，并按构建版本及浏览器运行能力区分服务端响应失败与 Web 本地运行故障。诊断仅使用排查所需的安全字段。
## Requirements
### Requirement: HTTP 请求能与安全服务端日志关联

应用接收的 HTTP 请求 MUST 获得服务端生成的唯一请求 ID。响应 MUST 携带该 ID，允许的跨源调用 MUST 能读取该响应头。应用 MUST 记录完成请求的状态与耗时，日志只能包含安全的诊断字段。

#### Scenario: 允许来源的登录请求

- **WHEN** 允许的 Web 来源发出登录请求
- **THEN** 响应返回 `X-Request-ID`，浏览器可读取，业务状态码与响应结构沿用认证合同
- **AND** 用该 ID 可以搜到对应请求的日志

### Requirement: 未预期的后端异常留下脱敏调用帧

未处理的非致命服务端异常在响应尚未提交时 MUST 返回固定的 `500` 错误，并以请求 ID 记录异常类型与有界的调用帧。该类意外异常的日志和响应 MUST 排除原始异常消息、原始 URI、请求或响应私密内容。已知异常继续使用原有合同。

#### Scenario: 异常包含敏感文本

- **WHEN** 应用代码抛出包含敏感内容的未知异常
- **THEN** 服务端日志保留请求 ID、异常类型和安全调用帧，HTTP 响应只有固定错误和请求 ID

### Requirement: Web 记录可定位构建和认证阶段的本地诊断

Web MUST 在加载 Wasm 之前记录构建版本和浏览器运行能力，并记录未捕获错误及未处理拒绝的固定事件。可读的认证响应 MUST 记录操作、状态和有效请求 ID。这些记录 MUST 有界，且仅使用安全字段。写入诊断失败 MUST 不影响应用流程。

#### Scenario: 登录已响应但浏览器缺少隔离能力

- **WHEN** 登录接口返回成功而浏览器上下文没有跨源隔离
- **THEN** 本地诊断同时包含构建版本、隔离状态和认证响应结果，可据此查找服务端日志

#### Scenario: 本地存储不可用

- **WHEN** 浏览器不允许写本地诊断记录
- **THEN** 诊断仍可通过 Console 查看，应用照常尝试启动

### Requirement: 可配置的脱敏错误上报

后端与 Wasm Web MUST 在各自配置接收方时只上报允许列事件。后端上报未预期异常，Wasm Web 上报启动与运行故障、认证 5xx 和无 HTTP 状态的认证未知失败。若可用，事件 MUST 关联构建版本及该次认证或 HTTP 调用的请求 ID。采集 MUST 排除原始异常消息、原始 URL、用户标识、凭据、请求内容、账本数据、回放和性能追踪。

#### Scenario: 配置接收方后发生故障

- **WHEN** 后端发生未预期异常或 Web 发生适用错误
- **THEN** 接收方得到固定类型及安全字段的事件，应用同时保留本地诊断

#### Scenario: 未配置或上报失败

- **WHEN** 接收方未配置或不可达
- **THEN** 应用保持原请求与浏览器流程

### Requirement: Web 生产分发兼容 Gradle 配置缓存

启用 Gradle 配置缓存时，Wasm Web 生产构建 MUST 成功生成分发包。构建配置有变化时，分发包 MUST 使用新配置。

#### Scenario: 在相同配置下重复构建

- **WHEN** 使用相同的 Web 构建参数连续执行生产构建
- **THEN** Gradle 可以复用配置缓存，Web 分发包携带对应版本与 Sentry 配置

#### Scenario: 修改 Web Sentry 配置

- **WHEN** 修改或清空 Web 的 Sentry DSN 后重新构建
- **THEN** 分发包使用新 DSN，清空时不附带 Sentry SDK

### Requirement: 后端安装分发兼容 Gradle 配置缓存

启用 Gradle 配置缓存时，后端 `:backend:installDist` MUST 成功生成安装分发，并生成与各自运行时依赖一致的 XLS worker 与后端运行时清单。

#### Scenario: 在相同依赖下重复构建

- **WHEN** 使用仓库默认的配置缓存连续执行 `:backend:installDist`
- **THEN** 首次构建保存配置缓存，再次构建复用缓存，两份运行时清单按 jar 名称排序生成

#### Scenario: 运行时依赖变化

- **WHEN** 后端或 XLS worker 的运行时依赖版本变化后重新构建
- **THEN** 清单包含新的 jar 名称，不保留旧名称
