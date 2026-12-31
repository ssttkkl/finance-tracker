---
name: finance-tracker
description: 使用 Finance Tracker 的 ft CLI 操作个人账本、运维后端业务和测试已接入的后端流程。适用于查看账户余额、汇总收支、记账和转账、管理工作区与分类，以及准备、核对、确认或恢复现金账单导入。
---

# 使用 ft 操作账本

## 连接服务与选择工作区

先运行 `ft --version`。若尚未安装，在仓库根目录构建 Rust CLI，将可执行文件安装为 `ft`。以下示例假定 `~/.local/bin` 已加入 PATH。

```sh
(cd rust && cargo build --locked --release -p ft-cli)
mkdir -p "$HOME/.local/bin"
install -m 755 rust/target/release/ft-cli "$HOME/.local/bin/ft"
ft --help
```

将 `FT_SERVER_URL` 设为服务地址，也可以逐次传 `--server URL`。远端使用 HTTPS，本机环回地址可用 HTTP。先执行 `ft auth status --json`。需要登录时，从用户指定的凭据文件通过标准输入提供密码，避免使用可能留在命令历史中的 `--password`。

```sh
ft auth login --email "$EMAIL" --password-stdin --json < "$PASSWORD_FILE"
ft workspace list --json
ft workspace use "$WORKSPACE_ID" --json
ft workspace member list --workspace "$WORKSPACE_ID" --json
```

从返回值选择工作区和账户 ID。支持 `--workspace` 的命令应传入预期工作区 ID。登录令牌和当前工作区以明文保存到 `~/.config/ft/cli.json`，Unix 下写入权限为 0600。自动化脚本通过 `FT_CLI_STATE` 指定仓库外独立的状态文件，不共享文件或输出令牌。

工作区写入返回 `result_unknown` 时，先运行 `ft workspace list --json` 刷新会话，确认当前工作区。成员变动再用 `ft workspace member list --workspace "$WORKSPACE_ID" --json` 查看。创建邀请的令牌无法补查。不要自动重发。遇到 `state_read_failed` 时保留文件，检查状态路径和权限，避免把凭据输出到日志。

## 后端运维与业务测试

优先通过实际 CLI 复现业务问题。以下命令在独立 SQLite 库中验证真实请求，使用合成数据，端口须空闲。

```sh
cd rust
cargo build --locked
work=$(mktemp -d)
scripts/verify/cli-e2e.sh "$work/qa" "sqlite://$work/cli.db?mode=rwc" 29871
```

验证 PostgreSQL 时，准备专用空库，库名以 `_test` 结尾。显式设置 `FT_TEST_POSTGRES_URL`，执行 `scripts/verify/cli-e2e.sh "$work/pg" "$FT_TEST_POSTGRES_URL" 29871 pg`。服务启动、部署、迁移及 CLI 未覆盖的流程使用对应的运维入口。

## 查账与记账

脚本使用 `--json`，同时检查退出码。下例查询上海时区的 11 月收支并列出最近的记录。

```sh
ft cash summary --workspace "$WORKSPACE_ID" --timezone Asia/Shanghai \
  --date-from 2026-11-01 --date-to 2026-11-30 --json
ft cash list --workspace "$WORKSPACE_ID" --limit 20 --json
```

从 `page.items[]` 取 `projection_id`，用 `ft cash show "$PROJECTION_ID" --json` 查看组成流水、关联、退款时间线和资金调拨依据。

续页使用原筛选条件和返回的 `page.next_cursor`，传 `--cursor "$CURSOR"`。按位置翻页时可用 `--start-index 20 --ledger-seq "$SEQ"` 读取同一版本。版本过期时重新读取第一页。列表和月度汇总都在线查询，按币种读取汇总。

用户要求保存一笔收入时，用已选账户 ID、原币种、十进制金额文本和带时区的发生时间。例如收到一笔 35 元报销款：

```sh
ft cash add --workspace "$WORKSPACE_ID" --account "$ACCOUNT_ID" \
  --amount 35.00 --currency CNY --type income --subtype not_applicable \
  --occurred-at '2026-11-12T04:00:00Z' --note '报销' --json
```

