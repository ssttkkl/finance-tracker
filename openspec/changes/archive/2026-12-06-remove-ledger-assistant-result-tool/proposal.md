## Why

用户明确拒绝模型可调用的历史结果回查工具。模型在预算内保留完整历史，在压力下依靠保留片段和摘要。

## What Changes

- 撤下 `read_tool_result` 及其模型可见引用。旧工具历史保存在原对话内，继续支持读取会话及推理。
- 保留既有自动压缩、内置技能重读和收支授权。文件化结果的保留及回收由独立产品决策确定。

## Capabilities

### Modified Capabilities

- `shared/ledger-assistant`：压缩后上下文和旧历史兼容。

## Impact

共享客户端与推理代理收敛工具目录，旧对话记录的存储合同延续。
