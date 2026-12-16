"""在独立空库通过真实 CLI 准备数据，验证 Compose 收支读取。"""
import http.client
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse

if not __debug__:
    raise RuntimeError("测试需要启用断言")
base, database = sys.argv[1:]
server = urllib.parse.urlsplit(base)
assert server.hostname == "127.0.0.1"
pg = database == "pg"
if pg:
    url = os.environ["FT_TEST_POSTGRES_URL"]
    assert urllib.parse.urlsplit(url).path.endswith("_test")
else:
    db = sqlite3.connect("file:" + database + "?mode=rw", uri=True)
    db.execute("PRAGMA foreign_keys=ON")


def sql(statement):
    if pg:
        return subprocess.run(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                              input=statement, text=True, check=True, capture_output=True).stdout.strip()
    if statement.startswith("SELECT"):
        return str(db.execute(statement).fetchone()[0])
    db.executescript(statement)


def cli(*args):
    result = subprocess.run(["target/debug/ft-cli", "--server", base, *args], text=True,
                            capture_output=True, check=True, timeout=15)
    return json.loads(result.stdout)


def page(status=200, scope=True, **kwargs):
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if scope:
        headers["x-ft-workspace-id"] = workspace if scope is True else scope
    conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    conn.request("POST", "/api/v1/cash-ledger/page",
                 json.dumps(dict({"timezone": "Asia/Shanghai", "filters": {}, "limit": 1}, **kwargs)), headers)
    res = conn.getresponse()
    body = res.read()
    assert res.status == status, (res.status, body[:200])
    conn.close()
    assert b'source_payload' not in body
    return json.loads(body)


if pg:
    assert sql("SELECT current_database()").endswith("_test")
