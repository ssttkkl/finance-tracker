# 文档索引

当前行为以 [`openspec/project-context.md`](../openspec/project-context.md)、`openspec/specs/` 和实现为准；尚未同步的变更另查 active change。本目录保留流程概览、业务规则说明、接口与数据参考、运行配置及 UI 约束，不再维护已退役实现的架构分析或逐步开发日志。现金导入后端与 Compose 共享导入入口已接通；页面覆盖、已执行验证和未覆盖 QA 见[功能地图](feature-map.md)及对应归档任务记录，代码接通不代表已部署。

运行时通过 `FT_DATABASE_URL`显式选择 PostgreSQL 或文件型 SQLite。两者共享应用服务和数据合同。Rust 服务端（`rust` 的 `ft-server`）负责空库初始化和版本校验。只有 Render 上的 PostgreSQL 实例启动时才应用已登记的 Rust 升级步骤，版本和恢复说明见[服务端与部署说明](../compose/README.md#render-部署)。SQLite 写入繁忙时应重试，目录或文件权限错误须先修正，不能改用另一数据库掩盖失败。

## 当前能力基线

- 运行时、账户与账本：`runtime-database`、`multi-currency-accounts`、`ledger-records`
- 现金导入、分类与关系：`statement-import`、`cash-record-classification`、`transaction-relations`
- 投资事件、对账单导入、估值与同步：`investment-event-model`、`investment-statement-import`、`portfolio-valuation`、`investment-connector-sync`

当前规格和 active changes 分别通过 `openspec list --specs` 与 `openspec list` 查看。

## 使用与架构

| 文档 | 说明 |
|---|---|
| [项目说明](../README.md) | 环境准备、后端、Compose 客户端、API 与开发验证 |
| [本地 Docker + PostgreSQL](deployment/local-docker-postgres.md) | 单机容器部署、Caddy 局域网 HTTPS、数据持久化、手工备份与回滚 |
| [Compose 功能地图](feature-map.md) | 产品总览、各模块页面与业务路径、实现证据和跨端待办 |
| [现金流水：存储、展示与操作](cash-ledger/cash-ledger.md) | 从业务对象、展示与操作顺序到存储职责、API 和一致性边界 |
| [导入、关系与同步流程](import/import-flow.md) | 当前主要导入和数据提交流程 |
| [现金账单导入流程](import/cash-import-flow.md) | 现金导入主阅读入口：业务、后端执行、接口与数据衔接、局部重建及失败恢复 |
| [现金账单导入全链路评审](reviews/cash-import.md) | 待补充的业务事实、重复流程与回归检查 |
| [投资管理架构（历史）](investment/investment-management-architecture.md) | Python 后端时期的模块与 API 契约记录；实现已迁至 Kotlin 后端 |
| [UI 设计约束](shared/ui-design-rules.md) | Compose UI 实现与审查规则 |
| [设计系统组件登记](shared/design-system/registry.yaml) | 当前共享展示辅助项 |

专题文档按业务模块归档，页面路径与覆盖状态仍以根目录功能地图为索引。

| 模块目录 | 收录内容 |
|---|---|
| [认证](authentication/feature-map.md) | 登录、注册与会话恢复页面 |
| [工作区](workspace/feature-map.md) | 工作区选择、邀请与管理页面 |
| [现金账本](cash-ledger/feature-map.md) | 收支列表、详情记账、分类管理及账本操作参考 |
| [导入](import/feature-map.md) | 现金账单导入、业务规则、接口契约与临时存储配置 |
| [投资](investment/feature-map.md) | 持仓、投资流水与投资管理架构 |
| [账户](accounts/feature-map.md) | 账户能力与现有页面入口 |
| [共享规则](shared/feature-map.md) | 跨端合同、UI 规范与设计系统 |

## 现金流水与账单导入阅读顺序

了解入库后的流水，先读 [现金流水：存储、展示与操作](cash-ledger/cash-ledger.md)；了解外部账单怎样入库，读 [现金账单导入流程](import/cash-import-flow.md)。两份主文档都从业务讲到技术，分别负责账本维护和导入链路；它们共用以下详细参考。

| 参考文档 | 只在这里维护的细节 |
|---|---|
| [现金流水与导入业务规则](import/cash-import-redesign.md) | 共同字段白名单、流水与关系状态、来源身份和无编号匹配、维护规则、账单样本依据 |
| [现金流水与导入契约参考](import/cash-import-redesign-contracts.md) | HTTP 请求／响应、逻辑表结构、详细 UI 合同、合成场景及协议示例 |
| [临时存储运行配置](import/cash-import-r2-staging.md) | R2／内存后端、TTL、清扫、权限与发布限制 |
| [导入回归夹具](import/cash-import-fixtures.md) | 身份脱敏月度切片、独立期望、重新生成和双后端／真实浏览器回归 |

详细参考不另写一套完整流程；实施范围、审查和验证证据保留在对应 OpenSpec 归档记录中。当前客户端入口覆盖以[功能地图](feature-map.md)为准。

## OpenSpec

[业务能力规格导航](../openspec/specs/README.md) 按模块列出当前主规格。`openspec/changes/` 保存 active changes，完成变更归档于 `openspec/changes/archive/`。迁移信息见 [`openspec/MIGRATION.md`](../openspec/MIGRATION.md)。编码取向与工程检查依据见 [产品编码规范](shared/product-coding-rules.md)，财务与运行约束见 [项目上下文](../openspec/project-context.md)，实施及审查流程见 [AGENTS.md](../AGENTS.md)。

## 解析与行情参考

供应商账单格式、解析器行为和行情适配细节见 [references/](../references/README.md)。参考资料补充特定来源细节；当前行为仍以代码、测试和对应规格为准。
