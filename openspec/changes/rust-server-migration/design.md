# 设计：Rust 服务端（前端不改）

实现级设计（crate 选型与版本、模块树、数据层逐表判定、落地阶段）见 `design-backend.md`。本文件负责范围、边界与取舍。

## 1. 目标结构

```
crates/ft-contracts   DTO、canonical JSON、契约导出（197 个现有 @Serializable 的等价物）
crates/ft-core        领域：金额/时间/python 兼容原语、行规范化、身份派生、关系匹配、
                      计划构造、写集组装、结论哈希、账本投影与分页
crates/ft-store       26 表 DDL（由 32 精简，见 design-backend.md §5）、sqlx 双后端、仓储与事务边界
crates/ft-server      axum 路由，覆盖现有 68 个入口
crates/ft-cli         clap 入口，在线优先，仅保留只读缓存
（Compose 客户端不改动代码：shared/presentation 与 cashImportWorker 保留但冻结，后续变更接入在线优先）
```

现有 Kotlin 模块与目标模块的对应关系：

| 现有 | 行数（生产） | 目标 |
|---|---|---|
| `business-domain` | 29,629 | `ft-core` |
| `business-contracts` | 1,994 | `ft-contracts` + 生成 TS |
| `client-operations` | 6,939 | Compose 侧保留原实现并冻结（过渡到在线优先）；Rust CLI 侧只保留传输与校验 |
| `shared/data` | 12,984 | 解析与规则进 `ft-core` 供新链路使用；Compose 侧原实现保留 |
| `shared/presentation` | 18,736 | **不变**（本变更不改前端） |
| `backend` | 28,809 | `ft-server` + `ft-store` |
| `cli` + `cli/npm` | 4,305 | `ft-cli` |
| `cashImportWorker` | 521 | **保留且冻结**（Compose 端侧预览；不得新增能力，随 Compose 迁移退役） |

## 2. 共享领域的边界

只允许会决定财务结果的逻辑进入 `ft-core`：Decimal 文本与四则、时区与本地日期、python 兼容语义（casefold/NFC/GB18030、时间戳与浮点文本）、行规范化、来源身份派生（`provider-v1:`/`binding:`/`occurrence`/`virtual id`）、关系判定、计划与写集、结论规范文本与 SHA-256、账本投影与分页。

不允许进入：HTTP、鉴权、会话、遥测、对象存储、UI 文案与格式化展示。

Kotlin 侧的 `business-domain` 实现**保留**，作为 Compose 客户端在迁移窗口内的过渡路径与语料/参考实现，但**冻结**：不新增来源格式、不新增或修改导入规则、不放宽校验。两条实现的等价性由同一份语料与字节级门禁一次性验收（D10），不是长期并存承诺；`ft-core` 是唯一演进方向。本变更不得为压缩代码量而先删 Kotlin 实现，也不得让 Kotlin 侧继续接收新规则。

## 3. 导入链路：目标单链路 + 弃用窗口

目标链路（Rust CLI，以及后续迁移过去的 Compose 与其他客户端）：

```
CLI                            ft-server                         存储
  │  POST batches                 │ 建批次（TTL）                    │ staging
  │  POST batches/{id}/files ────►│ 解析+规范化+身份派生（ft-core）   │ 原文与解析结果
  │  GET  batches/{id}           │ 源账户汇总                        │
  │  POST map / review ─────────►│ 账户映射 → 关系匹配 → 计划        │ 选择集与版本
  │  GET  items?cursor= ────────►│ 分页读取（不下发整份显示块）       │
  │  POST confirm ──────────────►│ 冻结 → 应用写集 → 收据（幂等键）   │ 26 表事实
  │  GET  receipt ──────────────►│ 收据与原键重放                     │
```

弃用窗口内的过渡链路（Compose 现状，本变更不改其代码）：

```
Compose ── 端侧解析/映射/匹配/计划/写集（现有 Kotlin 实现，冻结） ──► POST /cash-import/write-set ──► 服务端校验并应用
```

要点：

- 两条路径的**出口相同**：都落到同一次「校验 → 单事务应用 → 收据」，因此弃用窗口内不需要第二套写入逻辑。
- 过渡链路 MUST 保持语义不变（状态码、错误码、幂等收据），MUST NOT 新增字段或能力，调用量按调用方与时间窗计数（D12）。
- 同一份账单经两条路径 MUST 产出一致的写集与结论（已验证：1,000 行 4,787,623 字节逐字节相同）；该比对是一次性迁移验收，不是并存承诺。
- 目标链路的分页读取消除了现状 2.3 MB 显示块的生成与传输（占现状核对耗时 15.6%）。
- 移除条件：观测窗口内过渡链路调用量为零且 Compose 已迁移到批次链路，移除由后续变更执行。

