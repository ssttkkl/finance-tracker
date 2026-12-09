# 设计：实例级系统配置与多上游模型接入

## 上下文与分级

A 类变更：涉及新增持久化表、双后端迁移、密钥落库、鉴权边界、上游协议适配与新增用户入口。分级依据是数据安全与跨模块耦合，而不是代码量。

## 目标结构

```
Compose /admin ──> /api/v1/admin/system-settings ──> SystemSettingsRepository ──> system_settings 表
      │                        │                              │
      │                        └─ 管理员鉴权（邮箱白名单）      └─ SecretCipher（AES-GCM，密钥来自环境）
      └─ /api/v1/admin/assistant/{test,models} ──> AssistantModelTransport ──> 上游三种协议
                                                          │
LedgerAssistantInference（既有推理代理） ────────────────┘ 读取当前配置
```

## 数据模型

新表 `system_settings`（无工作区维度，全局唯一）：

| 列 | 说明 |
|---|---|
| `setting_key` | 稳定键，主键，例如 `assistant.protocol` |
| `value_type` | `text` / `integer` / `enum` / `secret` |
| `value_plain` | 非密钥项的值；密钥项为 `NULL` |
| `value_cipher` | 密钥项的密文（Base64）；非密钥项为 `NULL` |
| `key_fingerprint` | 加密密钥指纹，用于区分"密钥不匹配"与"数据损坏" |
| `revision` | 逐项版本号，写入时自增，用于乐观并发 |
| `updated_at` / `updated_by` | 最后修改时间与操作者邮箱 |

约束：`value_type = 'secret'` 时 `value_plain` 必须为 `NULL`，反之 `value_cipher` 为 `NULL`；单行只承载一个设置项，因此逐字段回写天然是单行更新。

选择"一项一行"而不是"一组一 JSON"的原因：逐字段回写与并发冲突粒度都是设置项，JSON 整组写入会让两个管理员改不同字段也互相覆盖；同时密钥项与非密钥项的存储位置需要在行级区分类型，便于审计与清理。

## 加密

- `SecretCipher` 使用 AES-256-GCM，密钥由环境变量 `FT_CONFIG_SECRET` 经 SHA-256 派生，12 字节随机 IV 前置，密文含 GCM tag。
- `key_fingerprint` = `HMAC-SHA256(secret, "ft-config-key-v1")` 的前 16 字节 Base64，用于只读判断"能否解密"，不需要真正解密。
- 解密只在真正调用上游前发生；解密失败抛内部错误并映射为"未配置"，绝不回退明文或旧值。
- 未设置 `FT_CONFIG_SECRET` 时服务正常启动：密钥项不可写，非密钥项照常读写；页面据 `secretWritable=false` 禁用密钥字段。

