"""仅对独立测试空库注入候选写入失败，通过真实 CLI 验证事务边界。"""
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import urllib.parse
import uuid

if not __debug__:
    raise RuntimeError("测试需要启用断言")
base, database = sys.argv[1:]
assert urllib.parse.urlsplit(base).hostname == "127.0.0.1"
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


def cli(*args, fail=None):
    result = subprocess.run(["target/debug/ft-cli", "--server", base, *args], text=True,
                            capture_output=True, timeout=15)
    assert (result.returncode != 0) == bool(fail), (args[:2], result.stderr)
    if fail:
        assert fail in result.stderr, (args[:2], fail, result.stderr)
        return
    return json.loads(result.stdout)


def cash_http(account_id, amount, day, kind, key, note="", fail=None):
    """直接验证单笔记账命令的固定操作键、事务和锁。"""
    session = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())
    conn = http.client.HTTPConnection("127.0.0.1", urllib.parse.urlsplit(base).port, timeout=12)
    conn.request("POST", "/api/v1/cash-records/commands",
                 json.dumps(dict(account_name="零钱",amount=amount,occurred_at=day,
                                 currency="CNY",record_type=kind,note=note)),
                 {"Authorization":"Bearer "+session["token"], "Content-Type":"application/json",
                  "x-ft-account-ids":str(account_id),
                  "x-ft-workspace-id":session["active_workspace_id"], "Idempotency-Key":key})
    response = conn.getresponse()
    value = json.loads(response.read())
    conn.close()
    if fail:
        assert response.status >= 400 and value["error"]["code"] == fail, (response.status,value)
    else:
        assert response.status == 200, (response.status,value)
    return value


def counts():
    tables = ["cash_transactions", "cash_transaction_components", "cash_entries", "cash_entry_members",
              "transaction_relations", "cash_relation_candidates", "cash_mutation_receipts"]
    return [int(sql(f"SELECT count(*) FROM {table}")) for table in tables] + [int(sql("SELECT ledger_seq FROM workspaces"))]


def rollback_and_retry(command, increase, table, failure):
    before = counts()
    if pg:
        sql(f"""CREATE FUNCTION fail_candidate() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'candidate failure'; END $$;
               CREATE TRIGGER fail_candidate BEFORE INSERT ON {table}
               FOR EACH ROW EXECUTE FUNCTION fail_candidate();""")
    else:
        sql(f"""CREATE TRIGGER fail_candidate BEFORE INSERT ON {table}
               BEGIN SELECT RAISE(ABORT,'candidate failure'); END;""")
    try:
        command(fail=failure)
        after = counts()
        assert before == after, (command, before, after)
    finally:
        sql(f"DROP TRIGGER fail_candidate ON {table}; DROP FUNCTION fail_candidate();" if pg
            else "DROP TRIGGER fail_candidate;")
    with ThreadPoolExecutor(max_workers=6) as workers:
        receipts = list(workers.map(lambda _: command(), range(6)))
    receipt = receipts[0]
    assert len({item["receipt_id"] for item in receipts}) == 1
    committed = counts()
    assert [b - a for a, b in zip(before, committed)] == increase, (before, committed)
    assert command()["receipt_id"] == receipt["receipt_id"]
    assert counts() == committed


if pg:
    assert sql("SELECT current_database()").endswith("_test")
