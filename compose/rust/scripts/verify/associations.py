"""在独立空库通过真实 CLI 准备数据，验证流水关联搜索。"""
from concurrent.futures import ThreadPoolExecutor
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


def search(anchor=1101, status=200, scope=None, **filters):
    conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    headers = {"Authorization": "Bearer " + token, "x-ft-workspace-id": scope or workspace}
    path = f"/api/v1/cash-records/{anchor}/association-targets?"
    conn.request("GET", path + urllib.parse.urlencode(filters), headers=headers)
    response = conn.getresponse()
    raw = response.read()
    conn.close()
    assert response.status == status, (response.status, filters, raw[:300])
    return json.loads(raw)


def seed(i, amount, kind="consumption", subtype="not_applicable", currency="CNY",
         state="posted", origin="import", note="", parts=None, owner=None):
    owner = owner or account
    parent = "NULL" if parts else owner
    when = "2020-01-01 16:00:00.000000"
    record = f"provider-v1:{i:064x}" if origin == "import" else f"r{i}"
    inserts = f"""INSERT INTO cash_transactions
        (id,workspace_id,account_id,source_type,record_id,amount,currency,occurred_at,created_at,
         record_type,record_subtype,cash_granularity,state,record_origin,counterparty,note,relation_metadata,source_payload)
        VALUES ({i},'{workspace}',{parent},'alipay','{record}','{amount}','{currency}','{when}','{when}',
         '{kind}','{subtype}','{'aggregate' if parts else 'atomic'}','{state}','{origin}','商家{i}','{note}',
         '{{"txn_id":"order-{i}"}}','{{"订单号":12345678901234567890123}}');"""
    for n, value in enumerate(parts or [amount]):
        inserts += f"""INSERT INTO cash_transaction_components
          (id,workspace_id,cash_transaction_id,account_id,amount,currency,ordinal)
          VALUES({5000+i+10000*n},'{workspace}',{i},{owner},'{value}','{currency}',{n});"""
    sql(inserts)