## 3.1 导入暂存介质与保留期

沿用现网既有配置（D11），不新增开关、不改默认值：

| 项 | 取值 | Rust 侧要求 |
|---|---|---|
| 介质 | `FT_IMPORT_STAGING_BACKEND` = `memory` \| `r2`（无默认值；`memory` 需 `FT_IMPORT_STAGING_ALLOW_MEMORY=1`） | 同名校验、同样报错 `import_session_storage_config_invalid`；本地 compose 用 memory，生产用 r2 |
| 保留期 | `FT_IMPORT_STAGING_TTL_SECONDS` 默认 1800 s，合法区间 1–1800 s | 同上限，拒绝越界值 |
| 清理 | `FT_IMPORT_STAGING_SWEEP_SECONDS` 默认 30、`FT_IMPORT_STAGING_SWEEP_PAGE_SIZE` 默认 100 | 同一后台清理循环语义 |
| 对象键 | `{FT_R2_PREFIX:-cash-import}/parsed/{tokenDigest(id)}/session` | 键位与 `tokenDigest` 定义不变 |
| 并发 | 条件写 `If-None-Match: *` / `If-Match: <etag>` | 保留 CAS，禁止无条件覆盖 |
| 体积 | 暂存对象 ≤ 128 MB，单份解析结果 ≤ 25 MB | 超限 `import_session_draft_too_large` / 存储不可用 |
| 端点 | `FT_R2_ENDPOINT` 必须 https、无 path/query/fragment | 同样启动期校验并拒绝 |

新链路新增的原始上传文件与新批次元数据放在同一前缀下的新键位，与解析结果共用同一 TTL；不引入第二套过期语义。

## 4. 备选方案与取舍

| 方案 | 结论 |
|---|---|
| 保留端侧计算 + wasm 领域核心 | 拒绝：在线优先后客户端只剩上传与渲染，wasm 层无剩余价值，且浏览器侧仍需一份加密本地库 |
| Rust 只做 CLI、后端继续 Kotlin | 拒绝：后端已重复实现导入计划构造器，规则仍在两处漂移 |
| 后端沿用 jOOQ 风格的强类型查询（如 diesel/sqlx 宏） | 拒绝：两套方言的编译期校验成本高于收益，改为运行期查询 + 双后端集成矩阵 |
| 导入预览继续返回整份显示块 | 拒绝：显示生成占现状核对耗时 15.6%，分页读取可整体消除 |
| 旧写集入口与批次链路长期同级并存 | 拒绝（D5/D12）：两条链路要各自保持等价就是第二条规则口径；改为弃用表面 + 可观测移除门禁 |
| 双跑迁移期（新旧实现并行对流量） | 拒绝（D6）：验收改用录制语料重放 + 语义不变量（字节级对照仅作 oracle），避免长期双份维护 |

## 5. 接口要点

沿用既有路径与方法；新增的批次入口与既有 `cash-mutations/plans` 协议同构（TTL、revision、幂等键、按页读取），不新造状态机：

- 新链路：`POST /api/v1/cash-import/batches`、`POST .../files`、`GET .../{id}`、`POST .../map`、`POST .../review`、`GET .../items?cursor=`、`POST .../confirm`、`GET .../receipt`
- 旧链路（**弃用**，D12）：`POST /api/v1/cash-import/write-set` 及其状态/收据读取在迁移窗口内保持可用，不返回弃用错误、不降级校验、不新增字段或能力；每次调用计入按调用方与时间窗的用量计数，`MAY` 通过响应头标注弃用但 `MUST NOT` 改变状态码与正文。**Compose 迁移完成即删除该路由及其校验入口、DTO、语料与测试**，删除前只需确认观测为零。

### 5.1 接口偏离清单（D10）

字节级等价不再是契约，允许的偏离必须逐条登记在此，未登记即视为缺陷：