用 `ft account list --json` 选择账户，用 `ft account show ID --json` 查看[分币种余额](../../compose/README.md#账本-cli)。已确认同笔支付的分项只计一次，已入账的账户间转账按实际方向计入。记账前确认账户已支持所需币种。`ft account create` 默认使用 CNY，多币种可重复传 `--currency`。需要追加时用 `ft account add-currency ID --currency CODE`，保留已有币种。创建普通账户和补币种如果返回 `result_unknown`，CLI 已按原键查询一次。保留 `error.operation_id`，重新读取账户及币种，不要自动重发。

用 `ft cash record ID --json` 查看单笔流水，ID 取自 `receipt.retained_transaction_id`。未收到明确结果时，命令在当前进程查一次原收据。若仍返回 `result_unknown`，保留 `error.operation_id`，先看账本，不要重新发起记账。

| 用户任务 | CLI 入口 |
|---|---|
| 账户间转账 | `ft cash transfer`。指定转出和转入账户、两端币种、日期和 UTC 时间。跨币种时必须提供实际到账金额 `--to-amount`，同币种禁止传入该参数 |
| 编辑收支和处理关联 | 用 `ft cash candidates ID --json` 查看可关联流水。`ft cash edit --input FILE --json` 预览，`ft cash plan PLAN --json` 查看。用 `ft cash plan PLAN --item ID --json` 读单项详情。ID 取自 `items[].preview_item_id`，已有建议从 `relation_choices` 选择后重新预览。用户确认后用 `ft cash commit PLAN --review N --json` 提交原版本。 |
| 分类或删除收支 | 分类用 `ft cash categorize ID... --ledger-seq SEQ (--category ID 或 --clear) --json`，ID 为 `cash-entry:` 加 `ledger pages --section cash_entries` 返回的收支 ID。用 `ft cash delete ID... --ledger-seq SEQ --json` 查看删除影响，用户确认后加 `--confirm`。结果未知时先刷新列表 |
| 查看或调整分类 | `ft category --help`。删除前用 `ft category impact ID --json` 查看引用影响，确认时传 `--revision`、`--category-revision`、`--usage` 和 `--confirm`。影响查询失败时停止。写入返回 `result_unknown` 时刷新目录，按需重查收支，不自动重发 |
| 创建账户、管理工作区成员或邀请 | `ft account --help`、`ft workspace --help`。财务账户用账户 ID，成员操作用用户 ID |

## 导入现金账单

先准备文件，按 `sources` 中每组的 `ref`、名称、笔数和建议账户选择目标账户。使用本次返回的 `preparation_id`，把示例映射替换成实际选择。只有一个来源时可直接执行 `ft import preview "$FILE" --account-id "$ACCOUNT_ID"`。

```sh
ft import prepare "$FILE1" "$FILE2"
ft import preview --preparation-id "$PREPARATION_ID" --map s1=12 --map s2=34
```

脚本使用 `ft --json import preview "$FILE"` 时，失败后从唯一的 JSON 结果读取 `error.code`，按可用的 `error.next_action` 处理。没有映射的可辨认流水在预览中显示为草稿。查看 `issue`，`import_account_required` 表示该组未选账户，`funding_unrecognized` 表示没有可靠的来源账户。需要补选时用预览 ID 和 `--map` 重新预览。不要用一个账户覆盖多组。

预览不入账。从 `batch_id` 取预览 ID，检查 `account_id` 或 `mappings`。预计保存的流水共 `total` 笔，明细 `items` 包含待分摊草稿和已有流水的更新，排除重复及跳过项。带 `transaction_id` 的更新行用 `changes` 列出变化，确认后计入 `updated`，不增加 `inserted`。对方账号和付款方式等敏感列只返回 `{"changed":true}`。旧户名像账号且没有独立户名依据时也只标明变化。需要核对具体值时打开有权限的账单详情。按需选择以下操作。

- 用 `ft import review "$BATCH_ID" --limit 50 --after 0` 翻看预计流水。预览和翻页都按每行的 `amount` 字符串和 `currency` 币种代码读金额。每行的 `relations` 列出关联建议，没有建议时为空数组。按 `suggestion_id` 去重。同一消费可有多笔部分退款建议，默认分别入账。接受其中几笔后，这几条建议的 `projection.amount` 都表示抵扣后的同一笔净额，不能重复相加。原订单唯一且通过校验的全额退款或微信原路退回默认显示 `action=accept`，确认导入后抵扣。银行和支付平台分别记录同一笔消费且通过同卡、唯一性和商户或凭证校验时，默认接受同笔支付关联，保留两条流水，只算一次支出。同一笔消费有两种独立建议时分别核对，建议本身不改变统计。若同笔支付建议包含 `relations[].merged_refund`，用 `relation_id`、`expense_transaction_id`、`refund_transaction_id` 和 `amount`、`currency` 核对已有全额抵扣。确认合并后仍只抵扣一次。

- 两边的退款全部接受且逐笔通过同笔支付校验后，每笔退款只减一次。只靠工行信用卡渠道前缀核对退款时，消费和退款要在导入后整组确认，不单独接受任何一条跨渠道合并。消费和多笔退款一起跨渠道合并时，`relations[].payment_mirrors` 前两项分别列出消费和当前退款的两对流水。双方早已确认抵扣、随本次合并的其他退款在组内首项一起列出。按引用去重。若消费本来就是同笔支付，`payment_mirrors` 只列本次新增的那对退款。两端都接受才合并。若消费及退款能逐笔唯一对应且没有拒绝项，未决定的抵扣和同笔支付留到详情整组处理。分批导入时，`--decide` 只处理本批预览中的建议。即使本批全部接受，前一批仍待确认的独立建议也要到详情处理。拒绝或解除整组不撤销已单独接受的抵扣。每对先列平台再列银行，本批新增流水用 `row_ref`，已入账流水用 `transaction_id`。`action=defer` 的建议在导入后仍待确认。
- 用 `ft import processing "$BATCH_ID" --limit 50 --after 0` 查看来源行的处理结果。`duplicate` 表示账本已有，`batch_duplicate` 表示批内重复，`skipped` 表示冲突跳过，原因见 `issue`。两个命令独立分页，`next` 非空时用它作为下一页的 `--after`。
- 如果 `relations[].review_together=true`，用 `members` 核对同笔消费或同笔退款两端。本批新增流水用 `row_ref`，已入账的流水用 `transaction_id`。这类合并显示为 `action=defer`，只能在导入后整组处理。批量决定前排除这些标识，否则返回 `plan_input_invalid`，原预览仍可用。
- 需要处理独立关联建议时，用 `ft import preview --batch-id "$BATCH_ID" --decide "$SUGGESTION_ID=accept"` 查看预计合并结果。`defer` 保留待确认建议，`ignore` 关闭建议。可重复传 `--decide` 处理不同建议。若 `relations[].conflict_fields` 列出手填值冲突，保留该建议待确认，导入后在流水详情选择公共值。改账户须单独预览。确认时使用最后返回的批次 ID。
- 用 `ft import preview --batch-id "$BATCH_ID" --map s2=56` 返回改选账户，其他组保留原选择。改选成功后检查新预览，改用新 ID。不要把预览 ID 传给 `--preparation-id`。

用户确认内容后执行以下命令，保留本次操作的幂等键。

```sh
ft import confirm "$BATCH_ID" --idempotency-key "$KEY"
```

确认不能改变账户或传入版本。账本变化或预览失效时，重新上传文件并预览。明确要求一步导入时，可执行 `ft import run "$FILE" --account-id "$ACCOUNT_ID"`，该命令会直接入账，包括未映射的草稿。若返回 `import_preview_invalid`，请重新准备并查看预览，不要直接确认响应中的批次。

无交易编号的银行账单中，若无法确认多出的消费是否重复，预览会返回 `state=draft` 和 `issue=source_identity_ambiguous`。确认后这笔草稿不计入收支，可从流水详情单独保留或合并。

## 中断后继续

用 `ft import status "$BATCH_ID"` 查看批次。确认结果未知时，使用原批次 ID 和原操作键重试 `ft import confirm`。即使暂存已过期，已提交的操作仍返回原收据。按顶层 `receipt_id` 和 `batch_id` 识别收据，读取 `inserted`、`updated`、`drafts` 和 `ledger_seq`。首次确认、重试和断线查回的结果相同。不要重新执行 `import run` 创建新批次。缺少原参数时先查证入账结果。
