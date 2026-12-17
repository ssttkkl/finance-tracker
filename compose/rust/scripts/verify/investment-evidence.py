"""在空白测试库验证投资流水详情。调用前按 legacy.sh 启动独立服务。"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
import socket
import sqlite3
import subprocess
import sys
import time
from urllib.parse import urlsplit

import legacy

if not __debug__ or urlsplit(legacy.BASE).hostname != "127.0.0.1":
    raise RuntimeError("需要本地测试服务和 Python 断言")
database = sys.argv[2]
pg = database == "pg"
if pg:
    url = os.environ["FT_TEST_POSTGRES_URL"]
    assert urlsplit(url).path.endswith("_test")
    psql = ["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url]
else:
    connection = sqlite3.connect("file:" + database + "?mode=rw", uri=True)
    connection.execute("PRAGMA foreign_keys=ON")


def sql(statement):
    if pg:
        return subprocess.run(psql, input=statement, text=True, capture_output=True,
                              check=True, timeout=10).stdout.strip()
    connection.executescript(statement)


if pg:
    assert sql("SELECT current_database()").endswith("_test")
    assert sql("SELECT count(*) FROM workspaces") == "0"
else:
    assert connection.execute("SELECT count(*) FROM workspaces").fetchone()[0] == 0
legacy.bootstrap()
if pg:
    assert sql("SELECT id FROM workspaces") == legacy.WORKSPACE
else:
    assert connection.execute("SELECT id FROM workspaces").fetchall() == [(legacy.WORKSPACE,)]
legacy.batch_three()
assert not legacy.FAILURES, legacy.FAILURES
path = "/api/v1/evidence/investment-events/ledger:1"
assert legacy.call("GET", path.replace("ledger:1", "1"))[0] == 404
assert legacy.call("GET", path.replace("ledger:1", "ledger:01"))[0] == 404
sql("""UPDATE cash_investment_funding_relations SET evidence=
    '{"business_day_window":3,"candidate_count":1,"cash_record_type":"investment_out",
      "match_keys":["amount","currency","direction","business_day"],"private_key":"private","other":{"token":"private"}}';""")
status, evidence, _ = legacy.call("GET", path)
assert status == 200 and evidence["event"]["event_id"] == "ledger:1"
assert evidence["data_version"] == 7
relation, = evidence["relations"]
assert relation["kind"] == "cash_investment_funding" and relation["cash_account"]["name"] == "零钱"
assert relation["cash_amount"] == "-1000" and relation["cash_currency"] == "CNY"
assert relation["evidence"] == {"business_day_window": 3, "candidate_count": 1,
                               "cash_record_type": "investment_out", "match_keys": ["amount", "currency", "direction", "business_day"]}
assert "private" not in str(evidence)
sql("""UPDATE cash_investment_funding_relations SET evidence=
    '{"business_day_window":-1,"candidate_count":true,"cash_record_type":{},
      "match_keys":["amount",42],"token":"private"}';""")
assert legacy.call("GET", path)[1]["relations"][0]["evidence"] == {}
number = 12345678901234567890123456789012345678


def check(data, expected, count=1):
    source = json.dumps(data, ensure_ascii=False).replace("'", "''")
    sql(f"UPDATE investment_events SET source_payload='{source}' WHERE id=1;")
    status, body, _ = legacy.call("GET", path)
    assert status == 200 and body["source_snapshot"] == expected
    assert len(body["relations"]) == count and body["relations"] == body["event"]["relations"]
    assert "internal-event-marker" not in str(body)


check({"quantity": number, "description": "字"*160, "password": "private", "nested": {},
       "fees": [number, True, "10.00"], "price": 1.573, "action": {"x": "private"}},
      {"quantity": number, "description": "字"*160, "fees": [str(number), "True", "10.00"]})
check({"amount": "x"*161, "fees": ["x"*321]}, None)
sql("UPDATE cash_investment_funding_relations SET active_slot='inactive' WHERE investment_event_id=1;")
check({"ticker": "AAA"}, {"ticker": "AAA"}, 0)
sql("""UPDATE cash_investment_funding_relations SET active_slot='active' WHERE investment_event_id=1;
       UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id IN (
         SELECT cash_transaction_id FROM cash_transaction_components c JOIN cash_investment_funding_relations r
         ON c.id=r.cash_transaction_component_id AND c.workspace_id=r.workspace_id WHERE r.investment_event_id=1);""")