assert sql("SELECT count(*) FROM users") == "0"
with tempfile.TemporaryDirectory() as temp:
    os.environ["FT_CLI_STATE"] = temp + "/state.json"
    cli("auth", "register", "--email", "page@example.invalid", "--password", "password-123456")
    cli("workspace", "create", "--name", "page")
    cli("account", "create", "--name", "零钱")
    workspace = sql("SELECT id FROM workspaces")
    account = sql("SELECT id FROM accounts")
    token = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())["token"]
    assert page(start_index=0)["total_count"] == 0
    page(403, scope=False)
    page(403, scope="wrong")
    page(400, limit=0)
    page(400, filters={"unknown": 1})
    for i, (amount, day) in enumerate([("-28", "2023-06-30T16:00:00Z"), ("7", "2023-06-30T15:59:59Z")]):
        cli("cash", "record", "--account-id", account, "--currency", "CNY", "--amount=" + amount,
            "--occurred-at", day, "--type", "consumption" if i == 0 else "income",
            "--note", "门店" if i == 0 else "入账", "--idempotency-key", str(i))
    seq = int(sql("SELECT ledger_seq FROM workspaces"))
    sql("UPDATE workspace_memberships SET role='viewer'")
    first = page(start_index=0)
    assert first["total_count"] == 2 and first["items_after"] == 1
    assert first["projection_version"] == seq == first["items"][0]["projection_version"]
    assert first["items"][0]["note"] == "门店"
    assert first["monthly_summaries"][0]["currencies"][0]["expense"] == "-28"
    assert first["monthly_summaries"][1]["currencies"][0]["income"] == "7"
    assert [m["month"] for m in first["month_positions"]] == ["2023-07", "2023-06"]
    assert first["month_positions"] == [{"month": "2023-07", "start_index": 0, "end_index": 1},
                                         {"month": "2023-06", "start_index": 1, "end_index": 2}]
    snapshot = first["snapshot"]
    second = page(start_index=1, expected_snapshot=snapshot)
    assert second["items"][0]["note"] == "入账" and not second["monthly_summaries"]
    beyond = page(start_index=42, expected_snapshot=snapshot)
    assert beyond["start_index"] == 42 and beyond["items_before"] == 2 and not beyond["items"]
    assert page(start_index=0, filters={"counterparty": "门店"})["total_count"] == 1
    assert page(start_index=0, filters={"currency": "USD"})["total_count"] == 0
    cursor = page()["next_cursor"]
    assert page(cursor=cursor)["items"] == second["items"]
    page(409, start_index=1, expected_snapshot=snapshot, timezone="UTC")
    assert int(sql("SELECT ledger_seq FROM workspaces")) == seq
    sql("UPDATE workspaces SET ledger_seq=ledger_seq+1")
    page(409, cursor=cursor)
    page(409, start_index=1, expected_snapshot=snapshot)
    # 先发送请求头，收齐正文前切换会话工作区，必须在读事务内拒绝。
    body = b'{"filters":{},"timezone":"UTC","limit":1}'
    conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    conn.putrequest("POST", "/api/v1/cash-ledger/page")
    conn.putheader("Authorization", "Bearer " + token)
    conn.putheader("x-ft-workspace-id", workspace)
    conn.putheader("Content-Type", "application/json")
    conn.putheader("Content-Length", str(len(body)))
    conn.putheader("Expect", "100-continue")
    conn.endheaders()
    with conn.sock.makefile("rb", buffering=0) as interim:
        assert interim.readline().startswith(b"HTTP/1.1 100")
        assert interim.readline() == b"\r\n"
    sql("UPDATE user_sessions SET active_workspace_id=NULL")
    conn.send(body)
    assert conn.getresponse().status == 403
    conn.close()
    sql("UPDATE user_sessions SET active_workspace_id=(SELECT id FROM workspaces)")
    sql("UPDATE workspace_memberships SET role='admin'")
    bill = Path(temp) / "refund.csv"
    bill.write_text("""微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R1,M1,
2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,R2,M2,
""", encoding="utf-8")
    cli("import", "run", str(bill), "--account-id", account)
    pending = page(start_index=0, limit=20, filters={"confirmation_status": "pending"})
    assert pending["total_count"] == pending["pending_item_count"] == 2
    assert all(row["attention_codes"] == ["relation_pending"] for row in pending["items"])
    assert pending["monthly_summaries"][0]["currencies"] == [{"currency": "CNY", "income": "28", "expense": "-28"}]
    if os.environ.get("FT_PAGE_FIXTURES"):
        dest = Path(os.environ["FT_PAGE_FIXTURES"]) / ("pg" if pg else "sqlite")
        dest.mkdir(parents=True, exist_ok=True)
        for name, response in [("first", first), ("beyond", beyond), ("pending", pending)]:
            (dest / (name + ".json")).write_text(json.dumps(response))
    # 复制已入账的一行以跨越原分页上限。造数期间服务端没有其他调用者。
    sql("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<1000)
        INSERT INTO cash_transactions(workspace_id,account_id,occurred_at,amount,currency,created_at,
            record_type,record_subtype,record_origin,record_id)
        SELECT workspace_id,account_id,occurred_at,amount,'USD',created_at,record_type,record_subtype,
            'manual','perf-' || i FROM n CROSS JOIN cash_transactions WHERE note='门店';
        INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
            counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT record_id,workspace_id,id,1,'规模测试','','','[]','[]',id FROM cash_transactions
            WHERE record_id LIKE 'perf-%';
        INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT workspace_id,id,record_id,'{}','[]' FROM cash_transactions WHERE record_id LIKE 'perf-%';
        UPDATE workspaces SET ledger_seq=ledger_seq+1;""")
    durations = []
    for _ in range(10):
        start = time.monotonic()
        large = page(start_index=999, filters={"currency": "USD"})
        durations.append(time.monotonic() - start)
    assert large["total_count"] == 1000 and len(large["items"]) == 1
    assert large["monthly_summaries"][0]["currencies"][0]["expense"] == "-28000"
    assert large["filter_options"]["currencies"] == ["CNY", "USD"]
    print("pg" if pg else "sqlite", "cash page OK, 1004 records, max ms", round(max(durations)*1000, 2))
