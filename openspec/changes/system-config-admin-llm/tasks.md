# 任务：实例级系统配置与多上游模型接入

## 1. 思考

- [x] 读 `shared/ledger-assistant`、`authentication/user-workspace-access`、`ManagementLayout`／`ManagementNavigation`、`LedgerAssistantInference` 与既有双后端迁移链。
- [x] 确认影响面：后端新增配置表、迁移、管理员路由、加密与协议适配；前端新增 `/admin` 目的地与设置页；`Main.kt` 删除 `FT_ASSISTANT_*` 读取。
- [x] 分级：A 类。依据是新增持久化与密钥落库、鉴权边界变化、上游协议适配，以及升级会中断既有部署的助手能力。
- [x] 需求澄清两轮（grilling）：管理员身份、配置作用域、密钥存储、协议选择、端点粒度、环境变量去留、面板范围、入口与端、自检、密钥更新语义、分类层级、逐字段回写、测试连接位置。

## 2. 计划

- [x] `proposal.md` 记录价值、范围、非目标、升级影响与回滚。
- [x] `design.md` 记录数据模型、加密、接口、协议缝隙、配置项、双后端迁移、风险与 UI 策略。
- [x] delta 覆盖三个能力：新增 `shared/system-configuration`、`authentication/user-workspace-access` 增加系统管理员身份、`shared/ledger-assistant` 增加多协议对等合同。
- [x] 工程约束先行：本轮结论已写入 `docs/shared/ui-design-rules.md` §2.6/§2.9/§2.10/§4.3、`docs/shared/product-coding-rules.md` §3.2、`openspec/project-context.md`（提交 `670f14267`）。
- [ ] 原型确认：`outputs/admin-prototype/admin-llm-config.html` 已接入骨架、复用管理页布局、可交互，61 项 Playwright 断言通过；已获用户确认。

## 3. 任务拆分

按"失败测试先行"排列，每步独立可验证：

1. [x] `SecretCipher` 单元测试（加密往返、指纹、错误密钥、缺失密钥）。
2. [x] `system_settings` 表与 `SystemSettingsRepository`：SQLite 追加 `system-settings.sql`，逐项读写、版本冲突、密钥只存密文、换钥不可解、清除即删除。
3. [x] PostgreSQL 迁移链推进到 `20261208_57` 并用真实 PostgreSQL 18 迁移校验；`generateJooq` 重新生成（顺带修正 `ledger_change_keys` 既有生成代码与 schema 的漂移）。
4. [x] 管理员身份：`FT_ADMIN_EMAILS` 解析、`Principal.systemAdmin`、`SessionDto.system_admin`、`/api/v1/admin/**` 走 `requireAdminContext` 并跳过工作区头校验。
5. [x] 管理员路由：`GET/PUT /api/v1/admin/system-settings`、`SystemConfigService`（目录校验、密钥加密、版本冲突），`openapi-contract.json` 同步并更新操作数断言。
6. [x] 协议适配层：三个 transport 的请求构造与响应解析单测（含工具调用与流式）。
7. [x] `LedgerAssistantInference` 改为读取系统配置，删除 `FT_ASSISTANT_*`，保持既有错误映射与重试。
8. [x] 自检与模型候选接口。
9. [x] 前端：`/admin` 独立路由、账本助手 / LLM 模型配置两级目录、逐字段回写 ViewModel、`Session.systemAdmin`。
10. 文档：`compose/README.md`、`docs/feature-map.md` 与模块文档、`DOMAIN_GLOSSARY.md`、`.hallmark/log.json`。

## 4. 构建

- [x] `SecretCipher`：先写 `SecretCipherTest` 确认编译失败，再实现到 8/8 通过；`:backend:ktlintCheck` 通过。
- [x] 存储层：`SystemSettingsRepositoryTest` 6 项在 SQLite 与 PostgreSQL 18 均通过（未跳过，PG 中可见写入行）；`:backend:ktlintCheck` 通过。
- [x] 管理员身份：`SystemAdminAccessTest` 5 项（白名单解析、白名单内外、无工作区管理员、会话标志、工作区 admin 不获运维权）通过。
- [x] 配置接口：`AdminSystemConfigHttpTest` 6 项（鉴权、快照掩码、逐项写入与 409、非法值与未知键、密钥存取不回显、缺加密密钥时明文字段仍可写）通过。
- [x] `:backend:ktlintCheck`、`:backend:detektMain`、`:backend:detektTest` 通过；`OpenApiContractTest` 随契约同步更新并通过。
- [x] 协议与推理链路：`AssistantProtocolsTest` 12 项、`AssistantStreamRelaysTest` 6 项、`AssistantTransportTest` 5 项（协议切换即时生效、Gemini 流式端点、换钥不可解降级、上游错误映射、未配置维持 503）通过。
- [x] 自检接口：`AdminAssistantSelfCheckHttpTest` 6 项（鉴权、未配置、探测请求体、失败保留上游原文、模型列表、完整地址模式）通过。
- [x] 前端：`AdminSystemConfigViewModelTest` 7 项、`AdminSystemRoutingTest` 3 项在 `:shared:wasmJsBrowserTest` 通过；`:shared:compileKotlinWasmJs` 通过。
- [x] 既有 schema 断言随修订号推进（`StorageContractTest`、`SchemaBootstrapPostgresTest` 的修订号与表数 33）；`OpenApiContractTest` 操作数 87 → 89。

## 5. 审查

- [ ] 5a 代码与范围审查（独立上下文）：边界、数据流、失败路径、兼容与回滚、测试覆盖。
- [ ] 5b 代码库防劣化检查：`$codebase-degradation-review` 调度 `$contract-design-review`（新增公共接口与协议缝隙）与 `$ui-reuse-review`（管理页与字段行复用）。
- [ ] 记录范围、按严重级别排序的 finding、处置理由与回写位置。

## 6. 测试与 QA

- [ ] 后端受影响测试 + `:backend:ktlintCheck`／`:backend:detekt`／`:backend:installDist`。
- [ ] 双后端：SQLite 回归 + 本机 PostgreSQL 专用 `_test` 库迁移与仓库契约；未配置则记未完成，不以 skip 记通过。
- [ ] 前端 Web 真实浏览器冒烟：1440 与 390 视口下打开 `/admin`、修改设置项、观察回写状态、测试连接、清除密钥、非管理员 404。
- [ ] Android／iOS 仅做相称编译与单元测试。

## 7. 发布

- [ ] 文档收尾核对：README、功能地图、词表、`.env.example`、`render.yaml`／`compose.yaml`（`FT_CONFIG_SECRET` 与 `FT_ADMIN_EMAILS` 是否需要声明）。
- [ ] 用户决策反思：判断本轮结论是否已全部沉淀为通用规则，未沉淀项说明理由。
- [ ] 归档 change 并同步主规格。
