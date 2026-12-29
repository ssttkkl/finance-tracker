#!/bin/bash
source "$(dirname "$0")/smoke.sh"

"$CLI" auth register --email rel$PORT@example.com --password password-123456 >/dev/null
"$CLI" workspace create --name REL >/dev/null
"$CLI" account create --name 零钱 >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")

# 退款配对：同一对方、同额、一出一进（走导入链路）
printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R1,M1,\n2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,R2,M2,\n' > "$D/refund.csv"
"$CLI" import run "$D/refund.csv" --account-id 1 | python3 -c 'import json,sys;print(json.load(sys.stdin)["confirm"])'
curl -fsS "$B/ledger/pages?section=transaction_relations&limit=5" -H "authorization: Bearer $T" >/dev/null

# 转账配对：同额一出一进、对方相同、间隔 1 天、类型是转账
for row in '2023-07-01 10:00:00,转账,银行,转账,支出,500.00,零钱,已支付,T1,M3,' \
           '2023-07-02 10:00:00,转账,银行,转账,收入,500.00,零钱,已收款,T2,M4,'; do
  { head -2 "$D/refund.csv"; echo "$row"; } > "$D/transfer.csv"
  "$CLI" import run "$D/transfer.csv" --account-id 1 >/dev/null
done
for action in adopt reject; do
  curl -sS -X POST "$B/cash-relations/1/decision" -H "authorization: Bearer $T" \
    -H 'content-type: application/json' -d "{\"decision\":\"$action\"}" | expect_error not_migrated
done
expect_rows "select state from transaction_relations order by id" $'draft\ndraft'

python3 - "$CLI" "$D" <<'PY'
import json
from pathlib import Path
import subprocess
import sys

cli, folder = sys.argv[1:]
source = Path(folder) / "relation.json"


def cash(*args):
    return json.loads(subprocess.check_output([cli, "cash", *args, "--json"]))


for row, action in [("1", "accept"), ("3", "ignore")]:
    command = dict(intent="maintain_relations", transaction_id=row, expected_revision=1, patch={})
    source.write_text(json.dumps(command))
    inspection = cash("edit", "--input", str(source))
    assert not inspection["can_commit"]
    item, = inspection["items"]
    item_id = item["preview_item_id"]
    detail = cash("plan", inspection["plan_id"], "--item", item_id)
    assert detail["preview_item_id"] == item_id
    suggestion, = detail["relation_choices"]
    assert action in suggestion["allowed_actions"]
    for flags, code in [
        (["--item", "999"], "plan_item_not_found"),
        (["--item", item_id, "--workspace", "other"], "workspace_conflict"),
    ]:
        failed = subprocess.run([cli, "cash", "plan", inspection["plan_id"], *flags, "--json"],
                                capture_output=True, text=True)
        assert failed.returncode and json.loads(failed.stdout)["error"]["code"] == code
    assert cash("plan", inspection["plan_id"]) == inspection
    command["relation_choices"] = [dict(suggestion_id=suggestion["suggestion_id"], action=action)]
    source.write_text(json.dumps(command))
    plan = cash("edit", "--input", str(source))
    assert plan["can_commit"]
    cash("commit", plan["plan_id"], "--review", str(plan["plan_revision"]))
    closed = subprocess.run([cli, "cash", "plan", plan["plan_id"], "--item", item_id, "--json"],
                            capture_output=True, text=True)
    assert closed.returncode and json.loads(closed.stdout)["error"]["code"] == "plan_changed"
PY

expect_rows "select kind,state,primary_role,secondary_role,applied_amount from transaction_relations order by id" \
    $'refund_offset|confirmed|expense|refund|28\ntransfer_pair|ignored|outgoing|incoming|500'
expect_rows "select relation_id,candidate_transaction_id,validity from cash_relation_candidates order by id" \
    $'1|1|stale\n1|2|stale\n2|3|stale\n2|4|stale'
expect_rows "select record_type from cash_transactions order by id" $'consumption\nrefund\ntransfer_out\ntransfer_in'

# 交换来源行顺序和先入账的一侧，按业务行标识比较同分时的建议。
python3 - "$CLI" "$D" <<'PY'
import json
from pathlib import Path
import subprocess
import sys

