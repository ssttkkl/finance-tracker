# Rust 后端设计：选型、架构、模块、数据层

本文件是 `design.md` 的实现级展开。`design.md` 说明「为什么迁、迁成什么样」，本文件说明「用哪些 crate、代码怎么分、库怎么改」。

前提（已定）：在线优先、服务端唯一导入链路（D4/D5）、不承担兼容负担（D13）、一次性迁移不设双跑期（D6）、数据库结构不作为兼容约束（D7）、导入暂存沿用既有配置（D11）、字节级等价只是语义 oracle（D10）。

## 1. 现状约束

| 项 | 现状 | 对设计的影响 |
|---|---|---|
| 后端体量 | Kotlin 28,809 行生产代码 | 一次性重写，必须按能力面切片而不是按文件直译 |
| HTTP 入口 | 68 条路由声明（`/api/v1/**` + `/openapi.json`） | 路由表显式登记，未实现入口按可识别状态返回 |
| 表 | 28 张基表 + `cash_import_confirmations` + 3 张 PG 专用变更流表 = 32 | 在线优先后可去掉 6 张（§5.2） |
| 读放大 | `/ledger/snapshot` 单次 5.34 MB 全量事实；`GET /ledger/version?changes=1` 走增量流 | 分页读取代整份快照，增量流整体删除 |
| 写放大 | 写集 5.70 MB；`review` 2,781 ms / 662 MB 峰值（1,000 行） | 服务端解析+匹配后写集在进程内流转，不进出客户端 |
| 解析 | CSV/XLSX 在客户端；XLS/PDF 已在服务端，但用 JVM 子进程（POI + PDFBox） | 全部收进服务端，保留「隔离 worker 子进程」形态（§3.9） |
| 方言差异 | SQLite（599 行 DDL）与 PostgreSQL（1,001 行 DDL）；变更流只有 PG 有 | 双后端不变量保留，但尽量把差异收敛为少数绑定函数 |
| 工具链 | 本机 rustc 1.100.1 / cargo 1.29.3 | 以 stable 为目标，不用 nightly 特性 |

已验证：同一导入链路在 Rust 下 63 ms / 55.8 MiB，写集 4,787,623 字节与 Kotlin 版一致（`design.md` §10）。骨架已在 axum 0.8 + sqlx 上跑通 schema 自举。

## 2. 技术选型

### 2.1 选型原则

1. 只选 stable 生态里有明确维护者的 crate，且版本锁定在 minor。
2. 能用「一个 crate 干一件事」就不引入框架，尤其不引入 ORM 与 DI 容器。
3. 双后端差异必须集中在一处（`ft-store::dialect`），领域层零感知。
4. 解析等不可信输入必须有硬隔离（子进程 + 上限 + 超时），不在主进程里跑。
5. 不为了兼容旧形态引入分支（D13）。

### 2.2 选定

