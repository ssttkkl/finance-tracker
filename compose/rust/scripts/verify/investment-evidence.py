"""在空白测试库验证投资流水详情。调用前按 legacy.sh 启动独立服务。"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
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
path = "/api/v1/evidence/investment-events/1"
number = 12345678901234567890123456789012345678


def check(data, expected, count=1):
    source = json.dumps(data, ensure_ascii=False).replace("'", "''")
    sql(f"UPDATE investment_events SET source_payload='{source}' WHERE id=1;")
    status, body, _ = legacy.call("GET", path)
    assert status == 200 and body["source_snapshot"] == expected
    assert len(body["funding_relations"]) == count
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
