#!/bin/bash
source "$(dirname "$0")/smoke.sh"

"$CLI" auth register --email inv$PORT@example.com --password password-123456 >/dev/null
"$CLI" workspace create --name INV >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")

"$CLI" account create --name 证券 >/dev/null

printf '{"account_id":1,"record_type":"trade","record_subtype":"security","occurred_at":"2023-06-12T02:00:00Z","currency":"CNY","from_ticker":"CNY","from_amount":"1000","to_ticker":"600519","to_amount":"1","commission":"5","commission_asset":"CNY","payload":{"venue":"test"}}' > "$D/i1.json"
send POST /investment-events "$D/i1.json" -f >/dev/null
printf '{"account_id":1,"record_type":"dividend","occurred_at":"2023-06-13T02:00:00Z"}' > "$D/i2.json"
send POST /investment-events "$D/i2.json" | expect_error investment_record_type_invalid
printf '{"note":"修正备注"}' > "$D/i3.json"
send PATCH /investment-events/1 "$D/i3.json" -f >/dev/null
send PATCH /investment-events/999 "$D/i3.json" | expect_error investment_event_not_found

printf '{"account_id":1,"source_type":"wechat","cursor_value":"cursor-1"}' > "$D/c1.json"
send PUT /sync-cursors "$D/c1.json" -f >/dev/null
printf '{"account_id":1,"source_type":"wechat","cursor_value":"cursor-2"}' > "$D/c2.json"
send PUT /sync-cursors "$D/c2.json" -f >/dev/null
curl -fsS "$B/sync-cursors?account_id=1" -H "authorization: Bearer $T" >/dev/null
printf '{"account_id":1,"source_type":"","cursor_value":""}' > "$D/c3.json"
send PUT /sync-cursors "$D/c3.json" | expect_error sync_cursor_invalid

expect_rows "select record_type,record_subtype,note,from_amount from investment_events order by id" 'trade|security|修正备注|1000'
expect_rows "select account_id,source_type,cursor_value from sync_cursors order by id" '1|wechat|cursor-2'