| 维度 | 选型 | 版本 | 理由 |
|---|---|---|---|
| HTTP | `axum` + `tower` / `tower-http` | 0.8 / 0.7 | 路由即函数、中间件即 tower Layer，无宏大框架；与 tokio 一等公民 |
| 运行时 | `tokio`（multi-thread） | 1.x | 事实标准；解析等 CPU 活在 blocking 池或子进程 |
| 数据库 | `sqlx`：显式 `SqlitePool` / `PgPool` 两个池，不用 `Any` | 0.9 | `Any` 会丢掉方言能力（`numeric`、`jsonb`、`RETURNING`）且报错信息变差；两池一个枚举包住即可 |
| 查询风格 | 运行期 `query()` + 手写 SQL，不用 `query!` 宏 | — | 双后端 + 不能在编译期连库；宏会把 CI 变成数据库驱动 |
| 迁移 | 自研 `ft-store::migrate`：单文件权威 DDL + `ft_schema_version` 表，幂等执行 | — | D7 已放弃迁移序号连续性，`sqlx::migrate` 的多文件版本链没有收益 |
| 金额 | `rust_decimal`（`Decimal`，96 位尾数）+ 领域包装 `ft_core::Money` | 1.43 | 28~29 位有效数字对账单场景足够（最长的现实金额不到 10 位有效数字）；`Decimal` 保留符号位（含负零）与 scale，能表达现有 `fixedCashDecimal`/`storedCashDecimal` 的全部用例。**已知偏离**：精度上限由 NUMERIC(38,18) 收紧到 28 位有效数字 / scale ≤ 28，超限一律 `cash_amount_out_of_range`（登记到 `design.md` §5.1） |
| JSON | `serde_json` + `preserve_order`（`indexmap`） | 1.x | 结论哈希依赖键的稳定顺序；`preserve_order` 使序列化顺序可预测，canonical 文本由 `ft-core` 自己写，不依赖库的格式细节 |
| 密码 | `argon2` + `password-hash` | 0.5 | 参数可配置；不保留旧 PHC 校验分支（D8） |
| 摘要 | `sha2` | 0.10 | 结论哈希、令牌摘要（SHA-256） |
| 时间 | `chrono` + `chrono-tz` | 0.4 / 0.10 | UTC 微秒 + `Asia/Shanghai` 本地日期；`chrono-tz` 内置 tzdata，不依赖宿主 OS 时区文件 |
| 表格解析 | `calamine` + `csv` + `encoding_rs` | 0.40 / 1.4 / 0.8 | `calamine` 同时读 xls/xlsx；GB18030 转换交给 `encoding_rs`；不引入 POI 等价物外的重依赖 |
| PDF 解析 | `pdfium-render` + 随二进制分发的 `libpdfium` | 0.9.7 | 需要带密码 PDF 与文本层顺序；`lopdf` 纯 Rust 但对加密与文字定位支持不足，`pdftotext` 子进程会引入系统依赖 |
| 隔离 worker | 同一二进制的 `worker` 子命令（stdin/stdout 长度前缀 JSON） | — | 保留现有「解析在独立进程」的隔离与可杀能力（§3.9） |
| 对象存储 | `aws-sdk-s3`（R2 兼容） | 1.x | 与现有 R2 配置、条件写语义直接对应；接受它带来的编译时间 |
| 出站 HTTP | `reqwest`（rustls） | 0.13 | 交易所/行情/助手调用；不用 openssl，部署省一层 |
| 配置 | 手写 `Config::from_env()` + 类型化校验 | — | 现有 `ParsedImportConfig` 的语义要逐条复刻（区间、必填、启动期拒绝），框架反而挡路 |
| 日志 | `tracing` + `tracing-subscriber`（JSON）+ `tower-http::trace` | 0.1 / 0.3 | 结构化日志、请求级 span；不落载荷 |
| 错误 | `thiserror` 定义枚举 + 单一 `FtError` → HTTP 映射 | 2.0 | 错误码是领域概念，不是字符串拼装 |
| 契约 | `serde` + `utoipa`（OpenAPI 与 JSON Schema 同源） | 6.0 | 一份 Rust 类型同时产出 OpenAPI 与 Schema，供 CLI 生成与后续 Compose 生成，不维护第二份 YAML |
| CLI | `clap` derive + `reqwest` + `tokio` | 4.6 / — | 与 server 共用 `ft-contracts`，无本地计算 |
| ID | `uuid` v4（收据、批次）+ 自增整数（事实表） | 1.29 | 与现状一致 |
| 随机 | `rand` | 0.10 | 令牌、盐；与 `password-hash` 的 `rand_core` 版本对齐在实现时确认 |

### 2.3 明确拒绝

| 候选 | 拒绝理由 |
|---|---|
| `diesel` / `sea-orm` | 编译期 schema 绑定只支持单一方言；双后端会退化成一堆 `#[cfg]` |
| `sqlx::Any` | 运行期丢失方言类型（`numeric`/`json`），金额与 JSON 列会被迫走字符串转换，错误不可控 |
| `actix-web` | 性能相当，但中间件与 extractor 模型更重；团队已习惯 tower 生态 |
| `raft`/外部队列（Redis、NATS） | 单实例部署，后台任务用 tokio task + 数据库租约即可；引入外部组件会新增运维面 |
| `bigdecimal`（金额） | 任意精度堆分配，追的是 >28 位的需求；账单金额不需要，且它的 scale 语义与现有 `setScale(18)` 规则对不齐 |
| `lopdf`（PDF） | 加密 PDF 与文字顺序支持不足，风险高于依赖 pdfium 动态库 |
| 保留 `ledger_snapshots` 余额文档 | 它是「名称键控、每次写入增量维护」的影子账本，同时兼任第二个版本计数器；在线优先后余额改为按需聚合、版本统一到 `ledger_seq`（§5.2 / §5.7） |
| 保留 PG 增量变更流 | 只有离线镜像需要它；删除后同时省掉 1 个触发器与 5 个 PL/pgSQL 函数 |
| gRPC / protobuf | 客户端是 CLI 与 Compose，HTTP+JSON 已够，且新契约需要人可读 |
| `nightly` 特性（如 `impl Trait` in trait 等） | 部署与 CI 都跟 stable，不用 nightly |

## 3. 架构

### 3.1 crate 图

```
ft-contracts   wire DTO + OpenAPI/Schema 导出（只依赖 serde/utoipa）
     ▲
     │
ft-core        领域：decimal/time/text/规范化/身份派生/关系/计划/写集/结论
     ▲
     │
ft-parsers     账单解析：csv/xlsx/xls/pdf + 来源识别 + 行规范化 + 空页证据
     ▲
     │
ft-store       仓储与方言：pool/migrate/page/事务封装，按聚合分包
     ▲
     │
ft-import      导入编排：批次、暂存(r2/memory)、map、match、review、plan、confirm、receipt
     ▲
     │
ft-server      HTTP 装配：config/state/router/middleware/各业务模块/worker/ops
     ▲
     │
ft-cli         在线优先客户端（唯一不依赖 store/import 的消费者）

ft-market      行情与交易所（quote + binance/okx/kraken + polymarket），只被 ft-server 使用
```

