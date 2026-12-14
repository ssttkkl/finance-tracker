# 写集语义门禁

`write-set-gate.sh [small|large|all]`

- `small`：3 文件 / 1,000 行；`large`：19 文件 / 14,424 行（`gen-fixtures.py`，seed 20231209，确定性）。
- 每一规模跑两次独立导入，比较事实摘要（`facts_digest.py`，sha256 over 规范化行）验证确定性。
- 设置 `FT_GATE_PG_URL` 时再跑一次 PostgreSQL，比较两端事实摘要验证双端等价。
- `FACTS_DUMP=<path>` 导出明细行，用于逐字段 diff。

时间列按方言归一到 UTC ISO（`YYYY-MM-DDTHH:MM:SSZ`），金额走规范化文本，收据 `request_digest` 含随机 batch_id 故不参与摘要（只计 `receipt_count`）。

# 差分模糊

`fuzz-gate.sh <工作目录> <数据库URL> <端口> [fixture 数]`

`gen-fuzz.py` 按 seed 生成随机 fixture（微信/支付宝真实表头、csv/xlsx、日期与金额变体、收/支符号、含逗号引号换行的备注、有无分类列），同时给出独立 Python oracle 的期望行；`fuzz.py` 把 fixture 送进服务端（建批次 → 上传 → `mapping`），按行逐字段比对 `occurred_at`/`amount`/`counterparty`/`category`/`identity`，差异定位到行号与字段。

原始 `/tmp/ft-fuzz-sqlite`、`/tmp/ft-fuzz-pg` 是最近一次运行的工作目录；fixture 由 seed 重放，不入库。

## 已登记偏离：Kotlin 侧字节 oracle 不可重放

写集门禁原设计以 Kotlin 侧产出的写集字节作为 oracle 逐字节比对。当前分支上该 oracle 不可用，原因：

1. 在线优先改造后，写集只由服务端产出（`write_set` 集合 + `cash-import/batches/{id}/confirm`），Kotlin CLI 侧的写集组装代码已随 `POST /cash-import/write-set` 一起进入弃用窗口，不再产生可比对的字节。
2. 即使保留该路径，Kotlin 侧需要 Gradle + Kotlin/JS + Node 全链构建，且其输出含客户端生成的 `batch_id`/`plan_id`，字段随会话变化，无法作为稳定 oracle。

因此双端等价改用「同一批 fixture 由 Rust 服务端在 SQLite 与 PostgreSQL 上各落一遍库，比较规范化事实摘要」的方式取证；Kotlin 侧的语义由 `scripts/corpus/` 的语料重放（对照设计文档的字段集合与错误分类）覆盖。这一偏离已写进 `openspec/changes/rust-server-migration/tasks.md` 第 6 阶段。

# 真实切片门禁（脱敏真实账单）

`real-slice-gate.sh <工作目录> <数据库URL> <端口>`（`scripts/verify/real-slice.sh` 是 run-all 入口，
已接进 `run-all.sh`；PG 模式同样跑一遍即为双端矩阵）

语料是 `fixtures-real/`：**脱敏后的真实账单切片**，由 `python3 make-fixtures-real.py` 生成。

- 脱敏口径：只处理身份相关字段（账户、卡号、邮箱、订单号、对方假名）；`交易对方`、`备注`、
  `金额`、`日期` 保持原值，所以关系配对（同一对方 + 等额 + 反向 + 时间窗）按真实语义触发。
- 身份一致性：真实切片里同一笔交易在不同文件被打成不同假名（同一 `交易单号` 在 wechat-01 是
  `测试对象000120`、在 02/03 是 `测试对象000175`），生成器按订单号对齐并写出 `aliases.json`；
  对照真实数据时按这份表折算。
- oracle 由 `make-fixtures-real.py` 用 Decimal 独立算出，不经过 Rust 实现。

覆盖面（每条都对应一次真实踩坑）：

| 坑 | 语料 |
|---|---|
| 支付宝 CSV 是 GB18030、首部 6 行说明、末尾空列 | `alipay-01..03.csv`（75 / 39 / 36 行，02+03 与 01 重叠） |
| 建行 XLS 是 BIFF8，日期 `20260501`，金额为两位小数文本 | `ccb-debit-01.xls`（11 行） |
| 微信 XLSX 三份互相覆盖、含「无秒」时间 | `wechat-01..03.xlsx`（102 / 67 / 51 行，去重后 102） |
| 备注取来源说明列（微信「商品」、支付宝「商品说明」），不回退「备注」 | 全部 |
| 账单本地墙钟（Asia/Shanghai）转 UTC | 全部 |
| PDF 尚未移植 | `icbc-debit-01.pdf`（断言返回登记错误码） |