| 项 | 处理 |
|---|---|
| 错误码文本与消息 | 允许改写为一致的英文 code；不改语义分类 |
| 字段命名 | 允许统一为 snake_case；同一响应内不得混用风格 |
| 分页游标形态 | 允许改为不透明游标；不得改变分页语义 |
| 写集/结论的 JSON 键顺序 | MUST 保持稳定（结论哈希依赖它），不属于可偏离项 |
| 弃用写集入口的关系集合 | `relations` / `relation_groups` / `statement_account_mappings` / `source_empty_pages` / `deleted_transactions` 已落地：引用（`existing.id` / 本次 `new.ref`）必须可达（否则 410 `write_set_reference_missing`）、`expected_revision` 与 `row_revision` 不符 409 `write_set_revision_mismatch`、锚点与已确认形状按 DDL 约束预校验（422 `invalid_field`）。**服务端不再重算关系图**：`applied_amount`、角色、锚点按客户端声明落库，不再校验金额一致性（旧实现的 `relation_amount_invalid` / `relation_role_unproven` 不再触发）。`relation_groups.common_fields` 只覆盖 `applied_amount` / `rule_id` / `decision_reason`，`decision_group_id` 形态为 `<receipt_id>:<组序号>`（不透明）。`entry_split_choices`、`entry_dependencies` 只做字段校验、不落表（端侧合成提示）；`issues` / `resolved_issues` / `issue_resolutions` 仍未移植，非空即 422 `write_set_scope_unsupported`  **判定：接受**（5a）。理由：`applied_amount` 在服务端只被 `sections.rs` 按文本读出用于呈现，不参与余额、聚合或投影计算，写错的金额不会造成财务错误；关系结构性约束仍由 DDL CHECK 与写入前预校验覆盖（锚点归属、已确认形状、引用可达、修订一致）；而该入口本身是弃用路径，Compose 迁移完成后整块删除，重算关系图的移植成本与即将删除的代码不匹配。若后续需要把关系决策迁移到在线主链路，必须先补「金额与角色重算」再迁移。 |
| 弃用写集入口的移植范围 | 只接受「新建交易 + 组成项」一种写法：`changes` 里出现 `relations`/`entries`/`source_bindings` 等未移植集合时返回 422 `write_set_scope_unsupported`，出现集合外的键返回 422 `write_set_field_unsupported`；`target` 只支持 `new`，`values.state` 只支持 `posted`，`cash_granularity` 只支持 `atomic`。入口同步返回最终收据（不模拟 `accepted → running` 的异步状态机），压缩请求体（`Content-Encoding: gzip`）未移植 |
| 组合聚合的求和精度 | **已修**：SQL 只取 `月份 × 币种 × 记录类型 × 金额`，求和在 Rust 侧用 `Money`（`Decimal`）相加，两端都不做浮点求和；`fin.sh` 的 `portfolio precision` 断言钉住 `-0.1 + -0.2 = -0.3`（双端一致） |
| 助手入口 | 没有移植推理客户端：未配置 `FT_ASSISTANT_BASE_URL` 时两个入口都返回 503 `assistant_unavailable`（与 Kotlin 未配置时一致），配置后 GET 返回上下文策略、POST 仍显式返回不可用。`assistant.rs` 的 `skill_capability` 固定 `ledger-assistant-v3` |
| 弃用写集入口的幂等上下文 | 收据 `context_kind` 取 `write_set`（DDL 的 CHECK 同步加了该取值，`SCHEMA_VERSION` 升到 3） |
| 账单编码与时间口径 | 解析入口先按 UTF-8 解码，失败回退 GB18030 并在文档 `warnings` 里带 `encoding_fallback:gb18030`（不静默）；墙钟文本规范化为 `YYYY-MM-DD HH:MM:SS`（无秒补 `:00`、纯日期补零点、`YYYYMMDD` 展开）；入库统一转 UTC（Asia/Shanghai → UTC），PostgreSQL 连接显式 `SET TIME ZONE 'UTC'`，两端绝对时刻一致；读接口返回带 `Z` 的 UTC 线格式，本地时区渲染交给客户端（CLI 输出保持 UTC 以便对账）。上传 `.pdf` 走 `ft_import::pdf_source`（工行信用卡/借记，支持 RC4 与 AES-128 打开密码；密码取 `?password=` 或文件名里的「密码NNN」），`POST /cash-import/pdf/parse` 复用同一解析器 |
| PDF 解析入口 | `POST /api/v1/cash-import/pdf/parse` 与上传 `.pdf` 共用 `ft_import::pdf_source`：未加密账单走纯 Rust（`lopdf` 解密 + `pdf-extract` 抽文本，`catch_unwind` 兜住上游 panic），加密账单（工行把对象放在加密对象流里，`lopdf` 只能看到 1 个对象、0 页）回落到外部抽取器 `mutool draw -F txt`（`FT_PDF_EXTRACTOR` 可覆盖，缺失时报 `import_pdf_password_extractor_unavailable`）；错误码 `import_pdf_password_required` / `import_pdf_password_invalid` / `import_pdf_unreadable` / `import_pdf_source_unsupported` / `import_pdf_header_invalid` / `import_pdf_rows_empty`；XLSX/XLS/CSV 走同一套 `tabular` 表头定位 |