依赖方向严格单向：`contracts ← core ← parsers ← store ← import ← server`，`market` 只依赖 `contracts` 与 `core`。`ft-cli` 只依赖 `contracts`（外加 `core` 的只读格式化）；CLI 里不出现 store/import，从编译期杜绝本地计算。

### 3.2 进程与并发

- 进程模型：一个 `ft-server` 进程；`worker` 子命令作为自身子进程按需启动（解析）。
- 线程模型：tokio multi-thread runtime；CPU 型工作（canonical 哈希、写集组装）在 `spawn_blocking` 或 worker 子进程里，绝不阻塞 reactor。
- 连接池：SQLite 默认单写多读（`max_connections` 独立配置，写事务串行化）；PostgreSQL 池默认 16。
- 准入控制：
  - 导入 review/match 重算：`Semaphore(4)`（并发上限，可按部署配置），排队超过 `queue_limit` 直接 `503 import_busy`；
  - 每用户并发批次：内存令牌桶（单实例部署下的既定取舍，见 §7 风险）；
  - 上传：`tower_http::limit::RequestBodyLimitLayer` 按路由设置（导入上传 64 MB，其余 8 MB）。
- 后台任务：tokio task + 数据库/对象存储租约，多实例时不会重复执行；单实例时也不会重复触发。

### 3.3 请求生命周期

```
RequestIdLayer → TraceLayer → TimeoutLayer(按路由)
  → CORS(WebOrigin 白名单) → BodyLimit
  → AuthLayer（Bearer → 会话 → Principal{user, workspace, role}）
  → WorkspaceGuard（query/body 的 workspace_id 必须等于会话活动工作区）
  → Handler（extractor: Db, Config, AppState）
  → FtError → HttpError（status + code + 可选 details）
```

认证与版本证据：`/ledger/version` 返回 `ledger_seq`；分页读取必须带 `ledger_seq`，读不到该版本则 `ledger_version_mismatch`（客户端重读，不本地重算）。

### 3.4 事务与一致性

- 写路径：一次命令一个事务。顺序固定为「事实表 → `workspaces.ledger_seq` 自增 → 收据写入」，任一步失败整体回滚。
- 读路径一致性：分页读用「版本快照」——PostgreSQL 用只读 `REPEATABLE READ` 事务 + `ledger_seq` 校验；SQLite 用单连接事务（写者唯一）。
- 幂等：`cash_mutation_receipts` 唯一键为准，重复提交读回原收据；不写两次。
- 隔离：PostgreSQL 使用默认隔离 + 必要处 `SELECT ... FOR UPDATE`；不使用乐观重试循环，冲突直接以可识别错误返回。
- 金额运算只在领域层发生：SQL 不做金额聚合（现状即如此，保持）。

### 3.5 读路径（在线优先的核心变化）

| 现状 | 目标 |
|---|---|
| `GET /ledger/snapshot` 返回 5.34 MB 全量事实 | 删除 |
| `GET /ledger/pages?section=&cursor=&ledger_seq=`（分页 + 每页大小上限） | 新增为唯一读模型 |
| `GET /ledger/version?changes=1` + `GET /ledger/changes`（增量流） | 删除；`/ledger/version` 只返回 `ledger_seq` |
| 读页兼容包 `READ_PAGE_BUNDLE_*`（多 chunk 拼接给旧客户端） | 删除；只保留单页 + gzip/identity 协商 |
| `CompatibleReadPageProtocol`（旧字段形态适配） | 删除；页面字段由 `ft-contracts` 定义 |

分页协议：游标是不透明 base64(`ledger_seq`,`section`,`last_id`)，服务端校验 `ledger_seq` 与游标一致；越界或版本不符一律 4xx 可识别错误。单页上限按字节（默认 256 KB，最大 1 MB）与条数（默认 500）双限。

### 3.6 错误模型

```rust
struct FtError { status: StatusCode, code: &'static str, details: Option<Value> }
// body: {"error":{"code":"import_batch_expired","details":{"batch_id":"..."}}}
```

- `code` 统一 `snake_case`，按域前缀分组（`auth_*`、`ledger_*`、`import_*`、`mutation_*`、`storage_*`、`worker_*`）。
- 与现状的差异（点号风格如 `storage.schema`、旧字段名）登记在 `design.md` §5.1 偏离清单。
- 不泄露内部细节：解析失败只给 `import_parse_failed` + 文件序号与行号区间；SQL 错误一律 `storage_unavailable` 并记日志。

### 3.7 配置与启动校验

单一 `Config`，全部来自环境变量，启动期一次校验、失败即退出（非零码 + 一行结构化原因）：