check({}, None, 0)

# 两类账户在上千个停用账户之间交错，读取各自的完整范围。
sql("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<1005)
       INSERT INTO accounts(workspace_id,name,type,active,metadata_json,created_at,updated_at,currencies)
       SELECT w.id,'view-'||i,CASE WHEN i=1 THEN 'security' WHEN i=1005 THEN 'crypto'
           WHEN i=2 THEN 'lend' ELSE 'loan' END,i=1005,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'["hkd","usd"]'
       FROM workspaces w CROSS JOIN n WHERE w.name='Legacy' ORDER BY i;""")
base = "/api/v1/accounts?view="
status, investments, _ = legacy.call("GET", base+"investment")
assert status == 200
rows = investments["items"]
assert [(a["name"], a["type"], a["active"]) for a in rows] == [
    ("view-1", "security", False), ("view-1005", "crypto", True)
], (len(rows), rows[0]["type"], rows[-1]["type"])
assert all(a.get("currencies") is None and "metadata_json" not in a for a in rows)
assert legacy.call("GET", base+"investment&active=true")[1] == investments
status, cash, _ = legacy.call("GET", base+"cash&workspace_id="+legacy.WORKSPACE)
assert status == 200
assert cash["items"] == legacy.call("GET", "/api/v1/cash-ledger/catalog",
                                     headers={"x-ft-workspace-id": legacy.WORKSPACE})[1]["accounts"]
assert len(cash["items"]) == 1004 and cash["items"][-1]["name"] == "view-1004"
assert cash["items"][1]["currencies"] == ["HKD", "USD"]
assert legacy.call("GET", base+"cash&active=true")[1] == cash
assert all(a["active"] for a in legacy.call("GET", "/api/v1/accounts?active=true")[1]["items"])
assert legacy.call("GET", base+"investment&workspace_id=other")[0] == 403
status, problem, _ = legacy.call("GET", base+"unsupported")
assert status == 400 and legacy.error_code(problem) == "invalid_filter"
print("投资和收支账户分开、停用账户、千条以上与越权通过")


def scalar(query):
    return sql(query) if pg else str(connection.execute(query).fetchone()[0])


def snapshot():
    return tuple(int(scalar(f"SELECT {field} FROM {table}")) for field, table in [
        ("count(*)", "investment_events"), ("ledger_seq", "workspaces WHERE name='Legacy'"),
        ("count(*)", "cash_mutation_receipts")])


direct = "/api/v1/investment-import"
sync = "/api/v1/operations/sync"
event = dict(account_id=rows[-1]["id"], record_type="trade", currency="USD",
             occurred_at="2026-04-15T10:00:00+08:00", from_ticker="USD",
             from_amount="12345678901234567890.123456789012345678", to_ticker="ABC",
             to_amount="1", commission="0.01", commission_asset="USD")


def submit(events, key="investment-batch", route=direct):
    data = {"events": events}
    if route == sync:
        data = {"operations": [dict(data, type="investment_import")]}
    return legacy.json_call("POST", route, data, {"idempotency-key": key})[:2]


before = snapshot()
for endpoint in [direct, sync]:
    assert submit([event, dict(event, account_id=9999999)], route=endpoint)[0] == 404
    assert snapshot() == before, (endpoint, before, snapshot())
for invalid in [[], [event, {"account_id": event["account_id"], "record_type": "trade"}]]:
    assert submit(invalid)[0] == 400 and snapshot() == before
for bad in [dict(from_amount="-1"), dict(to_amount="-2"), dict(to_amount=None),
            dict(from_ticker=" "), dict(to_ticker=""), dict(commission_asset=" "),
            dict(from_amount="NaN"), dict(to_amount=1.25), dict(commission="-1"),
            dict(from_amount="1e-19"), dict(to_amount="1e999999999999999"),
            dict(occurred_at="无效"), dict(record_subtype="external"), dict(note=[])]:
    status, problem = submit([event, dict(event, **bad)])
    assert status == 400 and snapshot() == before, (bad, status, problem)

if pg:
    sql("""CREATE FUNCTION reject_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'injected'; END $$;
           CREATE TRIGGER reject_batch BEFORE INSERT ON cash_mutation_receipts
           FOR EACH ROW WHEN (NEW.idempotency_key='investment-batch') EXECUTE FUNCTION reject_receipt();""")
else:
    sql("""CREATE TRIGGER reject_batch BEFORE INSERT ON cash_mutation_receipts
           WHEN NEW.idempotency_key='investment-batch' BEGIN SELECT RAISE(ABORT,'injected'); END;""")
try:
    status, problem = submit([event])
    assert 500 <= status < 600 and snapshot() == before, (status, problem, snapshot())
finally:
    sql("DROP TRIGGER reject_batch ON cash_mutation_receipts; DROP FUNCTION reject_receipt();" if pg
        else "DROP TRIGGER reject_batch;")

events = [event, dict(event, to_ticker="DEF")]
with ThreadPoolExecutor(max_workers=2) as pool:
    replies = list(pool.map(submit, [events, events]))
assert [s for s, _ in replies] == [200, 200], replies
a, b = [body for _, body in replies]
assert a["receipt_id"] == b["receipt_id"] and a["result_summary"] == b["result_summary"]
assert sorted([a["replayed"], b["replayed"]]) == [False, True]
summary = a["result_summary"]
assert summary["inserted"] == 2 and summary["ledger_seq"] == before[1]+1
first, second = summary["event_ids"]
assert scalar(f"""SELECT from_ticker||':'||from_amount||':'||to_ticker||':'||to_amount||':'||
                  commission||':'||commission_asset FROM investment_events WHERE id={first}""") == (
    "USD:12345678901234567890.123456789012345678:ABC:1:0.01:USD")
assert scalar(f"SELECT to_ticker FROM investment_events WHERE id={second}") == "DEF"
source = json.dumps({"action": "BUY", "quantity": 17, "fee": False, "fees": [1, True, "ordinary"],
                     "token": "SYNTHETIC_SECRET"})
sql(f"""UPDATE investment_events SET source_type='fixture',record_id='order:01/02',
         source_payload='{source}' WHERE id={first};""")
source_path = "/api/v1/evidence/investment-events/fixture%3Aorder%3A01%2F02"
assert legacy.call("GET", f"/api/v1/evidence/investment-events/ledger:{first}")[0] == 404
status, detail, _ = legacy.call("GET", source_path)
assert status == 200 and detail["data_version"] == summary["ledger_seq"]
trade = detail["event"]
assert "SYNTHETIC_SECRET" not in str(detail)
assert trade["event_id"] == "fixture:order:01/02" and trade["record_id"] == "order:01/02"
assert trade["from_asset"] == {"ticker": "USD", "amount": event["from_amount"]}
assert trade["to_asset"] == {"ticker": "ABC", "amount": "1.000000000000000000"}
assert trade["commission"] == {"asset": "USD", "amount": "0.010000000000000000"}
assert trade["account"]["id"] == event["account_id"] and trade["account"]["active"] is True
assert detail["relations"] == trade["relations"] == []
if os.getenv("FT_PAGE_FIXTURES"):
    with open(os.path.join(os.environ["FT_PAGE_FIXTURES"], "trade-" + ("pg" if pg else "sqlite") + ".json"), "w") as out:
        json.dump(detail, out)
assert submit([event])[0] == 409
assert legacy.json_call("POST", sync, {"events": events}, {"idempotency-key": "investment-batch"})[0] == 409
assert snapshot() == (before[0]+2, before[1]+1, before[2]+1)
print("投资事件批次回滚、精度、并发和操作键隔离通过")


def sync_request(parts, key):
    operations = [dict(type="investment_import", events=[part]) for part in parts]
    return legacy.json_call("POST", sync, {"operations": operations}, {"idempotency-key": key})[:2]


# 子项已经提交时，拿相同前缀和不同后续内容重试，不能写入多出来的子项。
bad_tail = dict(event, account_id=9999999)
assert sync_request([event, bad_tail], "sync-interrupted")[0] == 404
before_retry = snapshot()
assert sync_request(events, "sync-interrupted")[0] == 409
assert snapshot() == before_retry
assert sync_request([event, bad_tail], "sync-interrupted")[0] == 404
assert snapshot() == before_retry

# 同键请求共享第一笔，整次同步只有一个请求可以发布。
for attempt in range(3):
    before_race = snapshot()
    with ThreadPoolExecutor(max_workers=2) as pool:
        race = list(pool.map(lambda parts: sync_request(parts, "sync-race-" + str(attempt)),
                             [[event], events]))
    assert sorted(status for status, _ in race) == [200, 409], race
    count = next(reply["result_summary"]["applied"] for status, reply in race if status == 200)
    assert snapshot() == (before_race[0]+count, before_race[1]+count+1, before_race[2]+count+1)
long_key = "l" * 255
assert sync_request([event], long_key)[0] == 200
assert sync_request([event], long_key)[1]["replayed"] is True
print("同步中断及同键不同子项并发通过")

# 先成功导入，再对首次请求和收据重放分别在读取请求体时撤权。
host = urlsplit(legacy.BASE)
for endpoint, suffix in [(direct, "direct"), (sync, "sync")]:
    key = "existing-" + suffix
    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(lambda _: submit([event], key, endpoint), range(2)))
    assert all(s == 200 for s, _ in responses), responses
    assert len({reply["receipt_id"] for _, reply in responses}) == 1
    assert sorted(reply["replayed"] for _, reply in responses) == [False, True]
    before = snapshot()
    data = {"events": [event]}
    if endpoint == sync:
        data = {"operations": [dict(data, type="investment_import")]}
    body = json.dumps(data).encode()
    for attempt in ["new-" + suffix, key]:
        with socket.create_connection((host.hostname, host.port), timeout=5) as sock:
            request = (f"POST {endpoint} HTTP/1.1\r\nHost: localhost\r\n"
                       "Content-Type: application/json\r\nExpect: 100-continue\r\n"
                       f"Idempotency-Key: {attempt}\r\n"
                       f"Authorization: Bearer {legacy.TOKEN}\r\nContent-Length: {len(body)}\r\n\r\n")
            sock.sendall(request.encode())
            with sock.makefile("rb") as stream:
                assert stream.readline().split()[1] == b"100"
                while stream.readline().strip():
                    pass
                scope = " WHERE workspace_id=(SELECT id FROM workspaces WHERE name='Legacy');"
                sql("UPDATE workspace_memberships SET role='viewer'" + scope)
                try:
                    sock.sendall(body)
                    status = stream.readline().split()[1]
                    assert status == b"403", (attempt, status)
                    assert snapshot() == before
                finally:
                    sql("UPDATE workspace_memberships SET role='admin'" + scope)
print("投资批次写入前撤权通过")

if pg:
    status, scope, _ = legacy.json_call("POST", "/api/v1/auth/workspaces", {"name": "切换目标"})
    assert status == 200
    assert legacy.json_call("POST", "/api/v1/auth/workspaces/%s/select" % legacy.WORKSPACE)[0] == 200
    with ThreadPoolExecutor(max_workers=1) as pool, subprocess.Popen(
            psql, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as writer:
        writer.stdin.write("BEGIN; LOCK TABLE investment_events IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
        writer.stdin.flush()
        assert writer.stdout.readline().strip() == "1"
        pending = pool.submit(legacy.call, "GET", path)
        try:
            for _ in range(60):
                if sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                          AND wait_event_type='Lock' AND query LIKE '%investment_events%'""") != "0":
                    break
                time.sleep(0.03)
            else:
                raise AssertionError("未观察到投资事件读取等待")
            assert legacy.json_call("POST", "/api/v1/auth/workspaces/%s/select" % scope["id"])[0] == 200
        finally:
            writer.communicate("ROLLBACK;\n", timeout=10)
        status, body, _ = pending.result(timeout=10)
        assert status == 403 and "event" not in body, status
print("投资流水摘要、有效关系和工作区隔离通过", "PostgreSQL" if pg else "SQLite")