初始为空；每次新增偏离在同一变更内补一行，评审时对照。

错误码分类、`null` 与省略、分页语义、SSE、停用入口的处理按 `shared/kotlin-backend-parity` 的不变量执行；具体文本与形态由 Rust 侧定义，偏离记入 §5.1。

## 6. 事务边界与数据库差异

- 写集应用必须在单事务内完成：事实表（transactions/components/entries/members/relations/bindings/mappings）→ `workspaces.ledger_seq` 递增 → 快照缓存失效 → 收据写入。任一步失败整笔回滚，不留半成品。
- 幂等：`cash_mutation_receipts.idempotency_key` 唯一约束为准；重复提交返回原收据，不重复写入。
- 双后端差异：金额以文本绑定并在 PostgreSQL 侧 `::numeric` 转换；时间戳 PostgreSQL 用 `timestamptz`，SQLite 存 ISO 文本；JSON 列 PostgreSQL 用 `::json`；标识符序列在 SQLite 用 `MAX(id)+1` 事务内分配。所有差异集中在 `ft-store` 的方言层，领域层不得感知。
- 隔离级别：SQLite 使用单写事务；PostgreSQL 使用默认隔离 + 行级 `SELECT ... FOR UPDATE`。
- Schema 演进（D7/D16）：现有 32 表结构作为建模起点，按 `design-backend.md` §5 精简为 26 表；允许调整字段命名、补外键与索引；不写旧库迁移脚本，不保留 `alembic_version` 序号连续性；初始化路径 MUST 幂等，重复执行不报错。

## 7. 性能预算（重写后重跑，不沿用旧数值）

| 指标 | 目标 | 依据 |
|---|---|---|
| 服务端 review 重算（1,000 行） | ≤ 150 ms p95 | Rust 实测 63 ms |
| 服务端 review 重算（14,424 行） | ≤ 800 ms p95 | 线性外推 + 余量 |
| 单批次峰值内存（14,424 行） | ≤ 256 MB | 现状 1,000 行为 55.8 MiB，需紧凑化行结构 |
| 预览分页（50 项） | ≤ 60 ms p95 | 服务端分页替代 2.3 MB 显示块（新链路） |
| 上传 5 MB + 解析 3 文件 1,000 行 | ≤ 1.2 s p95 | 解析本身 21 ms，瓶颈在上传 |
| confirm（4.8 MB 写集） | ≤ 400 ms p95 | 现状 207 ms |
| CLI 冷启动（`ft version`） | ≤ 30 ms | Rust 静态二进制约 1 ms |

## 8. 风险

| 风险 | 缓解 |
|---|---|
| 单批内存随行数线性增长（1,000 行 55.8 MiB ≈ 55 KB/行） | 行结构紧凑化（字符串驻留）、写集流式写盘而非常驻内存；14,424 行场景作为验收硬指标 |
| 解析与规则语义偏移（casefold/NFC/GB18030/Decimal 文本） | 7,521 行字符表由脚本从现有 Kotlin 源码生成；边界向量逐条重跑；写集字节级比对 |
| 现有 1,000 行以外规模的行为未验证 | 语料重放覆盖 3 文件/1,000 行与 19 文件/14,424 行两档 |
| 上传面扩大（CSV/XLSX 首次上云） | 行数上限、解压比上限、单文件字节上限、解析 CPU 配额与超时；zip/xls bomb 单测 |
| 服务端算力集中 | 重算并发准入（4 个在跑，其余排队）+ 每用户配额 + 暂存 TTL |
| 断网可用性退化 | 规格明确拒绝而非静默降级；CLI/Web 均给出明确错误 |
| 弃用入口在观测为零前被误删，或长期无人用却无法证明 | 用量计数按调用方与时间窗落地并纳入门禁；移除执行前必须出示观测为零的证据 |
| 端侧被继续加规则导致两套口径回流 | 端侧冻结写进规格与代码审查清单：新来源格式与规则只在 `ft-core` 实现 |
| 密码/会话 | argon2id 重新定参并可配置，不保留旧 PHC 串校验分支（D8）；令牌摘要仍用 SHA-256 |
| 兼容性蔓延（顺手留旧分支“以防万一”） | D13 写明不承担兼容负担；代码审查把“保留旧行为”视为需要显式决策的动作 |
| 门禁失效（ABI 清单、Compose CI、旧预算） | Rust 入口盘点替代 Kotlin ABI 清单；字节级门禁降级为语义 oracle 并配 §5.1 偏离清单；CLI 场景按 Rust 重新标定预算 |