| 组 | 键 | 校验 |
|---|---|---|
| 监听 | `FT_BIND`、`FT_PUBLIC_ORIGIN` | 端口范围、origin 为绝对 URL |
| 数据库 | `FT_DATABASE_URL` | 仅 `sqlite:` / `postgresql:` 前缀；不可识别即拒绝 |
| 认证 | `FT_SESSION_TTL_SECONDS`、`FT_ARGON2_*` | 区间校验；argon2 参数越界拒绝 |
| 暂存 | `FT_IMPORT_STAGING_BACKEND`、`FT_IMPORT_STAGING_ALLOW_MEMORY`、`FT_IMPORT_STAGING_TTL_SECONDS`、`FT_IMPORT_STAGING_SWEEP_SECONDS`、`FT_IMPORT_STAGING_SWEEP_PAGE_SIZE`、`FT_R2_*` | 完全沿用 D11 的语义与错误码 |
| 准入 | `FT_IMPORT_CONCURRENCY`、`FT_IMPORT_QUEUE_LIMIT`、`FT_UPLOAD_MAX_BYTES` | 正整数；与解析上限一致 |
| 解析 | `FT_PARSE_TIMEOUT_MS`、`FT_IMPORT_MAX_ROWS`、`FT_PDFIUM_LIBRARY_PATH` | 上限必须小于或等于收敛值；pdfium 路径不存在即拒绝启动 |
| 观测 | `FT_LOG_FORMAT`、`FT_SENTRY_DSN`（可选） | — |

启动自检（`/readyz` 的同一套）：数据库连通 + schema 版本匹配 + 暂存后端可用 + pdfium 可加载。schema 版本不匹配（含历史 Kotlin 库）→ 拒绝启动并要求空库初始化（D7）。

### 3.8 可观测

- 请求日志：method、path 模板、status、耗时、请求 id、用户/工作区 id；不含载荷、不含令牌。
- 领域计数：导入批次各阶段耗时与行数、写集字节数、收据结果计数、弃用入口调用量（D12）。
- 运行期读数：`GET /api/v1/diagnostics/deprecated-usage` 返回旧写集入口按天的调用计数（仅管理员），供判断下线时机。
- 健康：`/healthz`（进程存活）、`/readyz`（依赖自检）。
- 错误上报：可选 Sentry（DSN 未配置时静默关闭）。

### 3.9 解析隔离 worker

```
ft-server worker --kind pdf|xls    ← 主进程 spawn，stdin/stdout 长度前缀 JSON
```

- 输入和输出帧以四字节大端长度开头。请求 JSON 传 kind、size、max_rows 及可选 password，紧接 size 字节原文。响应 JSON 传解析文档及每行来源字段、卡号和位置，失败时只返回白名单错误码。输入元数据最多 16 KiB，输出最多 64 MiB。
- 隔离：子进程设置 `RLIMIT_AS`（Linux 1 GiB，macOS 在初始映射外最多增加 1 GiB）、CPU 超时、stdout 上限；超时直接 kill 并返回 `worker_timeout`。
- 为什么不用线程：PDF/XLS 解析库有崩溃史，进程崩溃不能带走主进程；同时便于把 pdfium 动态库限制在 worker 里加载。
- 不用外部二进制（如 `pdftotext`）：部署少一层依赖，且要支持带密码 PDF。

### 3.10 后台任务

| 任务 | 周期 | 语义 |
|---|---|---|
| 暂存清理 | `FT_IMPORT_STAGING_SWEEP_SECONDS`（默认 30） | 按前缀分页扫描过期对象，单次 `PAGE_SIZE` 条 |
| 确认任务推进 | 事件驱动 + 1s 轮询兜底 | 领取 `cash_import_confirmations` 的租约，执行 confirm，写回状态 |
| 行情刷新 | 按 `FT_QUOTE_REFRESH_SECONDS` | 只刷新被引用标的 |
| 会话过期清理 | 每小时 | 删除过期 `user_sessions` / `workspace_invitations` |

## 4. 模块设计

### 4.1 `ft-contracts`

```
lib.rs
  money.rs      WireMoney（文本形式，读写都走 ft_core::Money 解析）
  time.rs       WireTimestamp（UTC 微秒字符串 / ISO）
  page.rs       PageCursor、PageRequest、Page<T>、Section 枚举
  error.rs      WireError { code, message?, details? }
  auth.rs       Register/Login/Session/Workspace/Member/Invitation DTO
  ledger.rs     Version、Page、各 section 行 DTO
  cash.rs       记录、明细、草稿、分类 DTO
  mutation.rs   Plan、PlanItem、Receipt、ReceiptRow/Relation DTO
  import.rs     Batch、File、SourceGroup、Map/Review 请求与响应、Preview 行、Confirm、Receipt DTO
  investment.rs / funding.rs / portfolio.rs / assistant.rs
  openapi.rs    utoipa 汇总（单一 OpenAPI 文档 + JSON Schema 导出）
```