def ids(page):
    return [row["transaction_id"] for row in page["items"]]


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
    cli("account", "create", "--name", "银行卡")
    card = sql("SELECT max(id) FROM accounts")
    sql("""UPDATE accounts SET currencies='["CNY","USD"]'""")
    seq = int(sql("SELECT ledger_seq FROM workspaces"))
    seed(1099, "-100", origin="manual")
    seed(1100, "-100", state="draft")
    seed(1101, "-100")
    seed(1102, "-100", note="原始账单备注%_")
    seed(1103, "-100", owner=card)
    seed(1104, "-100.000000000000000001")
    seed(1105, "-120", parts=["-20", "-100"])
    seed(1106, "-100")
    sql("UPDATE cash_transactions SET deleted_at=created_at WHERE id=1106")
    seed(1107, "40", "refund")
    seed(1108, "60", "refund")
    seed(1109, "60.000000000000000001", "refund")
    seed(1110, "-130", "transfer_out", "ordinary_transfer")
    seed(1111, "20", "fx_in", "currency_exchange", "USD", owner=card)
    seed(1112, "130", "repayment", "credit_repayment", parts=["100", "30"])
    seed(1113, "129.999999999999999999", "repayment", "credit_repayment")
    seed(1114, "130", "repayment", "credit_repayment")
    mirror = "payment_mirror"
    page = search(query="原始账单备注", amount="100.00")
    assert ids(page) == ["1102"], page
    item = page["items"][0]
    assert item["fields"]["source_payload"]["订单号"] == 12345678901234567890123
    assert item["ledger_seq"] == seq and item["fields"]["components"][0]["component_id"] == "6102"
    assert item["component_choices"] == [dict(anchor_component_id="6101", target_component_id="6102")]
    if os.environ.get("FT_PAGE_FIXTURES"):
        backend = "postgresql" if pg else "sqlite"
        directory = Path(os.environ["FT_PAGE_FIXTURES"]) / backend
        directory.mkdir(parents=True, exist_ok=True)
        capture = dict(backend=backend, status=200, body=page)
        (directory / "association-response.json").write_text(json.dumps(capture))
    first = search(kind=mirror, limit=1)
    assert ids(first) == ["1102"] and first["next_cursor"] == "1102", first
    last = search(kind=mirror, limit=1, cursor=first["next_cursor"])
    assert ids(last) == ["1105"] and last["next_cursor"] is None, last
    assert last["items"][0]["component_choices"] == [dict(anchor_component_id="6101", target_component_id="16105")]
    for text in ["商家1102", " %_ ", "order-1102", f"{1102:064x}"]:
        assert ids(search(kind=mirror, query=text)) == ["1102"]
    assert ids(search(kind=mirror, account_id=account, amount="-100.00", date_from="2020-01-02",
                      date_to="2020-01-02", timezone_name="Asia/Shanghai")) == ["1102"]
    for values in [dict(date_from="2020-01-02"), dict(account_id=card), dict(query="商家1103")]:
        assert search(kind=mirror, **values) == dict(items=[], next_cursor=None)
    assert ids(search(1110, kind="transfer_pair")) == ["1111", "1114"]
    assert ids(search(1111, kind="transfer_pair")) == ["1110"]
    for invalid in [dict(query="字"*257), dict(amount="NaN"), dict(cursor=0), dict(kind="transfer"),
                    dict(limit=101), dict(account_id=-1), dict(date_to="2020-02-30"), dict(timezone_name="bad")]:
        search(status=422, **invalid)
    search(1099, status=422)
    search(1100, status=422)
    search(1106, status=404)
    search(status=403, scope="other")
    sql(f"""INSERT INTO transaction_relations
       (workspace_id,kind,primary_transaction_id,secondary_transaction_id,primary_component_id,secondary_component_id,
        anchor_transaction_id,anchor_component_id,primary_role,secondary_role,applied_amount,state)
       VALUES ('{workspace}','refund_offset',1101,1107,6101,6107,1101,6101,'expense','refund','40','confirmed');""")
    assert ids(search(kind="refund_offset")) == ["1108"]
    assert "1101" not in ids(search(1109, kind="refund_offset"))
    sql("UPDATE workspace_memberships SET role='viewer'")
    assert ids(search(kind="refund_offset")) == ["1108"]
    sql(f"UPDATE accounts SET active=false WHERE id={card}")
    assert ids(search(1110, kind="transfer_pair")) == ["1114"]
    assert int(sql("SELECT ledger_seq FROM workspaces")) == seq
    assert sql("SELECT count(*) FROM transaction_relations") == "1"
    sql(f"""INSERT INTO transaction_relations
        (workspace_id,kind,primary_transaction_id,secondary_transaction_id,primary_component_id,secondary_component_id,
         anchor_transaction_id,anchor_component_id,primary_role,secondary_role,applied_amount,state)
        VALUES ('{workspace}','payment_mirror',1101,1102,6101,6102,1101,6101,'expense','expense','100','confirmed');""")
    assert ids(search(kind=mirror)) == ["1105"]
    assert ids(search(1102, kind="refund_offset")) == ["1108"]
    seed(1115, "-100", "investment_out")
    assert "1115" in ids(search(1108, kind="refund_offset"))
    sql(f"""INSERT INTO investment_events(workspace_id,account_id,occurred_at,record_type,record_subtype,currency,
            to_ticker,to_amount,payload,created_at,record_id)
        VALUES('{workspace}',{card},CURRENT_TIMESTAMP,'funding','external','CNY','CNY','100','{{}}',CURRENT_TIMESTAMP,'reserved');
        INSERT INTO cash_investment_funding_relations(workspace_id,cash_transaction_component_id,investment_event_id,
            direction,status,rule_id)
        SELECT '{workspace}',6115,id,'cash_to_investment','accepted','reserved' FROM investment_events
        WHERE workspace_id='{workspace}' AND record_id='reserved';""")
    assert "1115" not in ids(search(1108, kind="refund_offset"))
    assert ids(search(1115, kind="refund_offset")) == []
    for day in ("2020-01-02T00:00:00+08:00", "20200102T231500Z", "2020-W01-4 08:00"):
        assert ids(search(1110, kind="transfer_pair", date_from=day, date_to=day,
                          timezone_name="Asia/Shanghai")) == ["1114"]
    for day in ("20200102T25:00", "2020-01-02T12:00+24:00", "2020-01-02T", "20200102T22:60:30Z"):
        search(status=422, date_from=day)
    assert sql("SELECT count(*) FROM transaction_relations") == "2"
    # 独占测试服务，RUST_LOG=sqlx::query=debug，传入该进程的标准输出文件。
    if os.environ.get("FT_ASSOCIATION_PERF_LOG"):
        sql(f"""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<10000)
           INSERT INTO cash_transactions(id,workspace_id,account_id,record_id,source_type,amount,currency,
              occurred_at,created_at,record_type,record_origin)
           SELECT 20000+i,'{workspace}',{account},'cost-'||i,'bank','-100','CNY',CURRENT_TIMESTAMP,
              CURRENT_TIMESTAMP,'consumption','legacy' FROM n;
           INSERT INTO cash_transaction_components(id,workspace_id,cash_transaction_id,account_id,amount,currency,ordinal)
           SELECT 40000+id,workspace_id,id,account_id,amount,currency,0 FROM cash_transactions WHERE id>20000;""")
        samples = []
        for _ in range(5):
            start = time.monotonic()
            page = search(kind=mirror, limit=20, query="cost-")
            samples.append(time.monotonic()-start)
            assert len(page["items"]) == 20 and page["next_cursor"] == "20020"
        print("万笔流水搜索 5 次，最大毫秒", round(1000*max(samples), 2))
        # 确认已进入读事务、读过候选来源，再切换工作区。
        log = Path(os.environ["FT_ASSOCIATION_PERF_LOG"])
        with log.open("rb") as stream, ThreadPoolExecutor(max_workers=1) as pool:
            stream.seek(0, os.SEEK_END)
            pending = pool.submit(search, kind=mirror, query="cost-", status=403)
            output = b""
            while b"cash_source_bindings" not in output:
                assert not pending.done(), "搜索返回前未观察到工作区内的来源读取"
                output += stream.read()
                time.sleep(0.001)
            assert not pending.done()
            sql("UPDATE user_sessions SET active_workspace_id=NULL")
            assert "items" not in pending.result()
    print("关联搜索通过", "PostgreSQL" if pg else "SQLite")
