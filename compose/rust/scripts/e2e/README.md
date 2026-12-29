# ft-cli 端到端测试

`cli-e2e.sh <工作目录> <数据库URL> <端口> [pg]`（`scripts/verify/cli-e2e.sh` 是 `run-all.sh` 入口）

起一个全新库，**只用 `ft-cli`** 打后端（`/healthz` 仅用于等就绪），断言覆盖：

| 面 | 断言 |
|---|---|
| 认证 | 注册、会话、登出后令牌被拒（401） |
| 工作区 | 创建、列表、切换。同令牌的旧状态未选择工作区或选中不同工作区时，创建账户被拒绝 |
| 账户 | 创建 3 个、列表 |
| 手工现金命令 | 创建并拿收据、结果未知时用原操作键查收据，收据与命令不符时返回原操作 ID |
| 导入（真实格式） | 支付宝 GB18030 CSV 75 行、微信 XLSX 102 行、建行 BIFF8 XLS 11 行，跨文件重复导入应 0 新增 |
| 多文件和多账户 | `prepare` 后复用准备 ID，逐组选择账户，缺映射整批停止，验证组合支付的草稿、分摊金额和账户。跨文件重复和已存在流水不计入预计保存笔数 |
| 导入结果恢复 | 确认中断或返回无效收据时只查一次，收据必须属于原批次。无法确认时返回批次及操作键，首次确认、同键重试和查回后的收据逐字段相同，不重复入账 |
| 导入分步命令 | `preview` 先选账户、不入账，`review` 翻页，`confirm` 按 ID 确认和重放，`status` 查批次，`processing` 分页看重复和冲突，`preview --batch-id` 改选账户并使原预览失效 |
| 账本读路径 | `version` + 8 个分区可翻页、未知分区 400 `ledger_section_unknown` |
| 投资 | `import` / `events` / `portfolio` / `refresh` |
| 转账 | `cash transfer` 按账户和币种转账，移除的 `sync run` 命令无法调用 |
| 助手 | 仅提供 `ft assistant policy`，未配置时返回 503 `assistant_unavailable` |

`--report <file>` 落一份机器可读结果（断言明细），供 CI 归档与新旧对照。

# 与改造前 CLI 的结果对照

`run-legacy-parity.sh` 在 **HEAD（改造前）** 的 worktree 上构建 Kotlin/JS CLI 与旧后端，
让旧 CLI 导入同一批脱敏账单，再与当前 Rust CLI 逐条比对
`(UTC 时间, 金额, 交易对方, 备注)`。产物：`report.json`。

前置：docker（旧后端要 PostgreSQL）、JDK 21、node ≥ 26；旧栈首次构建会拉 gradle 依赖。

```bash
# 全流程（默认 ref=HEAD，worktree=/tmp/ft-legacy，旧后端 18400，旧库 15498）
scripts/e2e/legacy-parity/run-legacy-parity.sh

# 只重跑对照（旧栈已就绪时）
python3 scripts/e2e/legacy-parity/compare.py \
    --fixtures scripts/gate/fixtures-real --workdir /tmp/ft-parity-new \
    --docker-container ft-legacy-pg --report scripts/e2e/legacy-parity/report.json
```

**必须用干净旧库**：旧 CLI 对同一批账单重复导入时会抛 `system_error (IllegalStateException)`
（`build_write_set` 阶段），这是旧实现的重放限制，与本轮改造无关。脚本每次重建容器，
如果手工重跑请先 `docker rm -f ft-legacy-pg`。

## 记录在案的结果（report.json）

| 项 | 值 |
|---|---|
| 旧 CLI 落库 | 188 行（支付宝 75 / 微信 102 / 建行 11） |
| 新 CLI 落库 | 188 行，同上 |
| `(UTC 时间, 金额)` 差异 | **0 条** |
| 完全一致的行 | 177 行 |
| 只在文本字段上不同的行 | 11 行（全部是建行 XLS） |

建行的差异是取值口径不同，两侧都没有错：

| 字段 | 旧 CLI | 新 CLI |
|---|---|---|
| `counterparty` | `交易地点/附言` 去掉开头的渠道前缀（`支付宝-`、`财付通-` 等） | `对方账号与户名` 整列（含账号段） |
| `note` | `交易地点/附言` 原文 | `摘要` |

`references/ccb-debit-xls-format.md` 只说「支付源和交易对手会结合交易地点、摘要及对方信息推导」，
没有把列位固定成规则，所以这属于旧实现的启发式，不是契约。当前选择**保留新口径**
（信息更全、可判定），并由 `compare.py` 默认容忍这一处差异，`--strict` 可要求逐字一致：

```bash
python3 scripts/e2e/legacy-parity/compare.py ... --strict   # 有文本差异就返回 1
```