约束：DTO 只做 serde 与校验，不含业务规则；`money`/`time` 的文本解析委托 `ft-core`，避免两套口径。

### 4.2 `ft-core`（领域，无 IO）

```
money.rs      Money（包装 rust_decimal::Decimal：解析校验、比较、规范化文本、负零与尾零规则）
time.rs       UTC 微秒、Asia/Shanghai 本地日期、python 时间戳/浮点文本兼容
text.rs       casefold / NFC / GB18030 字符表（由脚本从现有 Kotlin 源码生成）
normalize.rs  行规范化（金额、日期、备注、对手方字段）
identity.rs   provider-v1 / binding / occurrence / virtual id 派生
relation.rs   关系判定（转账、退款、报销、融资）与证据
plan.rs       计划构造与校验（引用、币种、账户资格、修订）
writeset.rs   写集组装与校验
conclusion.rs 结论规范文本 + SHA-256（键序稳定）
rules.rs      CASH_RULES_VERSION 与规则常量
```

`ft-core` 是全仓唯一允许实现「决定财务结果」逻辑的地方（D3）；Kotlin 侧同名实现冻结，只作为 oracle。

### 4.3 `ft-parsers`

```
detect.rs     来源识别（文件特征 + 表头探针）
csv.rs        alipay/wechat CSV
xlsx.rs       wechat xlsx（calamine）
xls.rs        ccb xls（calamine + encoding_rs）
pdf.rs        ccb/icbc PDF（pdfium-render，密码重试）
worker.rs     worker 子进程协议（长度前缀 JSON）
evidence.rs   空页/覆盖证据、解析警告
```

每个解析器输出统一的 `ParsedDocument { source_type, account_groups, rows, empty_pages, warnings }`，不产出写集（写集属于 `ft-import`）。

### 4.4 `ft-store`

```
pool.rs       Db 枚举（Sqlite/Pg）、连接池、方言标记
dialect.rs    绑定函数：金额、时间、JSON、ID 分配、upsert 语法
migrate.rs    权威 DDL 执行 + ft_schema_version 校验
tx.rs         事务封装（读写两种模式）、租约
workspace.rs / auth.rs / accounts.rs / categories.rs
cash.rs       事实层读写（transactions/components/entries/members/bindings）
relation.rs   关系与候选
issue.rs      问题与候选
receipt.rs    收据与结果分页
import.rs     statement mappings、空页证据、确认状态机
investment.rs / funding.rs / sync.rs
page.rs       SQL 层分页（keyset by id，section 到表/列的映射）
```

分页在每个 section 一个实现：`page::accounts(ctx, after_id, limit)` 等。禁止在 handler 里写 SQL。

### 4.5 `ft-import`

```
batch.rs      批次生命周期（创建/读取/关闭）、版本号裁决
staging.rs    暂存抽象（memory / r2），键位与 CAS 沿用 D11
map.rs        账户映射（含 statement_account_mappings 持久化）
match.rs      关系/退款/报销匹配
review.rs     核对：结论计数、写集组装、结论哈希（captures 与 display 分离）
plan.rs       计划冻结与 plan_changed 裁决
confirm.rs    单事务应用 + 收据（幂等键）
receipt.rs    收据读取与按页重放
deprecation.rs 旧写集入口的用量计数（D12）
```

`review` 的输出**只包含**：结论摘要（计数 + 哈希）、按页可读的核对项、写集字节。不再生成「整份显示块」——现状它占核对耗时 15.6%。

### 4.6 `ft-server`

```
main.rs       子命令分派（serve / worker / migrate）
config.rs     环境解析与启动校验
state.rs      AppState{db, config, staging, semaphore, clock}
http/mod.rs   Router 装配与路由登记表
http/middleware.rs  request-id / trace / timeout / auth / workspace guard
modules/auth.rs / workspace.rs / ledger.rs / cash.rs / mutation.rs / import.rs
        / investment.rs / funding.rs / portfolio.rs / assistant.rs / sync.rs / ops.rs
worker.rs     worker 子进程管理（spawn/超时/kill/协议编解码）
telemetry.rs  日志与计数
```

未实现入口统一由 `ops::not_migrated` 返回 `501 not_migrated` 并登记在 `/api/v1/diagnostics/routes`，禁止静默 404。

### 4.7 `ft-cli`

```
main.rs       clap：auth / workspace / account / cash / import / ledger / diagnostics
client.rs     reqwest 客户端（超时、重试边界、错误解码）
render.rs     表格/JSON 双输出（--json 稳定）
cache.rs      只读缓存（可选，可整体删除）
state.rs      凭据与当前工作区（本地文件，0600）
```

`ft import` 子命令只做四件事：上传、提交选择集、读取分页、提交确认。没有任何解析或匹配代码路径（编译期由 crate 依赖保证）。