## 9. 回滚

回滚以进程为单位：保留旧镜像与二进制，切回即恢复旧实现。由于没有已发布数据（D13），数据库按空库重建即可，不做反向迁移；导入暂存（批次、解析结果、显示页）在新旧实现间不通用，切换前清空未完成批次。

若 schema 在迁移中被调整（D7 允许），回滚到 Kotlin 实现时需要按旧 DDL 重建库。既有数据已确认按丢弃处理，因此回滚不涉及任何数据抢救，重建即回滚。

### 导入确认绑定不可变预览

预览返回的 `batch_id` 唯一确定文件内容、目标账户、用户选择和预览时的账本版本。服务端保存这些输入，确认时不得重新选择默认账户或改用最新预览。修改输入后生成新的 ID，旧 ID 不能再提交。读取同一预览的其他页不改变其身份。

账本版本仍参与请求摘要和事务内的条件更新，版本由服务端从原预览取得。版本变化返回 409 `ledger_version_mismatch`，其余输入变化返回 409 `plan_changed`。成功请求按原身份重放时优先返回原收据。并发修改与确认只能有一方成功，失败不得留下部分写入。

### CLI 预览与确认

`ft import preview FILE [--account-id ID]` 先上传和选择有效账户，再 POST 到批次的 `/preview`。服务端绑定账户、文件暂存键和当时的账本版本，返回 `batch_id`、`account_id`、`total`、`items`、`next`。仅当来源身份能可靠匹配唯一有效账户时才自动预选。单来源无可靠映射时，preview 和 run 都停止并提示先用 --account-id 选择账户，不得按账户 ID 顺序猜测。多来源使用 `prepare FILE...` 返回准备 ID 和来源列表。按首次出现顺序分配本次准备内的来源引用，名称只用于显示。以 `--map s1=12 --map s2=34` 逐组选择，显式选择优先，`--account-id` 仅适用于一个来源。预览和一步导入复用服务端已解析文件。缺少任何来源映射时列出全部缺失组，整批停止，不写草稿和映射。

服务端按渠道、来源账户作用域和资金账户标识分组。同一行组合支付的各资金账户分别参与分组，笔数按组内业务行去重。微信只在本次准备内分组，不自动预选；其他来源优先使用有效历史映射，其次使用唯一有效账户别名。缺少稳定身份时按文件隔离，不按显示名称推断。GET `/review` 仅翻页。确认只使用预览 ID 和幂等键，拒绝旧版本或账户参数。`import run` 共用此流程并直接确认。

SQLite 和 PostgreSQL 在 cash_import_batches 保存预览账户及账本版本。发布预览时原子更换批次 UUID，上传替换已预览文件时同步使原 ID 失效。账本变化后重新执行 preview，不兼容旧 ID 和旧数据。空库初始化版本升至 5，旧库明确拒绝启动，不自动清库。回退需使用配套二进制和对应版本的空库。

### 多文件准备和分组确认

`prepare FILE...` 顺序上传文件，按本次准备中的引用返回 `preparation_id` 和 `sources`。每组包含 `ref`、`name`、`count`、`suggested_account_id`。preview 和 run 接受文件或 `--preparation-id ID`，两者互斥。映射可重复使用 `--map s1=12`，单组可改用 `--account-id`。重复引用、未知引用或混用两种参数均拒绝。缺映射时非零退出，标准输出 JSON 列出 preparation_id 和 missing_sources，原准备仍可重试。多来源预览的 mappings 按引用索引，单组保留 account_id。原子流水提供 source_ref、account_id，组合支付提供 components。