assert sql("SELECT count(*) FROM users") == "0", "仅使用专用空库"
with tempfile.TemporaryDirectory() as temp:
    os.environ["FT_CLI_STATE"] = temp + "/state.json"
    cli("auth", "register", "--email", "atomic@example.invalid", "--password", "password-123456")
    cli("workspace", "create", "--name", "atomic")
    cli("account", "create", "--name", "零钱")
    account = sql("SELECT id FROM accounts")
    cash_http(account, "-500", "2023-07-01T02:00:00Z", "consumption", "out", "餐费")
    def incoming(fail=None):
        return cash_http(account, "500", "2023-07-02T02:00:00Z", "income", "in", fail=fail)
    rollback_and_retry(incoming,
                       [1, 1, 1, 1, 0, 0, 1, 1], "cash_entry_members", "storage_unavailable")
    assert sql("""SELECT count(*) FROM cash_entries e JOIN cash_entry_members m ON
               e.workspace_id=m.workspace_id AND e.id=m.entry_id AND e.root_transaction_id=m.transaction_id
               WHERE e.note='餐费'""") == "1"
    bill = Path(temp) / "refund.csv"
    bill.write_text("""微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R1,M1,
2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,R2,M2,
""", encoding="utf-8")
    if os.environ.get("FT_IMPORT_MAX_UPLOAD_BYTES") == "1024":
        other = Path(temp) / "other.csv"
        other.write_text(bill.read_text().replace("R1", "R3").replace("R2", "R4").replace("M2,", "M2," + "x"*200))
        assert other.stat().st_size < 1024
        initial = counts()
        cli("import", "prepare", str(bill), str(other), fail="import_file_too_large")
        prepared = cli("import", "prepare", str(bill))["preparation_id"]
        conn = http.client.HTTPConnection("127.0.0.1", urllib.parse.urlsplit(base).port, timeout=10)
        token = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())["token"]
        conn.request("POST", f"/api/v1/cash-import/batches/{prepared}/files?filename=other.csv&append=true",
                     other.read_bytes(), {"Content-Type": "application/octet-stream", "Authorization": "Bearer " + token})
        assert conn.getresponse().status == 413
        conn.close()
        previous = cli("import", "preview", "--preparation-id", prepared, "--account-id", account)
        assert previous["total"] == 2
        assert counts() == initial
    repeated = Path(temp) / "duplicate-columns.csv"
    repeated.write_text(bill.read_text().replace("商户单号", "交易单号"), encoding="utf-8")
    initial = counts()
    cli("import", "prepare", str(bill), str(repeated), fail="import_parse_failed")
    assert counts() == initial
    preview = cli("import", "preview", str(bill), "--account-id", account)
    assert "source_payload" not in str(preview)
    batch = preview["batch_id"]
    rollback_and_retry(lambda fail=None: cli("import", "confirm", batch, "--idempotency-key", "refund", fail=fail),
                       [2, 2, 2, 2, 1, 2, 1, 1], "cash_relation_candidates", "导入结果未知")
    before = counts()
    sql("UPDATE cash_import_batches SET expires_at='2000-01-01T00:00:00', staged_key=NULL")
    replay = cli("import", "confirm", batch, "--idempotency-key", "refund")
    assert sql("SELECT count(*) FROM cash_transactions WHERE source_payload IS NOT NULL") == "2"
    assert replay["receipt_id"] == sql("SELECT id FROM cash_mutation_receipts WHERE idempotency_key='refund'")
    cli("import", "confirm", batch, "--idempotency-key", "expired", fail="import_batch_expired")
    other_batch = str(uuid.uuid4())
    session = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())
    # 暂存已过期，三种入口都必须依赖已提交的完整收据。
    headers = {"Content-Type":"application/json", "Authorization":"Bearer "+session["token"],
               "x-ft-workspace-id":session["active_workspace_id"], "Idempotency-Key":"refund"}
    def read_receipt(method, path):
        conn = http.client.HTTPConnection("127.0.0.1", urllib.parse.urlsplit(base).port, timeout=10)
        conn.request(method, "/api/v1/"+path, b"{}" if method == "POST" else None, headers)
        response = conn.getresponse()
        data = json.loads(response.read())
        conn.close()
        return response.status, data

    paths = [("POST", f"cash-import/batches/{batch}/confirm"),
             ("GET", "cash-mutations/receipts/by-key?key=refund"),
             ("GET", "cash-mutations/receipts/"+replay["receipt_id"])]
    condition = "WHERE idempotency_key='refund'"
    summary = json.loads(sql("SELECT CAST(result_summary AS TEXT) FROM cash_mutation_receipts "+condition))
    def replace_summary(value):
        sql(f"UPDATE cash_mutation_receipts SET result_summary='{json.dumps(value)}' {condition}")

    try:
        for damaged in [{k:v for k,v in summary.items() if k!="batch_id"}, dict(summary,batch_id=other_batch),
                        dict(summary,entries=99),dict(summary,drafts=summary["inserted"]+1)]:
            replace_summary(damaged)
            for method,path in paths:
                status, error = read_receipt(method,path)
                assert status == 500 and error["error"]["code"] == "storage_decode_failed", (method,status,error.get("error"))
    finally:
        replace_summary(summary)
    for method,path in paths:
        assert read_receipt(method,path) == (200,replay)
    assert counts() == before
    status,rejected = read_receipt("POST", f"cash-import/batches/{other_batch}/confirm")
    assert status == 409 and rejected["error"]["code"] == "mutation_idempotency_conflict"
    assert rejected.get("commit_state") == "not_committed"
    cli("import", "confirm", other_batch, "--idempotency-key", "refund", fail="mutation_idempotency_conflict")
    assert counts() == before
    assert sql("SELECT count(*) FROM cash_entries WHERE cast(counterparty_account_attrs as text)='[]'") == "4"
    for table, column in [("cash_entries", "manual_fields"), ("cash_entry_members", "standalone_manual_fields")]:
        assert sql(f"SELECT count(*) FROM {table} WHERE cast({column} as text)='[]'") == "2"
        assert sql(f"""SELECT count(*) FROM {table} WHERE cast({column} as text)='["note"]'""") == "2"
    ids = sql("SELECT " + ("string_agg(id::text, ',')" if pg else "group_concat(id)") + " FROM cash_transactions")
    for transaction in map(int, ids.split(",")):
        row = json.loads(sql(f"SELECT standalone_values FROM cash_entry_members WHERE transaction_id={transaction}"))
        assert row == {"category_id": None, "note": sql(f"SELECT note FROM cash_transactions WHERE id={transaction}"),
                       "counterparty": sql(f"SELECT counterparty FROM cash_transactions WHERE id={transaction}"),
                       "counterparty_account": "", "counterparty_account_attrs": []}
    cash_http(account, "500", "2023-07-02T02:00:00Z", "income", "refund", fail="mutation_idempotency_conflict")
    assert counts() == before
    # 让服务端先读取请求头，收齐正文前撤销写权限。
    session = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())
    token = session["token"]
    body = json.dumps({"account_name": "零钱", "amount": "3", "occurred_at": "2023-07-02T02:00:00Z",
                       "record_type": "income", "currency": "CNY"}).encode()
    conn = http.client.HTTPConnection("127.0.0.1", urllib.parse.urlsplit(base).port, timeout=10)
    conn.putrequest("POST", "/api/v1/cash-records/commands")
    conn.putheader("Authorization", "Bearer " + token)
    conn.putheader("Content-Type", "application/json")
    conn.putheader("X-FT-Workspace-ID", session["active_workspace_id"])
    conn.putheader("X-FT-Account-IDs", account)
    conn.putheader("Idempotency-Key", "changed-role")
    conn.putheader("Content-Length", str(len(body)))
    conn.putheader("Expect", "100-continue")
    conn.endheaders()
    with conn.sock.makefile("rb", buffering=0) as interim:
        assert interim.readline().startswith(b"HTTP/1.1 100")
        assert interim.readline() == b"\r\n"
    sql("UPDATE workspace_memberships SET role='viewer'")
    conn.send(body)
    assert conn.getresponse().status == 403
    conn.close()
    assert counts() == before
    sql("UPDATE workspace_memberships SET role='editor'")
    cash_http(account, "3", "2023-07-02T02:00:00Z", "income", "changed-role")
    assert counts()[-1] == before[-1] + 1
    if pg:
        bill.write_text(bill.read_text().replace("R1", "R3").replace("R2", "R4"), encoding="utf-8")
        delayed = cli("import", "preview", str(bill), "--account-id", account)["batch_id"]
        before = counts()
        with subprocess.Popen(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as lock:
            lock.stdin.write("""UPDATE cash_import_batches SET expires_at=clock_timestamp()+interval '1 second' WHERE status='reviewed';
BEGIN;
SELECT 'locked' FROM accounts FOR UPDATE;
SELECT pg_sleep(2);
COMMIT;
""")
            lock.stdin.close()
            assert lock.stdout.readline().strip() == "locked"
            cli("import", "confirm", delayed, "--idempotency-key", "waiting", fail="import_batch_expired")
            assert lock.wait(timeout=5) == 0
        assert counts() == before
        with subprocess.Popen(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as lock:
            lock.stdin.write("""BEGIN;
UPDATE accounts SET active=false;
SELECT 'locked';
SELECT pg_sleep(2);
COMMIT;
""")
            lock.stdin.close()
            assert lock.stdout.readline().strip() == "locked"
            result = cash_http(account, "4", "2023-07-02T02:00:00Z", "income", "disabled")
            assert result["status"] == "failed" and not result["commit_outcome"]["has_business_writes"]
            assert result["commit_outcome"]["reason_codes"] == ["account_changed"]
            assert lock.wait(timeout=5) == 0
        before[-2] += 1  # 失败收据
        assert counts() == before
    print("现金手工记账、导入关联、条目、版本、回滚和重放通过", "PostgreSQL" if pg else "SQLite")
