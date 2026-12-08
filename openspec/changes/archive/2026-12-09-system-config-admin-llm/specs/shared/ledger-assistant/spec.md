## ADDED Requirements

### Requirement: 模型连接按系统配置适配多种上游接口

账本助手的模型连接 MUST 来自实例级系统配置，不得再从部署环境变量读取。服务端 MUST 支持 OpenAI Chat Completions、Anthropic Messages 与 Gemini 三种上游接口形式，并在适配层把三种形状统一为既有的消息与流式帧合同；客户端协议、工具目录与流式帧 MUST 不因上游形式变化。三种形式 MUST 等价支持流式文本与工具调用。

#### Scenario: 切换到另一种接口形式

- **WHEN** 系统管理员把接口形式从一种改为另一种并保存
- **THEN** 下一次推理请求 MUST 使用新形式，无需重启服务
- **AND** 客户端收到的消息形状、工具目录与流式帧 MUST 与切换前一致

#### Scenario: 上游工具调用形状不同

- **WHEN** 上游以增量参数（OpenAI、Anthropic）或一次性完整参数（Gemini）返回工具调用
- **THEN** 服务端 MUST 统一为既有的 `tool_calls` 形状并完成既有参数校验
- **AND** 不可用的工具名或非法参数 MUST 按既有规则拒绝，不得透传给客户端

#### Scenario: 上游拒绝或超时

- **WHEN** 上游返回错误、明确拒绝超长请求或超时
- **THEN** 服务端 MUST 维持既有错误映射与一次性重试行为
- **AND** MUST NOT 把上游错误正文直接当作助手回复返回

#### Scenario: 连接尚未配置

- **WHEN** 系统配置缺少完成连接所必需的项
- **THEN** 推理接口 MUST 返回既有 `assistant_unavailable`，不发起上游请求