### 4.8 `ft-market`

```
quote.rs      行情获取与缓存（现 QuoteHttp/SecurityQuoteProvider）
exchange/binance.rs / okx.rs / kraken.rs   最小 REST 客户端（替换 ccxt）
polymarket.rs 现有 Polymarket 接口
```

### 4.9 测试布局

- 单元测试随模块；`ft-core` 用字符表与边界向量覆盖（python 兼容语义）。
- 集成测试按后端两套：`FT_TEST_SQLITE=1` 开内存库；`FT_TEST_PG_URL` 指向 CI 的 PG 容器。没有该变量时跳过而不是失败。
- 语料重放：`tests/corpus/` 放 20–30 条关键路径的请求/响应，跑语义不变量（D10）。
- 性能门禁：复用 `compose/client-operations/perf` 的预算表，把 CLI 场景指向 Rust 二进制（`design.md` §7 重标定）。

## 5. 数据层设计

### 5.1 权威 DDL 与初始化

- 新增 `compose/rust/schema/sqlite.sql` 与 `compose/rust/schema/postgresql.sql` 作为唯一权威；现有 4 个 Kotlin 时期 SQL 文件随 Kotlin 后端一起删除，不做双向同步。
- `ft_schema_version`（单行）记录结构版本与生成时间；`migrate` 幂等执行，重复运行不报错。
- 启动时若发现库中有表但缺少匹配的 `ft_schema_version` → 拒绝启动（`storage_schema_mismatch`），提示空库初始化。历史 Kotlin 库因此直接拒绝（D7）。

### 5.2 表清单：32 → 26

| 表 | 判定 | 依据 |
|---|---|---|
| `workspaces` | 保留 | `ledger_seq` 是读一致性与写提交的锚点 |
| `users` / `user_sessions` / `workspace_memberships` / `workspace_invitations` | 保留 | 认证与工作区隔离；`password_hash` 换新 argon2 参数（D8） |
| `accounts` / `account_aliases` | 保留 | |
| `cash_categories` / `cash_category_states` | 保留 | `revision` 作为目录版本，页面校验用 |
| `cash_transactions` / `cash_transaction_components` / `cash_entries` / `cash_entry_members` | 保留 | 财务事实层，语义不变 |
| `cash_source_bindings` / `cash_source_empty_pages` | 保留 | 来源证据；空页证据改由服务端解析产出（内容不变） |
| `cash_transaction_issues` / `cash_issue_candidates` | 保留 | 未决问题与其候选；候选由服务端匹配产出 |
| `transaction_relations` / `cash_relation_candidates` | 保留 | `expected_row_revision` 保留：它是候选失效标记（行被编辑后候选置 stale），不是客户端竞态字段 |
| `cash_investment_funding_relations` | 保留 | 现金—投资融资关系 |
| `statement_account_mappings` | 保留 | 云端导入必须记住用户确认过的账户映射 |
| `sync_cursors` | 保留 | 交易所增量游标 |
| `investment_events` | 保留 | |
| `cash_mutation_receipts` | **改造** | 见 §5.3 |
| `cash_mutation_results` | 保留 | 幂等重放的分页结果 |
| `cash_import_confirmations` | 保留 | 异步确认状态机（服务端链路继续用） |
| `alembic_version` | **删除** | D7：不再维护迁移序号 |
| `ledger_snapshots` | **删除** | 它不是缓存而是影子账本：`payload` 是「账户名 → 类型 → 币种 → 余额」文档，每次现金写入都由 `CashSnapshotRepository` 增量改写，`version` 还被投资读取当成第二个版本号；账户在用判断也依赖这份名称桶。在线优先后余额按需聚合、版本统一到 `workspaces.ledger_seq`、在用判断直接查引用（替代路径见 §5.7） |
| `cash_relation_migration_audit` | **删除** | 一次性关系迁移的审计台账，无读点 |
| `ledger_change_heads` / `ledger_change_versions` / `ledger_change_keys` | **删除** | 增量变更流只服务离线镜像；连同 1 个触发器与 5 个 PL/pgSQL 函数一起删除，顺带减少每次写入的触发器开销 |

结果：26 张表；PostgreSQL 不再有 SQLite 缺失的功能面（变更流是 PG 独有，删除后两端结构对齐）。

### 5.3 字段级变化

