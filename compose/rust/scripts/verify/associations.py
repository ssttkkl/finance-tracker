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

    def mutation(path, data=None, key=None, status=200):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        headers = {"Authorization": "Bearer "+token, "Content-Type":"application/json","x-ft-workspace-id":workspace}
        if key:
            headers["Idempotency-Key"] = key
        conn.request("GET" if data is None else "POST", "/api/v1/cash-mutations/"+path,
                     None if data is None else json.dumps(data), headers)
        response = conn.getresponse()
        body = response.read()
        conn.close()
        assert response.status == status, (path, response.status, body[:190])
        return json.loads(body)

    sql(f"""UPDATE user_sessions SET active_workspace_id='{workspace}';
           UPDATE workspace_memberships SET role='admin';""")
    seed(1301, "-100", note="原付款")
    seed(1302, "40", "refund", note="退款")
    seed(1303, "60", "refund")
    seed(1304, "1", "refund")
    seed(1305, "-100")
    seed(1306, "-100", origin="manual")
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
           counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
           SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id FROM cash_transactions
           WHERE id BETWEEN 1301 AND 1306;
           INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
           SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1301 AND 1306;""")
    def proposal(anchor=1301, target=1302, kind="refund_offset", **options):
        addition = dict(target_transaction_id=str(target), expected_target_revision=1,
                        anchor_component_id=str(5000+anchor), target_component_id=str(5000+target), kind=kind)
        return dict(intent="maintain_relations", transaction_id=str(anchor), expected_revision=1,
                    patch={}, relation_additions=[{**addition, **options}])

    def preview(command, status=200):
        return mutation("plans", command, status=status)

    def save(plan, key="add-relation", status=200):
        return mutation("plans/"+plan["plan_id"]+"/commit", dict(expected_plan_revision=plan["plan_revision"]), key, status)

    def detail(plan):
        return mutation("plans/"+plan["plan_id"]+"/items/"+plan["items"][0]["preview_item_id"])

    def snapshot():
        return [sql("SELECT count(*) FROM "+table) for table in (
            "transaction_relations", "cash_entries", "cash_mutation_receipts", "cash_mutation_results"
        )] + [sql("SELECT ledger_seq FROM workspaces"), sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1302")]

    sql(f"""INSERT INTO transaction_relations
        (workspace_id,kind,primary_transaction_id,secondary_transaction_id,primary_component_id,secondary_component_id,
         anchor_transaction_id,anchor_component_id,primary_role,secondary_role,applied_amount,state,decision_reason)
        VALUES ('{workspace}','refund_offset',1301,1302,6301,6302,1301,6301,'expense','refund','40','ignored','rejected');""")
    assert "1302" in ids(search(1301,kind="refund_offset"))
    initial = snapshot()
    preview(dict(proposal(), relation_additions=[["1302",1,"6301","6302","refund_offset",None]]),400)
    inspection = preview(dict(proposal(),relation_additions=[]))
    assert not inspection["can_commit"] and len(detail(inspection)["members"])==1
    save(inspection,"inspect",409)
    preview(proposal(common_fields={"counterparty_account":""}),422)
    sql("""UPDATE cash_entries SET counterparty_account='1234',counterparty_account_attrs='["tail"]',
         manual_fields='["counterparty_account"]' WHERE id='e-1302'""")
    unique = preview(proposal())
    assert unique["items"][0]["display"]["counterparty_account_attrs"]==["tail"] and unique["can_commit"]
    sql("""UPDATE cash_entries SET counterparty_account='',counterparty_account_attrs='[]',
         manual_fields='[]' WHERE id='e-1302'""")
    plan = preview(proposal(anchor=1302, target=1301))
    assert plan["can_commit"] and plan["items"][0]["display"]["amount"] == "-60"
    assert len(detail(plan)["members"]) == 2 and snapshot() == initial
    preview(proposal(target_component_id="6303"), 422)
    preview(proposal(expected_target_revision=2), 409)
    preview(proposal(anchor=1306), 422)
    preview(dict(proposal(), intent="save_draft"), 400)
    preview(dict(proposal(), relation_additions=proposal()["relation_additions"]*2), 400)
    sql("UPDATE cash_entries SET revision=revision+1 WHERE id='e-1301'")
    save(plan, status=409)
    assert snapshot() == initial
    plan = preview(proposal(anchor=1302, target=1301))
    sql("""CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'receipt failure'; END $$;
            CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts FOR EACH ROW EXECUTE FUNCTION fail_receipt();"""
        if pg else """CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts
            BEGIN SELECT RAISE(ABORT, 'receipt failure'); END;""")
    save(plan, status=503)
    sql("DROP TRIGGER fail_receipt ON cash_mutation_receipts; DROP FUNCTION fail_receipt()" if pg else "DROP TRIGGER fail_receipt")
    assert snapshot() == initial
    receipt = save(plan)
    assert receipt["summary"]["relations_confirmed"] == 1 and receipt["projection_version"] == seq+1
    assert save(plan) == receipt
    assert mutation("resolve", dict(plan_id=plan["plan_id"], idempotency_key="add-relation"))["receipt"] == receipt
    assert sql("SELECT primary_component_id FROM transaction_relations WHERE secondary_component_id=6302 AND active AND state='confirmed'") == "6301"
    assert sql("SELECT decision_reason FROM transaction_relations WHERE secondary_component_id=6302 AND NOT active AND state='ignored'") == "rejected"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN(1301,1302)") == "1"
    assert sql("SELECT note FROM cash_transactions WHERE id=1302") == "退款"
    preview(proposal(), 422)
    remaining = preview(proposal(target=1303))
    assert len(detail(remaining)["members"]) == 3 and remaining["items"][0]["display"]["amount"] == "0"
    sql("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE primary_transaction_id=1301 AND active")
    save(remaining, "second-refund", 409)
    remaining = preview(proposal(target=1303))
    save(remaining, "second-refund")
    preview(proposal(target=1304), 422)
    sql("""UPDATE cash_entries SET manual_fields='["note"]',note='手填一' WHERE root_transaction_id=1301;
           UPDATE cash_entries SET manual_fields='["note"]',note='手填二' WHERE root_transaction_id=1305;""")
    def mirror_command(**options):
        return proposal(target=1305, kind="payment_mirror", **options)
    conflict = preview(mirror_command())
    assert not conflict["can_commit"]
    conflicts = detail(conflict)["relation_choices"][0]["common_field_conflicts"]
    assert set(conflicts["note"]) == {"手填一","手填二"}
    save(conflict, "unresolved", 409)
    preview(mirror_command(common_fields=dict(note="未提供")), 422)
    resolved = preview(mirror_command(common_fields=dict(note="")))
    assert resolved["can_commit"] and resolved["items"][0]["display"]["note"] == ""
    sql("UPDATE workspace_memberships SET role='viewer'")
    save(resolved, "mirror", 403)
    sql("UPDATE workspace_memberships SET role='admin'")
    save(resolved, "mirror")
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN(1301,1302,1303,1305)") == "1"
    assert sql("SELECT note FROM cash_entries WHERE id=(SELECT entry_id FROM cash_entry_members WHERE transaction_id=1301)") == ""
    assert int(sql("SELECT ledger_seq FROM workspaces")) == seq+3
    print("主动新增关联通过", "PostgreSQL" if pg else "SQLite")
    seed(1401, "-130", "transfer_out", "ordinary_transfer")
    seed(1402, "20", "fx_in", "currency_exchange", "USD")
    seed(1403, "130", "transfer_in", "ordinary_transfer")
    seed(1404, "-10")
    seed(1405, "6", "refund")
    sql(f"""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
            counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT 'e-'||id,workspace_id,id,1,note,counterparty,CASE WHEN id=1401 THEN '1234' ELSE '5678' END,
            '["tail"]','["counterparty_account","counterparty_account_attrs"]',id
            FROM cash_transactions WHERE id BETWEEN 1401 AND 1405;
        INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT workspace_id,id,'e-'||id,'{{}}','[]' FROM cash_transactions WHERE id BETWEEN 1401 AND 1405;
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
            primary_component_id,secondary_component_id,anchor_transaction_id,anchor_component_id,decision_group_id)
        VALUES ('{workspace}','transfer_pair',1401,1402,6401,6402,1401,6401,'joint');""")
    transfer = proposal(1401,1402,"transfer_pair")
    assert "1402" not in ids(search(1401,kind="transfer_pair"))
    preview(transfer,422)
    sql(f"""UPDATE transaction_relations SET decision_group_id=NULL WHERE primary_transaction_id=1401;
         INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
           primary_component_id,secondary_component_id,anchor_transaction_id,anchor_component_id)
         VALUES ('{workspace}','transfer_pair',1403,1402,6403,6402,1403,6403);""")
    assert "1402" in ids(search(1401,kind="transfer_pair"))
    assert not preview(transfer)["can_commit"]
    transfer["relation_additions"][0]["common_fields"] = dict(counterparty_account="")
    cleared = preview(transfer)
    assert cleared["can_commit"] and cleared["items"][0]["display"]["counterparty_account_attrs"] == []
    transfer["relation_additions"][0]["common_fields"]["counterparty_account_attrs"] = ["tail"]
    preview(transfer, 422)
    transfer["relation_additions"][0]["common_fields"]["counterparty_account_attrs"] = []
    final_plan = preview(transfer)
    with ThreadPoolExecutor(max_workers=2) as pool:
        receipts = list(pool.map(lambda _:save(final_plan,"transfer"),range(2)))
    assert receipts[0]==receipts[1] and receipts[0]["needs_attention_count"]==0 and receipts[0]["pending_item_count"]==1
    assert sql("SELECT count(*) FROM transaction_relations WHERE primary_transaction_id=1401 AND active AND state='confirmed'")=="1"
    assert json.loads(sql("SELECT counterparty_account_attrs FROM cash_entries WHERE id=(SELECT entry_id FROM cash_entry_members WHERE transaction_id=1401)"))==[]
    print("跨币种转账、单条替代、共同账号清空和并发重放通过")

    sql("""UPDATE cash_entries SET counterparty_account='',counterparty_account_attrs='[]',manual_fields='[]' WHERE id='e-1404';
        UPDATE cash_entries SET manual_fields='["counterparty_account"]' WHERE id='e-1405';""")
    save(preview(proposal(1404,1405)), "unique-party")
    assert sql("SELECT counterparty_account FROM cash_entries WHERE root_transaction_id=1404") == "5678"
    assert json.loads(sql("SELECT counterparty_account_attrs FROM cash_entries WHERE root_transaction_id=1404")) == ["tail"]
    assert json.loads(sql("SELECT manual_fields FROM cash_entries WHERE root_transaction_id=1404")) == ["counterparty_account"]
