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
curl -fsS -X POST "$B/cash-relations/1/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"adopt"}' >/dev/null
curl -fsS -X POST "$B/cash-relations/2/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"reject"}' >/dev/null
curl -sS -X POST "$B/cash-relations/1/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"maybe"}' | expect_error relation_decision_invalid
curl -sS -X POST "$B/cash-relations/999/decision" -H "authorization: Bearer $T" -H 'content-type: application/json' -d '{"decision":"adopt"}' | expect_error relation_not_found

expect_rows "select kind,state,primary_role,secondary_role,applied_amount from transaction_relations order by id" \
    $'refund_offset|confirmed|expense|refund|28\ntransfer_pair|ignored|outgoing|incoming|500'
expect_rows "select relation_id,candidate_transaction_id,validity from cash_relation_candidates order by id" \
    $'1|1|stale\n1|2|stale\n2|3|stale\n2|4|stale'
expect_rows "select record_type from cash_transactions order by id" $'consumption\nrefund\ntransfer_out\ntransfer_in'