cli, folder = sys.argv[1:]
root = Path(folder)
header = (root / "refund.csv").read_text().splitlines()[:2]
debits, credits = [], []
for kind, amount, outgoing, incoming in [
    ("转账", 111, 1, 2), ("转账", 112, 2, 1),
    ("商户消费", 113, 2, 1), ("商户消费", 114, 1, 2),
]:
    for i in range(outgoing):
        debits.append(f"2026-11-01 08:00:00,{kind},同名,付款,支出,{amount},零钱,已支付,D{amount}{i},DM{amount}{i},")
    back = "转账" if kind == "转账" else "退款"
    for i in range(incoming):
        credits.append(f"2026-11-02 09:00:00,{back},同名,收款,收入,{amount},零钱,已收款,C{amount}{i},CM{amount}{i},")

debits += [
    "2026-11-01 08:00:00,商户消费,同店,早,支出,116,零钱,已支付,early,early-order,",
    "2026-11-02 08:00:00,商户消费,同店,晚,支出,116,零钱,已支付,recent,recent-order,",
]
credits.append("2026-11-02 08:01:00,退款,同店,退,收入,116,零钱,退款成功,returned,returned-order,")

for day, label in [(1, "早"), (2, "晚")]:
    debits.append(f"2026-11-0{day} 09:00:00,商户消费,两笔退款,{label},支出,117,零钱,已支付,shop{day},OD{day},")
    credits.append(f"2026-11-0{day+2} 10:00:00,退款,两笔退款,{label},收入,117,零钱,退款成功,return{day},OR{day},")

for name, batches in [
    ("正序", [debits + credits]),
    ("逆序", [credits[::-1] + debits[::-1]]),
    ("先付", [debits[::-1], credits]),
    ("先收", [credits[::-1], debits]),
]:
    subprocess.check_output([cli, "workspace", "create", "--name", name])
    account = json.loads(subprocess.check_output([cli, "account", "create", "--name", "零钱"]))
    for rows in batches:
        path = root / "ties.csv"
        path.write_text("\n".join(header + rows) + "\n")
        subprocess.check_output([cli, "import", "run", str(path), "--account-id", str(account["id"])])
    # 两端都是两笔，交换每一侧的行序。商户相同也只能建议。
    platform = root / "platform.csv"
    bank = root / "bank.csv"
    purchases = [f"2026-11-04 08:00:00,商户消费,茶馆,茶,支出,115,建设银行储蓄卡(5678),已支付,P{i},PM{i},"
                 for i in (1, 2)]
    transactions = [f"{i},消费,人民币,钞,20261104,-115,{500-i*115},消费,茶馆,B{i}" for i in (1, 2)]
    if batches[0][0] in credits:
        purchases.reverse()
    if len(batches) == 2:
        transactions.reverse()
    platform.write_text("\n".join(header + purchases) + "\n")
    bank.write_text("卡号：6222020012345678\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名,交易流水号\n"
                    + "\n".join(transactions) + "\n")
    card = json.loads(subprocess.check_output([cli, "account", "create", "--name", "建设银行储蓄卡(5678)"]))
    for path in (platform, bank):
        subprocess.check_output([cli, "import", "run", str(path), "--account-id", str(card["id"])])
PY
expect_rows "SELECT r.kind,count(DISTINCT w.id),count(*)
    FROM transaction_relations r JOIN workspaces w ON w.id=r.workspace_id
    JOIN cash_transactions a ON a.workspace_id=w.id AND a.id=r.primary_transaction_id
    JOIN cash_transactions b ON b.workspace_id=w.id AND b.id=r.secondary_transaction_id
    WHERE w.name IN ('正序','逆序','先付','先收') AND r.active AND r.state='draft'
    GROUP BY r.kind, a.record_id, b.record_id ORDER BY r.kind" $'payment_mirror|4|4\npayment_mirror|4|4\nrefund_offset|4|4\nrefund_offset|4|4\nrefund_offset|4|4\nrefund_offset|4|4\nrefund_offset|4|4\ntransfer_pair|4|4\ntransfer_pair|4|4'
expect_rows "SELECT count(*) FROM transaction_relations r
    JOIN cash_transactions a ON a.workspace_id=r.workspace_id AND a.id=r.primary_transaction_id
    WHERE a.counterparty='同店' AND a.note='晚' AND r.state='draft' AND r.active" "4"
expect_rows "SELECT count(*) FROM transaction_relations r
    JOIN cash_transactions a ON a.workspace_id=r.workspace_id AND a.id=r.primary_transaction_id
    JOIN cash_transactions b ON b.workspace_id=r.workspace_id AND b.id=r.secondary_transaction_id
    WHERE a.counterparty='两笔退款' AND a.note=b.note AND r.state='draft' AND r.active" "8"