每份文件只解析一次。服务端按工作区和用户隔离，追加文件后重算来源引用并更新准备 ID。预览冻结账户选择，确认按组重验资格，并在一个事务内写入流水、组成项、实际采用的映射和收据。多资金账户都已映射但金额不能守恒时保存一笔待分摊草稿，其余流水照常入账。草稿不参与关系匹配。

替换已上传的文件也更新准备 ID，写入时校验原暂存键。银行缺少可复用身份时，允许文件级选择的渠道按原文件摘要隔离流水，不把文件序号当作跨批次身份。工行借记卡仍强制校验文件顶部卡号。相同映射不更新修订。按账户查询覆盖组合支付中的各账户，自动关联仅处理正式的单账户流水。

预览沿用 Compose 的预计流水口径。首次发布前校验全部来源行，按渠道身份归组并排除无需写入的既有流水。相同新订单只保存一次，金额、时间、类型或账户分配冲突时不取任意一行。暂存计划包含来源行位置、交易身份、时间及账户分配，预览、翻页与确认共用。上传行数保留原始业务行口径。确认通过账本版本条件更新保护计划。

### 与 Compose 的导入动作对应

以 prepare、preview、confirm 对应选择文件、选择对应账户、预览后确认。review 翻看预计流水，status 查看批次，run 保留一步导入。preview 的 FILE、--preparation-id、--batch-id 三选一。返回改选用 --batch-id 和新的 --map 或单来源 --account-id，未修改的组沿用预览中的账户，仍校验资格。请求用 reselect 区分改选和首次预览，分别校验 reviewed 和 uploaded 状态，不能混用两种 ID。按币种和十进制数比较父金额与组成项。新预览发布前失败不丢失原计划，确认后的 ID 不可再编辑。沿用同一个版本检查与批次更新事务。

CLI processing BATCH_ID [--after N] [--limit N] 替换 mapping。GET /processing 只读预览时冻结的逐行结果，按文件次序和来源行分页，返回文件序号、行号、账户、金额、处理结果及原因。区分 posted、draft、duplicate、batch_duplicate 和 skipped。来源冲突不进入预计流水。原 HTTP /mapping 仍服务已登记调用方。

### 已提交批次保护

上传为每次解析结果分配独立暂存位置，按批次状态有条件发布。SQLite 用 BEGIN IMMEDIATE，PostgreSQL 用 SELECT FOR UPDATE，在写锁内读取前一个暂存键，提交后清理旧内容。确认写入在同一事务内检查状态和暂存位置，防止并发上传覆盖已采用的内容。已提交批次拒绝继续上传和新键再次入账，允许原请求重放。

### 在线请求的工作区与角色

会话创建时间与到期时间曾反向写入，且读取时未检查期限。双库按实际创建时间和配置的 FT_SESSION_TTL_SECONDS 保存，所有身份读取拒绝已到期会话。原错误记录按存储期限过期，需重新登录，不迁移或延长令牌。

按 shared/client-operations 的宿主范围约束和 workspace/workspace-management 的角色规则执行。Compose 使用 X-FT-Workspace-ID，CLI 对账本命令携带本地会话已选择的工作区。服务端从会话和实时成员关系取得当前工作区与角色。请求头及 workspace_id 查询值只能校验范围，不可指定其他工作区；不一致拒绝，未选择工作区不能以查询值代替选择。显式切换、列举工作区、接受邀请和退出独立于原工作区的写权限。

在读取业务请求体之前执行工作区校验。查看者只读，编辑者可以记账与导入，工作区资料、权限和邀请写入要求管理员。撤销成员后旧令牌不得继续访问原账本，仍可在其他有权访问的工作区使用。每次请求按鉴权时的工作区执行，写入不可转移到切换后的另一个工作区。Web 跨源预检允许工作区请求头。保持既有错误码和 CLI 入参，不增加客户端联网探测。

CLI 登录后未选工作区时停止账本操作。管理请求的路径、查询和请求头必须与活动工作区一致。管理写事务锁定工作区、原会话和成员关系，重新验证期限、身份、选择及管理员权限。删除时精确匹配请求中的 name，集合清理会话、删除依赖数据并为发起会话选择剩余工作区，任一步失败整体回滚。SQLite 先取得写锁，PostgreSQL 使用行锁。上传文件解析同样要求编辑权限。跨域预检覆盖 Compose 发送的账户、分页和压缩请求头。

### 会话与工作区响应

