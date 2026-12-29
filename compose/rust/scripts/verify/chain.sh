#!/bin/bash
# 端到端冒烟链：注册 → 建工作区 → 记一笔 → 重放 → 收据 → 导入 → 确认 → 读回。
#
#   chain.sh <工作目录> <数据库URL> <端口> [pg]
source "$(dirname "$0")/smoke.sh"

"$CLI" auth register --email "chain$PORT@example.com" --password password-123456 >/dev/null
"$CLI" workspace create --name CHAIN >/dev/null
"$CLI" account create --name 零钱 >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")

W=$(python3 -c 'import json,os;print(json.load(open(os.environ["FT_CLI_STATE"]))["active_workspace_id"])')
record() {
  curl -fsS "$B/cash-records/commands" -H "authorization: Bearer $T" -H "x-ft-workspace-id: $W" \
    -H 'x-ft-account-ids: 1' -H 'idempotency-key: chain-1' -H 'content-type: application/json' \
    -d '{"account_name":"零钱","amount":"-12.30","currency":"CNY","occurred_at":"2023-06-12T08:00:00Z","record_type":"consumption"}'
}
first=$(record)
replay=$(record)
[[ "$first" == "$replay" ]]
RID=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["receipt_id"])' <<< "$first")
curl -fsS "$B/cash-mutations/receipts/$RID" -H "authorization: Bearer $T" >/dev/null

printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,W1,M1,\n2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,W2,M2,\n' > "$D/w.csv"
"$CLI" import run "$D/w.csv" --account-id 1 | python3 -c 'import json,sys;d=json.load(sys.stdin);print(d["confirm"])'
"$CLI" ledger version | tr -d '\n '
"$CLI" ledger pages --section cash_transactions --limit 2 | python3 -c 'import json,sys;d=json.load(sys.stdin);print(len(d["items"]),"items, next=",d["next"])'
"$CLI" ledger pages --section transaction_relations --limit 5 | python3 -c 'import json,sys;d=json.load(sys.stdin);print([(i["kind"],i["state"]) for i in d["items"]])'

expect_rows "select count(*) from cash_transactions" 3
expect_rows "select kind,state from transaction_relations" 'refund_offset|draft'
