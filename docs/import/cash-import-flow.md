# 现金账单导入

在当前工作区选择账单文件，指定资金进出哪个账户，预览将保存的流水，最后确认一次。Web、Android、iOS 和 CLI 共用 Rust 服务。每个入口的操作见[导入功能地图](feature-map.md)和 [CLI 示例](../../compose/README.md#账本-cli)。

<a id="整体流程"></a>

```mermaid
flowchart TD
    A[选择文件] --> B[服务端解析和识别来源]
    B -->|文件有问题| C[按提示补充或更换文件]
    C --> B
    B --> D[选择来源对应的账户]
    D --> E[预览将保存的流水]
    E -->|改账户或账本变化| D
    E -->|查看重复和跳过原因| F[处理明细]
    F --> E
    E -->|确认| G[服务端保存并生成收据]
    G -->|未收到结果| H[按原操作查询]
    G --> I[查看结果和待处理收支]
    H -->|已保存| I
```

<a id="business-model"></a>

## 1. 从账单行到收支

来源身份用于判断这行是否已经导入。账户选择决定资金归属。修改账户名称不会改变来源身份，但会改变账本版本，原预览因此失效。

同一平台订单出现在多份文件时，预览只显示一笔将保存的流水。平台消费与银行卡扣款各有独立来源，若能确认是同笔支付，可以保留两条流水并合并展示。文件名、交易对方或金额相同都不足以单独证明是同一笔。

例如一笔 100 元消费用银行卡支付 80 元、余额支付 20 元，流水总额为 100 元，两个组成项分别记录账户实付。计算余额时不能再扣一次总额。账户已对应但分摊金额未知时，可保存为待分摊草稿。草稿不计入收支，补齐并转为正式流水后才计入。已有正式流水也可能因关联建议显示待确认。

<a id="architecture"></a>

## 2. 端与服务的分工

[Compose 在线任务](../../compose/shared/src/commonMain/kotlin/com/finance/tracker/data/OnlineImportWorkflow.kt)负责选文件、收集选择、分页展示和查询未确定的提交。[Rust 导入服务](../../rust/crates/ft-server/src/import.rs)负责解析、来源识别、账户建议、去重、预览、确认和逐行结果。CLI 可按相同的动作分步操作，也可以用 `import run` 直接导入。

服务用隔离进程读取 PDF 和工作簿，PDFium 随包分发。默认暂存 30 分钟，支持内存和 R2。会话只暂存解析结果、逐行原文、摘要以及继续操作所需的选择和版本。上传文件和密码不落入暂存。部署限制见[运行配置](../../compose/README.md)。

<a id="execution-flow"></a>

## 3. 选择文件、预览和确认

进入导入页时按当前工作区读取账户和选项。请求无法发出时显示“网络异常”，可以重试。需要密码、缺少本方卡号或无法识别的文件单独显示原因。补充或替换有问题的文件时，可复用仍有效的其余解析结果。

微信或支付宝账单缺少平台交易号列时，拒绝该文件。单行的必需交易号、方向、时间、金额、币种或行结构异常时，只跳过该行并在处理明细说明原因。银行流水缺少可靠账号与流水号时，按文件内容和行位置区分，同一文件改名后重传不会新增。

CLI 只在有可靠建议时预选账户。多来源分别用 `--map` 指定，单来源也可用 `--account-id`。CLI 和 Compose 都允许将暂时无法确定资金归属的行保留为草稿。若选中的账户缺少币种，Compose 提示将自动添加，点击下一步时先补齐再预览。CLI 须先用 `account add-currency` 添加。

预览只列即将保存的流水。处理明细另列重复、已存在、冲突和跳过的行。修改文件、账户选择或账本版本后都需重新生成预览。返回更换账户可复用原会话。手工分摊只作用于当前流水。

再次导入有可靠交易号的账单时，先核对时间、金额、币种、类型和付款账户。只有这些事实一致时才能[更新原流水](../../rust/crates/ft-server/src/import/updates.rs)。来源明确更正或移除对方账号时，账号和属性一起更新。任一项手填或手动清空，两项都保留。没有提供该列、CSV 缺少尾格或工作表缺格时，沿用旧值。多列能表示同一项时，按列优先级取实际提供的值，明确给出的空值不会改用另一列。选择稍后处理的变化在采用前不参与匹配。

<a id="relation-matching"></a>
<a id="8-一致性机制只更新必要范围结果可以核实"></a>
<a id="82-配对提交组"></a>

### 确认时的关联与一致性

服务在工作区写事务内检查预览与账本版本，保存流水和支付组成，针对涉及的流水执行[关联匹配](../../rust/crates/ft-server/src/relation.rs)。同笔支付、退款和转账分别校验来源、类型、方向、账户、金额及时间。普通收入不能作为转账的另一端，转账退回不能当作普通消费退款。相关写入、版本和收据一起提交，失败时不能只保留一部分。

<a id="api"></a>
<a id="7-接口与数据如何衔接"></a>

## 4. 接口

下列路径相对于 `/api/v1/cash-import/`。Compose 通过在线会话引用文件与计划，CLI 用准备 ID 和预览 ID 区分两个阶段。

| 动作 | Compose | CLI 对应请求 |
|---|---|---|
| 准备与查看来源 | `files`、`context`、`files/remove` | `batches`、`batches/{id}/files`、`batches/{id}/sources` |
| 预览 | `plans`、`plans/summary`、`plans/items`、`plans/detail` | `batches/{id}/preview`、`batches/{id}/review` |
| 查看处理明细 | `plans/processing` | `batches/{id}/processing` |
| 确认 | `plans/confirm` | `batches/{id}/confirm` |

CLI 向 `batches/{id}/files` 上传时，`filename` 使用带扩展名的固定文件名，首份用 `append=false`，后续用 `append=true`。文件引用、追加标志、文件名、修改时间和密码均不可重复传入。缺少文件名、参数重复或存在未知参数时，原文件和预览保持不变。

单独解析文件可调用 `POST pdf/parse` 或 `POST xls/parse?kind=xls`、`POST xls/parse?kind=xlsx`。这些请求只返回规范化的有效行，不创建导入会话。需要密码的 PDF 使用 `X-FT-PDF-Password` 请求头。异常行只在 `warnings` 中标明错误代码和位置。工作表按原行号定位，PDF 使用解析顺序，无法据此判断物理页码。

导入预览、处理明细和无法识别来源账户时返回的 `line` 使用原工作表行号、CSV 记录序号或 PDF 解析顺序。核对 CSV 时，从文件开头算起，说明和表头都计入序号，仅含换行符的空行不计入。引号内的换行仍属于同一条记录。表格软件若保留了空行，显示的行号可能比记录序号大。

每个服务进程最多同时生成 4 个预览。排队时返回 HTTP 202 和任务 ID，客户端通过 `preview-jobs` 等待结果。Compose 显示处理中，CLI 只输出最终 JSON。

<a id="recovery"></a>

## 5. 提交结果与恢复

确认前可以退出。Compose 在发送确认前保存操作引用，确认后等待结果，不提供取消。中断后用 `plans/resolve` 查询原操作，仅在服务允许时使用原请求重试。不能根据网络错误推断未写入。已提交的会话返回实际收据。同一操作键不能用于另一份请求。

收据分别列出新增正式流水、草稿、更新、稍后处理、重复和跳过的笔数。临时会话过期后，本人仍可在原工作区通过 `receipt` 和 `results` 查看收据及逐行结果。已删除或隐藏的流水保留历史处理结果。点“返回账本”查看默认列表。账本的“待确认”按当前筛选条件显示所有待核对流水，数量可能与本次导入不同。补齐草稿、采用账单更新和处理关联见[收支账本](../cash-ledger/feature-map.md)。

<a id="database"></a>

## 6. 数据库模型

### 6.1 存储边界与类型约定

以下 14 张表覆盖导入直接维护的来源、流水、关系、公共属性、待处理项和结果。表中类型是业务与存储记法；准确 DDL、空值、默认值和约束分别以 [PostgreSQL 基线](../../rust/schema/postgresql.sql)、[SQLite 基线](../../rust/schema/sqlite.sql)及生成结构为准。

| 本章类型记法 | PostgreSQL／SQLite 实际表达 |
|---|---|
| `ID` | PostgreSQL `BIGINT`，SQLite `INTEGER`；实际主键分配沿当前仓储和 DDL |
| `String(n)` | 字符串长度声明；不能把 SQLite 的类型声明当作已强制执行长度校验 |
| `BigInteger`、`Integer` | 整数类型；修订号的取值约束另行列出 |
| `Decimal` | PostgreSQL `NUMERIC(38,18)`；SQLite `VARCHAR(96)` 无损十进制文本，绑定前校验有限值及精确范围 |
| `UTC` | 带时区输入规范化到 UTC，持久化保留微秒精度 |
| `JSON`、`Boolean`、`Text` | 沿对应 DDL 和持久化适配；JSON 的业务结构由应用校验 |

业务表之间的外键普遍包含 `workspace_id`，防止引用另一个工作区的账户、流水或关系。`accounts`、`cash_categories` 和 `workspaces` 是外部主数据；本章列出引用和删除约束，不展开相邻模块。旧 `cash_projection_*` 物化表及其内部读取已删除，当前导入由服务端读取账本事实并计算结果，不把旧表作为来源或公共属性的事实源。

新导入材料保存在客户端原范围加密批次，不建立服务端导入会话。`ParsedImportStore` 保留维护私有上下文和旧对象清扫；结果表中的历史 `session_digest` 是消费证明，不是可还原文件的快照。

```mermaid
erDiagram
    accounts ||--o{ statement_account_mappings : maps
    accounts o|--o{ cash_transactions : atomic_account
    cash_transactions ||--o{ cash_transaction_components : allocates
    accounts o|--o{ cash_transaction_components : funds
    cash_transactions ||--o{ cash_source_bindings : identifies
    cash_transactions ||--o{ cash_transaction_issues : needs_attention
    cash_transaction_issues ||--o{ cash_issue_candidates : candidates
    cash_transactions ||--o{ cash_issue_candidates : candidate_record
    cash_entries ||--o{ cash_entry_members : contains
    cash_transactions ||--o| cash_entry_members : belongs
    cash_transactions ||--o{ transaction_relations : endpoints
    cash_transaction_components o|--o{ transaction_relations : component_endpoints
    transaction_relations ||--o{ cash_relation_candidates : candidates
    cash_mutation_receipts ||--o{ cash_mutation_results : records
```

图中关系表的端点合并表示多个外键角色；`cash_source_empty_pages` 单独保存文档证据，没有流水外键。收据结果中的对象 ID 是历史引用，不是外键。以下各节给出准确约束。

### 6.2 `statement_account_mappings`：账单账户映射

记住来源账户到工作区账户的整组选择，供后续导入生成建议；读取建议不会改写账本。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `source_type` | `String(64)` | 非空 | 导入渠道 |
| `identity_kind` | `String(64)` | 非空 | 来源账户身份类别 |
| `source_account_key` | `String(255)` | 非空 | 规范化后的来源账户键 |
| `account_id` | `ID` | 非空 | 目标资金账户 |
| `confirmed_by` | `String(128)` | 默认 `''` | 确认映射的操作者 |
| `revision` | `BigInteger` | 默认 `1` | 映射修订号，由仓储维护 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |
| `updated_at` | `UTC` | 默认当前 UTC | 最近更新时间；由仓储在创建及实际更新时维护 |

唯一键为 `(workspace_id, source_type, identity_kind, source_account_key)`，另有 `(workspace_id, id)` 唯一约束。`workspace_id` 引用工作区并随工作区删除级联；`(workspace_id, account_id)` 引用账户，账户物理删除时级联删除映射。没有已保存映射与映射目标缺失是不同状态；实际映射必须引用账户，不能保存空目标。工作区索引用于读取当前映射。

### 6.3 `cash_transactions`：现金流水父记录

保存内部流水身份、业务总额、来源快照、人工保护和入账状态。来源变化可以更新同一内部流水；内部 ID 不由来源内容哈希代替。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `account_id` | `ID` | 非空 | 目标资金账户 |
| `state` | `String(16)` | 默认 `'posted'` | 入账状态，`draft` 或 `posted` |
| `record_origin` | `String(24)` | 必填，无默认值 | 账单导入 `import`、手工记账 `manual`、手工转账 `manual_transfer` |
| `manual_transfer_id` | `String(64)` | 可空 | 手工资金调拨的共同标识；普通导入不使用 |
| `row_revision` | `BigInteger` | 默认 `1` | 本流水修订号 |
| `cash_granularity` | `String(16)` | 默认 `'atomic'` | `atomic` 为单账户，`aggregate` 为多组成项聚合父记录 |
| `source_type` | `String(64)` | 可空 | 导入渠道 |
| `record_id` | `String(512)` | 默认 `''` | 业务行标识；有作用域的来源身份仍由绑定表管理 |
| `source_payload` | `JSON` | 可空 | 来源行快照，保留渠道解释所需字段 |
| `relation_metadata` | `JSON` | 可空 | 关系计算使用的派生元数据 |
| `source_fingerprint` | `String(64)` | 可空 | 来源指纹 |
| `manual_overrides` | `JSON` | 可空 | 字段级人工保护信息 |
| `occurred_at` | `UTC` | 可空 | 业务发生时间 |
| `amount` | `Decimal` | 可空 | 带方向的精确金额，单位为对应币种的主单位 |
| `currency` | `String(3)` | 可空 | 币种代码 |
| `counterparty` | `String(512)` | 默认 `''` | 交易对方 |
| `counterparty_account` | `String(512)` | 默认 `''` | 对方账号 |
| `counterparty_account_attrs` | `JSON` | 默认 `[]` | 对方账号属性列表 |
| `note` | `Text` | 默认 `''` | 备注 |
| `category_id` | `String(64)` | 可空 | 现金分类 |
| `record_type` | `String(32)` | 可空；默认 `'other'` | 内部流水类型 |
| `record_subtype` | `String(32)` | 可空；默认 `'not_applicable'` | 与类型匹配的流水子类型 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |
| `deleted_at` | `UTC` | 可空 | 软删除时间；为空表示未软删除 |
| `deleted_by` | `String(128)` | 默认 `''` | 删除操作者 |
| `delete_reason` | `Text` | 默认 `''` | 删除原因 |

数据库检查 `state`、`record_origin`、`cash_granularity` 的枚举及 `row_revision >= 1`。正式流水要求 `amount`、`occurred_at`、`currency`、`record_type`、`record_subtype` 非空；`atomic` 要求 `account_id` 非空，`aggregate` 要求其为空。币种非空时长度为 3 且为大写；组成项的守恒、账户资格和完整性由应用进一步校验。

`record_type` 允许 `consumption`、`refund`、`reversal`、`transfer_reversal`、`withdrawal_in`、`withdrawal_out`、`transfer_in`、`transfer_out`、`repayment`、`income`、`investment_in`、`investment_out`、`interest`、`fee`、`fx_in`、`fx_out`、`other`。类型与子类型的数据库约束如下：

| 类型 | 允许的子类型 |
|---|---|
| `transfer_in`、`transfer_out` | `ordinary_transfer`、`cross_border_remittance`、`internal_account_transfer` |
| `fx_in`、`fx_out` | `currency_exchange` |
| `repayment` | `credit_repayment` |
| `withdrawal_in`、`withdrawal_out` | `withdraw_to_bank` |
| 其他非空类型 | `not_applicable` |

`(workspace_id, id)` 唯一；账户及分类通过工作区复合外键引用，删除策略为 `RESTRICT`。当 `source_type`、`record_id` 非空字符串且 `deleted_at IS NULL` 时，`(workspace_id, source_type, record_id)` 有部分唯一索引。查询索引覆盖工作区下的时间、账户、分类、状态和来源标识。`state`、`record_origin`、`row_revision` 同时有服务端默认值；实际更新由仓储推进 `row_revision`。SQLite 主键启用 `AUTOINCREMENT`，避免删除后复用标识。

### 6.4 `cash_transaction_components`：支付组成项

表达流水在每个资金账户上的分摊。草稿可保留待补齐组成项；只有满足正式入账约束的组成项才具有完整资金含义。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `cash_transaction_id` | `ID` | 非空 | 所属父记录 |
| `account_id` | `ID` | 非空 | 目标资金账户 |
| `amount` | `Decimal` | 可空 | 带方向的精确金额，单位为对应币种的主单位 |
| `currency` | `String(3)` | 可空 | 币种代码 |
| `ordinal` | `Integer` | 非空 | 父记录内的稳定顺序，从 0 开始 |
| `label` | `String(255)` | 默认 `''` | 组成项显示标签 |
| `source_key` | `String(255)` | 默认 `''` | 组成项来源键 |
| `metadata_json` | `JSON` | 默认 `{}` | 组成项附加元数据 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |

唯一约束为 `(workspace_id, id)`、`(workspace_id, cash_transaction_id, id)`、`(workspace_id, cash_transaction_id, ordinal)`。父记录复合外键采用 `CASCADE`，账户复合外键采用 `RESTRICT`。数据库检查 `ordinal >= 0`，币种非空时长度为 3；大写币种、方向、金额合计和正式组成项完整性由领域策略校验。账户及父记录均有工作区索引，SQLite 主键启用 `AUTOINCREMENT`。

### 6.5 `cash_source_bindings`：来源对应记录

一条内部流水可以拥有多个来源定位或别名；同一规范来源身份只能指向一条当前流水。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `transaction_id` | `ID` | 非空 | 关联的内部流水 |
| `source_type` | `String(64)` | 非空 | 导入渠道 |
| `source_scope_kind` | `String(16)` | 非空 | 来源范围：`account` 或 `file_local` |
| `source_scope_key` | `String(256)` | 非空 | 规范化来源范围键 |
| `identity_kind` | `String(32)` | 非空 | 身份类别：`provider_id` 或 `file_occurrence` |
| `identity_key` | `String(64)` | 非空 | 来源身份摘要键 |
| `identity_strength` | `String(16)` | 非空 | 证据强度：`provider`、`validated`、`manual`、`file_local` |
| `stable_evidence_key` | `String(64)` | 可空 | 稳定证据摘要，用于候选检索 |
| `strategy_version` | `String(64)` | 非空 | 来源对应策略版本 |
| `coverage` | `JSON` | 默认 `{}` | 时间范围、完整性、筛选条件、精度或分页证明等覆盖证据 |
| `revision` | `BigInteger` | 默认 `1` | 当前对象修订号 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |
| `updated_at` | `UTC` | 默认当前 UTC | 最近更新时间；由仓储在创建及实际更新时维护 |

唯一约束包含 `(workspace_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key)`。微信使用固定 `source_scope_key` 和必有交易单号，允许跨微信账号匹配；支付宝使用独立固定范围和必有 `交易订单号`，允许跨支付宝账号匹配；银行等其他渠道仍按来源账户隔离。流水复合外键采用 `CASCADE`。数据库检查范围、身份类别、证据强度枚举，范围键和身份键非空字符串，以及 `revision >= 1`。修订号默认值为 `1`，实际更新由仓储推进；索引覆盖所属流水和稳定证据键。流水软删除时来源释放依赖业务删除流程，不能把物理外键级联当作软删除行为。

### 6.6 `cash_source_empty_pages`：认证空页证据

保存已认证的文档空页，使多文件和分页覆盖判断保留空页事实；不会为此创建占位流水，也不保存原始页面。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `workspace_id` | `String(64)` | 主键 | 所属工作区 |
| `source_type` | `String(64)` | 主键 | 导入渠道 |
| `parser_version` | `String(64)` | 主键 | 产生证据的解析器版本 |
| `document_key` | `String(64)` | 主键 | 文档身份摘要 |
| `page_number` | `Integer` | 主键 | 文档页码 |
| `coverage` | `JSON` | 非空 | 该页所属文档的覆盖证明 |

全部五个标识列共同组成主键：`(workspace_id, source_type, parser_version, document_key, page_number)`。页码检查为 `1 <= page_number <= 2000`。工作区外键采用 `CASCADE`；本表没有流水外键。

### 6.7 `cash_transaction_issues`：当前待处理项

保存尚未解决的问题及必要的候选来源内容。问题解决后移除；历史提交结果由收据保存。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `transaction_id` | `ID` | 非空 | 关联的内部流水 |
| `issue_key` | `String(128)` | 非空 | 同一流水中的稳定问题键 |
| `code` | `String(64)` | 非空 | 稳定业务原因码 |
| `field_path` | `String(255)` | 可空 | 问题对应的字段路径 |
| `pending_source_payload` | `JSON` | 可空 | 尚未应用的来源行快照 |
| `pending_fields` | `JSON` | 可空 | 等待处理的字段和值 |
| `origin` | `JSON` | 默认 `{}` | 问题来源及关联上下文 |
| `revision` | `BigInteger` | 默认 `1` | 当前对象修订号 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |
| `updated_at` | `UTC` | 默认当前 UTC | 最近更新时间；由仓储在创建及实际更新时维护 |

`(workspace_id, id)` 和 `(workspace_id, transaction_id, issue_key)` 唯一，流水复合外键采用 `CASCADE`。`revision >= 1`，默认值为 `1`，实际更新由仓储推进。所属流水有索引；SQLite 主键启用 `AUTOINCREMENT`。

### 6.8 `cash_issue_candidates`：待处理项的流水候选

为存在来源歧义的待处理项保存候选内部流水及其修订快照。候选 ID 不能直接作为无条件覆盖授权。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `issue_id` | `ID` | 非空 | 所属当前待处理项 |
| `candidate_transaction_id` | `ID` | 非空 | 候选内部流水 |
| `expected_row_revision` | `BigInteger` | 非空 | 候选流水被记录时的修订号，用于发现候选失效 |

`(workspace_id, issue_id, candidate_transaction_id)` 唯一。问题和候选流水均使用工作区复合外键并采用 `CASCADE`。`expected_row_revision >= 1`；候选流水有检索索引。实际采用候选前还要重验当前修订与候选集合。

### 6.9 `cash_entries`：稳定收支对象

保存一笔当前收支的公共属性，使这些属性不会随展示投影重建丢失。已确认关系改变成员集合时，由业务服务维护对象及公共属性。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `String(64)` | 主键 | 稳定收支对象标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `root_transaction_id` | `ID` | 非空 | 当前展示代表流水 |
| `identity_transaction_id` | `ID` | 非空 | 决定合并／拆分时保留对象的持久身份锚，不随展示代表改变 |
| `revision` | `BigInteger` | 默认 `1` | 当前对象修订号 |
| `category_id` | `String(64)` | 可空 | 现金分类 |
| `note` | `Text` | 默认 `''` | 备注 |
| `counterparty` | `String(512)` | 默认 `''` | 交易对方 |
| `counterparty_account` | `String(512)` | 默认 `''` | 对方账号 |
| `counterparty_account_attrs` | `JSON` | 默认 `[]` | 对方账号属性列表 |
| `manual_fields` | `JSON` | 默认 `[]` | 公共属性中由用户明确决定的字段集合 |
| `split_inherit` | `Boolean` | 可空 | 拆分时是否继承公共属性的决定，未决定时为空 |

`id` 为主键，另有 `(workspace_id, id)` 唯一约束和 `revision >= 1` 检查。工作区外键采用 `CASCADE`；分类复合外键采用 `RESTRICT`。当前基线没有为 `root_transaction_id` 声明外键，其一致性由仓储与业务流程维护，不能将概念上的根引用误写成数据库强制约束。修订号的推进由仓储维护，不依赖自动更新触发器。

### 6.10 `cash_entry_members`：稳定收支对象成员

将每条流水归入一个稳定收支对象，并保留其独立时的公共属性及人工字段，以支持拆分恢复。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `workspace_id` | `String(64)` | 主键 | 所属工作区 |
| `transaction_id` | `ID` | 主键 | 关联的内部流水 |
| `entry_id` | `String(64)` | 非空 | 所属稳定收支对象 |
| `standalone_values` | `JSON` | 非空 | 成员独立时的公共属性快照 |
| `standalone_manual_fields` | `JSON` | 默认 `[]` | 成员独立时的人工字段集合 |

主键是 `(workspace_id, transaction_id)`，保证一条当前成员流水只属于一个稳定收支对象。对象及流水复合外键均采用 `CASCADE`；`(workspace_id, entry_id)` 有索引。`standalone_values` 的业务内容由仓储维护，不是数据库逐字段展开的列。

### 6.11 `transaction_relations`：当前现金流水关系

关联连接父流水及具体支付组成项。建议在用户确认前不改变收支结果，单纯确认导入不能接受转账建议。来源分类保留在流水上，展示时按关联及流水类型生成标签。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `kind` | `String(32)` | 非空 | 关系类别：`payment_mirror`、`transfer_pair`、`refund_offset` |
| `primary_transaction_id` | `ID` | 非空 | 主端流水 |
| `secondary_transaction_id` | `ID` | 可空 | 另一端流水，开放关系可为空 |
| `primary_component_id` | `ID` | 可空 | 主端支付组成项 |
| `secondary_component_id` | `ID` | 可空 | 另一端支付组成项 |
| `anchor_transaction_id` | `ID` | 非空 | 供待处理及操作定位的锚点流水 |
| `anchor_component_id` | `ID` | 可空 | 锚点支付组成项 |
| `primary_role` | `String(32)` | 可空 | 主端业务角色 |
| `secondary_role` | `String(32)` | 可空 | 另一端业务角色 |
| `state` | `String(16)` | 默认 `'draft'` | 关系状态：`draft`、`confirmed`、`ignored` |
| `active` | `Boolean` | 默认 `True` | 是否为有效的当前关系 |
| `row_revision` | `BigInteger` | 默认 `1` | 本关系修订号 |
| `decision_group_id` | `String(128)` | 可空 | 共同决策及原子保存的关系组标识 |
| `decision_source` | `String(32)` | 默认 `'rule'` | 决策来源 |
| `evidence` | `JSON` | 默认 `{}` | 关系判断证据 |
| `applied_amount` | `Decimal` | 默认 `Decimal('0')` | 关系应用金额，具体符号及上限由关系规则校验 |
| `rule_id` | `String(128)` | 默认 `''` | 产生关系的规则标识 |
| `created_by` | `String(128)` | 默认 `'system'` | 创建者 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |
| `decided_by` | `String(128)` | 默认 `''` | 作出决定的操作者 |
| `decided_at` | `UTC` | 可空 | 决定时间 |
| `decision_reason` | `Text` | 默认 `''` | 决定原因 |

所有父记录端点及锚点使用工作区复合外键，删除策略为 `RESTRICT`。组成项外键还包含所属父记录 ID，防止引用另一条流水的组成项。`(workspace_id, id)` 唯一，`row_revision >= 1`，实际更新由仓储推进修订。

数据库检查关系类别、状态及角色枚举。角色允许 `expense`、`refund`、`p2p_out`、`p2p_in`、`outgoing`、`incoming`。两个父记录端点不能相同；第二端为空时其组成项和角色也必须为空。锚点父记录必须来自端点，非空锚点组成项必须来自端点组成项。`confirmed` 要求第二端、三个组成项引用和两端角色均非空。

有效双端关系以工作区、类别和规范端点／组成项建立部分唯一索引；镜像按无序端点规范化，退款与转账保留角色方向。有效单端关系以工作区、类别、锚点及 `coalesce(anchor_component_id, 0)` 建立部分唯一索引。其他索引覆盖状态、端点、锚点和决策组。`active`、`row_revision`、`applied_amount` 有服务端默认值；SQLite 主键启用 `AUTOINCREMENT`。

这些约束只保证基本结构；关系角色、完整金额、端点资格、组成项占用及最终图由共同领域规则校验。来源分类、证据、时间窗口和细分账户指向仅影响自动发现；人工确认不重跑发现证明。退款完整计入、镜像去重及转账币种约束见 [关系合同](cash-import-redesign-contracts.md#46-transaction_relations-与候选)。关系失败须按完整关联组回滚，不能依赖单个外键代替业务校验。

### 6.12 `cash_relation_candidates`：关系候选

为尚需选择的关系保存候选流水／组成项、证据及有效性。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `relation_id` | `ID` | 非空 | 所属关系 |
| `candidate_transaction_id` | `ID` | 非空 | 候选流水 |
| `candidate_component_id` | `ID` | 可空 | 候选流水中的支付组成项 |
| `expected_row_revision` | `BigInteger` | 非空 | 候选流水被记录时的修订号，用于发现候选失效 |
| `evidence` | `JSON` | 默认 `{}` | 关系判断证据 |
| `validity` | `String(16)` | 默认 `'valid'` | 候选状态：`valid`、`incomplete`、`stale` |

关系和候选流水的工作区复合外键采用 `CASCADE`；候选组成项复合外键包含候选流水 ID，采用 `RESTRICT`。唯一索引为 `(workspace_id, relation_id, candidate_transaction_id, coalesce(candidate_component_id, 0))`。数据库检查有效性枚举和 `expected_row_revision >= 1`，索引覆盖候选父记录及组成项。

### 6.13 `cash_mutation_receipts`：持久处理收据

记录导入、维护及账户等命令的幂等结果。确认导入时按原键和请求摘要识别重试。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `String(36)` | 主键；默认 `UUID` | 收据 UUID |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `user_id` | `String(128)` | 非空 | 提交命令的操作者 |
| `idempotency_key` | `String(255)` | 非空 | 客户端提交的幂等键 |
| `request_digest` | `String(64)` | 非空 | 请求身份摘要，用于防止同键异义 |
| `operation_kind` | `String(32)` | 非空 | 命令类别；在线导入使用 `import_confirm` |
| `plan_id` | `String(128)` | 可空 | 被提交的计划 ID |
| `session_digest` | `String(64)` | 可空 | 已消费导入会话的 SHA-256 摘要 |
| `edit_context_digest` | `String(64)` | 可空 | 已消费维护上下文的摘要 |
| `result_summary` | `JSON` | 非空 | 业务结果汇总、投影版本及原命令恢复信息 |
| `created_at` | `UTC` | 默认当前 UTC | 创建时间；默认当前 UTC 时间 |

`(workspace_id, id)`、`(workspace_id, user_id, idempotency_key)` 唯一。非空 `session_digest`、`edit_context_digest` 分别与工作区和用户组成部分唯一索引，阻止同一上下文换键重复提交。两个上下文摘要不能同时非空；摘要非空时长度为 64，`request_digest` 必须为 64 字符，幂等键不能为空。工作区外键采用 `CASCADE`。

收据与本次成功业务写入同事务提交。数据库约束没有把 `operation_kind` 限定为导入；不能给所有收据都补上导入会话或假定存在 `plan_id`。

### 6.14 `cash_mutation_results`：逐项实际结果

在线确认按来源行保存处理结果，重复与跳过也有各自的原因。只有本次保存的正式流水或草稿才带对应流水 ID。后续删除流水不改写原处理结果。

| 字段 | 类型 | 可空性与默认值 | 业务含义 |
|---|---|---|---|
| `id` | `ID` | 主键；自增 | 内部标识 |
| `workspace_id` | `String(64)` | 非空 | 所属工作区 |
| `receipt_id` | `String(36)` | 非空 | 所属持久收据 |
| `result_kind` | `String(16)` | 非空 | 结果类别：`row`、`relation`、`file`、`account` |
| `item_ref` | `String(255)` | 非空 | 该类别下的输入或结果对象引用 |
| `outcome` | `String(32)` | 非空 | 实际执行结果 |
| `code` | `String(64)` | 可空 | 稳定原因码 |
| `operation_ref` | `String(128)` | 可空 | 计划操作引用，多个来源行可指向同一操作 |
| `transaction_id` | `String(128)` | 可空 | 结果涉及的流水 ID 字符串 |
| `relation_id` | `String(128)` | 可空 | 结果涉及的关系 ID 字符串 |
| `account_id` | `String(128)` | 可空 | 结果涉及的账户 ID 字符串 |

`(workspace_id, receipt_id, result_kind, item_ref)` 唯一，收据复合外键采用 `CASCADE`。数据库检查 `result_kind` 枚举；`outcome` 由各命令合同约束。`transaction_id`、`relation_id`、`account_id` 是可空字符串，没有业务对象外键，不占用账户删除引用，也不保证对象仍存在。分页索引覆盖 `(workspace_id, receipt_id, result_kind, id)` 及 `(workspace_id, receipt_id, id)`。
