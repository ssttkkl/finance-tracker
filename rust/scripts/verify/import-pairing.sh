#!/bin/bash
source "$(dirname "$0")/smoke.sh"
"$CLI" auth register --email pairing$PORT@example.com --password password-123456 >/dev/null
"$CLI" workspace create --name First >/dev/null
"$CLI" account create --name 零钱 >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")
W=$("${database[@]}" 'select id from workspaces')
preference() {
    curl -fsS -H "authorization: Bearer $T" -H 'content-type: application/json' "$B/auth/import-pairing?workspace_id=$W" "$@"
}
test "$(preference)" = '{"enabled":true,"revision":1}'
preview() {
    printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R%s,M%s,\n2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,退款成功,S%s,M%s,\n' "$1" "$1" "$1" "$1" > "$D/refund.csv"
    "$CLI" import preview "$D/refund.csv" --account-id 1 | python3 -c '
import json, sys
plan = json.load(sys.stdin)
if sys.argv[1] == "1":
    assert plan["items"][0]["relations"][0]["action"] == "accept"
else:
    assert len(plan["items"]) == 2 and not any(row.get("relations") for row in plan["items"])
print(plan["batch_id"])' "$1"
}
plan=$(preview 1)
test "$(preference -X PUT -d '{"enabled":false,"revision":1}')" = '{"enabled":false,"revision":2}'
"$CLI" import confirm "$plan" >/dev/null
expect_rows 'select count(*) from transaction_relations' 1
plan=$(preview 2)
test "$(preference -X PUT -d '{"enabled":true,"revision":2}')" = '{"enabled":true,"revision":3}'
"$CLI" import confirm "$plan" >/dev/null
expect_rows 'select count(*) from transaction_relations' 1
expect_rows 'select count(*) from cash_transactions' 4

# 关闭后仍能在详情搜索并手动关联本批流水。
test "$(preference -X PUT -d '{"enabled":false,"revision":3}')" = '{"enabled":false,"revision":4}'
curl -fsS "$B/cash-records/3/association-targets?kind=refund_offset" \
    -H "authorization: Bearer $T" -H "x-ft-workspace-id: $W" |
    python3 -c 'import json,sys;assert "4" in [item["transaction_id"] for item in json.load(sys.stdin)["items"]]'
cat >"$D/manual.json" <<'JSON'
{"intent":"maintain_relations","transaction_id":"3","expected_revision":1,"patch":{},
 "relation_additions":[{"target_transaction_id":"4","expected_target_revision":1,
 "anchor_component_id":"3","target_component_id":"4","kind":"refund_offset"}]}
JSON
"$CLI" cash edit --input "$D/manual.json" --json >"$D/plan.json"
python3 - "$CLI" "$D/plan.json" <<'PY'
import json, subprocess, sys
plan = json.load(open(sys.argv[2]))
assert plan["can_commit"]
subprocess.check_call([sys.argv[1], "cash", "commit", plan["plan_id"], "--review", str(plan["plan_revision"]), "--json"])
PY
expect_rows "select count(*) from transaction_relations where state='confirmed'" 2

# 同一工作区的其他成员、同一用户的另一工作区均有独立默认值。
guest="guest$PORT@example.com"
guest_token=$(curl -fsS "$B/auth/register" -H 'content-type: application/json' \
    -d "{\"email\":\"$guest\",\"password\":\"password-123456\"}" | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')
curl -fsS "$B/auth/workspaces/$W/members" -H "authorization: Bearer $T" -H 'content-type: application/json' \
    -d "{\"email\":\"$guest\",\"role\":\"viewer\"}" >/dev/null
curl -fsS -X POST "$B/auth/workspaces/$W/select" -H "authorization: Bearer $guest_token" >/dev/null
test "$(T=$guest_token preference)" = '{"enabled":true,"revision":1}'
test "$(T=$guest_token preference -X PUT -d '{"enabled":false,"revision":1}')" = '{"enabled":false,"revision":2}'
test "$(preference)" = '{"enabled":false,"revision":4}'
test "$(preference -X PUT -d '{"enabled":false,"revision":4}')" = '{"enabled":false,"revision":4}'
for body in '{"enabled":true,"revision":1}' '{"enabled":true}' '{"enabled":"false","revision":4}'; do
    code=$(curl -sS -o /dev/null -w '%{http_code}' -X PUT "$B/auth/import-pairing?workspace_id=$W" \
        -H "authorization: Bearer $T" -H 'content-type: application/json' -d "$body")
    if [[ "$body" == *'"revision":1'* ]]; then test "$code" = 409; else test "$code" = 400; fi
done
test "$(preference)" = '{"enabled":false,"revision":4}'
"$CLI" workspace create --name Second >/dev/null
test "$(curl -s -o /dev/null -w '%{http_code}' "$B/auth/import-pairing?workspace_id=$W" -H "authorization: Bearer $T")" = 403
W=$("${database[@]}" "select id from workspaces where name='Second'")
test "$(preference)" = '{"enabled":true,"revision":1}'
