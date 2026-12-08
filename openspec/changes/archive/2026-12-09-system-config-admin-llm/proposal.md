## Why

账本助手的大模型连接目前只能通过部署期环境变量配置，改一次模型或换一把密钥都要重新部署，且只接受 OpenAI Chat Completions 一种上游形状。运维需要一个实例级后台，能在页面上直接维护连接与容量参数，并把 Anthropic Messages 与 Gemini 这两种实际在用的接口形式一并支持。

## What Changes

- 新增实例级系统配置存储：全局唯一、按设置项逐条写入、带版本号；密钥类设置项以静态加密形态落库，加密密钥来自部署环境。
- 新增 Web 运维入口 `/admin`：一级分类「账本助手」、二级分类「LLM 模型配置」。设置项修改即回写，不设整页保存。
- 新增系统管理员身份：由部署方以环境变量声明的邮箱白名单决定，与工作区 `admin`/`editor`/`viewer` 角色正交；非管理员访问 `/admin` 页面按不存在处理、接口明确拒绝。
- 服务端新增上游协议适配层，支持 OpenAI Chat Completions、Anthropic Messages、Gemini 三种接口形式，三者对账本助手暴露同一套消息与流式帧合同。
- 删除 `FT_ASSISTANT_COMPLETIONS_URL`、`FT_ASSISTANT_MODEL`、`FT_ASSISTANT_API_KEY`、`FT_ASSISTANT_ROUND_SIGNING_KEY`、`FT_ASSISTANT_CONTEXT_WINDOW_TOKENS`、`FT_ASSISTANT_MAX_OUTPUT_TOKENS`、`FT_ASSISTANT_CONTEXT_HEADROOM_TOKENS`；对应能力改为面板设置项。
- 新增连接自检（发送一次真实最小请求）与模型名候选读取（best-effort）。

## Capabilities

### New Capabilities

- `shared/system-configuration`：实例级系统配置的存储、凭据保护、逐字段回写、自检与降级行为。
- `authentication/user-workspace-access` 增加系统管理员身份要求（工作区角色之外的运维权限）。

### Modified Capabilities

- `shared/ledger-assistant`：模型连接来源改为系统配置，新增三种上游接口形式的对等合同与未配置时的降级行为。

## Impact

后端新增配置表与迁移（SQLite 基线、PostgreSQL 迁移链、jOOQ 生成类型）、管理员路由、加密工具与协议适配层；`Main.kt` 不再读取 `FT_ASSISTANT_*`；`FinanceModule` 增加管理员通道与写权限豁免处理。前端新增 `/admin` 目的地、管理页分组、设置页与 ViewModel，并复用现有 `ManagementLayout`。会话与 `SessionDto` 增加 `systemAdmin` 标志。更新 `openapi-contract.json`（缺失会导致服务启动失败）。文档同步 `compose/README.md`、功能地图与词表。

**升级影响：** 删除环境变量后，已部署实例升级完成时账本助手立即不可用，须由系统管理员在 `/admin` 重新填写连接。未配置时推理接口继续返回既有的 `assistant_unavailable`，客户端文案不变。不提供环境变量到数据库的自动迁移：保留两套来源会让"当前到底用哪份配置"重新变成隐式状态。

**回滚：** 未使用的配置表可保留，回滚到旧版本只需恢复环境变量并重新部署；加密密文与业务数据无关联，删除表不损失账本事实。
