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
- [x] 原型确认：`outputs/admin-prototype/admin-llm-config.html` 已接入骨架、复用管理页布局、可交互，61 项 Playwright 断言通过；已获用户确认。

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
- [x] 协议与推理链路：`AssistantProtocolsTest` 11 项、`AssistantStreamRelaysTest` 8 项、`AssistantTransportTest` 7 项（协议切换即时生效、Gemini 流式端点、换钥不可解降级、上游错误映射、未配置维持 503、整包 JSON 回退仍校验工具、并行工具块被拒绝）通过。
- [x] 自检接口：`AdminAssistantSelfCheckHttpTest` 7 项（鉴权、未配置、探测请求体、失败保留上游原文、模型列表、完整地址模式、写入期非法值拒绝）通过。
- [x] 前端：`AdminSystemConfigViewModelTest` 9 项、`AdminSystemRoutingTest` 3 项在 `:shared:wasmJsBrowserTest` 通过；`:shared:compileKotlinWasmJs` 通过。
- [x] 既有 schema 断言随修订号推进（`StorageContractTest`、`SchemaBootstrapPostgresTest` 的修订号与表数 33）；`OpenApiContractTest` 操作数 87 → 89。

## 5. 审查

- [x] 5a 代码与范围审查（独立上下文，只读子 agent）：范围 `bff9e8947` 的协议适配、推理链路、自检接口、`/admin` 面板与路由；结论「需修改后合并」，1 阻断 + 5 高。
- [x] 5b 代码库防劣化检查（独立上下文）：contract-design-review（12 项）与 ui-reuse-review（12 项），结论「复用面正确，最贵处另起一套」。
- [x] 处置记录（修/记录/延后），findings 全文见本提交的两份审查回执：

已修（含新增测试）：

| finding | 处置 |
|---|---|
| 5a B-1 / 5b U1 回合签名密钥不可填 | 密钥行改由 `field.type == "secret"` 驱动，`commitSecret(key)` 参数化；`roundSigningKeyUsesTheSameSecretPathAsTheApiKey` 覆盖。 |
| 5a H-1 / 5b C3 整包 JSON 回退绕过校验 | `validateMessage` 成为唯一校验出口，三条出口共用 `canonicalChoiceFor`；`jsonFallbackStillValidatesToolCalls`、`geminiJsonFallbackIsParsedWithTheGeminiShape` 覆盖。 |
| 5a H-2 超时不能中断阻塞 IO | `post`/`readJson` 回到 `runInterruptible`，两条新 relay 的逐行读取同样可中断。 |
| 5a H-3 / M-5 并行工具调用 | Anthropic 请求下发 `disable_parallel_tool_use`，流式按 `content_block` 的 index 分组；canonical 只接受一条工具调用，Gemini 并行/截断按不可用降级；`parallelAnthropicToolBlocks…`、`geminiTruncatedOrBlocked…` 覆盖。 |
| 5a H-4 / M-3 / M-4 非法配置逃逸为 500 | 写入期校验地址为可解析 HTTPS、模型名形状、密钥可打印 ASCII、回合签名密钥 32–256、回复上限小于上下文窗口；运行期把 `IllegalArgumentException` 折叠为暂不可用；`rejectsUnusableAddressModelAndSecretsAtWriteTime` 覆盖。 |
| 5a H-5 换钥后无重填提示 | 快照新增 `secret_decryptable`（指纹比对，不解密），面板显示「请重新填写」并禁用测试连接；`rotatedEncryptionKeyMarksTheStoredSecretUndecryptable` 覆盖。 |
| 5a M-1 / 5b U3 冲突丢输入 | 冲突时刷新版本与最后修改人但保留本地值；密钥草稿由状态驱动，只有成功才清空；`staleRevisionReloadsTheSnapshot` 断言保留。 |
| 5a M-2 无字段级预校验 | 前端按服务端同规则校验后再写；`invalidValuesNeverReachTheRepository` 覆盖。 |
| 5a M-6 并发首插返回 503 | 改捕 `DataAccessException` 并按冲突返回 409。 |
| 5a L-1 / L-3 / L-5 / L-6 / L-7 / L-11 | 鉴权先于读库；GET 策略走一次 `policySnapshot()` 并在 IO 派发；JSON 回退按协议解析；恢复响应体超限显式判断；草稿按提交结果清理；测试计数回写。 |
| 5b C2 / C4 / C7 / C8 / U2 / U4 / U10 / U12 | 连接读取收敛为每次调用一次；模型候选失败显示原因而不是同一句文案；Gemini `MAX_TOKENS` 按不可用；清除密钥改为文本按钮 + 确认对话框；删除无区分作用的目录与不可达弹窗；`semanticId` 统一 `admin-config.*`；网络失败不再显示「上游返回 0」。 |

记录未修（理由与风险）：