沿用 Compose 的用户操作和旧服务的写入边界。创建、切换、接受邀请均在一次写事务内锁定操作目标和原会话，更新活动工作区并返回完整会话。成员列表和角色变更返回工作区名称、成员及本人标识。调整角色保留至少一位管理员。持邀请链接可在登录前查看有效邀请的工作区名与角色，默认期限七天。接受需要登录，已加入的成员保留现有角色，邀请仅消费一次，过期或已使用的链接不可预览或接受。保留 CLI 输入与返回字段，创建后无需额外选择。登录令牌沿用 Rust 的 token 字段，由客户端生成合同对接。

## 10. 证据基线

本变更立项时的实测数据（Darwin arm64，M4/10 核/16 GB，Node 26.8.1，JDK 21，PostgreSQL 18.7）：

- 现状 `ft import review`（3 文件 / 1,000 行）：2,781 ms / 662 MB；阶段热点为结论 SHA-256 647 ms、显示与工作区写入 484 ms、写集组装 327 ms、预览冻结 289 ms、关系匹配 188 ms，另有 GC 236 ms、fsync 276 ms。
- Rust 重建同一链路：63 ms / 55.8 MiB；写集 4,787,623 字节与现状逐字节一致（仅 100 条 ccb 行的随机 `import-v1:` UUID 不同），交易/分录/关系/绑定/映射计数 1,000/998/2/2,900/2 全部一致。
- 同一段 demo 两语言对照：手写同一 SHA-256 吞吐 66 MB/s（Kotlin/JS）对 420 MB/s（Rust）；规范文本流式哈希 202 ms 对 67 ms；JSON 体编码 151 ms 对 7.7 ms；进程峰值 RSS 1.47 GB 对 74.6 MB。语言差距 3–7 倍，端到端 44 倍中的其余部分来自“同一份数据编码三趟”的架构问题。

### 收支写入和读取版本

收支在线浏览要求一次已提交版本包含全部相关事实。手工记账和导入确认在取得工作区写锁后复查原会话和写权限，流水、组成项、条目、成员、候选关联、收据和一次版本递增必须全部成功才提交。手工记账复用导入的独立条目写入。保存五个公共字段的完整独立值，属性和手改字段用数组。锁内先按工作区、用户、幂等键及原批次标识读取持久收据，成功后无须暂存仍有效。新写再锁定批次并检查有效期和账户，防止等待期间失效。匹配规则和 CLI 合同保持不变。候选写入失败时，整个事务回滚，原幂等键可继续提交。旧写集及关系决策独立验证，不在这一步改变其合同。通过两库注入候选写入失败，检查全部表和版本，再用真实 CLI 重试和重放。

### 关联决定与收支浏览

通过真实导入生成 28 元消费与退款，在拒绝后旧定位仍获成功，采纳后查询返回 relation_graph_invalid。决定必须在工作区写锁内复查成员和会话。仅当前有效候选可改变，重放相同决定不得重复发布，过期候选或相反决定不得覆盖。采纳前验证候选两端修订、组成项、来源身份、金额、角色和完整生效图。候选保存匹配时的两端修订。转账使用 outgoing 和 incoming，草稿沿用匹配金额，确认时按生效图规则分摊金额为零，两端实际金额仍由组成项校验并展示。来源排序优先账本绑定，Rust 导入保存在 record_id 的 provider-v1 摘要可作为对应原始来源的稳定标识。按 transaction-relations 主规格，普通手工记录不参与外部配对，手动转账只允许自身双端。匹配入口跳过这两类记录，单条采纳复查来源。需要成组决定的关系不能单独决定。缺少可信证据或冲突时回滚，不伪造绑定或金额。

复用读端投影推导合并分组，按 CashEntryReconciliationRules 优先保留经济根对应的条目，其次按条目标识排序。合并保留成员独立值，公共字段使用展示代表和各条目的手工覆盖，冲突拒绝。关联、条目、候选状态和账本版本同事务生效。拒绝只撤销待处理状态，不改流水和条目。保持现有 HTTP 请求、返回和 CLI 命令集。双库验证采纳、拒绝、重放、撤权、过期、失败回滚及旧分页标识失效。

### 账户、分类和资金关联的发布版本

按 shared/ledger-snapshot-sync 的工作区账本版本约束，创建或修改账户、创建或修改分类、创建投资事件或修改其备注、创建或决定资金关联的每笔事实写入在当前工作区锁内复查权限，业务检查、全部字段写入、结果读取、推进一次 ledger_seq 同事务。兼用上述处理函数的旧入口同样生效。任一语句失败不得留下部分写入或推进版本。版本变化后拒绝旧分页和导入确认。原回归样本在创建账户后仍假定版本为零，按实际写入次数校正断言，不修改请求字段和 CLI 格式。此步只修正发布原子性，资金识别和完整投资规则仍需按业务流程验证。

