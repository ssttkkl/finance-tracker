#!/bin/bash
source "$(dirname "$0")/smoke.sh"

printf '微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,W1,M1,\n2023-06-13 09:00:00,转账,张三,转账,收入,100.00,零钱,已收钱,W2,M2,备注\n' > "$D/w.csv"
"$CLI" auth register --email cat$PORT@example.com --password password-123456 >/dev/null
"$CLI" workspace create --name CAT >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")

"$CLI" account create --name 微信零钱 --currency CNY

printf '{"expected_revision":0,"name":"餐饮","sort_order":1}' > "$D/c1.json"
C1=$(send POST /cash-categories "$D/c1.json" -f)
echo "category create: $C1"
CID=$(echo "$C1" | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')

# 即使数组顺序刚好与内部字段一致，也不能改变目录。
reject_category_input() {
    local status
    printf '%s' "$3" > "$D/invalid-category.json"
    status=$(send "$1" "$2" "$D/invalid-category.json" -w '%{http_code}' -o "$D/rejection.json")
    if [[ "$status" != 400 ]]; then
        echo "分类写入应返回 400，实际返回 $status" >&2
        return 1
    fi
    expect_error payload_invalid < "$D/rejection.json"
}
original=$("$CLI" category list --json)
version=$("$CLI" ledger version --json)
reject_category_input POST /cash-categories '[1,"另一分类",null,"",2]'
reject_category_input PATCH "/cash-categories/$CID" '[1,"改名",null,"",2]'
reject_category_input POST "/cash-categories/$CID/reorder" '[1,null,null,2]'
reject_category_input POST /cash-categories '{"expected_revision":1,"name":"甲","name":"乙"}'
reject_category_input PATCH "/cash-categories/$CID" '{"expected_revision":0,"expected_revision":1,"name":"已改"}'
reject_category_input POST "/cash-categories/$CID/reorder" '{"expected_revision":1,"sort_order":1,"sort_order":2}'
after=$("$CLI" category list --json)
latest=$("$CLI" ledger version --json)
[[ "$original" == "$after" && "$version" == "$latest" ]] || {
    echo "无效请求改变了分类目录或账本版本" >&2
    exit 1
}

python3 -c "import json,sys;print(json.dumps({'expected_revision':1,'name':'外卖','parent_id':sys.argv[1]}))" "$CID" > "$D/c2.json"
send POST /cash-categories "$D/c2.json" -f >/dev/null

printf '{"expected_revision":2,"name":"吃喝"}' > "$D/c3.json"
send PATCH /cash-categories/$CID "$D/c3.json" -f >/dev/null

CHILD=$(curl -fsS "$B/ledger/pages?section=cash_categories&limit=10" -H "authorization: Bearer $T" | python3 -c 'import json,sys;items=json.load(sys.stdin)["items"];print([i["id"] for i in items if i["depth"]==2][0])')
printf '{"expected_revision":3,"name":"外卖改","sort_order":5}' > "$D/c4.json"
send PATCH /cash-categories/$CHILD "$D/c4.json" -f >/dev/null
printf '{"expected_revision":4}' > "$D/c5.json"
send PATCH /cash-categories/$CHILD "$D/c5.json" | expect_error category_patch_empty
printf '{"expected_revision":4,"parent_id":null}' > "$D/c6.json"
send POST /cash-categories "$D/c6.json" | expect_error category.invalid_name

"$CLI" import run "$D/w.csv" --account-id 1 | python3 -c 'import json,sys;print("confirm:",json.load(sys.stdin)["confirm"])'

expect_rows "select name,depth from cash_categories order by depth,name" $'吃喝|1\n外卖改|2'
expect_rows "select count(*) from statement_account_mappings where account_id <> 1" 0
python3 scripts/verify/category-cli.py "$FT_SERVER_URL"
