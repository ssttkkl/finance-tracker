#!/bin/bash
source "$(dirname "$0")/smoke.sh"

"$CLI" auth register --email fin$PORT@example.com --password password-123456 >/dev/null
"$CLI" workspace create --name FIN >/dev/null
"$CLI" account create --name 证券 >/dev/null
T=$(python3 -c 'import json,sys;print(json.load(sys.stdin)["token"])' < "$FT_CLI_STATE")

printf '{"account_id":1,"amount":"-1000","currency":"CNY","occurred_at":"2023-07-01T02:00:00Z","record_type":"investment_out"}' > "$D/c1.json"
curl -fsS -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-1' -H 'content-type: application/json' --data-binary @"$D/c1.json" >/dev/null
printf '{"account_id":1,"record_type":"funding","record_subtype":"external","occurred_at":"2023-07-01T02:00:00Z","currency":"CNY","to_ticker":"600519","to_amount":"1000"}' > "$D/i1.json"
send POST /investment-events "$D/i1.json" -f >/dev/null

printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"cash_to_investment","rule_id":"manual","expected_revision":1}' > "$D/f1.json"
send POST /investment-funding-relations "$D/f1.json" -f >/dev/null
printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"cash_to_investment","expected_revision":9}' > "$D/f2.json"
send POST /investment-funding-relations "$D/f2.json" | expect_error funding_revision_mismatch
printf '{"cash_transaction_component_id":1,"investment_event_id":1,"direction":"sideways"}' > "$D/f3.json"
send POST /investment-funding-relations "$D/f3.json" | expect_error funding_direction_invalid
curl -fsS $B/investment-funding-relations -H "authorization: Bearer $T" >/dev/null
printf '{"decision":"accept","expected_revision":1}' > "$D/f4.json"
send POST /investment-funding-relations/1/decision "$D/f4.json" -f >/dev/null
printf '{"decision":"reject","expected_revision":9}' > "$D/f5.json"
send POST /investment-funding-relations/1/decision "$D/f5.json" | expect_error funding_revision_mismatch

printf '{"account_id":1,"amount":"1000","currency":"CNY","occurred_at":"2023-07-05T02:00:00Z","record_type":"investment_in"}' > "$D/c2.json"
curl -fsS -X POST $B/cash-records -H "authorization: Bearer $T" -H 'idempotency-key: fin-2' -H 'content-type: application/json' --data-binary @"$D/c2.json" >/dev/null
curl -fsS "$B/portfolio/summary?from=2023-01-01T00:00:00Z&to=2023-12-31T00:00:00Z" -H "authorization: Bearer $T" >/dev/null
"$CLI" cash add --account 1 --amount=-0.10 --currency CNY --type consumption --occurred-at 2023-08-01T02:00:00Z >/dev/null
"$CLI" cash add --account 1 --amount=-0.20 --currency CNY --type consumption --occurred-at 2023-08-02T02:00:00Z >/dev/null
curl -fsS "$B/portfolio/summary?from=2023-01-01T00:00:00Z&to=2023-12-31T00:00:00Z" -H "authorization: Bearer $T" | python3 -c 'import json,sys;d=json.load(sys.stdin);sys.exit([b["total"] for b in d["buckets"] if b["record_type"]=="consumption" and b["month"]=="2023-08"] != ["-0.3"])'
curl -sS $B/ledger-assistant/inference -H "authorization: Bearer $T" | expect_error assistant_unavailable
curl -sS -X POST $B/ledger-assistant/inference -H "authorization: Bearer $T" -d '{}' -H 'content-type: application/json' | expect_error assistant_unavailable

expect_rows "select direction,status,rule_id from cash_investment_funding_relations order by id" 'cash_to_investment|accepted|manual'