### 目录删除、分类排序和投资账户边界

保留读取接口供旧页面过渡。旧账户删除、分类删除和排序入口也必须在写事务内校验工作区，并且只有事实提交才推进版本。按账户规格，先停用再删除，无论是否停用均不得删除已有现金流水、组成项或投资事件引用的账户。引用或子分类会阻止直接删除。删除分类不隐式清除使用中的流水，需确认的批量解除引用留给分类命令。创建投资事件在锁内验证账户归属，避免把其他工作区的标识写成投资端。缺少资金决定值时拒绝请求，不能默认同意。完整并发修订和收据合同随账户、分类及投资业务切换验收。

分类的使用提示只统计未删除流水。被删除的流水、成员独立值或条目保留的引用仍阻止直接删除，避免拆分后恢复失效分类。分类创建、修改和排序共用分页合同的有符号 32 位排序范围，超出时拒绝写入。

### 导入流水保留账单原文

按 statement-import 已有来源行要求，在文件解析时保留来源行，先于金额方向、交易分类及账户归一化。CSV 与工作簿按表头保留空列和原值，重名列整批失败。工行 PDF 仅保存单笔记录能识别的列，排除页眉页脚、文件级卡号、文件名和密码。每行的原文只编码一次，追加文件和复制暂存时共享同一份内容。表格按展开预算防止重复长表头放大写入。暂存前按 `FT_IMPORT_MAX_UPLOAD_BYTES` 限制整批原文总字节数，包含 PDF，超限返回已有的 `import_file_too_large` 并保留原暂存。原文和交易在同一事务写入两库，独立于公共备注。原文只通过已授权的来源详情读取，不进入 CLI 预览、分组、日志或幂等键。已丢失原文不能从标准字段反推。本步只覆盖新写入的流水，不改变重导更新策略或对外命令。

### Compose 普通记账命令

复用 POST /api/v1/cash-records/commands。单笔请求沿用 Compose 发送的扁平字段、工作区、Idempotency-Key 和 X-FT-Account-IDs 中的一个稳定账户标识。原批量维护入口只处理 commands 数组。Rust 负责校验当前账户、名称、币种、分类、精确金额、时间、交易类型及子类型。账户或币种已不可用时在写锁内保存失败收据，标记无账务写入，不推进版本。原操作无论查询或重发始终返回相同结果。分类缺失、对方账号记录类型不合法或时间超出公元 1 至 9999 年及微秒精度时拒绝写入。流水、组成项、公共条目、独立值、版本与永久收据在同一写事务完成。收据带原操作类型、提交状态、创建时间与十进制文本版本，可按原操作键查询。相同操作重复发送仅返回原收据，换账户或改内容拒绝。POST /api/v1/accounts 可显式提交 currencies 数组，按输入顺序保留不重复的三位大写币种，不预设主币种。普通 CLI 命令参数及返回保持不变。转账另行验收。

### Compose 内部转账

POST /api/v1/cashflow/transfer/commands 使用原表单数据和按转出、转入顺序排列的两个账户 ID。日期与时间为现有表单拆开的 UTC 时刻。同币种只传一个正金额，不允许同账户同币种。明确选择跨币种换汇时保留各端精确正金额，允许同一账户的不同币种。Rust 写锁内检查双方账户后在一个事务中写入两笔带相同手工转账标识的流水、组成项、一个公共条目、两个独立值和一项已确认转账关系。列表显示一笔，外部收支不变。重试、失败收据和授权与普通记账相同，收据绑定动作和两个账户。此步不调整既有直接转账、批量维护和 CLI 契约。

### 记账入口创建账户

已有 POST /api/v1/accounts 在携带 Idempotency-Key 且提交 type 时使用 Compose 账户命令合同，保留普通 CLI 的 account_type 及响应。命令要求显式工作区，服务端写锁内验证现金、借入或借出类型和币种，同一事务保存账户、账本版本及账户收据。按原操作键恢复后，用 GET /api/v1/accounts/by-id/{id}?view=cash 读取最新账户，旧收据不能替代当前数据。账户选择列表直接复用在线收支目录。账户修改、停用、删除与批量补齐币种另行验证。