驱动只用 `ft-cli`（注册 → 工作区 → 账户 → 导入 → 分页读回），断言 24 条：每来源行数等于去重后
oracle、事实集合（UTC 时间 + 规范化金额 + 对方 + 备注）双侧相等、备注非空行数一致、`occurred_at`
不残留本地墙钟、关系端点满足同对方/等额/反向、关系种类在登记集合内、oracle 里的配对全部命中。

# 全量账单门禁（本机全量真实账单的脱敏版）

`full-bills-gate.sh <工作目录> <数据库URL> <端口>`（`scripts/verify/full-bills.sh` 是 run-all 入口，
已接进 `run-all.sh`；PG 模式跑一遍即双端矩阵）

语料 `fixtures-full/` 由 `python3 make-fixtures-full.py [输出目录] [真实账单目录]` 从本机
`~/.ft/bills/账单流水` 生成，包含**全部 14 份表格账单**：微信 6 份 xlsx、支付宝 6 份 csv、建行 2 份 xls。

| 来源 | 文件 | 原始行 | 去重后 |
|---|---|---|---|
| 微信 | 6 份 xlsx（2023-06 ~ 2026-09，后三份与前三份重叠） | 3,974 | 3,549 |
| 支付宝 | 6 份 csv（同上，GB18030 + 6 行说明 + 末尾空列；关闭/未付款流水按设计丢弃 46 行） | 3,813 | 3,396 |
| 建行 | 2 份 xls（BIFF8，两张卡，日期 `20260501`，金额两位小数文本） | 953 | 952 |
| 合计 | 14 份 | 8,740 | 7,897 |

脱敏口径：订单号/商户单号 → `fixture-order-*`，账号/卡号 → `9900…`（同长度），邮箱 → `user*@example.invalid`，
抬头里的账户主体名 → `账户主体`，建行「对方账号与户名」的户名 → `测试对象NNNNNN`（同一原名恒等）。
`交易对方`、`商品说明/摘要`、`金额`、`交易时间` 保持原值，所以关系配对仍按真实语义触发；
交易对方里的电话、邮箱、长数字会被抹成 fixture 值（商户名里常带手机号）。

生成器同时写 `expected.json`：每份文件的 `rows`/`inserted`、按来源的去重行数、关系配对期望
（`relation_pairs`，按服务端匹配语义逐步模拟：同对方、等额、反向、负号侧向后/正号侧向前、
≤3 天转账类 → `transfer_pair`，否则 ≤30 天 → `refund_offset`）。

断言 36 条：每份文件的解析行数与新增行数（跨文件重叠去重）、按来源去重行数、总行数 7,930、
同一份文件重放 `inserted = 0`、关系条数 159 与 oracle 完全相等、每条关系端点满足同对方/等额/反向、
`ledger_seq` 已推进。SQLite 与 PostgreSQL 18 结果完全一致。

**PDF 覆盖**：这份语料是表格账单；PDF 抽取由 `scripts/gate/real-slice` 之外的本机真实账单验证（5 份工行 PDF：信用卡 3 / 借记 2，含 AES-128 与 RC4 打开密码），实现见 `crates/ft-import/src/pdf_source.rs`。

## 与旧系统（Kotlin）的行数对照

旧库 `~/.ft/finance-tracker.sqlite3` 的绑定行数是 `wechat 3540 / alipay 3394 / icbc_debit 1254`
（合计 8,188）。本次全量导入落 `7930`，差异全部可解释：

- **去重键曾用内容摘要，已修**：身份原本是 `sha256(来源, 时间, 金额, 对方, 备注)`。全量数据里
  9 笔微信交易的 `交易对方` 在两次导出之间从 `Zelophre` 改成 `美团 林智帆 (Zelophre)`，
  内容摘要不同 → 同一笔被导入两次（微信 3,558 行）。现在有订单号时按订单号派生身份
  （`ft-import/src/identity.rs`），行数回落到按订单号去重后的 3,549，与旧系统同一口径。
- **差 9 / 48 行属旧系统丢行**：旧库比「按订单号去重」还少 9（微信）、48（支付宝），是旧实现
  自身的丢弃（关闭/退款类流水），新实现宁可多留也不静默丢；这批行在语义核对里没有对应关系影响。
- 建行 2 份 xls（939 行）旧库从未导入（旧库只有 `icbc_debit` 这一种卡来源）。

# 真实 vs 脱敏 对照

`python3 real-vs-desensitized.py <工作目录> [轮数] [seed]`

每轮随机抽 2–4 份账单（强制含同来源至少两份，形成覆盖/去重场景），真实侧与脱敏侧各起一个全新库、
按**不同随机顺序**导入，导出事实行后按 `aliases.json` 折算对方假名再比对。两侧事实集合必须完全一致；
行数差异只允许由「真实切片假名不一致」造成（已在脱敏版修复，故脱敏侧行数 ≤ 真实侧）。