替代方案：把加密密钥与密文同库保存（自生成）会在数据库泄露时失去保护；只用环境变量而不落库则无法满足"面板改 KEY"，均被否决。

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/api/v1/admin/system-settings?group=assistant` | 返回该组的设置项、版本、最后修改人、`secretConfigured`、`secretWritable` |
| `PUT` | `/api/v1/admin/system-settings/{key}` | 单项写入；body 含 `value` 或 `secret_action`（`set`/`clear`/`none`）与 `revision` |
| `GET` | `/api/v1/admin/assistant/models` | best-effort 模型候选，失败返回空列表与原因码 |
| `POST` | `/api/v1/admin/assistant/test` | 发送一次真实最小请求，返回耗时、模型、工具支持与失败原文 |

鉴权：`intercept` 阶段解析会话后，`/api/v1/admin/**` 要求 `Principal.systemAdmin`，否则 `AccessFailure(true)`；该前缀豁免"必须有活跃工作区"的既有检查，因为运维账号可能不属于任何工作区。非管理员访问 `/admin` 页面由客户端路由呈现 404。

`openapi-contract.json` 必须同组补上这四个路径，否则 `LegacyOpenApi.install` 的 `require` 会让服务启动失败。

## 协议适配层

在既有 `LedgerAssistantInference` 之上引入单一缝隙：

```kotlin
internal interface AssistantModelTransport {
    suspend fun complete(body: JsonObject): JsonObject
    suspend fun stream(body: JsonObject, emit: suspend (JsonObject) -> Unit)
}
```

- `OpenAiChatTransport`：既有逻辑下沉，保留 `choices[0].message`、SSE `delta.tool_calls` 解析。
- `AnthropicMessagesTransport`：`/v1/messages`，`x-api-key` + `anthropic-version`，`tool_use`/`input_json_delta` 增量拼参数，`stop_reason` 映射。
- `GeminiTransport`：`v1beta/models/{model}:streamGenerateContent?alt=sse`，`functionCall` 一次性完整参数，`candidates[0].content.parts` 映射。

三者都输出既有的 canonical 消息（`role`/`content`/`tool_calls[{id,type:"function",function{name,arguments}}]`）与既有 SSE 帧（`text`/`complete`/`error`）。业务侧、`compact`、路由与客户端合同不感知上游形式。

替代方案：让客户端按协议分支——会把上游差异扩散到三端并破坏既有客户端合同，否决。只支持 OpenAI 兼容网关——Gemini 无等价兼容层，否决。

## 配置项

| 键 | 类型 | 说明 |
|---|---|---|
| `assistant.protocol` | enum | `openai` / `anthropic` / `gemini` |
| `assistant.address` | text | base URL；`assistant.address_full=true` 时视为完整请求地址 |
| `assistant.address_full` | boolean | 完整请求地址开关 |
| `assistant.model` | text | 模型名 |
| `assistant.api_key` | secret | 上游凭据 |
| `assistant.context_window_tokens` | integer | 上下文容量，≥8192 |
| `assistant.max_output_tokens` | integer | 回复上限，≥1 |
| `assistant.context_headroom_tokens` | integer | 额外余量，默认 65536 |
| `assistant.round_signing_key` | secret | 多实例回合签名密钥，32–256 字符 |

`FT_ASSISTANT_*` 全部删除；`assistantModelContextPolicy` 改为读取配置，校验规则（窗口与回复上限的联动、触发阈值与保留量的关系）保持原样。

## 后端差异与迁移

- SQLite：`sqlite-baseline.sql` 追加建表语句，`Database.baseTables` 增加 `system_settings`；既有非空库只做校验，不做自动迁移，因此表必须同时进基线。
- PostgreSQL：新增 `system-settings.sql` 并追加 `PostgresMigration(from = 20261129_56, to = <新修订>)`，`addedTables` 声明新表；`alembic_version` 目标版本随之推进。
- jOOQ：`GenerateJooq` 的硬编码修订号校验必须同步推进，然后重新生成 `src/generated`；若本机没有可迁移的 PostgreSQL 18 `_test` 库，则改为只读查询用显式 SQL + 既有 `DSL` 表对象之外的 JDBC，代价是失去类型安全，须在 tasks 记录取舍。

## 风险

| 风险 | 处置 |
|---|---|
| 密钥泄露 | 密文 + 环境密钥分离；接口永不回显；日志不打印请求体与密钥 |
| 加密密钥丢失导致能力中断 | 面板明确显示"无法解密"，要求重填；服务不因此拒绝启动 |
| 上游协议差异导致助手静默降级 | 三种形式必须等价支持工具调用与流式，用同一套合同测试覆盖 |
| 管理员白名单配置错误锁死运维入口 | 白名单缺失时只是无人可写，不影响既有业务；文档给出恢复方式 |
| 逐字段回写放大请求数 | 文本防抖 700ms、失焦立即写入；单行更新，无整组写 |
| 版本冲突被静默吞掉 | 写入返回 409，页面保留输入并提示重新读取 |

## 回滚

旧版本不读新表即可回到环境变量配置；回滚步骤：恢复环境变量 → 部署旧镜像。表与密文可保留，不影响账本事实。若已在面板改过配置，回滚后需把值抄回环境变量。

## UI 策略

按 `docs/shared/ui-design-rules.md` §2.10 与新增约束实现：一级分类「账本助手」、二级分类「LLM 模型配置」；`连接`（接口形式、地址 + 完整请求地址、模型名、密钥 + 测试连接）与 `高级`（上下文窗口、回复上限、额外余量、回合签名密钥）作为页内分块；逐字段回写、状态在标签行、无整页保存；模型名为可编辑下拉。原型见 `outputs/admin-prototype/admin-llm-config.html`（Git 忽略，仅本机证据），已用 Playwright 覆盖 61 项交互断言。

Hallmark 预检：macrostructure 沿用现有管理页 Workbench 结构，主题沿用 Cobalt token，无新增视觉系统；`.hallmark/log.json` 追加本次记录。