| 表.列 | 变化 | 理由 |
|---|---|---|
| `cash_mutation_receipts.session_digest`、`.edit_context_digest` | 删除，替换为 `context_kind`（`import_batch` \| `edit`）+ `context_digest` | 两个互斥上下文来自客户端两种计划键；云端导入只剩批次上下文，双列 + 两个部分唯一索引可以合成一个 |
| `cash_mutation_receipts`（索引） | `uq_cash_mutation_receipt_session`、`uq_cash_mutation_receipt_edit_context` → 单个 `uq_cash_mutation_receipt_context (workspace_id, user_id, context_kind, context_digest) WHERE context_digest IS NOT NULL` | 同上 |
| `cash_transactions.source_payload` | 保留，语义改为「服务端规范化后的来源行」 | 客户端原始行不再存在；证据仍需可审计，但只存一份规范形态 |
| `cash_source_empty_pages.document_key` | 保留，语义改为服务端文档摘要 | 客户端生成的文件摘要在在线优先后不存在 |
| `cash_transaction_issues.pending_source_payload` / `pending_fields` | 保留 | 记录待用户处理的行级问题，服务端产出 |
| `cash_mutation_receipts.plan_id` | 保留（可空） | 手动编辑仍走 TTL 计划；导入批次用 `context_digest` |
| `workspaces.ledger_seq` | 保留（非空、单调） | 每次提交自增，读页版本锚点 |
| `cash_import_confirmations.payload` | 保留，内容改为批次句柄（token，不含写集） | 服务端链路里确认所需的输入是批次引用而非客户端算好的写集 |

新增列只有一个：`context_kind`。不新增表——批次与解析结果按 D11 存在暂存层（R2/memory），不在数据库落行；批次列表靠对象前缀分页与内存配额维持（单实例部署的既定取舍，见 §7）。

### 5.4 索引调整

- 删除 `ledger_change_*` 的 3 个主键 + 外键级联与触发器，PostgreSQL 每次写入不再触发 `ledger_changes_barrier`。
- 分页读需要 keyset 索引：`cash_transactions (workspace_id, id)`、`cash_entries (workspace_id, id)`、`cash_transaction_components (workspace_id, cash_transaction_id, ordinal)` 等；现有索引已覆盖大部分，补齐 entries 与 components 的 keyset 缺项。
- `cash_import_confirmations (state, lease_until_ms, accepted_at_ms)` 保留：确认任务领取依赖它。

### 5.5 读模型对表

| 页面 | 主要表 | 备注 |
|---|---|---|
| 账户页 | `accounts`, `account_aliases` | keyset by id |
| 流水页 | `cash_transactions` + `cash_transaction_components`（按事务聚合） | 每行带 `row_revision` 供编辑冲突 |
| 分录页 | `cash_entries` + `cash_entry_members` | 与流水页分开分页，避免一次拉全 |
| 关系页 | `transaction_relations`, `cash_relation_candidates` | |
| 问题页 | `cash_transaction_issues`, `cash_issue_candidates` | |
| 分类页 | `cash_categories`, `cash_category_states.revision` | 目录 revision 作为页版本 |
| 账户余额 | `cash_transactions` + `cash_transaction_components` 按 `(account_id, currency, state='posted')` 聚合 | 索引覆盖 `(workspace_id, account_id, state)`；单次只算被请求的账户，不再维护整份文档 |
| 助手上下文 | 聚合查询（计数 + 期间汇总），**不读整份快照** | 现状助手上下文依赖 5.34 MB 事实包，改为服务端聚合 |

### 5.7 在线优先后删掉的三处影子状态

| 影子状态 | 现状作用 | 删除后由谁承担 |
|---|---|---|
| `ledger_snapshots.payload` 余额文档 | 每次现金写入增量维护的「名称键控多币种余额」；导入预览用它算期初余额；账户删除用它判断「账户仍在使用」 | 余额 → 聚合查询；预览期初余额 → 批次上下文内基于批次行 + 账户集合计算（落暂存，不落库）；在用判断 → 查 `cash_transactions` / `cash_entries` / `cash_transaction_components` 的引用 |
| `ledger_snapshots.version` | 投资读取拿它当版本号（与 `workspaces.ledger_seq` 并存的第二套版本） | 统一用 `workspaces.ledger_seq`；一次提交只推进一个版本 |
| `ledger_change_*` 增量流 | 给离线镜像算 `base_ledger_seq → ledger_seq` 的差量 | 在线优先不存在离线镜像；客户端按页重读 |

### 5.6 存储约定

- 金额：`Money`（`rust_decimal::Decimal`）写 SQLite 为定长十进制文本（无指数、保留负零符号位），写 PostgreSQL 为 `numeric`（绑定文本 + `::numeric`），读回一律 `::text` 再解析，避免驱动做定点化。数据库列类型保持 `numeric(38,18)` / `VARCHAR(96)` 不变，精度上限由应用层按 28 位收口。SQL 不做金额聚合。
- 时间：统一 UTC 微秒；SQLite 存 ISO 文本（`YYYY-MM-DDTHH:MM:SS.ffffff`），PostgreSQL 用 `timestamptz`。本地日期换算只在领域层（`Asia/Shanghai`）。
- JSON：PostgreSQL 用 `json`（不用 `jsonb`，避免键序重排影响证据比对），SQLite 存紧凑文本。
- ID：事实表整数自增（SQLite 走事务内 `MAX(id)+1` 的等价实现或 `INTEGER PRIMARY KEY` 语义；PostgreSQL 用 `GENERATED BY DEFAULT AS IDENTITY`）；收据、批次、会话用 UUID/随机串。