| finding | 理由 |
|---|---|
| 5b U5 / 5a L-9 未复用 `ManagementLayout` 骨架 | `ManagementLayout` 与工作区 `ManagementSection` 枚举、目录与初始锚定强耦合；本轮抽出通用骨架会同时改动既有管理页与其回归面。已删除不可达目录代码并补 `imePadding`，结构收敛登记为后续 change（`tasks.md` 待办）。 |
| 5b C1 设置键与协议值三处手写 | 后端 `AssistantSetting` 是权威校验表，客户端键表只用于定位字段；跨三个模块共享枚举需先迁移 `business-contracts`，与本轮范围无关，登记待办。 |
| 5b C5／C9／C11 类型为裸字符串、派生属性重复、design 与实现的字段名不一致 | 不影响正确性；`design.md` 的 `secret_action` 已按实现为准在 README 描述，登记待办统一。 |
| 5a L-2／L-4／L-8／L-10 | 运维越权文案复用工作区文案、自检无并发上限、逐键在途请求未串行化、Gemini 找不到工具名即整体降级；均需单独设计，登记待办。 |
| 5a M-7（无产品内运维入口） | 「`/admin` 不进主导航、仅 Web 提供入口」是用户已确认决策，入口发现性依赖 README；标题已按 404 处理。 |
| 5a M-9 超时与 UI E2E 缺口 | 超时需可注入的时钟与假上游，UI E2E 需要 Web 构建产物；本轮以静态审查 + 单元测试覆盖，登记待办。 |

## 6. 测试与 QA

- [x] 后端受影响测试 + `:backend:ktlintCheck`／`:backend:detektMain`／`:backend:detektTest`／`:backend:installDist` 通过；`AssistantProtocolsTest` 11、`AssistantStreamRelaysTest` 8、`AssistantTransportTest` 7、`AdminAssistantSelfCheckHttpTest` 7、`AdminSystemConfigHttpTest` 7、`SystemSettingsRepositoryTest` 7、`SystemAdminAccessTest` 5。
- [x] 双后端：SQLite 回归 + 本机 PostgreSQL 18 专用 `_test` 库（`FT_TEST_POSTGRES_URL`）迁移、仓库契约与并发首插；`LedgerChangeHttpContractTest` 的固定账户 id 需清理上一轮残留行（既有测试的非幂等性，已在本次清理后通过）。
- [x] 前端 Web 真实浏览器冒烟（Chromium headless，生产 Wasm 构建 + 同源反代）：管理员登录后在 1440×900 与 390×844 打开 `/admin`，截图为证；一级「Ledger assistant」/二级「LLM model configuration」、`Connection` 与 `Advanced` 分块、逐字段「Last changed by …」状态均渲染；「Test connection」触发真实 Anthropic 请求并保留上游 401 原文；「Clear key」弹出确认对话框；非管理员同一路由显示 `Page not found`（标题同为 404）。截图与脚本在 `/tmp/ft-smoke/`（本机证据，不入库）。
- [x] 接口证据：管理员 `GET /api/v1/admin/system-settings` 200、匿名 401、普通成员 403；逐字段写入 protocol/address/model/api_key/round_signing_key 均 200 且密钥只回 `secret_configured`/`secret_decryptable`；清除密钥后 `GET /api/v1/ledger-assistant/inference` 由 200 变 503 `assistant_unavailable`。
- [x] Android：`:shared:compileAndroidMain` 通过（`/admin` 为 Web 入口，Android 编译同一 `shared` 代码）。
- [ ] iOS：本轮未跑 `:shared:compileKotlinIosSimulatorArm64`（需要完整 Xcode 工具链）；登记为未完成项。
- 全量后端回归：`:backend:test` 1688 项、1 失败——`LedgerChangeHttpContractTest.postgresAccountCreationCapturesOnlyTheNewAccountInFullSnapshotOrder` 每次运行都往共享 `_test` 库写入固定账户 id（`Long.MAX_VALUE - 100`）且不清理，第二次运行必然主键冲突。属既有测试非幂等缺陷，与本 change 无关；清理残留行后单跑通过。已登记为后续跟进：该测试应自行清理或改用唯一 id。

## 7. 发布

- [x] 文档收尾核对：`compose/README.md` 改写「账本助手与系统配置」（删除 `FT_ASSISTANT_*`，新增 `FT_ADMIN_EMAILS`／`FT_CONFIG_SECRET`，写明升级后须在 `/admin` 重配与 GET 策略 503 的变化）；`compose/backend/README.md` 修订号推进到 `20261208_57`；`.env.example` 与 `render.yaml` 声明两个新变量；`docs/feature-map.md` 增 F-12 系统配置；`docs/shared/feature-map.md` 增 `/admin` 段落；`DOMAIN_GLOSSARY.md` 增「系统配置」「LLM 模型配置」「完整请求地址」；`.hallmark/log.json` 追加记录。
- [x] 用户决策反思：原型阶段确认的「分类层级」「逐字段回写」「可编辑下拉」已写入 `docs/shared/ui-design-rules.md` §2.10 与 `docs/shared/product-coding-rules.md` §3.2（提交 `670f14267`）；本轮新增的两条通用结论——「整包 JSON 回退与 SSE 必须共用同一校验出口」与「密钥字段按类型而非按具体键渲染」——属实现约束而非产品规则，已写入本文件审查表，未升级为 §级规则。
- [x] 归档 change 并同步主规格。
