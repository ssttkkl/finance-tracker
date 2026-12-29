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