## 6. 与 Kotlin 实现的偏离汇总

结构性偏离（此外的字段级差异统一登记在 `design.md` §5.1）：

| 偏离 | 内容 |
|---|---|
| 读模型 | 删除 `/ledger/snapshot` 与 `/ledger/changes`，新增 `/ledger/pages`；不再下发整份事实包 |
| 读页协议 | 删除多 chunk bundle 模式与旧字段适配层；单页 + gzip |
| 错误码 | 统一 `snake_case`，去掉点号风格的混合形态 |
| 导入 | `POST /cash-import/write-set` 弃用（D12），解析/匹配入口改为批次链路 |
| 认证 | 不校验旧 PHC 串（D8）；会话令牌与摘要格式不变（SHA-256） |
| 旧接口 | `LegacyCashflowService` / `LegacyTransactionQueryService` / `LegacyCashRecordSearchService` 所服务的 `/queries/*`、`/cashflow/*`、旧 `/cash-records` 形态在窗口内保留能力，但与旧写集入口同批删除，不保留双实现 |
| 投影 | `PUT /cash-projections/*` 在窗口内保留，随 Compose 迁移一并评估（其能力已被分页读覆盖） |

## 7. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| PDF 文本抽取与 PDFBox 不一致（换行、文字顺序、连字） | 账单解析结果差异，直接错账 | 用 PDFBox 对同一批 fixture 产出期望文本，作为 pdfium 的对齐门禁；差异按行比对并逐条判定；不可接受时改为「pdfium 取字符框 + 自研行重建」 |
| `calamine` 对 ccb `.xls`（GBK、合并单元格、多表头）的行为差异 | 行数/金额错位 | 用现有 19 文件 fixture 做行级快照对比；GB18030 先转码再解析 |
| 金额文本 round-trip（`stripTrailingZeros`、负零） | 写集哈希变化 | 用 `Money` 在 `Decimal` 上复刻现有 `fixedCashDecimal`/`storedCashDecimal` 规则，配边界向量（`-0`、`1E+3`、28 位上限、超限拒绝）；`Decimal` 是否保留负零由单测钉住 |
| 双后端行为分叉（`numeric` 文本、JSON 键序、ID 分配） | 同一请求两端结果不同 | 差异只允许出现在 `ft-store::dialect`；双后端矩阵作为必跑门禁 |
| 余额从「增量文档」改为「按需聚合」后与旧值漂移 | 余额显示错误，直接影响账 | 语料重放时逐 (账户 × 币种) 比对旧实现的余额文档快照；对 `state`、`cash_granularity`、退款/报销关系等口径逐条列出并配测试 |
| 单实例内存配额在扩容时失效 | 配额绕过 | 明确限制为单实例部署；多实例化时改为数据库租约计数（记录为已知边界） |
| 删除增量流后离线镜像能力消失 | 客户端必须在线 | 这是在线优先的既定结果；CLI 只保留可丢弃只读缓存 |
| 交易所客户端（替换 ccxt）行为差异 | 组合同步数据不全 | 每个交易所的最小 REST 客户端先覆盖「余额 + 成交分页」，其余能力显式返回不支持 |
| pdfium 动态库分发 | 部署复杂 | 随二进制放在同目录并在启动自检校验；`FT_PDFIUM_LIBRARY_PATH` 可覆盖 |

## 8. 落地顺序

不估时，按可验证的出口推进：

| 阶段 | 内容 | 出口 |
|---|---|---|
| G0 | 工作区搭建、`ft_schema_version`、26 表权威 DDL、迁移幂等 | 空库初始化双后端通过；历史库被拒绝 |
| G1 | `ft-contracts` + `ft-core`（金额/时间/文本/规范化/身份/关系/计划/写集/结论） | 语料重放的写集与结论哈希与 oracle 一致 |
| G2 | `ft-store` 读路径（分页 + 版本）+ `ft-server` 认证/工作区/账本页 | CLI 能注册、登录、读页 |
| G3 | 写路径（命令、计划、收据、幂等）+ 手动现金/分类/转账 | 双后端矩阵通过；幂等重放通过 |
| G4 | `ft-parsers` + worker + `ft-import`（批次→map→match→review→plan→confirm→receipt） | 3 文件 1,000 行与 19 文件 14,424 行两档端到端通过 |
| G5 | `ft-cli` 全命令面 + 弃用入口与用量计数 | CLI 走完导入全流程；旧入口可用且计数可读 |
| G6 | `ft-market`（行情/交易所）+ 投资/融资/组合/助手 | 现有能力面全部有归属，未实现项登记 |
| G7 | 性能门禁重标定、部署产物、旧代码删除 | 预算表按 Rust 重跑通过；Kotlin 后端与 CLI 删除 |
