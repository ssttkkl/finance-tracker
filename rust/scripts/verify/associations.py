"""在独立空库通过真实 CLI 准备数据，验证流水关联搜索。"""
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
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
    when = "2020-01-01 16:00:00.000000+00:00"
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
    try:
        sql(f"""INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,
                operation_kind,context_kind,context_digest,result_summary,created_at)
            SELECT 'receipt','{workspace}',id,'retired','{'a'*64}','import','write_set','{'b'*64}','{{}}',CURRENT_TIMESTAMP
            FROM users""")
    except (sqlite3.IntegrityError, subprocess.CalledProcessError) as error:
        detail = error.stderr if pg else str(error)
        assert "ck_cash_mutation_receipt_context_kind" in detail, detail
    else:
        raise AssertionError("数据库接受了客户端写集收据")
    seed(1099, "-100", origin="manual")
    seed(1100, "-100", state="draft")
    seed(1101, "-100")
    # 复制一笔合法流水的必填字段，只改变写入来源。
    for column, value in [("", ""), (",record_origin", ",'legacy'")]:
        try:
            sql(f"""INSERT INTO cash_transactions(workspace_id,account_id,amount,currency,occurred_at,
                    created_at,record_type,record_subtype{column})
                SELECT workspace_id,account_id,amount,currency,occurred_at,created_at,record_type,record_subtype{value}
                FROM cash_transactions WHERE id=1101""")
        except (sqlite3.IntegrityError, subprocess.CalledProcessError) as error:
            detail = error.stderr if pg else str(error)
            assert "record_origin" in detail, detail
        else:
            raise AssertionError(f"数据库接受了不受支持的流水来源 {value or '缺省'}")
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
        capture = dict(backend=backend, workspace=workspace, status=200, body=page)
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
              occurred_at,created_at,record_type,record_origin,note)
           SELECT 20000+i,'{workspace}',{account},'provider-v1:{'0'*59}'||(20000+i),
              'bank','-100','CNY',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'consumption','import','cost-'||i FROM n;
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

    def mutation(path, data=None, key=None, status=200, scope=True):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        headers = {"Authorization": "Bearer "+token, "Content-Type":"application/json","x-ft-workspace-id":workspace}
        if not scope:
            del headers["x-ft-workspace-id"]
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

    def capture_plan(label, plan, previews, key):
        if not os.environ.get("FT_PAGE_FIXTURES"):
            return save(plan, key)
        path = "plans/"+plan["plan_id"]
        current = mutation(path)
        assert current == plan
        items = [mutation(path+"/items/"+row["preview_item_id"]) for row in current["items"]]
        receipt = save(plan, key)
        sample = dict(backend=backend, workspace=workspace, plan=current, key=key,
                      previews=[dict(request=request, body=body) for request, body in previews],
                      items=items, receipt=receipt)
        (directory / (label+".json")).write_text(json.dumps(sample))
        return receipt

    def snapshot():
        return [sql("SELECT count(*) FROM "+table) for table in (
            "transaction_relations", "cash_entries", "cash_mutation_receipts", "cash_mutation_results"
        )] + [sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'"), sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1302")]

    sql(f"""INSERT INTO transaction_relations
        (workspace_id,kind,primary_transaction_id,secondary_transaction_id,primary_component_id,secondary_component_id,
         anchor_transaction_id,anchor_component_id,primary_role,secondary_role,applied_amount,state,decision_reason)
        VALUES ('{workspace}','refund_offset',1301,1302,6301,6302,1301,6301,'expense','refund','40','ignored','rejected');""")
    assert "1302" in ids(search(1301,kind="refund_offset"))
    initial = snapshot()
    candidates = cli("cash","candidates","1301","--kind","refund_offset","--workspace",workspace,"--json")
    row = next(row for row in candidates["items"] if row["transaction_id"] == "1302")
    assert row["component_choices"] == [dict(anchor_component_id="6301",target_component_id="6302")]
    assert row["row_revision"] == "1" and "ledger_seq" not in row
    source = Path(temp)/"relation.json"
    source.write_text(json.dumps(proposal()))
    proposed = cli("cash","edit","--input",str(source),"--json")
    assert proposed["can_commit"] and proposed["items"][0]["display"]["amount"]=="-60"
    assert cli("cash","plan",proposed["plan_id"],"--json")==proposed and snapshot()==initial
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
    manual = proposal(anchor=1302, target=1301)
    plan = preview(manual)
    def fail_receipt(plan,key):
        sql("""CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'receipt failure'; END $$;
                CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts FOR EACH ROW EXECUTE FUNCTION fail_receipt();"""
            if pg else """CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts
                BEGIN SELECT RAISE(ABORT, 'receipt failure'); END;""")
        save(plan,key,status=503)
        sql("DROP TRIGGER fail_receipt ON cash_mutation_receipts; DROP FUNCTION fail_receipt()" if pg else "DROP TRIGGER fail_receipt")
    fail_receipt(plan,"add-relation")
    assert snapshot() == initial
    receipt = capture_plan("manual-plan", plan, [(manual, plan)], "add-relation")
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

    for i in (1501, 1503, 1505, 1511):
        seed(i, "-25")
        seed(i+1, "25", "refund")
        sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
            anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
            primary_role,secondary_role,applied_amount,created_by,state,active,decision_source)
            VALUES ('{workspace}','refund_offset',{i},{i+1},{i},{i+5000},{i+5001},{i+5000},
                    'expense','refund','25','matcher','draft',true,'rule');
            INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,
                candidate_component_id,expected_row_revision,evidence,validity)
            SELECT workspace_id,id,primary_transaction_id,primary_component_id,1,'{{}}','valid'
                FROM transaction_relations WHERE primary_transaction_id={i}
            UNION ALL SELECT workspace_id,id,secondary_transaction_id,secondary_component_id,1,'{{}}','valid'
                FROM transaction_relations WHERE primary_transaction_id={i};""".replace(
                "1,'{}','valid'", "1,'{}'::json,'valid'" if pg else "1,'{}','valid'"))
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
           counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
           SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id FROM cash_transactions
           WHERE id BETWEEN 1501 AND 1512;
           INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
           SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1501 AND 1512;""")

    def decide(i, choice=None, action="accept", **extra):
        return dict(intent="maintain_relations",transaction_id=str(i),expected_revision=1,patch={},
                    relation_choices=[] if not choice else [dict(suggestion_id=choice, action=action, **extra)])

    def suggestions(i):
        view = preview(decide(i))
        assert not view["can_commit"]
        return detail(view)["relation_choices"]

    sql("UPDATE cash_transactions SET occurred_at='2020-01-02T00:00:00+08:00' WHERE id=1501")
    sql("UPDATE transaction_relations SET anchor_component_id=NULL WHERE primary_transaction_id=1501")
    invalid_anchor, = suggestions(1501)
    assert invalid_anchor["allowed_actions"]==["ignore"]
    sql("UPDATE transaction_relations SET anchor_component_id=6501 WHERE primary_transaction_id=1501")
    before = snapshot()
    first, = suggestions(1501)
    second, = suggestions(1502)
    suggestion = first["suggestion_id"]
    assert suggestion == second["suggestion_id"] and set(first["allowed_actions"]) == {"accept","ignore"}
    assert {ref["transaction_id"] for ref in first["member_refs"]} == {"1501","1502"}
    assert snapshot() == before
    preview(decide(1503, suggestion),409)
    preview(decide(1501,suggestion,"ignore",common_fields={"note":"abc"}),400)
    preview(dict(decide(1501),relation_choices=[[suggestion,"accept",None]]),400)
    preview(dict(decide(1501,suggestion),relation_additions=proposal()["relation_additions"]),400)
    accepted = preview(decide(1502,suggestion))
    assert accepted["can_commit"] and accepted["items"][0]["display"]["amount"]=="0",accepted
    assert len(detail(accepted)["members"]) == 2
    rejected = preview(decide(1501,suggestion,"ignore"))
    assert rejected["item_counts"]==dict(confirmed=2,pending=0)
    assert {row["preview_item_id"] for row in rejected["items"]}=={"1501","1502"}
    assert mutation("plans/"+rejected["plan_id"]+"/items/1502")["members"][0]["transaction_id"]=="1502"
    assert snapshot()==before
    sql("UPDATE workspace_memberships SET role='viewer'")
    save(accepted,"denied",403)
    sql("UPDATE workspace_memberships SET role='admin'")
    fail_receipt(accepted,"take-suggestion")
    assert snapshot()==before
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1501")=="draft"
    assert sql("SELECT count(*) FROM cash_relation_candidates WHERE candidate_transaction_id IN (1501,1502) AND validity='valid'")=="2"
    saved = save(accepted, "take-suggestion")
    assert saved["summary"]["relations_confirmed"] == 1 and saved==save(accepted,"take-suggestion")
    save(rejected,"too-late",409)
    assert not any("ignore" in choice["allowed_actions"] for choice in suggestions(1501))
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1501")=="confirmed"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN (1501,1502)")=="1"
    assert sql("SELECT count(*) FROM cash_relation_candidates WHERE candidate_transaction_id IN (1501,1502) AND validity='valid'")=="0"
    suggestion = suggestions(1503)[0]["suggestion_id"]
    outdated = preview(decide(1503,suggestion))
    sql("UPDATE cash_relation_candidates SET validity='stale' WHERE candidate_transaction_id=1504")
    before = snapshot()
    save(outdated,"expired-candidate",409)
    preview(decide(1503,suggestion),409)
    assert before==snapshot()
    limited, = suggestions(1503)
    assert limited["allowed_actions"]==["ignore"]
    seed(1507,"-25")
    sql(f"""INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            VALUES ('{workspace}',1507,'e-1503','{{}}','[]');
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
            anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
            primary_role,secondary_role,applied_amount,state)
            VALUES ('{workspace}','payment_mirror',1503,1507,1503,6503,6507,6503,'expense','expense','25','confirmed');
        INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
            VALUES('{workspace}',1507,'split-missing','allocation_missing','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);""")
    rejected = preview(decide(1503,limited["suggestion_id"],"ignore"))
    assert rejected["can_commit"] and rejected["item_counts"]==dict(confirmed=1,pending=1)
    sql("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE primary_transaction_id=1503 AND state='confirmed'")
    save(rejected,"relation-changed",409)
    rejected=preview(decide(1504,suggestions(1504)[0]["suggestion_id"],"ignore"))
    sql("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE primary_transaction_id=1503 AND state='confirmed'")
    save(rejected,"other-side-changed",409)
    rejected=preview(decide(1503,suggestions(1503)[0]["suggestion_id"],"ignore"))
    saved = save(rejected,"reject-stale")
    assert saved["needs_attention_count"]==0 and saved["pending_item_count"]==1
    assert saved["summary"]["relations_ignored"]==1 and saved==save(rejected,"reject-stale")
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1503 AND kind='refund_offset'")=="ignored"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN (1503,1504)")=="2"
    assert not suggestions(1504)
    sql("""UPDATE cash_entries SET manual_fields='["note"]',note=id,revision=revision+1 WHERE id IN ('e-1505','e-1506')""")
    suggestion = suggestions(1505)[0]["suggestion_id"]
    problem = preview(decide(1505,suggestion))
    assert not problem["can_commit"] and detail(problem)["relation_choices"][0]["common_field_conflicts"]["note"]
    plan = preview(decide(1505,suggestion,common_fields={"note":"e-1506"}))
    assert plan["can_commit"]
    sql("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE primary_transaction_id=1505")
    save(plan,"expired-relation",409)
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1505")=="draft"
    print("单条建议接受、拒绝、冲突和过期通过")

    bill=Path(temp)/'suggestion.csv'
    bill.write_text('''微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2026-07-01 08:00:00,转账,银行,转账,支出,421.00,零钱,已支付,TX01,T1,
2026-07-02 09:00:00,转账,银行,转账,收入,421.00,零钱,已收款,TX02,T2,
''')
    cli("import","run",str(bill),"--account-id",account)
    anchor=sql("SELECT primary_transaction_id FROM transaction_relations WHERE kind='transfer_pair' AND created_by='matcher'")
    matched, = suggestions(anchor)
    transfer=preview(decide(anchor,matched["suggestion_id"]))
    with ThreadPoolExecutor(max_workers=2) as pool:
        pair=list(pool.map(lambda _:save(transfer,"take-transfer"),range(2)))
    assert pair[0]==pair[1]
    assert sql("SELECT CAST(applied_amount AS TEXT) FROM transaction_relations WHERE kind='transfer_pair' AND created_by='matcher'")=="0"
    print("真实转账建议并发确认只生效一次")

    # 改选另一笔退款。原建议、原对侧和新组合在同一次提交中生效。
    seed(1588,"10","refund")
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
           counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
           SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id FROM cash_transactions WHERE id=1588;
           INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
           SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id=1588;""")
    def replace_target(**options):
        request=proposal(1505,1588,**options)
        request["relation_choices"]=decide(1505,suggestions(1505)[0]["suggestion_id"],"ignore")["relation_choices"]
        return request

    # 新选择已有另一条待确认关系，补入端点之外的候选后不得单独替换。
    sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
            anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
            primary_role,secondary_role,applied_amount,state)
            VALUES ('{workspace}','refund_offset',1505,1588,1505,6505,6588,6505,'expense','refund','10','draft')""")
    prior=sql("SELECT id FROM transaction_relations WHERE secondary_transaction_id=1588")
    old=preview(replace_target())
    for candidate in (1505,1588,1506):
        sql(f"""INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,
                candidate_component_id,expected_row_revision,evidence,validity)
                VALUES ('{workspace}',{prior},{candidate},{5000+candidate},1,'{{}}','valid')""")
    assert "1588" not in ids(search(1505,kind="refund_offset"))
    preview(replace_target(),422)
    save(old,"new-alternative",409)
    assert sql(f"SELECT count(*) FROM cash_relation_candidates WHERE relation_id={prior} AND validity='valid'")=="3"
    sql(f"DELETE FROM transaction_relations WHERE id={prior}")
    before=snapshot()
    command=replace_target()
    old=preview(command)
    assert old["can_commit"] and old["item_counts"]==dict(pending=0,confirmed=2)
    assert [row["display"]["amount"] for row in old["items"]]==["-15","25"]
    assert {c["action"] for c in detail(old)["relation_choices"]}=={"accept","ignore"}
    preview(replace_target(kind="payment_mirror"),400)
    preview(replace_target(expected_target_revision=2),409)
    preview(dict(command,transaction_id="1501"),409)
    assert snapshot()==before
    sql("UPDATE cash_entries SET revision=revision+1 WHERE id='e-1506'")
    save(old,"old-opposite",409)
    preview(command,409)
    sql("""UPDATE cash_entries SET manual_fields='["note"]',note='新备注',revision=revision+1 WHERE id='e-1588'""")
    conflict=preview(replace_target())
    assert not conflict["can_commit"]
    save(conflict,"missing-value",409)
    resolved=preview(replace_target(common_fields=dict(note="新备注")))
    assert resolved["can_commit"]
    fail_receipt(resolved,"replace")
    assert snapshot()==before
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1505")=="draft"
    saved=save(resolved,"replace")
    assert saved==save(resolved,"replace") and saved["projection_version"]==int(before[4])+1
    assert saved["summary"]["relations_ignored"]==1 and saved["summary"]["relations_confirmed"]==1
    assert saved["pending_item_count"]==saved["needs_attention_count"]==0
    assert sql(f"SELECT count(*) FROM cash_mutation_results WHERE result_kind='relation' AND receipt_id='{saved['receipt_id']}'")=="2"
    assert sql("SELECT state FROM transaction_relations WHERE secondary_transaction_id=1506")=="ignored"
    assert sql("SELECT state FROM transaction_relations WHERE secondary_transaction_id=1588")=="confirmed"
    assert sql("SELECT note FROM cash_entries WHERE root_transaction_id=1506")=="e-1506"
    assert sql("SELECT note FROM cash_entries WHERE root_transaction_id=1505")=="新备注"
    assert not suggestions(1506)
    print("改选其他流水、完整结果、冲突、失效和原子回滚通过")

    # 从搜索结果重新选到原备选，忽略旧建议和人工确认同一对现金部分。
    same=proposal(1511,1512)
    same["relation_choices"]=decide(1511,suggestions(1511)[0]["suggestion_id"],"ignore")["relation_choices"]
    plan=preview(same)
    assert plan["item_counts"]==dict(confirmed=1,pending=0)
    save(plan,"same-again")
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1511 AND active")=="confirmed"
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1511 AND NOT active")=="ignored"

    def removals(i):
        return [row for row in suggestions(i) if "remove" in row["allowed_actions"]]

    # 一笔全额退款，拆开后各自显示流水金额，原收支身份保留。
    choices=removals(1502)
    assert len(choices)==1,choices
    remove=choices[0]
    assert remove["split_field_diffs"]==[] and len(remove["relation_ids"])==1
    cmd=decide(1502,remove["suggestion_id"],"remove")
    before=snapshot()
    detached=preview(cmd)
    assert detached["can_commit"] and len(detached["items"])==2
    assert {i["display"]["amount"] for i in detached["items"]}=={"-25","25"}
    assert before==snapshot()
    preview(decide(1501,remove["suggestion_id"],"accept",inherit_common_fields=False),400)
    preview(decide(1502,remove["suggestion_id"],"remove",common_fields={}),400)
    preview(dict(cmd,transaction_id="1302"),409)
    preview(dict(cmd,relation_additions=proposal()["relation_additions"]),400)
    sql("UPDATE workspace_memberships SET role='viewer'")
    save(detached,"split",403)
    sql("UPDATE workspace_memberships SET role='admin'")
    fail_receipt(detached,"split")
    assert before==snapshot()
    assert sql("SELECT count(*) FROM transaction_relations WHERE primary_transaction_id=1501 AND active")=="1"
    with ThreadPoolExecutor(max_workers=2) as pool:
        pair=list(pool.map(lambda _:save(detached,"split"),range(2)))
    assert pair[0]==pair[1] and pair[0]["summary"]["relations_removed"]==1
    assert mutation("resolve",dict(plan_id=detached["plan_id"],idempotency_key="split"))["receipt"]==pair[0]
    assert sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1501")=="e-1501"
    assert sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1502")!="e-1501"
    assert sql("SELECT decision_reason FROM transaction_relations WHERE primary_transaction_id=1501 AND NOT active")=="user_removed"
    assert not removals(1502)
    preview(cmd,409)
    print("移除退款关联、只读预览、原键重放和失败回滚通过")

    # 组合中有两笔退款和一笔同笔支付。仅移除同笔支付时保留两笔退款。
    sql("""UPDATE cash_entry_members SET standalone_values='{"note":"合并前备注"}',
        standalone_manual_fields='["note"]' WHERE transaction_id=1305;
        UPDATE cash_entry_members SET standalone_values='{"counterparty":"独立商家"}',
        standalone_manual_fields='["counterparty"]' WHERE transaction_id=1302;
        UPDATE cash_entries SET counterparty=(SELECT counterparty FROM cash_transactions WHERE id=1301),
        manual_fields='["note","counterparty"]',revision=revision+1 WHERE root_transaction_id=1301;""")
    def mirror_removal():
        return next(x for x in removals(1305) if x["kind"]=="payment_mirror")
    choice=mirror_removal()
    assert any(x["restored"]=="独立商家" and x["field"]=="counterparty" and
               x["member_refs"]==[{"transaction_id":"1302"}] for x in choice["split_field_diffs"]),choice
    assert {"原付款","合并前备注","退款"} <= {x["restored"] for x in choice["split_field_diffs"] if x["field"]=="note" and x["current"]==""}
    preview(decide(1305,choice["suggestion_id"],"remove"),422)
    def split_mirror(inherit):
        return preview(decide(1305,mirror_removal()["suggestion_id"],"remove",inherit_common_fields=inherit))
    inherited=split_mirror(True)
    assert all(x["display"]["note"]=="" for x in inherited["items"])
    sql("""UPDATE cash_entry_members SET standalone_values='{"note":"新的独立备注"}' WHERE transaction_id=1305""")
    save(inherited,"stale-standalone",409)
    preview(decide(1305,choice["suggestion_id"],"remove",inherit_common_fields=True),409)
    restored=split_mirror(False)
    assert {(x["display"]["note"],x["display"]["amount"]) for x in restored["items"]}=={("原付款","0"),("新的独立备注","-100")}
    save(restored,"restore-fields")
    assert sql("SELECT note FROM cash_entries WHERE root_transaction_id=1305")=="新的独立备注"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN(1301,1302,1303)")=="1"
    assert sql("SELECT note FROM cash_transactions WHERE id=1301")=="原付款"

    # 联合移除只处理活动边。即使合并手填值被清空，也能保留这次清空。
    sql("""UPDATE transaction_relations SET decision_group_id='both-refunds' WHERE primary_transaction_id=1301 AND kind='refund_offset';
           UPDATE cash_entries SET manual_fields='["note"]',note='',revision=revision+1 WHERE root_transaction_id=1301""")
    group,=removals(1302)
    assert len(group["relation_ids"])==len(group["relations"])==2
    assert {m["transaction_id"] for m in group["member_refs"]}=={"1301","1302","1303"}
    keep=decide(1302,group["suggestion_id"],"remove",inherit_common_fields=True)
    joined=preview(keep)
    assert len(joined["items"])==3 and all(x["display"]["note"]=="" for x in joined["items"])
    sql("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE active AND secondary_transaction_id=1303")
    save(joined,"stale-group",409)
    preview(keep,409)
    group,=removals(1302)
    joined=preview(decide(1302,group["suggestion_id"],"remove",inherit_common_fields=True))
    assert next(x for x in joined["items"] if x["preview_item_id"]=="1302")["display"]["counterparty"]=="独立商家"
    receipt=save(joined,"split-group")
    assert sql("SELECT counterparty FROM cash_entries WHERE root_transaction_id=1302")=="独立商家"
    assert set(json.loads(sql("SELECT manual_fields FROM cash_entries WHERE root_transaction_id=1302")))=={"note","counterparty"}
    assert set(json.loads(sql("SELECT standalone_manual_fields FROM cash_entry_members WHERE transaction_id=1302")))=={"note","counterparty"}
    assert receipt["summary"]["relations_removed"]==2
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='both-refunds' AND active")=="0"
    assert sql("SELECT count(*) FROM cash_entries WHERE root_transaction_id IN(1301,1302,1303) AND note=''")=="3"
    assert sql("SELECT note FROM cash_transactions WHERE id=1302")=="退款"
    assert json.loads(sql("SELECT standalone_values FROM cash_entry_members WHERE transaction_id=1302"))["note"]==""
    assert "note" in json.loads(sql("SELECT standalone_manual_fields FROM cash_entry_members WHERE transaction_id=1302"))
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='both-refunds' AND decision_reason='rejected'")=="1"
    print("部分移除、联合移除、保留明确清空及恢复独立备注通过")

    # 有手填标记但内容没有改变时，直接预览拆分。成员保存的额外字段不能改写结果金额。
    sql("""UPDATE cash_entries SET manual_fields='["note"]' WHERE root_transaction_id=1511;
           UPDATE cash_entry_members SET standalone_values='{"amount":"9999"}' WHERE transaction_id=1512""")
    same,=removals(1511)
    assert same["split_field_diffs"]==[]
    unpair=preview(decide(1511,same["suggestion_id"],"remove"))
    assert {p["display"]["amount"] for p in unpair["items"]}=={"-25","25"}
    save(unpair,"equal-values")
    assert json.loads(sql("SELECT standalone_values FROM cash_entry_members WHERE transaction_id=1512"))["amount"]=="9999"

    # 保留手填账号时也要保留相配的属性，不为原来未标记的属性增加手填保护。
    account_choice,=removals(1404)
    assert {d["field"] for d in account_choice["split_field_diffs"]}=={"counterparty_account","counterparty_account_attrs"}
    account_plan=preview(decide(1404,account_choice["suggestion_id"],"remove",inherit_common_fields=True))
    save(account_plan,"inherit-account")
    for tid in (1404,1405):
        query=f" FROM cash_entries WHERE root_transaction_id={tid}"
        assert sql("SELECT counterparty_account"+query)=="5678"
        assert json.loads(sql("SELECT counterparty_account_attrs"+query))==["tail"]
        assert json.loads(sql("SELECT manual_fields"+query))==["counterparty_account"]
    print("相同手填值、来源金额和配套账号属性通过")

    # 一个决定同时影响转账和退款两笔收支，从任一端发起都必须整组解除。
    sql("""UPDATE transaction_relations SET decision_group_id='two-entries', row_revision=row_revision+1
           WHERE active AND state='confirmed' AND primary_transaction_id IN (1401,1505)""")
    joint,=removals(1401)
    other,=removals(1588)
    assert joint["relation_ids"]==other["relation_ids"] and len(joint["relations"])==2
    plan=preview(decide(1588,other["suggestion_id"],"remove",inherit_common_fields=False))
    assert {x["preview_item_id"] for x in plan["items"]}=={"1401","1402","1505","1588"}
    assert [x["preview_item_id"] for x in plan["items"] if x["confirmation_status"]=="pending"]==["1402"]
    before=snapshot()
    fail_receipt(plan,"detach-both")
    assert snapshot()==before
    assert sql("SELECT count(*) FROM transaction_relations WHERE active AND decision_group_id='two-entries'")=="2"
    result=save(plan,"detach-both")
    assert result["summary"]["relations_removed"]==2 and result["pending_item_count"]==1
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN (1401,1402,1505,1588)")=="4"
    assert sql("SELECT count(*) FROM transaction_relations WHERE active AND decision_group_id='two-entries'")=="0"
    print("跨收支联合移除、待处理状态和回滚通过")

    # 只有父流水的建议没有可直接接受的对侧。不虚构第二条流水。
    seed(1601,"-63")
    seed(1602,"63","refund")
    seed(1603,"-51")
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
            counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
        FROM cash_transactions WHERE id BETWEEN 1601 AND 1603;
        INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1601 AND 1603;
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id)
        SELECT workspace_id,'refund_offset',id,id FROM cash_transactions WHERE id IN(1601,1603);""")
    before=snapshot()
    open_choice,=suggestions(1601)
    assert open_choice["allowed_actions"]==["ignore"] and open_choice["candidates"]==[]
    assert open_choice["member_refs"]==open_choice["relations"][0]["member_refs"]==[{"transaction_id":"1601"}]
    preview(decide(1601,open_choice["suggestion_id"]),409)
    preview(decide(1602,open_choice["suggestion_id"],"ignore"),409)
    rejected=preview(decide(1601,open_choice["suggestion_id"],"ignore"))
    assert rejected["item_counts"]==dict(confirmed=1,pending=0)
    assert snapshot()==before
    sql("""INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,
            candidate_component_id,expected_row_revision,evidence,validity)
            SELECT workspace_id,id,1602,6602,1,'{}','valid' FROM transaction_relations WHERE primary_transaction_id=1601""")
    save(rejected,"has-candidate",409)
    assert not suggestions(1601)
    sql("DELETE FROM cash_relation_candidates WHERE candidate_transaction_id=1602")
    sql("UPDATE transaction_relations SET decision_group_id='paired' WHERE primary_transaction_id=1601")
    save(rejected,"joined-group",409)
    assert not suggestions(1601)
    sql("UPDATE transaction_relations SET decision_group_id=NULL,secondary_transaction_id=1602 WHERE primary_transaction_id=1601")
    save(rejected,"bound",409)
    sql("UPDATE transaction_relations SET secondary_transaction_id=NULL,row_revision=row_revision+1 WHERE primary_transaction_id=1601")
    open_choice,=suggestions(1601)
    assert "1602" in ids(search(1601,kind="refund_offset",query="商家1602"))
    chosen=proposal(1601,1602)
    chosen["relation_choices"]=decide(1601,open_choice["suggestion_id"],"ignore")["relation_choices"]
    selected=preview(chosen)
    assert selected["can_commit"] and selected["item_counts"]==dict(confirmed=1,pending=0)
    assert len(detail(selected)["members"])==2 and len(selected["items"])==1
    fail_receipt(selected,"choose-open")
    assert before==snapshot()
    receipt=save(selected,"choose-open")
    assert receipt==save(selected,"choose-open") and receipt["summary"]["relations_confirmed"]==1
    assert receipt["summary"]["relations_ignored"]==1
    assert sql("SELECT count(*) FROM transaction_relations WHERE primary_transaction_id=1601 AND state='ignored' AND secondary_transaction_id IS NULL")=="1"
    remaining,=suggestions(1603)
    alone=preview(decide(1603,remaining["suggestion_id"],"ignore"))
    assert save(alone,"ignore-open")["pending_item_count"]==0 and not suggestions(1603)
    print("无对侧建议、忽略、过期、同类补选和回滚通过")

    # 搜索用例只准备了流水，来源读取要求整个工作区的收支投影完整。
    previous=(workspace,account)
    cli("workspace","create","--name","备选")
    workspace=sql("SELECT id FROM workspaces WHERE name='备选'")
    cli("workspace","use",workspace)
    cli("account","create","--name","备选零钱")
    account=sql(f"SELECT id FROM accounts WHERE workspace_id='{workspace}'")
    sql(f"""UPDATE accounts SET currencies='["CNY"]' WHERE id={account}""")

    def source_relations(tid):
        entry=sql(f"SELECT entry_id FROM cash_entry_members WHERE transaction_id={tid}")
        conn=http.client.HTTPConnection(server.hostname,server.port,timeout=10)
        headers={"Authorization":"Bearer "+token,"Content-Type":"application/json","x-ft-workspace-id":workspace}
        conn.request("POST","/api/v1/cash-ledger/sources",json.dumps(dict(projection_id="cash-entry:"+entry)),headers)
        response=conn.getresponse()
        body=json.loads(response.read())
        conn.close()
        assert response.status==200,response.status
        return next(member["relations"] for member in body["members"] if member["id"]==str(tid))

    # 退款从两笔消费中选一笔。候选不占用收支，选择仅绑定当前证据。
    for i in (1701,1702):
        seed(i,"-75")
    seed(1703,"30","refund")
    seed(1704,"60","income")
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
            counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
        FROM cash_transactions WHERE id BETWEEN 1701 AND 1704;
        INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1701 AND 1704;
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id,primary_component_id,anchor_component_id)
        SELECT workspace_id,'refund_offset',id,id,id+5000,id+5000 FROM cash_transactions WHERE id=1703;
        INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
            expected_row_revision,evidence,validity)
        SELECT r.workspace_id,r.id,t.id,t.id+5000,t.row_revision,'{}','valid'
        FROM transaction_relations r JOIN cash_transactions t ON t.workspace_id=r.workspace_id
        WHERE r.primary_transaction_id=1703 AND t.id BETWEEN 1701 AND 1704 ORDER BY t.id;""")
    def alternatives():
        choice,=suggestions(1703)
        assert "accept" in choice["allowed_actions"]
        return choice,{next(m["transaction_id"] for m in c["member_refs"] if m["transaction_id"]!="1703"):c["candidate_id"]
            for c in choice["candidates"]}
    before=snapshot()
    choice,options=alternatives()
    assert options.keys()=={"1701","1702"} and len(set(options.values()))==2
    group_id=choice["suggestion_id"]
    preview(decide(1703,group_id),409)
    preview(decide(1703,group_id,candidate_id="candidate_"+"a"*40),409)
    preview(decide(1703,group_id,"ignore",candidate_id=options["1702"]),400)
    preview(decide(1701,group_id,candidate_id=options["1702"]),409)
    request=decide(1703,group_id,candidate_id=options["1702"])
    previewed=preview(request)
    assert previewed["items"][0]["display"]["amount"]=="-45"
    assert detail(previewed)["relation_choices"][0]["candidate_id"]==options["1702"]
    assert snapshot()==before
    sql("UPDATE cash_relation_candidates SET validity='stale' WHERE candidate_transaction_id=1701")
    save(previewed,"old-candidates",409)
    assert not source_relations(1701),source_relations(1701)
    preview(request,409)
    choice,options=alternatives()
    assert options.keys()=={"1702"}
    current=decide(1703,choice["suggestion_id"],candidate_id=options["1702"])
    ready=preview(current)
    fail_receipt(ready,"pick-spending")
    assert before==snapshot()
    assert sql("SELECT state FROM transaction_relations WHERE primary_transaction_id=1703")=="draft"
    receipt=save(ready,"pick-spending")
    assert receipt==save(ready,"pick-spending") and receipt["summary"]["relations_confirmed"]==1
    assert receipt["pending_item_count"]==0
    assert sql("""SELECT count(*) FROM transaction_relations WHERE anchor_transaction_id=1703 AND
        primary_transaction_id=1702 AND primary_component_id=6702 AND primary_role='expense' AND secondary_role='refund'
        AND secondary_transaction_id=1703 AND secondary_component_id=6703 AND state='confirmed' AND active""")=="1"
    assert sql("SELECT count(*) FROM cash_relation_candidates WHERE candidate_transaction_id BETWEEN 1701 AND 1704 AND validity='valid'")=="0"
    assert sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1701")=="e-1701"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN(1702,1703)")=="1"
    for tid in (1701,1704):
        assert not source_relations(tid)
    for tid in (1702,1703):
        active,=source_relations(tid)
        assert active["state"]=="confirmed" and active["active"]
    print("选择退款对应的消费、无效备选、证据过期、原子回滚和重放通过")

    # 已经有推荐对象的建议也要展示全部合法备选。退款或消费均可为固定端。
    for start in (1720,1730,1740,1800,1750):
        last=start+(21 if start==1800 else 2)
        expense=start==1730
        seed(start,"-75" if expense else "30","consumption" if expense else "refund")
        for other in range(start+1,last+1):
            seed(other,"30" if expense else "-75","refund" if expense else "consumption")
        a,b=(start,start+1) if expense else (start+1,start)
        sql(f"""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
            SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
            FROM cash_transactions WHERE id BETWEEN {start} AND {last};
            INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            SELECT workspace_id,id,'e-'||id,'{{}}','[]' FROM cash_transactions WHERE id BETWEEN {start} AND {last};
            INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
                anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
                primary_role,secondary_role,applied_amount,created_by,state,active,decision_source)
            VALUES ('{workspace}','refund_offset',{a},{b},{start},{a+5000},{b+5000},{start+5000},
                    'expense','refund','30','matcher','draft',true,'rule');
            INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                expected_row_revision,evidence,validity)
            SELECT r.workspace_id,r.id,t.id,t.id+5000,t.row_revision,'{{}}','valid'
            FROM transaction_relations r JOIN cash_transactions t ON t.workspace_id=r.workspace_id
            WHERE r.primary_transaction_id={a} AND t.id BETWEEN {start} AND {last} ORDER BY t.id DESC;""")
        def bound_options():
            group,=suggestions(start)
            values={next(int(m["transaction_id"]) for m in c["member_refs"] if int(m["transaction_id"])!=start):c["candidate_id"]
                    for c in group["candidates"]}
            return group["suggestion_id"],values
        key,values=bound_options()
        if start==1800:
            source.write_text(json.dumps(decide(start)))
            plan = cli("cash", "edit", "--input", str(source), "--json")
            item, = plan["items"]
            view = cli("cash", "plan", plan["plan_id"], "--item", item["preview_item_id"], "--json")
            option, = view["relation_choices"]
            assert option["suggestion_id"] == key
            assert {c["candidate_id"] for c in option["candidates"]} == set(values.values())
            assert len(values)==20 and start+1 in values,values.keys()
            continue
        assert values.keys()=={start+1,start+2}
        if start in (1720,1750):
            sql(f"UPDATE cash_relation_candidates SET validity='stale' WHERE candidate_transaction_id={last}")
            if start==1750:
                save(preview(decide(start,bound_options()[0],"ignore")),"ignore-stale-option")
                assert not suggestions(start)
                continue
            preview(decide(start,key,candidate_id=values[last]),409)
            sql("UPDATE cash_relation_candidates SET validity='valid' WHERE candidate_transaction_id=1722")
        preview(decide(start,key),409)
        preview(decide(start+1,key,candidate_id=values[start+2]),409)
        assert str(start+1) not in ids(search(start,kind="refund_offset"))
        original=preview(decide(start,key,candidate_id=values[start+1]))
        assert original["item_counts"]==dict(confirmed=1,pending=0)
        if start==1730:
            save(original,"bound-original")
            assert sql(f"SELECT secondary_transaction_id FROM transaction_relations WHERE primary_transaction_id={start} AND state='confirmed'")==str(start+1)
        elif start==1740:
            rejected=preview(decide(start,key,"ignore"))
            assert rejected["item_counts"]==dict(confirmed=2,pending=0)
            save(rejected,"bound-ignore")
            assert not suggestions(start)
            assert sql(f"SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id BETWEEN {start} AND {last}")=="3"
        else:
            changed=preview(decide(start,key,candidate_id=values[start+2]))
            assert [r["display"]["amount"] for r in changed["items"]]==["-45","-75"]
            assert changed["item_counts"]==dict(confirmed=2,pending=0)
            sql("UPDATE cash_entries SET revision=revision+1 WHERE id='e-1721'")
            save(changed,"bound-expired",409)
            key,values=bound_options()
            changed=preview(decide(start,key,candidate_id=values[start+2]))
            before=snapshot()
            fail_receipt(changed,"bound-switch")
            assert snapshot()==before
            assert sql("SELECT primary_transaction_id FROM transaction_relations WHERE secondary_transaction_id=1720 AND state='draft'")=="1721"
            receipt=save(changed,"bound-switch")
            assert receipt==save(changed,"bound-switch") and receipt["pending_item_count"]==0
            assert sql("SELECT primary_transaction_id FROM transaction_relations WHERE secondary_transaction_id=1720 AND state='confirmed'")=="1722"
            assert sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id=1721")=="e-1721"
            assert not source_relations(1721)
        assert sql(f"SELECT count(*) FROM cash_relation_candidates WHERE candidate_transaction_id BETWEEN {start} AND {last} AND validity='valid'")=="0"
    print("已配对建议保留推荐、改选、拒绝、原收支过期与回滚通过")

    # 两份消费和退款账单只产生一笔净支出。不能单独接受或拒绝其中一条关联。
    def seed_joint(start,name):
        for i,amount in enumerate(("-75","-75","30","30"),start):
            seed(i,amount,"consumption" if i<start+2 else "refund")
        sql(f"""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
            SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
            FROM cash_transactions WHERE id BETWEEN {start} AND {start+3};
            INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            SELECT workspace_id,id,'e-'||id,'{{}}','[]' FROM cash_transactions WHERE id BETWEEN {start} AND {start+3};
            INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
                anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
                primary_role,secondary_role,applied_amount,decision_group_id,state) VALUES
            ('{workspace}','payment_mirror',{start},{start+1},{start},{start+5000},{start+5001},{start+5000},'expense','expense','75','{name}','draft'),
            ('{workspace}','refund_offset',{start},{start+2},{start},{start+5000},{start+5002},{start+5000},'expense','refund','30','{name}','draft'),
            ('{workspace}','payment_mirror',{start+2},{start+3},{start+2},{start+5002},{start+5003},{start+5002},'refund','refund','30','{name}','draft');
            INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                expected_row_revision,evidence,validity)
            SELECT r.workspace_id,r.id,t.id,t.id+5000,1,'{{}}','valid' FROM transaction_relations r
            JOIN cash_transactions t ON t.workspace_id=r.workspace_id AND t.id IN(r.primary_transaction_id,r.secondary_transaction_id)
            WHERE r.decision_group_id='{name}';""")

    seed_joint(1860,"joint")
    before=snapshot()
    inspect_joint = preview(decide(1863))
    assert not inspect_joint["can_commit"]
    joint,=detail(inspect_joint)["relation_choices"]
    assert joint["allowed_actions"]==["accept","ignore"] and len(joint["relation_ids"])==3,joint
    assert [r["kind"] for r in joint["relations"]]==["payment_mirror","refund_offset","payment_mirror"]
    assert {r["transaction_id"] for r in joint["member_refs"]}=={"1860","1861","1862","1863"}
    key=joint["suggestion_id"]
    for i in range(1860,1863):
        assert suggestions(i)==[joint]
    accepted=preview(decide(1863,key))
    assert accepted["can_commit"] and accepted["items"][0]["display"]["amount"]=="-45",accepted
    assert len(detail(accepted)["members"])==4 and len(accepted["items"])==1
    rejected=preview(decide(1861,key,"ignore"))
    assert rejected["item_counts"]==dict(confirmed=4,pending=0)
    path = "plans/"+rejected["plan_id"]+"/items"
    mutation(path, status=403, scope=False)
    assert mutation(path) == dict(items=rejected["items"], next_cursor=None)
    assert mutation(path+"?confirmation_status=pending") == dict(items=[], next_cursor=None)
    for invalid in ("limit=201", "limit=0", "limit=x", "confirmation_status=other"):
        assert mutation(path+"?"+invalid, status=400)["error"]["code"]=="plan_page_invalid"
    first = mutation(path+"?confirmation_status=confirmed&limit=2")
    cursor = first["next_cursor"]
    assert first["items"] == rejected["items"][:2] and cursor
    last = mutation(path+"?confirmation_status=confirmed&cursor="+cursor)
    assert last == dict(items=rejected["items"][2:], next_cursor=None)
    for query in ("cursor="+cursor, "confirmation_status=confirmed&cursor=broken"):
        assert mutation(path+"?"+query, status=400)["error"]["code"]=="plan_cursor_invalid"
    mutation("plans/"+accepted["plan_id"]+"/items?confirmation_status=confirmed&cursor="+cursor, status=400)
    assert snapshot()==before
    fail_receipt(accepted,"joint-accept")
    assert before==snapshot()
    sql("UPDATE cash_relation_candidates SET validity='stale' WHERE candidate_transaction_id=1861")
    save(accepted,"joint-stale",409)
    preview(decide(1863,key),409)
    preview(decide(1863,key,"ignore"),409)
    stale, = suggestions(1863)
    assert stale["allowed_actions"] == ["ignore"] and stale["suggestion_id"] != key
    assert stale["member_refs"] == joint["member_refs"] and stale["relations"] == joint["relations"]
    preview(decide(1863,stale["suggestion_id"]),409)
    reject_stale = preview(decide(1863,stale["suggestion_id"],"ignore"))
    assert reject_stale["can_commit"] and len(reject_stale["items"]) == 4
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='joint' AND state='draft'")=="3"
    sql("UPDATE transaction_relations SET row_revision=9223372036854775807 WHERE secondary_transaction_id=1861")
    sql("UPDATE cash_relation_candidates SET validity='valid' WHERE candidate_transaction_id=1861")
    assert not suggestions(1863)
    sql("UPDATE transaction_relations SET row_revision=1,active=false WHERE secondary_transaction_id=1861")
    assert not suggestions(1863)
    save(rejected,"joint-incomplete",409)
    sql("UPDATE transaction_relations SET active=true WHERE secondary_transaction_id=1861")
    save(reject_stale,"joint-changed-back",409)
    receipt = capture_plan("joint-plan", accepted, [
        (decide(1863), inspect_joint), (decide(1863, key), accepted)
    ], "joint-accept")
    assert receipt==save(accepted,"joint-accept") and receipt["summary"]["relations_confirmed"]==3
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='joint' AND state='confirmed'")=="3"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id BETWEEN 1860 AND 1863")=="1"
    assert sql("SELECT count(*) FROM cash_relation_candidates WHERE candidate_transaction_id BETWEEN 1860 AND 1863 AND validity='valid'")=="0"
    seed_joint(1870,"reject-group")
    sql("UPDATE cash_relation_candidates SET expected_row_revision=2 WHERE candidate_transaction_id=1872")
    choice,=suggestions(1871)
    assert choice["allowed_actions"] == ["ignore"]
    assert all(suggestions(i) == [choice] for i in range(1870,1874))
    preview(decide(1871,choice["suggestion_id"]),409)
    rejected=preview(decide(1871,choice["suggestion_id"],"ignore"))
    assert rejected["item_counts"] == dict(confirmed=4,pending=0)
    fail_receipt(rejected,"joint-ignore")
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='reject-group' AND state='draft'")=="3"
    ignored=save(rejected,"joint-ignore")
    assert ignored==save(rejected,"joint-ignore") and ignored["summary"]["relations_ignored"]==3
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='reject-group' AND state='ignored'")=="3"
    assert sql("SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id BETWEEN 1870 AND 1873")=="4"
    assert not suggestions(1870)
    print("联合建议完整成员、净支出、忽略、失效、回放和回滚通过")

    seed(1711,"-80",parts=["-40","-40"])
    seed(1712,"40","refund")
    sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
            counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
        SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
        FROM cash_transactions WHERE id BETWEEN 1711 AND 1712;
        INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
        SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1711 AND 1712;
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id,primary_component_id,anchor_component_id)
        SELECT workspace_id,'refund_offset',id,id,id+5000,id+5000 FROM cash_transactions WHERE id=1712;
        INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
            expected_row_revision,evidence,validity)
        SELECT r.workspace_id,r.id,1711,c.id,1,'{}','valid'
        FROM transaction_relations r JOIN cash_transaction_components c ON c.workspace_id=r.workspace_id
        WHERE r.primary_transaction_id=1712 AND c.cash_transaction_id=1711;""")
    split_choice,=suggestions(1712)
    assert not split_choice["candidates"] and "accept" not in split_choice["allowed_actions"]
    target,=search(1712,kind="refund_offset",query="商家1711")["items"]
    assert len(target["component_choices"])==2,target.keys()
    split_request=proposal(1712,1711, target_component_id="16711")
    split_request["relation_choices"]=decide(1712,split_choice["suggestion_id"],"ignore")["relation_choices"]
    assert save(preview(split_request),"pick-split")["summary"]["relations_confirmed"]==1
    assert sql("SELECT primary_component_id FROM transaction_relations WHERE primary_transaction_id=1711 AND state='confirmed'")=="16711"
    # 同一支付项有三份凭证，两笔都指向第二笔。父流水还含一笔独立的等额付款。
    def check_mirror_balance():
        wallet = str(cli("account", "create", "--name", "核对付款分项")["id"])
        seed(1901, "-60", parts=["-30", "-30"], owner=wallet)
        for tid in (1902, 1903, 1904, 1905):
            seed(tid, "-30", owner=wallet)
        for tid in (1906, 1907):
            seed(tid, "4", "refund", owner=wallet)
        seed(1908, "-20", "transfer_out", "ordinary_transfer", owner=wallet)
        seed(1909, "-0.000000000000000001", owner=wallet)

        def balance():
            row, = cli("account", "show", wallet, "--json")["balances"]
            assert row["currency"] == "CNY"
            return row["balance"]

        assert balance() == "-172.000000000000000001"
        sql(f"""INSERT INTO transaction_relations
            (workspace_id,kind,primary_transaction_id,secondary_transaction_id,primary_component_id,
             secondary_component_id,anchor_transaction_id,anchor_component_id,primary_role,secondary_role,applied_amount,state)
            VALUES
            ('{workspace}','payment_mirror',1901,1902,6901,6902,1901,6901,'expense','expense','30','confirmed'),
            ('{workspace}','payment_mirror',1903,1902,6903,6902,1903,6903,'expense','expense','30','confirmed'),
            ('{workspace}','payment_mirror',1901,1904,6901,6904,1901,6901,'expense','expense','30','draft'),
            ('{workspace}','payment_mirror',1905,1902,6905,6902,1905,6905,'expense','expense','30','ignored'),
            ('{workspace}','payment_mirror',1906,1907,6906,6907,1906,6906,'refund','refund','4','confirmed')""")
        assert balance() == "-116.000000000000000001"
        # 中间的凭证一旦失效，另外两份就没有连通关系。币种大小写沿用关系校验口径。
        sql("UPDATE cash_transactions SET deleted_at=created_at WHERE id=1902")
        assert balance() == "-146.000000000000000001"
        sql("UPDATE cash_transactions SET deleted_at=NULL, state='draft' WHERE id=1902")
        assert balance() == "-146.000000000000000001"
        sql("""UPDATE cash_transactions SET state='posted' WHERE id=1902;
               UPDATE cash_transaction_components SET currency='cny' WHERE id=6902;""")
        assert balance() == "-116.000000000000000001"
        sql("UPDATE transaction_relations SET active=false WHERE primary_transaction_id=1903")
        assert balance() == "-146.000000000000000001"

    check_mirror_balance()

    def check_repayment_charges():
        wallet = str(cli("account", "create", "--name", "还款余额")["id"])
        bank = str(cli("account", "create", "--name", "还款扣款卡")["id"])
        seed(1921, "-100", "repayment", "credit_repayment", owner=wallet, parts=["-70", "-30"])
        sql(f"UPDATE cash_transaction_components SET account_id={bank} WHERE id=16921")
        seed(1922, "-30", owner=bank)
        seed(1923, "-70", owner=wallet)
        seed(1924, "-30", owner=bank)
        seed(1925, "-30", "transfer_out", "ordinary_transfer", owner=bank)
        seed(1926, "-35", parts=["-30", "-5"], owner=bank)
        seed(1927, "30", "refund", owner=bank)
        seed(1928, "-30", "repayment", "credit_repayment", owner=bank)
        seed(1929, "30", "repayment", "credit_repayment", owner=bank)
        sql("""INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
            SELECT 'e-'||id,workspace_id,id,1,note,counterparty,'','[]','[]',id
            FROM cash_transactions WHERE id BETWEEN 1921 AND 1929;
            INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            SELECT workspace_id,id,'e-'||id,'{}','[]' FROM cash_transactions WHERE id BETWEEN 1921 AND 1929;""")

        def balance(owner):
            row, = cli("account", "show", owner, "--json")["balances"]
            return Decimal(row["balance"])

        kind = "payment_mirror"
        assert ids(search(1921, kind=kind)) == ["1922", "1923", "1924"]
        page = cli("cash", "candidates", "1922", "--kind", kind, "--keyword", "商家1921", "--json")
        target, = page["items"]
        assert target["component_choices"] == [dict(anchor_component_id="6922", target_component_id="16921")]
        preview(proposal(1921, 1922, kind), 422)
        for other in [1925, 1926, 1927, 1928, 1929]:
            preview(proposal(1921, other, kind, anchor_component_id="16921"), 422)

        # 从扣款端选择其中一项，金额按整笔还款。重复提交不再扣款。
        sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
                anchor_transaction_id,primary_component_id,secondary_component_id,anchor_component_id,
                primary_role,secondary_role,applied_amount,created_by,state,active,decision_source)
            VALUES ('{workspace}','refund_offset',1922,1927,1922,6922,6927,6922,
                    'expense','refund','30','matcher','draft',true,'rule');
            INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,
                candidate_component_id,expected_row_revision,evidence,validity)
            SELECT r.workspace_id,r.id,t.id,t.id+5000,t.row_revision,'{{}}','valid'
            FROM transaction_relations r JOIN cash_transactions t ON t.workspace_id=r.workspace_id
            WHERE r.primary_transaction_id=1922 AND t.id IN (1922,1927);""")
        pending, = suggestions(1927)
        assert "accept" in pending["allowed_actions"]
        refund_plan = preview(decide(1927, pending["suggestion_id"]))
        assert refund_plan["can_commit"]
        before = (balance(wallet), balance(bank))
        stale = preview(proposal(1921, 1924, kind, anchor_component_id="16921"))
        plan = preview(proposal(1922, 1921, kind, target_component_id="16921"))
        assert plan["can_commit"] and plan["items"][0]["display"]["amount"] == "-100"
        assert (balance(wallet), balance(bank)) == before
        receipt = save(plan, "repayment-bank")
        assert receipt["summary"]["relations_confirmed"] == 1
        assert save(plan, "repayment-bank") == receipt
        assert (balance(wallet), balance(bank)) == (before[0], before[1]+30)
        save(stale, "repayment-stale", 409)
        save(refund_plan, "repayment-stale-refund", 409)
        pending, = suggestions(1927)
        assert pending["allowed_actions"] == ["ignore"]
        assert (balance(wallet), balance(bank)) == (before[0], before[1]+30)
        assert ids(search(1921, kind=kind)) == ["1923"]
        assert "1927" not in ids(search(1922, kind="refund_offset"))
        preview(proposal(1922, 1927), 422)
        preview(proposal(1922, 1924, kind), 422)

        # 另一分项可独立核对。解除两项后再选，验证扣款与抵扣、还款与到账互斥。
        second = preview(proposal(1921, 1923, kind))
        assert second["items"][0]["display"]["amount"] == "-100"
        save(second, "repayment-wallet")
        assert (balance(wallet), balance(bank)) == (before[0]+70, before[1]+30)
        for index, anchor in enumerate([1923, 1922]):
            item, = [choice for choice in removals(anchor) if len(choice["relations"]) == 1
                     and {ref["transaction_id"] for ref in choice["relations"][0]["member_refs"]}
                     == {"1921", str(anchor)}]
            save(preview(decide(anchor, item["suggestion_id"], "remove")), f"detach-repayment-{index}")
            assert balance(wallet) == before[0]
            assert balance(bank) == before[1]+(30 if index == 0 else 0)
        assert (balance(wallet), balance(bank)) == before
        save(preview(proposal(1922, 1927)), "charge-refund")
        assert "1922" not in ids(search(1921, kind=kind))
        assert "1924" in ids(search(1928, kind=kind))
        save(preview(proposal(1928, 1929, "transfer_pair")), "repayment-arrival")
        assert not ids(search(1928, kind=kind))
        preview(proposal(1928, 1924, kind), 422)

    check_repayment_charges()
    workspace,account=previous
    cli("workspace","use",workspace)

    # 预置流水和付款分项时都显式指定了编号，PostgreSQL 的自增序列需要分别跟上。
    if pg:
        for table in ("cash_transactions", "cash_transaction_components"):
            sql(f"SELECT setval(pg_get_serial_sequence('{table}','id'), max(id)) FROM {table}")

    # 使用实际命令分别覆盖交易类型、商品说明、账户以及超时转账。
    def import_rows(name, rows, chosen):
        bill = Path(temp) / (name + ".csv")
        header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        bill.write_text(header+"\n".join(rows)+"\n")
        cli("import","run",str(bill),"--account-id",chosen)

    # 同商户同额消费，只有可唯一证明的原订单才自动抵扣。
    def refund_order(label, first, later, refund, expected, *, sources=None, alipay=False):
        def upload(suffix, rows, nickname):
            path = Path(temp) / f"order-{label}-{suffix}.csv"
            if alipay:
                header = ((f"支付宝账号：{nickname}\n" if nickname else "") +
                          "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n")
            else:
                header = "微信支付账单明细\n"
                if nickname:
                    header += f"微信昵称：[{nickname}]\n"
                header += "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
            path.write_text(header + "\n".join(rows) + "\n", encoding="utf-8")
            cli("import", "run", str(path), "--account-id", account)

        purchase, method, paid = ("购物", "余额", "交易成功") if alipay else ("商户消费", "零钱", "已支付")
        expense = f"2026-06-01 08:00:00,{purchase},{label},早,支出,26,{method},{paid},{first},"
        recent = f"2026-06-02 08:00:00,{purchase},{label},晚,支出,26,{method},{paid},{later},"
        returned = f"2026-06-03 08:00:00,退款,{label},退,收入,26,{method},退款成功,{refund},"
        if sources:
            upload("a", [expense], sources[0])
            upload("b", [recent, returned], sources[1])
        else:
            upload("both", [recent, expense, returned], "test@example.invalid" if alipay else None)
        actual = sql(f"""SELECT a.note || ':' || r.state FROM transaction_relations r
            JOIN cash_transactions a ON a.workspace_id=r.workspace_id AND a.id=r.primary_transaction_id
            JOIN cash_transactions b ON b.workspace_id=r.workspace_id AND b.id=r.secondary_transaction_id
            WHERE b.counterparty='{label}' AND r.kind='refund_offset' AND r.active""")
        assert actual == expected, (label, actual)

    refund_order("微信原单", "WA1,OA1", "WA2,OA2", "RA1,OA1", "早:confirmed")
    refund_order("微信跨批", "WB1,RB1", "WB2,OB2", "RB1,OB1", "早:confirmed", sources=("甲", "甲"))
    refund_order("微信异源", "WC1,OC1", "WC2,OC2", "RC1,OC1", "晚:draft", sources=("乙", "甲"))
    refund_order("微信空号", "WD1,/", "WD2,OD2", "RD1,/", "晚:draft")
    refund_order("支付宝原单", "PAY01,A1", "PAY02,A2", "PAY01_1,R1", "早:confirmed", alipay=True)
    refund_order("支付宝前缀", "PAY03,A3", "PAY04,A4", "PAY031,R2", "晚:draft", alipay=True)

    refund_order("支付宝未知", "PAY05,A5", "PAY06,A6", "PAY05*1,R3", "晚:draft", sources=(None, None), alipay=True)
    refund_order("支付宝星号", "PAY07,A7", "PAY08,A8", "PAY07*1,R4", "早:confirmed", alipay=True)
    refund_order("微信缺来源", "WG1,OG1", "WG2,OG2", "RG1,OG1", "晚:draft", sources=(None, "甲"))
    refund_order("微信多单", "WE1,OE1", "WE2,OE1", "RE1,OE1", "晚:draft")
    refund_order("微信同号不同昵称", "WH1,OH1", "WH2,OH1", "RH1,OH1", "晚:draft", sources=("乙", "甲"))
    refund_order("微信多证", "WF1,OF1", "WF2,RF1", "RF1,OF1", "晚:draft")

    # 找原订单时不能先按金额排除同号的其他消费或退款。
    def ambiguous_order(label, direction, separate, other_account=False):
        paid = f"2026-06-13 10:00:00,商户消费,{label},买,支出,100,零钱,已支付,{label}-paid,{label},"
        returned = f"2026-06-15 10:00:00,退款,{label},退,收入,100,零钱,退款成功,{label}-refund,{label},"
        if direction == "expense":
            second = f"2026-06-13 09:00:00,商户消费,{label},买,支出,30,零钱,已支付,{label}-extra,{label},"
        else:
            second = f"2026-06-14 09:00:00,退款,{label},退,收入,30,零钱,退款成功,{label}-extra,{label},"
        if separate:
            import_rows(label+"-first", [second], card if other_account else account)
        import_rows(label, [paid, returned] if separate else [paid, second, returned], account)
        confirmed = sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE t.counterparty='{label}' AND r.active AND r.state='confirmed'""")
        assert confirmed == ("1" if other_account else "0"), (label,confirmed)

    ambiguous_order("消费重号", "expense", False)
    ambiguous_order("退款重号", "refund", False)
    ambiguous_order("另批消费重号", "expense", True)
    ambiguous_order("另批退款重号", "refund", True)

    # 退回不按同名或金额猜测。双方都引用相同商户单号并不代表原交易编号相同。
    def transfer_return(label, sent, received, date, matched):
        import_rows(label, [
            f"2026-01-01 08:00:00,转账,{label},转出,支出,71,零钱,已退回,{sent},",
            f"{date},转账退回,{label},退回,收入,71,零钱,已退回,{received},",
        ], account)
        count = sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE t.counterparty='{label}' AND r.active""")
        assert count == str(int(matched)), (label, count)
        if matched:
            assert sql(f"""SELECT r.state || ':' || r.primary_role || ':' || r.secondary_role
                FROM transaction_relations r JOIN cash_transactions t
                ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
                WHERE t.counterparty='{label}' AND r.active""") == "confirmed:p2p_out:p2p_in"

    transfer_return("退回同单", "T01,T02", "T02,M02", "2026-03-02 08:00:00", True)
    transfer_return("退回反向", "T03,M03", "T04,T03", "2026-01-02 08:00:00", True)
    transfer_return("退回缺编号", "T05,M05", "T06,M05", "2026-01-02 08:00:00", False)
    transfer_return("退回过期", "T07,T08", "T08,M08", "2026-03-02 08:00:01", False)
    transfer_return("退回同时", "T11,T12", "T12,M12", "2026-01-01 08:00:00", False)
    transfer_return("退回逆序", "T09,T10", "T10,M10", "2026-01-01 07:59:59", False)

    # 同一退回跨批到达，双向都使用原交易编号。旧负向退回仍可与新回款匹配。
    for i, (outgoing_first, historical, status, matched) in enumerate([
        (True, False, "对方已退还", True), (False, False, "已全额退款", True),
        (True, True, "已退回", True), (True, False, "已收钱", False),
    ]):
        label = f"分批退回{i}"
        original = f"2026-01-01 08:00:00,微信红包（单发）,{label},红包,支出,72,零钱,{status},WXsend{i},Msend{i},"
        incoming = f"2026-01-02 08:00:00,微信红包-退款,{label},退回,收入,72,零钱,已全额退款,WXback{i},WXsend{i},"
        if outgoing_first:
            import_rows(label + "out", [original], account)
            if historical:
                sql(f"UPDATE cash_transactions SET record_type='transfer_reversal',record_subtype='not_applicable' WHERE counterparty='{label}'")
        import_rows(label + "in", [incoming], account)
        if not outgoing_first:
            import_rows(label + "out", [original], account)
        kind = "transfer_reversal" if historical else "transfer_out"
        assert sql(f"SELECT record_type FROM cash_transactions WHERE counterparty='{label}' AND CAST(amount AS NUMERIC)<0") == kind
        assert sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE t.counterparty='{label}' AND r.active AND r.state='confirmed' AND r.kind='refund_offset'
            AND r.primary_role='p2p_out' AND r.secondary_role='p2p_in'""") == str(int(matched)), label

    # CLI 明确延后自动抵扣时，以本次预览决定为准。
    order = Path(temp) / "defer.csv"
    order.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                     "2026-04-12 08:00:00,商户消费,文具店,笔,支出,48,零钱,已支付,m01,mm1,\n"
                     "2026-04-12 08:10:00,退款,文具店,退货,收入,48,零钱,退款成功,m02,mm1,\n")
    selected = cli("import", "preview", str(order), "--account-id", account)
    pair = selected["items"][0]["relations"][0]
    assert pair["action"] == "accept" and Decimal(pair["projection"]["amount"]) == 0
    deferred = cli("import", "preview", "--batch-id", selected["batch_id"], "--decide", pair["suggestion_id"] + "=defer")
    assert all(row["relations"][0]["action"] == "defer" for row in deferred["items"])
    cli("import", "confirm", deferred["batch_id"])
    assert sql("""SELECT r.state FROM transaction_relations r JOIN cash_transactions t
        ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id WHERE t.counterparty='文具店' AND r.active""") == "draft"

    import_rows("ordinary",[
        "2026-07-01 08:00:00,商户消费,用例甲,点心,支出,39,零钱,已支付,CS1,M1,",
        "2026-07-01 08:01:00,其他收入,用例甲,奖励,收入,39,零钱,已收款,CS2,M2,",
        "2026-07-01 08:00:00,商户消费,用例乙,晚餐,支出,36,零钱,已支付,CS3,M3,",
        "2026-07-01 08:01:00,其他收入,用例乙,非退款活动,收入,36,零钱,已收款,CS4,M4,",
        "2026-07-01 08:00:00,商户消费,用例丙,晚餐,支出,35,零钱,已支付,CS5,M5,",
        "2026-07-01 08:01:00,转账,用例丙,转账,收入,35,零钱,已收款,CS6,M6,",
        "2026-07-01 08:00:00,转账,用例丁,转账,支出,38,零钱,已支付,CS7,M7,",
        "2026-07-04 08:00:01,转账,用例丁,转账,收入,38,零钱,已收款,CS8,M8,",
        "2026-07-01 08:00:00,商户消费,用例戊,文具,支出,37,零钱,已支付,CS9,M9,",
    ],account)
    for i, kind in enumerate(("微信红包（单发）", "微信红包（群红包）", "群收款", "二维码收款")):
        import_rows(f"ordinary-transfer-{i}",[
            f"2026-07-01 08:00:00,{kind},用例转账{i},午餐,支出,28,零钱,已支付,OUT{i},O{i},",
            f"2026-07-02 08:00:00,退款,用例转账{i},午餐,收入,28,零钱,退款成功,REF{i},R{i},",
        ],account)
    import_rows("top-up",[
        "2026-07-01 08:00:00,零钱充值,用例充值,充值,/,29,零钱,已支付,TOP1,T1,",
        "2026-07-01 08:01:00,转账,用例充值,转账,收入,29,零钱,已收款,TOP2,T2,",
    ],account)
    assert sql("SELECT count(*) FROM cash_transactions WHERE counterparty LIKE '用例转账%' AND record_type='transfer_out'")=="4"
    assert sql("SELECT count(*) FROM cash_transactions WHERE counterparty='用例充值' AND record_type='consumption' AND amount='-29'")=="1"
    sql(f"UPDATE accounts SET active=true WHERE id={card}")
    ambiguous_order("其他账户同号", "refund", True, other_account=True)
    import_rows("other-account",["2026-07-02 08:00:00,退款,用例戊,文具,收入,37,银行卡,退款成功,CS10,M10,"],card)
    def auto_count():
        return sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE t.counterparty LIKE '用例%' AND r.active""")
    assert auto_count()=="0",auto_count()
    assert sql("SELECT record_type FROM cash_transactions WHERE note='非退款活动'")=="income"
    import_rows("pay-later",["2026-07-02 08:00:00,退款,用例己,文具,收入,53.00,零钱,退款成功,CS11,M11,"],account)
    import_rows("paid",["2026-07-01 08:00:00,商户消费,用例己,文具,支出,53,零钱,已支付,CS12,M12,"],account)
    assert auto_count()=="1",auto_count()
    import_rows("returned",[
        "2026-07-01 08:00:00,转账,用例庚,红包,支出,71,零钱,已退回,CS13,M13,",
        "2026-07-01 08:01:00,转账退回,用例庚,红包,收入,71,零钱,已退回,CS14,M14,",
    ],account)
    assert sql("SELECT count(*) FROM cash_transactions WHERE counterparty='用例庚' AND record_type='transfer_reversal' AND CAST(amount AS NUMERIC)>0")=="1"
    assert sql("SELECT count(*) FROM cash_transactions WHERE counterparty='用例庚' AND record_type='transfer_out' AND CAST(amount AS NUMERIC)<0")=="1"
    assert auto_count()=="1",auto_count()
    import_rows("no-proof",[
        "2026-07-01 08:00:00,退款,用例辛,订单,支出,81,零钱,退款处理中,CS15,M15,",
        "2026-07-02 08:00:00,退款,用例辛,订单,收入,81,零钱,已退款,CS16,M16,",
        "2026-07-01 08:00:00,商户消费,用例壬,订单,支出,82,零钱,已支付,CS17,M17,",
    ],account)
    assert auto_count()=="1",auto_count()
    sql("UPDATE cash_transactions SET occurred_at='2026-07-01T10:00:00Z' WHERE counterparty='用例壬'")
    import_rows("earlier",["2026-07-01 17:00:00,退款,用例壬,订单,收入,82,零钱,已退款,CS18,M18,"],account)
    assert auto_count()=="1",auto_count()
    sql("UPDATE cash_transactions SET occurred_at='2026-07-01T19:00:00+08:00' WHERE counterparty='用例壬' AND record_type='consumption'")
    import_rows("later",["2026-07-01 19:00:01,退款,用例壬,订单,收入,82,零钱,已退款,CS19,M19,"],account)
    assert auto_count()=="2",auto_count()
    local_time_id=sql("SELECT id FROM cash_transactions WHERE counterparty='用例壬' AND record_type='consumption'")
    time_choice,=suggestions(local_time_id)
    time_preview=preview(decide(local_time_id,time_choice["suggestion_id"]))
    assert time_preview["can_commit"] and len(detail(time_preview)["members"])==2
    assert save(time_preview,"offset-refund")["summary"]["relations_confirmed"]==1
    import_rows("proof",[
        "2026-07-01 08:00:00,商户消费,用例癸,订单,支出,83,零钱,已全额退款,CS20,M20,",
        "2026-07-01 08:01:00,退款,用例癸,冲正说明,收入,83,零钱,退款成功,CS21,M21,",
    ],account)
    assert sql("SELECT record_type FROM cash_transactions WHERE counterparty='用例癸' AND note='订单'") == "consumption"
    assert auto_count()=="3",auto_count()
    import_rows("boundary-expenses",[
        "2026-07-01 08:00:00,商户消费,边界内,订单,支出,84,零钱,已支付,CS22,M22,",
        "2026-07-01 08:00:00,商户消费,边界外,订单,支出,85,零钱,已支付,CS23,M23,",
    ],account)
    sql("UPDATE cash_transactions SET occurred_at='2026-06-30T23:59:59.999999Z' WHERE counterparty='边界外'")
    import_rows("boundary-refunds",[
        "2026-07-31 08:00:00,退款,边界内,订单,收入,84,零钱,退款成功,CS24,M24,",
        "2026-07-31 08:00:00,退款,边界外,订单,收入,85,零钱,退款成功,CS25,M25,",
    ],account)
    assert sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
        WHERE t.counterparty='边界内' AND r.active""")=="1"
    assert sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
        WHERE t.counterparty='边界外' AND r.active""")=="0"
    print("普通收入、退款证据、不同账户、转账超时和先导入退款通过")
    started=time.monotonic()
    import_rows("dense",[f"2026-07-01 08:00:00,商户消费,密集同商家,订单,支出,89,零钱,已支付,DENSE{i},DM{i},"
                         for i in range(500)],account)
    assert sql("SELECT count(*) FROM cash_transactions WHERE counterparty='密集同商家'")=="500"
    print("同商家同向 500 笔耗时 ms",round((time.monotonic()-started)*1000,2))

    cli("workspace","create","--name","账单证据")
    workspace = sql("SELECT id FROM workspaces WHERE name='账单证据'")
    cli("account","create","--name","转出账户")
    cli("account","create","--name","转入账户")
    account = sql("SELECT id FROM accounts WHERE name='转出账户'")
    card = sql("SELECT id FROM accounts WHERE name='转入账户'")
    def partial_refunds(name, amounts, accept, expected, reverse=False):
        paid = f"2026-07-20 09:00:00,商户消费,{name},书,支出,100,零钱,已支付,p-{name},o-{name},"
        refunds = [f"2026-07-21 09:00:{i:02},退款,{name},退,收入,{value},零钱,退款成功,r-{name}-{i},o-{name},"
                   for i,value in enumerate(amounts)]
        if reverse:
            import_rows(name+"-refunds",refunds,account)
            refunds = []
        path = Path(temp) / (name+".csv")
        path.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                        + "\n".join([paid]+refunds)+"\n")
        first = cli("import","preview",str(path),"--account-id",account)
        rows = first["items"]
        assert len(rows) == 1+len(refunds)
        pending = rows[0]["relations"]
        assert len(pending) == len(amounts) and all(p["action"]=="defer" for p in pending), pending
        assert len({p["suggestion_id"] for p in pending}) == len(amounts)
        assert all(row["relations"]==[pending[i]] for i,row in enumerate(rows[1:]))
        plan = first
        if accept:
            args = [a for p in pending[:accept] for a in ("--decide",p["suggestion_id"]+"=accept")]
            plan = cli("import","preview","--batch-id",first["batch_id"],*args)
            assert cli("import","review",plan["batch_id"]) == plan
            for row in plan["items"]:
                for relation in row["relations"]:
                    if relation["action"]=="accept":
                        assert relation["projection"]["amount"] == expected, relation
                    else:
                        assert "projection" not in relation
        receipt = cli("import","confirm",plan["batch_id"])
        assert receipt["inserted"] == len(rows)
        links = sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.secondary_transaction_id=t.id
            WHERE t.workspace_id='{workspace}' AND t.counterparty='{name}' AND r.active
            AND r.kind='refund_offset' AND CAST(r.applied_amount AS NUMERIC)=CAST(t.amount AS NUMERIC)""")
        assert int(links) == len(amounts)
        result = cli("cash","list","--start-index","0","--hide-zero-amount","false",
                     "--timezone","Asia/Shanghai","--date-from","2026-07-20","--date-to","2026-07-21","--json")
        values = [Decimal(i["amount"]) for i in result["page"]["items"] if i["counterparty"]==name]
        assert sorted(values) == sorted(map(Decimal,[expected]+amounts[accept:])), values
        assert cli("import","run",str(path),"--account-id",account)["confirm"]["inserted"] == 0

    partial_refunds("单笔部分", ["12.01"], 1, "-87.99")
    partial_refunds("多笔部分", ["30.01","20.02"], 2, "-49.97")
    partial_refunds("全部退完", ["30.01","69.99"], 2, "0")
    partial_refunds("暂未处理", ["19","19"], 0, "-100")
    partial_refunds("确认第一笔", ["30","20"], 1, "-70")
    partial_refunds("原单后到", ["30","40"], 2, "-30", reverse=True)

    def later_partial(label, amount, expected, origin="单笔部分"):
        bill = Path(temp) / (label+".csv")
        bill.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                        f"2026-07-22 09:00:00,退款,{origin},退,收入,{amount},零钱,退款成功,{label},o-{origin},\n")
        plan = cli("import","preview",str(bill),"--account-id",account)
        links = plan["items"][0]["relations"]
        if expected is None:
            assert not links, links
            return
        link, = links
        assert link["action"] == "defer"
        chosen = cli("import","preview","--batch-id",plan["batch_id"],"--decide",link["suggestion_id"]+"=accept")
        assert chosen["items"][0]["relations"][0]["projection"]["amount"] == expected
        assert cli("import","confirm",chosen["batch_id"])["inserted"] == 1

    partial_refunds("更新退款", ["60"], 0, "-100")
    import_rows("更新退款备注", ["2026-07-21 09:00:00,退款,更新退款,书款退回,收入,60,零钱,退款成功,r-更新退款-0,o-更新退款,"],account)
    assert sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON r.workspace_id=t.workspace_id AND r.secondary_transaction_id=t.id
        WHERE t.workspace_id='{workspace}' AND t.note='书款退回' AND r.active AND r.state='draft'""") == "1"

    later_partial("超过余额","88",None)
    later_partial("再次退回","30.99","-57")
    later_partial("余额退完","57","0")
    later_partial("没有余额","1",None)
    later_partial("新增退款","20","-80","暂未处理")
    later_partial("包含待确认后超额","43",None,"暂未处理")
    later_partial("包含待确认后刚好退完","42","-38","暂未处理")
    for label, amounts in [("超过原额", ["120"]), ("部分与全额", ["30","100"]), ("多笔超额", ["40","61"])]:
        paid = f"2026-07-23 10:00:00,商户消费,{label},书,支出,100,零钱,已支付,{label}a,{label}ord,"
        rows = [paid] + [
            f"2026-07-24 10:00:00,退款,{label},退,收入,{amount},零钱,退款成功,{label}r{i},{label}ord,"
            for i, amount in enumerate(amounts)]
        if len(amounts)==1:
            rows.append(f"2026-07-23 11:00:00,商户消费,{label},书,支出,120,零钱,已支付,{label}b,{label}other,")
        import_rows(label,rows,account)
        assert sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.secondary_transaction_id=t.id
            WHERE t.workspace_id='{workspace}' AND t.counterparty='{label}' AND r.active""") == "0", label

    bank_header = "序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n"
    def bank_import(name, rows, chosen):
        path = Path(temp) / (name + ".csv")
        owner = "1234567812345678" if chosen == card else "6222020012345678"
        path.write_text(f"卡号：{owner}\n" + bank_header + "\n".join(rows) + "\n")
        return cli("import", "run", str(path), "--account-id", chosen)["confirm"]

    for day, placeholder in [(22, ""), (23, "/")]:
        for note, inserted in [("第一次", 1), ("补充说明", 0)]:
            doc = Path(temp) / f"bank-order-{day}-{note}.csv"
            doc.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",交易流水号,交易单号\n"
                           f"1,消费,人民币,钞,202609{day},-11,117,消费,银行商户{note},{placeholder},bank-{day}\n")
            result = cli("import","run",str(doc),"--account-id",account)["confirm"]
            assert result["inserted"] == inserted, (day, note, result["inserted"])

    shared_order = Path(temp) / "shared-order.csv"
    shared_order.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号\n"
                            "1,消费,人民币,钞,20260823,-17,200,消费,原店,shared-17\n"
                            "2,退款,人民币,钞,20260824,17,217,退款,退货店,shared-17\n")
    receipt = cli("import","run",str(shared_order),"--account-id",account)["confirm"]
    assert receipt["inserted"] == 2
    assert cli("import","run",str(shared_order),"--account-id",account)["confirm"]["inserted"] == 0

    def mirror(day, bank_first, party, state, *, proof="", other_day=None, other_account=None, count=1,
               method="建设银行储蓄卡(5678)", alias="", partial=False):
        label = "mirror-" + day
        when = "2026-09-" + day
        merchant = "茶馆" + day
        wx = [f"{when} 00:01:0{i},商户消费,{merchant},茶水,支出,28,{method},已支付,tx-{day}-{i},mo-{day}-{i}," for i in range(count)]
        if partial:
            wx.append(f"{when} 01:01:00,退款,{merchant},退款,收入,7,{method},退款成功,refund-{day},mo-{day}-0,")
        bank = Path(temp) / f"{label}-bank.csv"
        bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号,商家订单号\n" +
                        f"1,消费,人民币,钞,{other_day or when},-28,100,消费,{party},{proof},{alias}\n")
        def upload():
            return cli("import", "run", str(bank), "--account-id", other_account or account)["confirm"]
        if bank_first:
            upload()
        import_rows(label, wx, account)
        if not bank_first:
            upload()
        actual = sql(f"""SELECT coalesce(max(r.state),'') FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE t.counterparty='{merchant}' AND r.kind='payment_mirror' AND r.active""")
        assert actual == state, (day, actual)
        assert upload()["inserted"] == 0
        if state == "confirmed":
            args = ("--timezone","Asia/Shanghai","--date-from",when,"--date-to",when,"--json")
            summary = cli("cash","summary",*args)["months"]
            assert summary[0]["currencies"][0]["expense"] == "-28", summary
            page = cli("cash","list","--start-index","0",*args)["page"]
            assert page["total_count"] == 1, (page["total_count"], len(page["items"]))

    mirror("01", True, "茶馆01", "confirmed")
    mirror("02", False, "茶馆02", "confirmed")
    mirror("03", True, "平台收单", "draft")
    def preview_files(*files):
        prepared = cli("import","prepare",*map(str, files))
        args = [arg for s in prepared["sources"] for arg in ("--map",s["ref"]+"="+str(account))]
        return cli("import","preview","--preparation-id",prepared["preparation_id"],*args)

    # 两张账单末四位、时间、金额和商户名都吻合。信用还款只能由用户核实同笔扣款。
    def check_imported_repayment():
        platform = Path(temp) / "repayment.csv"
        platform.write_text("交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号\n"
                            "2028-06-10 12:00:01,信用借还,本期还款,还款,不计收支,97,工商银行信用卡(5678),还款成功,paid-one\n")
        bank = Path(temp) / "charge.csv"
        bank.write_text("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要\n"
                        "2028-06-10 12:00:01,6222020012345678,借,人民币,97,100,支付宝-本期还款,消费\n")
        for inserted in [2, 0]:
            batch = preview_files(platform, bank)
            assert not any(row["relations"] for row in batch["items"])
            assert cli("import", "confirm", batch["batch_id"])["inserted"] == inserted
        paid = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='本期还款'")
        assert sql(f"SELECT record_type FROM cash_transactions WHERE id={paid}") == "repayment"
        assert not suggestions(int(paid))
        item, = cli("cash", "candidates", paid, "--kind", "payment_mirror", "--keyword", "本期还款", "--json")["items"]
        charge = int(item["transaction_id"])
        command = proposal(int(paid), charge, "payment_mirror", **item["component_choices"][0])
        source.write_text(json.dumps(command))
        plan = cli("cash", "edit", "--input", str(source), "--json")
        assert plan["can_commit"] and Decimal(plan["items"][0]["display"]["amount"]) == -97
        result = cli("cash", "commit", plan["plan_id"], "--review", str(plan["plan_revision"]), "--json")
        assert result["receipt"]["summary"]["relations_confirmed"] == 1
        assert cli("import", "confirm", preview_files(bank, platform)["batch_id"])["inserted"] == 0
        assert len(removals(charge)) == 1

    check_imported_repayment()

    # 秒级时间、明确的支付渠道、卡和唯一的商户名必须同时成立。
    def channel_purchase(day, channel, party, expected, *, seconds="08:00:05", method="工商银行信用卡(5678)",
                         order_column="商户单号", bank_order="", duplicate=False, first="both", legacy=False, old_number=None):
        date = "2027-01-" + day
        bank = Path(temp) / f"credit-{day}.csv"
        bank.write_text("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要,商户单号\n"
                        f"{date} {seconds},6222020012345678,借,人民币,28,100,{party},消费,{bank_order}\n")
        platform = Path(temp) / f"platform-{day}.csv"
        if channel == "alipay":
            header = "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n"
            kind, status = "购物", "交易成功"
        else:
            header = f"微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,{order_column},备注\n"
            kind, status = "商户消费", "已支付"
        platform.write_text(header + "".join(
            f"{date} 08:00:00,{kind},茶馆,点单,支出,28,{method},{status},channel-{day}-{i},ref-{day}-{i},\n"
            for i in range(2 if duplicate else 1)))
        def upload(*files):
            return cli("import","confirm",preview_files(*files)["batch_id"])["inserted"]
        if first == "both":
            assert upload(platform, bank) == 2 + int(duplicate)
        else:
            for doc in ([bank, platform] if first == "bank" else [platform, bank]):
                assert upload(doc) == 1
                if legacy and doc == platform:
                    # 旧版保留了账单原文，来源解释中没有别名列。
                    expr = ("(relation_metadata::jsonb-'payment_merchant_alias')::json" if pg
                            else "json_remove(relation_metadata,'$.payment_merchant_alias')")
                    if old_number:
                        expr = (f"jsonb_set(({expr})::jsonb,'{{merchant_order_id}}',to_jsonb('{old_number}'::text))::json" if pg
                                else f"json_set({expr},'$.merchant_order_id','{old_number}')")
                    saved = f"workspace_id='{workspace}' AND CAST(relation_metadata AS TEXT) LIKE '%channel-{day}-%'"
                    sql(f"UPDATE cash_transactions SET relation_metadata={expr} WHERE {saved}")
                    before = sql(f"SELECT CAST(relation_metadata AS TEXT) FROM cash_transactions WHERE {saved}")
                    assert "payment_merchant_alias" not in before
        assert upload(bank,platform) == 0
        if legacy:
            assert before == sql(f"SELECT CAST(relation_metadata AS TEXT) FROM cash_transactions WHERE {saved}")
        actual = sql(f"""SELECT coalesce(max(r.state),'') FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE t.workspace_id='{workspace}' AND CAST(t.relation_metadata AS TEXT) LIKE '%channel-{day}-%'
                AND r.kind='payment_mirror' AND r.active""")
        assert actual == expected, (day,actual)
        summary = cli("cash","summary","--timezone","Asia/Shanghai","--date-from",date,"--date-to",date,"--json")
        assert summary["months"][0]["currencies"][0]["expense"] == str(-28 * (1 + (expected=="draft") + duplicate))

    channel_purchase("02","wechat","财付通-茶馆","confirmed")
    channel_purchase("03","alipay","支付宝-茶馆","confirmed",method="工商银行信用卡(5678)(28元)&优惠券",first="bank")
    channel_purchase("04","alipay","支付宝-茶馆","confirmed",method="工商银行信用卡(5678)&银行立减",first="platform")
    channel_purchase("05","wechat","支付宝-茶馆","draft")
    channel_purchase("06","alipay","支付宝-茶馆","draft",seconds="08:00:06")
    channel_purchase("07","wechat","财付通-茶馆","draft",method="工商银行信用卡(9876)")
    channel_purchase("08","wechat","财付通-茶馆","draft",duplicate=True)
    channel_purchase("09","wechat","茶馆","draft",order_column="商 户 单 号",bank_order="other-9")
    channel_purchase("10","wechat","财付通-茶馆","draft",order_column="商家订单号",bank_order="other-10")
    channel_purchase("11","wechat","财付通-茶馆","draft",method="工商银行储蓄卡(5678)")
    channel_purchase("12","wechat","财付通-茶馆","draft",seconds="08:00")
    channel_purchase("13","wechat","财付通-茶馆","draft",seconds="08:00:05.000001")
    channel_purchase("14","alipay","支付宝-茶馆","draft",method="工商银行信用卡(5678)&证券账户(1元)")

    channel_purchase("15","wechat","茶馆","draft",order_column="商 户 单 号",bank_order="other-15",
                     first="platform", legacy=True)

    channel_purchase("16","wechat","茶馆","draft",order_column="商家订单号",bank_order="other-16",
                     first="platform", legacy=True, old_number="x"*513)

    # 全退可以单独核对。两边都退时，只允许能一次抵扣的完整方案合并消费。
    def overlapping(day, *, platform=True, bank=False, auto=False, same=True, gap=5,
                    split=None, explicit=False, duplicate=False, accept=None, ignore=False, cross=False):
        date = "2027-04-" + day
        party = "春日茶社" + day
        method = "工商银行信用卡(5678)"
        prefix = "财付通-" if same else "其他渠道-"
        docs = [Path(temp) / f"overlap-{day}-{i}.csv" for i in range(3)]
        paid, card, returned = docs
        header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        purchase = f"{date} 08:00:00,商户消费,{party},茶,支出,100,{method},已支付,overlap-paid-{day},overlap-shop-{day},\n"
        order = f"overlap-shop-{day}" if auto else "/"
        refund = f"{date} 08:30:00,退款,{party},退款,收入,100,{method},退款成功,overlap-refund-{day},{order},\n"
        paid.write_text(header + purchase + (purchase.replace("paid-", "more-") if duplicate else ""))
        returned.write_text(header + (refund.replace(party, prefix + party) if cross else refund))
        card.write_text("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要\n"
                        f"{date} 08:00:03,6222020012345678,借,人民币,100,200,{prefix}{party},消费\n" +
                        (f"{date} 08:30:{gap:02},6222020012345678,贷,人民币,100,300,{prefix}{party},退货\n" if bank else ""))
        batches = {None:[docs if platform else [card,paid]], "payment":[[paid,card],[returned]],
                   "bank":[[card],[paid,returned]], "platform":[[paid,returned],[card]]}
        joint = platform and bank and same and gap <= 5 and not duplicate
        for files in batches[split]:
            plan = preview_files(*files)
            links = {p["suggestion_id"]:p for item in plan["items"] for p in item["relations"]}
            grouped = [p for p in links.values() if p.get("review_together")]
            if joint and files == batches[split][-1]:
                assert len(grouped) == 2, (day, "须分别列出消费和退款的同笔合并")
                assert all(p["kind"] == "payment_mirror" and p["action"] == "defer"
                           and "projection" not in p for p in grouped)
                refs = [m for p in grouped for m in p["members"]]
                assert len(refs) == 4 and len({tuple(ref.items()) for ref in refs}) == 4
                assert {m["row_ref"] for m in refs if "row_ref" in m} == {row["row_ref"] for row in plan["items"]}
                assert sum("transaction_id" in m for m in refs) == (2 if split else 0)
                for row in plan["items"]:
                    link, = [p for p in row["relations"] if p.get("review_together")]
                    assert link in grouped and {"row_ref":row["row_ref"]} in link["members"]
                if auto and split == "platform":
                    saved, = [p["merged_refund"] for p in grouped if "merged_refund" in p]
                    assert saved["amount"] == "100" and saved["currency"] == "CNY"
                if day == "05":
                    offset = next(r["suggestion_id"] for r in links.values() if r["kind"]=="refund_offset")
                    for action, other in [("accept",[]), ("defer",[]), ("ignore",[]),
                                          ("accept",["--decide",offset+"=accept"])]:
                        result = subprocess.run(["target/debug/ft-cli","--server",base,"--json","import","preview",
                            "--batch-id",plan["batch_id"],*other,"--decide",grouped[0]["suggestion_id"]+"="+action],
                            text=True,capture_output=True,timeout=15)
                        assert result.returncode and json.loads(result.stdout)["error"]["code"] == "plan_input_invalid"
                    for i, row in enumerate(plan["items"]):
                        page = cli("import","review",plan["batch_id"],"--after",str(i),"--limit","1")
                        assert page["items"] == [row]
            else:
                assert not grouped, day
            if cross:
                assert [p["kind"] for p in links.values()] == ["payment_mirror"], day
                return
            if not split and not (platform and bank):
                expected = {"refund_offset":"accept" if auto else "defer",
                            "payment_mirror":"accept" if same and not auto else "defer"}
                assert {p["kind"]:p["action"] for p in links.values()} == expected, (day,links)
            if split == "platform" and auto and not bank and files == [card]:
                assert len(links) == 1, day
                key, relation = next(iter(links.items()))
                assert relation["kind"] == "payment_mirror" and relation["action"] == "defer"
                assert relation["merged_refund"]["amount"] == "100"
                plan = cli("import","preview","--batch-id",plan["batch_id"],"--decide",key+"=accept")
                assert plan["items"][0]["relations"][0]["projection"]["amount"] == "0"
                explicit = True
            elif explicit:
                args = [v for key in links for v in ("--decide",key+"=accept")]
                plan = cli("import","preview","--batch-id",plan["batch_id"],*args)
                assert all(p["projection"]["amount"] == "0" for item in plan["items"] for p in item["relations"])
            receipt = cli("import","confirm",plan["batch_id"])
            assert cli("import","confirm",plan["batch_id"]) == receipt
        scope = f"""FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE r.workspace_id='{workspace}' AND r.active AND t.counterparty IN ('{party}','{prefix}{party}')"""
        def count(kind, state):
            return int(sql(f"SELECT count(*) {scope} AND r.kind='{kind}' AND r.state='{state}'"))
        assert count("refund_offset","confirmed") == int(auto or explicit), day
        assert count("refund_offset","draft") == int(platform)+int(bank)-int(auto or explicit), day
        mirror = explicit or (same and not auto and not (platform and bank))
        assert count("payment_mirror","confirmed") == int(mirror), day
        assert count("payment_mirror","draft") == (2 if joint else int(not mirror and not (platform and bank))), day
        assert int(sql(f"SELECT count(*) {scope} AND r.decision_group_id IS NOT NULL")) == (4-int(auto) if joint else 0)
        if accept or joint:
            def choose(kind, action):
                anchor = sql(f"SELECT r.primary_transaction_id {scope} AND r.state='draft' AND r.kind='{kind}' ORDER BY r.id LIMIT 1")
                link = sql(f"SELECT r.id {scope} AND r.state='draft' AND r.kind='{kind}' ORDER BY r.id LIMIT 1")
                option, = [s for s in suggestions(anchor) if link in s["relation_ids"]]
                result = preview(decide(anchor,option["suggestion_id"],action))
                assert result["can_commit"], day
                save(result, f"combine-{day}-{kind}")
            choose(accept or "payment_mirror","ignore" if ignore else "accept")
            if accept:
                choose("refund_offset" if accept == "payment_mirror" else "payment_mirror","accept")
            if ignore:
                assert count(accept,"ignored") == 1 and count("refund_offset","confirmed") == 1
        if explicit or joint or accept and not ignore:
            page = cli("cash","list","--start-index","0","--timezone","Asia/Shanghai",
                       "--date-from",date,"--date-to",date,"--hide-zero-amount","false","--json")["page"]
            assert page["total_count"] == 1 and Decimal(page["items"][0]["amount"]) == 0, (day,page)

    overlapping("01", same=False, explicit=True)
    overlapping("02", auto=True)
    overlapping("03")
    overlapping("04", platform=False, bank=True)
    overlapping("05", bank=True)
    overlapping("06", bank=True, auto=True)
    overlapping("07", bank=True, gap=6)
    overlapping("08", bank=True, same=False)
    overlapping("09", bank=True, duplicate=True)
    overlapping("10", split="payment", same=False)
    overlapping("11", split="bank", bank=True)
    overlapping("12", split="platform", bank=True)
    overlapping("13", split="platform", same=False)
    overlapping("14", same=False, accept="payment_mirror")
    overlapping("15", same=False, accept="refund_offset")
    overlapping("16", same=False, accept="payment_mirror", ignore=True)
    overlapping("17", platform=False, bank=True, same=False, explicit=True)

    overlapping("18", same=False, cross=True)
    overlapping("19", split="platform", auto=True)
    overlapping("20", split="platform", auto=True, bank=True)

    def retained_payment(day, scenario):
        date = "2027-07-" + day
        shop = "荷香" + day
        payment = Path(temp) / ("kept-" + day + ".csv")
        card = Path(temp) / ("card-" + day + ".csv")
        header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        paid = f"{date} 08:00:00,商户消费,{shop},茶点,支出,66,工商银行信用卡(5678),已支付,kept-pay-{day},kept-{day},\n"
        returned = f"{date} 08:05:00,退款,{shop},退货,收入,66,工商银行信用卡(5678),退款成功,kept-r-{day},kept-{day},\n"
        bank = ("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要\n"
                f"{date} 08:00:01,6222020012345678,借,人民币,66,80,财付通-{shop},消费\n")
        if scenario == "bank-returned":
            card.write_text(bank+f"{date} 08:05:01,6222020012345678,贷,人民币,66,146,财付通-{shop},退货\n")
            initial = preview_files(card)
            action = "accept"
        else:
            card.write_text(bank.replace("财付通-","其他-"))
            payment.write_text(header + paid + (returned if scenario == "ignored" else ""))
            initial = preview_files(payment, card)
            action = "defer" if scenario == "deferred-parts" else "ignore"
        pair = next(r for r in initial["items"][0]["relations"] if r["kind"] == "refund_offset") if action == "accept" else next(
            r for item in initial["items"] for r in item["relations"] if r["kind"] == "payment_mirror")
        plan = cli("import","preview","--batch-id",initial["batch_id"],"--decide",pair["suggestion_id"]+"="+action)
        cli("import","confirm",plan["batch_id"])
        if scenario in ("ignored-parts", "deferred-parts"):
            for i, amount in enumerate((20, 30)):
                payment.write_text(header + returned.replace("收入,66,",f"收入,{amount},").replace("kept-r-",f"kept-{i}-r-"))
                later = preview_files(payment)
                links = later["items"][0]["relations"]
                assert len(links) == 1 and links[0]["kind"] == "refund_offset", (scenario, i, links)
                if scenario == "ignored-parts":
                    later = cli("import","preview","--batch-id",later["batch_id"],"--decide",links[0]["suggestion_id"]+"=accept")
                    net = later["items"][0]["relations"][0]["projection"]["amount"]
                    assert Decimal(net) == (-46 if i == 0 else -16), net
                cli("import","confirm",later["batch_id"])
            actual = sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
                ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
                WHERE r.workspace_id='{workspace}' AND t.counterparty='{shop}' AND r.active AND r.kind='refund_offset'""")
            assert actual == "2"
            if scenario == "ignored-parts":
                booked = cli("cash","list","--start-index","0","--timezone","Asia/Shanghai","--date-from",date,
                             "--date-to",date,"--hide-zero-amount","false","--json")["page"]
                assert sorted(Decimal(row["amount"]) for row in booked["items"]) == [-66,-16]
            return
        if scenario == "ignored":
            card.write_text(bank.replace("08:00:01","08:00:02"))
            later = preview_files(card)
            assert not any(row["relations"] for row in later["items"]), scenario
        else:
            payment.write_text(header + (paid.replace("茶点","糕点") if scenario == "update" else paid) + returned)
            later = preview_files(payment)
            links = [link for item in later["items"] for link in item["relations"]]
            offsets = [r for r in links if not r.get("review_together")]
            assert offsets and all(r["kind"] == "refund_offset" and r["action"] == "accept"
                                   and not r.get("payment_mirrors") for r in offsets), scenario
            together = [r for r in links if r.get("review_together")]
            assert len(together) == (2 if scenario == "bank-returned" else 0)
            if together:
                assert all(r["kind"] == "payment_mirror" and r["action"] == "defer" for r in together)
                saved, = [r["merged_refund"] for r in together if "merged_refund" in r]
                assert saved["amount"] == "66" and saved["currency"] == "CNY"
        receipt = cli("import","confirm",later["batch_id"])
        assert receipt == cli("import","confirm",later["batch_id"])
        scope = f"""FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE r.workspace_id='{workspace}' AND r.active AND t.counterparty IN ('{shop}','财付通-{shop}')"""
        if scenario == "bank-returned":
            assert sql(f"SELECT count(*) {scope} AND r.kind='refund_offset' AND r.state='confirmed'") == "2"
            assert sql(f"SELECT count(*) {scope} AND r.state='draft' AND r.decision_group_id IS NOT NULL") == "2"
            anchor = sql(f"SELECT r.primary_transaction_id {scope} AND r.kind='payment_mirror' AND r.primary_role='expense'")
            option, = [s for s in suggestions(anchor) if "accept" in s["allowed_actions"]]
            assert len(option["relation_ids"]) == 2
            result = preview(decide(anchor, option["suggestion_id"]))
            assert result["can_commit"] and result["items"][0]["display"]["amount"] == "0"
            save(result,"accept-remaining-mirrors")
        else:
            assert sql(f"SELECT count(*) {scope} AND r.kind='payment_mirror' AND r.state='ignored'") == "1"
            assert sql(f"SELECT count(*) {scope} AND r.kind='refund_offset' AND r.state='confirmed'") == "1"

    retained_payment("01","bank-returned")
    retained_payment("02","update")
    retained_payment("03","ignored")
    retained_payment("04","ignored-parts")
    retained_payment("05","deferred-parts")

    def mirror_endpoints(party):
        row = sql(f"""SELECT CAST(r.primary_transaction_id AS TEXT) || ',' || CAST(r.secondary_transaction_id AS TEXT)
            FROM transaction_relations r JOIN cash_transactions t ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE r.workspace_id='{workspace}' AND t.counterparty='{party}'
                AND r.kind='payment_mirror' AND r.active AND r.state='draft'""")
        return row.split(",")

    def mirror_choice(party):
        left,right=mirror_endpoints(party)
        source,=suggestions(left)
        other,=suggestions(right)
        assert source["allowed_actions"] == other["allowed_actions"] == ["accept","ignore"], (source,other)
        assert source["suggestion_id"]==other["suggestion_id"]
        return left,right,source["suggestion_id"]

    left,right,choice=mirror_choice("茶馆03")
    for anchor in (left,right):
        result=preview(decide(anchor,choice))
        assert result["can_commit"] and result["items"][0]["display"]["amount"]=="-28"
    saved=save(result,"accept-bank-side")
    assert save(result,"accept-bank-side")==saved
    undo,=removals(right)
    save(preview(decide(right,undo["suggestion_id"],"remove")),"undo-bank-side")
    mirror("04", False, "平台收单", "confirmed", proof="mo-04-0")
    mirror("05", True, "茶馆05", "draft", count=2)

    def component(i):
        return sql(f"SELECT id FROM cash_transaction_components WHERE workspace_id='{workspace}' AND cash_transaction_id={i}")

    def mirror_options(party, bank_anchor):
        platform,bank=mirror_endpoints(party)
        anchor,other=(bank,platform) if bank_anchor else (platform,bank)
        choice,=suggestions(anchor)
        candidates=choice["candidates"]
        assert len(candidates)==2, (party, len(candidates))
        def target(c):
            return next(m["transaction_id"] for m in c["member_refs"] if m["transaction_id"]!=anchor)
        assert target(candidates[0])==other and target(candidates[1])!=other
        key=choice["suggestion_id"]
        preview(decide(anchor,key),409)
        preview(decide(other,key,candidate_id=candidates[0]["candidate_id"]),409)
        extra=target(candidates[1])
        for a,b in ((anchor,extra),(extra,anchor)):
            preview(proposal(int(a),int(b),"payment_mirror",anchor_component_id=component(a),target_component_id=component(b)),422)
            assert b not in ids(search(a,kind="payment_mirror"))
        return anchor,key,candidates[1]["candidate_id"],extra

    anchor,key,candidate,chosen=mirror_options("茶馆05",True)
    result=preview(decide(anchor,key,candidate_id=candidate))
    saved=save(result,"mirror-replace")
    assert save(result,"mirror-replace")==saved
    assert sql(f"SELECT count(DISTINCT entry_id) FROM cash_entry_members WHERE transaction_id IN ({anchor},{chosen})")=="1"
    dates=("--timezone","Asia/Shanghai","--date-from","2026-09-05","--date-to","2026-09-05","--json")
    page=cli("cash","list","--start-index","0",*dates)["page"]
    assert sorted(i["amount"] for i in page["items"])==["-28","-28"]

    import_rows("single-platform", [
        "2026-09-22 10:00:00,商户消费,茶馆22,茶水,支出,28,建设银行储蓄卡(5678),已支付,tea22,order22,"
    ],account)
    cards=Path(temp)/"two-banks.csv"
    cards.write_text("卡号：6222020012345678\n"+bank_header.rstrip()+",交易流水号\n"+
        "".join(f"{i},消费,人民币,钞,20260922,-28,{200-i*28},消费,茶馆22,bank22-{i}\n" for i in (1,2)))
    assert cli("import","run",str(cards),"--account-id",account)["confirm"]["inserted"]==2
    anchor,key,_,_=mirror_options("茶馆22",False)
    preview(decide(anchor,key),409)
    save(preview(decide(anchor,key,"ignore")),"ignore-bank-options")
    assert not suggestions(anchor)
    assert sql(f"""SELECT count(DISTINCT entry_id) FROM cash_entry_members m JOIN cash_transactions t
        ON t.workspace_id=m.workspace_id AND t.id=m.transaction_id
        WHERE t.workspace_id='{workspace}' AND t.counterparty='茶馆22'""")=="3"

    # 同日同卡等额消费。商户或支付凭证能区分时优先推荐相符的两端，仍由用户决定。
    def mirror_evidence(day, shops, bank_rows, *, bank_first=False):
        purchases = [
            f"2026-09-{day} 08:0{i}:00,商户消费,{shop},点单,支出,33,建设银行储蓄卡(5678),已支付,pay-{day}-{i},ref-{day}-{i},"
            for i, shop in enumerate(shops)
        ]
        bank = Path(temp) / f"purchases-bank-{day}.csv"
        bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号\n" +
            "".join(f"{i},消费,人民币,钞,202609{day},-33,{300-33*i},消费,{shop},{order}\n"
                    for i, (shop, order) in enumerate(bank_rows)))
        def upload_bank():
            receipt = cli("import","run",str(bank),"--account-id",account)["confirm"]
            assert receipt["inserted"] == len(bank_rows)
        if bank_first:
            upload_bank()
        import_rows("purchases-"+day, purchases, account)
        if not bank_first:
            upload_bank()
        for shop, (party, _) in zip(reversed(shops), bank_rows):
            _,right = mirror_endpoints(shop)
            assert sql(f"SELECT counterparty FROM cash_transactions WHERE workspace_id='{workspace}' AND id={right}") == party

    mirror_evidence("25", ["餐厅25","书店25"], [("书店25","")])
    mirror_options("书店25",True)
    mirror_evidence("26", ["餐厅26","书店26"], [("书店26",""),("餐厅26","")])
    mirror_evidence("27", ["餐厅27","书店27"], [("平台收单甲","ref-27-1"),("平台收单乙","ref-27-0")],bank_first=True)

    first,bank_a,accept = mirror_choice("餐厅26")
    second,bank_b,ignore = mirror_choice("书店26")
    save(preview(decide(first,accept)), "accept-first-mirror")
    assert mirror_choice("书店26") == (second,bank_b,ignore)
    save(preview(decide(second,ignore,"ignore")), "ignore-other-mirror")
    assert sql(f"""SELECT count(DISTINCT entry_id) FROM cash_entry_members
        WHERE workspace_id='{workspace}' AND transaction_id IN ({first},{second},{bank_a},{bank_b})""") == "3"

    # 两组建议都拒绝后，能另选两组流水，不会被原建议占用。
    first,bank_a,key_a = mirror_choice("餐厅27")
    second,bank_b,key_b = mirror_choice("书店27")
    save(preview(decide(first,key_a,"ignore")), "release-mirror-a")
    save(preview(decide(second,key_b,"ignore")), "release-mirror-b")
    for a,b in [(first,bank_b),(second,bank_a)]:
        command = proposal(int(a),int(b),"payment_mirror",
                           anchor_component_id=component(a),target_component_id=component(b))
        save(preview(command), "switch-mirror-"+a)
        assert sql(f"""SELECT count(DISTINCT entry_id) FROM cash_entry_members
            WHERE workspace_id='{workspace}' AND transaction_id IN ({a},{b})""") == "1"

    for day,action,state in (("23","accept","confirmed"),("24","ignore","ignored")):
        import_rows("payment-"+day,[
            f"2026-09-{day} 11:00:0{i},商户消费,茶馆{day},茶水,支出,28,建设银行储蓄卡(5678),已支付,explicit-{day}-{i},exp-{day}-{i},"
            for i in range(2)],account)
        bank=Path(temp)/f"explicit-{day}.csv"
        bank.write_text("卡号：6222020012345678\n"+bank_header+
            f"1,消费,人民币,钞,202609{day},-28,200,消费,茶馆{day}\n")
        plan=cli("import","preview",str(bank),"--account-id",account)
        link,=plan["items"][0]["relations"]
        assert link["action"]=="defer"
        selected=cli("import","preview","--batch-id",plan["batch_id"],"--decide",link["suggestion_id"]+"="+action)
        cli("import","confirm",selected["batch_id"])
        assert sql(f"""SELECT count(*) FROM transaction_relations r
            JOIN cash_transactions t ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            JOIN cash_relation_candidates c ON c.workspace_id=r.workspace_id AND c.relation_id=r.id
            WHERE r.workspace_id='{workspace}' AND t.counterparty='茶馆{day}' AND r.state='{state}'
                AND r.kind='payment_mirror' AND c.validity='stale'""")=="2"

    # 旧建议已拒绝，流水本身仍在账本，不能使同日的另一笔消费或同号订单变成唯一。
    next_bank=Path(temp)/"next-bank.csv"
    next_bank.write_text("卡号：6222020012345678\n"+bank_header.rstrip()+",交易流水号\n"
        "1,消费,人民币,钞,20260924,-28,172,消费,茶馆24,next-bank-24\n")
    plan=cli("import","preview",str(next_bank),"--account-id",account)
    link,=plan["items"][0]["relations"]
    next_action=link["action"]
    receipt=cli("import","confirm",plan["batch_id"])
    assert cli("import","confirm",plan["batch_id"])["receipt_id"]==receipt["receipt_id"]
    # 两笔平台消费中被拒绝的一笔仍能否定同订单的唯一性。
    import_rows("order-after-reject",[
        "2026-09-25 13:00:00,商户消费,复用订单,点心,支出,49,建设银行储蓄卡(5678),已支付,next-order,exp-24-0,",
        "2026-09-25 14:00:00,退款,复用订单,退款,收入,49,建设银行储蓄卡(5678),退款成功,next-refund,exp-24-0,"
    ],account)
    # 同号的另一笔退款也要参加反向检查，即使它已经与另一笔消费抵扣。
    import_rows("settled-order",[
        "2026-09-26 11:00:00,商户消费,原消费,本子,支出,47,建设银行储蓄卡(5678),已支付,paid-first,already-paid,",
        "2026-09-26 14:00:00,退款,原消费,退款,收入,47,建设银行储蓄卡(5678),退款成功,refunded-first,already-paid,"
    ],account)
    import_rows("other-settled-order",[
        "2026-09-26 10:00:00,商户消费,第二笔,笔,支出,48,建设银行储蓄卡(5678),已支付,paid-second,already-paid,",
        "2026-09-26 10:30:00,退款,第二笔,退款,收入,48,建设银行储蓄卡(5678),退款成功,refunded-second,already-paid,"
    ],account)
    def states(party):
        return sql(f"""SELECT count(*) || ':' || min(r.state) || ':' || max(r.state)
            FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE r.workspace_id='{workspace}' AND t.counterparty='{party}' AND r.active""")
    observed=(next_action,states("茶馆24"),states("复用订单"),states("原消费"),states("第二笔"))
    assert observed==("defer","2:draft:ignored","1:draft:draft","1:confirmed:confirmed","1:draft:draft"),observed

    # 同批更新旧流水的备注时，它仍然是同号订单之一。
    import_rows("update-and-repeat",[
        "2026-09-22 10:00:00,商户消费,茶馆22,下午茶,支出,28,建设银行储蓄卡(5678),已支付,tea22,order22,更新备注",
        "2026-09-22 12:00:00,商户消费,更新时重用,文具,支出,50,建设银行储蓄卡(5678),已支付,changed-paid,order22,",
        "2026-09-22 13:00:00,退款,更新时重用,退款,收入,50,建设银行储蓄卡(5678),退款成功,changed-refund,order22,"
    ],account)
    assert sql(f"SELECT max(row_revision) FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='茶馆22'")=="2"
    assert states("更新时重用")=="1:draft:draft",states("更新时重用")

    def mirrored_return(day, label, amount, expected, *, defer=False):
        path = Path(temp) / f"return-{day}-{label}.csv"
        path.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                        f"2026-09-{day} 08:00:00,退款,茶馆{day},退,收入,{amount},建设银行储蓄卡(5678),退款成功,back-{day}-{label},mo-{day}-0,\n")
        plan = cli("import","preview",str(path),"--account-id",account)
        row, = plan["items"]
        if expected is None:
            assert not row["relations"], row["relations"]
            return
        link, = row["relations"]
        assert link["kind"] == "refund_offset" and link["action"] == "defer"
        if not defer:
            plan = cli("import","preview","--batch-id",plan["batch_id"],"--decide",link["suggestion_id"]+"=accept")
            assert plan["items"][0]["relations"][0]["projection"]["amount"] == expected
        receipt = cli("import","confirm",plan["batch_id"])
        replay = cli("import","confirm",plan["batch_id"])
        assert replay == receipt
        dates = ("--timezone","Asia/Shanghai","--date-from","2026-09-"+day,"--date-to","2026-09-"+day,"--json")
        result = cli("cash","list","--start-index","0","--hide-zero-amount","false",*dates)["page"]
        assert [Decimal(i["amount"]) for i in result["items"] if Decimal(i["amount"]) <= 0] == [Decimal(expected)], result

    # 先收到银行卡退款，下一份微信账单使用同一额度。
    mirror("30", False, "茶馆30", "confirmed", proof="mo-30-0")
    first_bank = Path(temp) / "first-card-return.csv"
    first_bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号\n"
                          "1,退款,人民币,钞,20260930,7,300,退款,茶馆30,mo-30-0\n")
    bank_plan = cli("import","preview",str(first_bank),"--account-id",account)
    link, = bank_plan["items"][0]["relations"]
    assert link["action"]=="defer"
    selected = cli("import","preview","--batch-id",bank_plan["batch_id"],"--decide",link["suggestion_id"]+"=accept")
    assert selected["items"][0]["relations"][0]["projection"]["amount"] == "-21"
    cli("import","confirm",selected["batch_id"])
    mirrored_return("30","overflow","22",None)
    mirrored_return("30","balance","21","0")
    mirror("28", True, "茶馆28", "confirmed")
    mirrored_return("28","first","7.01","-20.99")
    mirrored_return("28","over","21",None)
    mirrored_return("28","second","20.99","0")
    mirror("29", False, "茶馆29", "confirmed")
    mirrored_return("29","pending","10","-28",defer=True)
    mirrored_return("29","over","18.01",None)
    mirrored_return("29","second","18","-10")
    # 已有退款的消费仍参与唯一性检查。不能自动把银行流水归到另一笔同额消费。
    mirror("25", True, "茶馆25", "draft", count=2, partial=True)
    mirror("26", False, "茶馆26", "draft", count=2, partial=True)
    import_rows("ordered-wallet", [
        f"2026-09-27 11:00:0{i},商户消费,茶馆27,茶水,支出,28,建设银行储蓄卡(5678),已支付,ordered-{i},tea-{i},"
        for i in range(2)],account)
    for i in range(2):
        bank = Path(temp) / f"ordered-bank-{i}.csv"
        bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",交易流水号\n" +
            f"1,消费,人民币,钞,20260927,-28,{200-i*28},消费,茶馆27,bank-tea-{i}\n")
        assert cli("import","run",str(bank),"--account-id",account)["confirm"]["inserted"] == 1
    ordered_counts = sql(f"""SELECT count(*) || ':' || sum(CASE WHEN r.state='confirmed' THEN 1 ELSE 0 END)
        FROM transaction_relations r JOIN cash_transactions t
        ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
        WHERE t.workspace_id='{workspace}' AND t.counterparty='茶馆27' AND r.active
          AND r.kind='payment_mirror'""")
    assert ordered_counts == "2:0", ordered_counts
    mirror("06", False, "茶馆06", "", other_account=card)
    mirror("07", False, "茶馆07", "", other_day="2026-09-08")
    mirror("09", True, "茶馆09", "draft", proof="different")
    left,right,choice=mirror_choice("茶馆09")
    ignored=preview(decide(right,choice,"ignore"))
    assert len(ignored["items"])==2
    save(ignored,"ignore-bank-side")
    assert not suggestions(left) and not suggestions(right)
    mirror("10", True, "茶馆10", "draft", proof="mo-10-0", alias="conflict")
    mirror("11", False, "茶馆11", "draft", method="零钱")
    mirror("12", True, "茶馆12", "draft", method="建设银行储蓄卡(7777)")
    mirror("13", False, "茶馆13", "draft", method="工商银行储蓄卡(5678)")
    mirror("14", False, "茶馆14", "draft", method="建设银行储蓄卡")
    mirror("15", True, "其他", "confirmed", proof="mo-15-0", alias="mo-15-0")

    # 已合并的 31 元微信消费仍有可退额度，不能从原订单唯一性检查中消失。
    import_rows("occupied-wechat", [
        "2026-09-15 10:00:00,商户消费,书店,笔,支出,31,建设银行储蓄卡(5678),已支付,old-sale,reused-order,",
    ], account)
    old_bank = Path(temp) / "occupied-bank.csv"
    old_bank.write_text("卡号：6222020012345678\n" + bank_header +
                        "1,消费,人民币,钞,2026-09-15,-31,200,消费,书店\n")
    assert cli("import","run",str(old_bank),"--account-id",account)["confirm"]["inserted"] == 1
    assert sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
        WHERE t.counterparty='书店' AND t.amount='-31' AND r.active AND r.kind='payment_mirror'
            AND r.state='confirmed'""") == "1"
    import_rows("occupied-order", [
        "2026-09-16 10:00:00,商户消费,订单重用,手袋,支出,100,建设银行储蓄卡(5678),已支付,new-sale,reused-order,",
        "2026-09-16 11:00:00,退款,订单重用,退款,收入,100,建设银行储蓄卡(5678),退款成功,new-return,reused-order,",
    ], account)
    assert sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
        WHERE t.counterparty='订单重用' AND r.active AND r.state='confirmed'""") == "0"

    def later_refund(day, party, order, expected):
        name = "later-" + day
        import_rows(name, [
            f"2026-09-{day} 10:00:00,退款,{party},退款,收入,28,建设银行储蓄卡(5678),退款成功,{name},{order},"
        ], account)
        actual = sql(f"""SELECT coalesce(max(a.source_type || ':' || r.state),'') FROM transaction_relations r
            JOIN cash_transactions a ON a.workspace_id=r.workspace_id AND a.id=r.primary_transaction_id
            JOIN cash_transactions b ON b.workspace_id=r.workspace_id AND b.id=r.secondary_transaction_id
            WHERE b.counterparty='{party}' AND r.kind='refund_offset' AND r.active""")
        assert actual == expected, (day, actual)

    later_refund("16", "原单退回", "mo-01-0", "wechat:confirmed")
    dates = ("--timezone","Asia/Shanghai","--date-from","2026-09-01","--date-to","2026-09-01","--json")
    amounts = cli("cash","summary",*dates)["months"]
    assert all(Decimal(item["expense"]) == Decimal(item["income"]) == 0
               for month in amounts for item in month["currencies"]), amounts
    assert cli("cash","list","--start-index","0",*dates)["page"]["total_count"] == 0
    paid = cli("cash","list","--start-index","0","--hide-zero-amount","false",*dates)["page"]
    assert paid["total_count"] == 1 and Decimal(paid["items"][0]["amount"]) == 0, paid
    later_refund("17", "茶馆01", "mo-01-0", "")
    later_refund("18", "平台收单", "/", "ccb_debit:draft")
    path = Path(temp) / "bank-refund.csv"
    path.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号\n"
                    "1,退款,人民币,钞,20260919,28,128,原路退款,9527/银行退货,mo-15-0\n")
    bank_plan = cli("import","preview",str(path),"--account-id",account)
    assert bank_plan["items"] and bank_plan["items"][0]["relations"][0].get("action") == "defer", bank_plan
    cli("import","confirm",bank_plan["batch_id"])

    mirror("20", True, "门店", "confirmed", proof="mo-20-0")
    import_rows("two-refunds", [
        "2026-09-21 08:00:00,退款,门店,退货,收入,28,建设银行储蓄卡(5678),退款成功,two-a,/,",
        "2026-09-21 08:01:00,退款,茶馆20,退货,收入,28,建设银行储蓄卡(5678),退款成功,two-b,/,",
    ], account)
    assert sql("""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
        ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
        WHERE t.counterparty IN ('门店','茶馆20') AND r.kind='refund_offset' AND r.active""") == "1"

    def interrupt_mirror_write(batch):
        def totals():
            return [sql("SELECT count(*) FROM "+table+" WHERE workspace_id='"+workspace+"'")
                    for table in ("cash_transactions","cash_entry_members","cash_entries",
                                  "transaction_relations","cash_mutation_receipts","cash_mutation_results")]
        before = totals()
        sql("""CREATE FUNCTION stop_refund() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'refund mirror'; END $$;
                CREATE TRIGGER stop_refund BEFORE INSERT ON transaction_relations
                FOR EACH ROW WHEN (NEW.kind='payment_mirror' AND NEW.primary_role='refund')
                EXECUTE FUNCTION stop_refund();""" if pg else
            """CREATE TRIGGER stop_refund BEFORE INSERT ON transaction_relations
                WHEN NEW.kind='payment_mirror' AND NEW.primary_role='refund'
                BEGIN SELECT RAISE(ABORT,'refund mirror'); END;""")
        try:
            rejected = subprocess.run(["target/debug/ft-cli","--server",base,"import","confirm",batch],
                                      text=True,capture_output=True,timeout=15)
            assert rejected.returncode != 0 and totals() == before
        finally:
            sql("DROP TRIGGER stop_refund ON transaction_relations; DROP FUNCTION stop_refund()" if pg
                else "DROP TRIGGER stop_refund")

    def refund_channels(day, order, *, joined=True, different=False, accept_bank=True,
                        extra=False, partial=False, mismatch=False, conflict=False):
        party = "茶社" + day
        when = f"2026-10-{day}"
        amount = int(day) + 80
        returned = 13 if partial else amount
        wx = Path(temp) / f"pair-{day}-platform.csv"
        wx.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                      f"{when} 09:30:00,商户消费,{party},商品,支出,{amount},建设银行储蓄卡(5678),已支付,pay-{day},shop-{day},\n"
                      f"{when} 09:31:00,退款,{party},退款,收入,{returned},建设银行储蓄卡(5678),退款成功,refund-{day},shop-{day},\n")
        bank = Path(temp) / f"pair-{day}-bank.csv"
        reference = (",different-" if conflict else ",shop-") + day if partial else ""
        header = bank_header.rstrip() + ",商户单号\n" if partial else bank_header
        bank.write_text("卡号：6222020012345678\n" + header +
                        f"1,消费,人民币,钞,{when},-{amount},200,消费,{party}{reference}\n"
                        f"2,退款,人民币,钞,{when},{returned + int(mismatch)},300,退款,{party}{reference}\n")
        if different:
            wx.write_text(wx.read_text().replace(f"退款,{party},", "退款,其他商户,"))
        if extra:
            with wx.open("a") as f:
                f.write(f"{when} 09:35:00,商户消费,{party},茶,支出,{amount},建设银行储蓄卡(5678),已支付,extra-{day},other-{day},\n")
        batches = {"bank":[[bank],[wx]], "platform":[[wx],[bank]], "same":[[bank,wx]]}
        if order == "more-refunds":
            later = Path(temp) / f"pair-{day}-later.csv"
            later.write_text("卡号：6222020012345678\n" + header +
                             f"1,退款,人民币,钞,2026-10-16,10,300,退款,{party}{reference}\n")
            batches[order] = [[bank],[wx,later]]
        if order == "refund-first":
            lines = wx.read_text().splitlines(keepends=True)
            pending = Path(temp) / f"pair-{day}-refund.csv"
            pending.write_text("".join(lines[:2]+lines[3:]))
            wx.write_text("".join(lines[:3]))
            batches[order] = [[bank],[pending],[wx]]
        for docs in batches[order]:
            args = [str(p) for p in docs]
            if len(docs) == 1:
                args += ["--account-id",account]
            else:
                prepared = cli("import","prepare",*args)
                args = ["--preparation-id",prepared["preparation_id"]]
                for group in prepared["sources"]:
                    args += ["--map",group["ref"]+"="+str(account)]
            plan = cli("import","preview",*args)
            if any(row["source_type"]=="ccb_debit" for row in plan["items"]):
                bank_pair = next(i["relations"][0] for i in plan["items"] if i["source_type"]=="ccb_debit")
                assert bank_pair["kind"] == "refund_offset" and bank_pair["action"] == "defer"
                assert not any(i["relations"][0].get("payment_mirrors") for i in plan["items"])
                if accept_bank:
                    plan = cli("import","preview","--batch-id",plan["batch_id"],
                               "--decide",bank_pair["suggestion_id"]+"=accept")
            if partial and wx in docs:
                platform = next(i["relations"][0] for i in plan["items"] if i["source_type"]=="wechat")
                assert platform["kind"] == "refund_offset" and platform["action"] == "defer"
                assert "payment_mirrors" not in platform
                plan = cli("import","preview","--batch-id",plan["batch_id"],
                           "--decide",platform["suggestion_id"]+"=accept")
            if order == "refund-first" and not accept_bank and docs == [wx]:
                # 两笔退款都已入账，本次只补消费。只读提示只随本次消费列出。
                item, = plan["items"]
                refund, mirror = item["relations"]
                assert refund["kind"] == "refund_offset" and refund["action"] == "accept"
                assert mirror["kind"] == "payment_mirror" and mirror["review_together"]
                assert mirror["action"] == "defer" and mirror["members"][0] == {"row_ref":item["row_ref"]}
                assert "transaction_id" in mirror["members"][1]
            if order=="same" and joined:
                interrupt_mirror_write(plan["batch_id"])
                assert cli("import","review",plan["batch_id"]) == plan
            confirmed = cli("import","confirm",plan["batch_id"])
        counts = sql(f"""SELECT count(*) || ':' || count(distinct r.decision_group_id)
            FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            JOIN cash_transactions b ON b.workspace_id=r.workspace_id AND b.id=r.secondary_transaction_id
            WHERE t.workspace_id='{workspace}' AND b.counterparty='{party}'
            AND r.kind='payment_mirror' AND r.active AND r.state='confirmed'""")
        assert counts == ("2:1" if joined else "0:0"), (order, counts)
        for item in plan["items"]:
            links = [link for pair in item["relations"] for link in pair.get("payment_mirrors", [])]
            assert len(links) == (2 if joined else 0)
            if joined:
                assert len({tuple(ref.items()) for link in links for ref in link}) == 4
                assert all(pair["kind"] == "refund_offset" and "merged_refund" not in pair
                           and "review_together" not in pair for pair in item["relations"])
        if joined:
            assert sql(f"""SELECT count(*) FROM cash_mutation_results
                WHERE workspace_id='{workspace}' AND receipt_id='{confirmed["receipt_id"]}'
                AND result_kind='relation' AND outcome='confirmed'""") == str(4 if order=="same" else 3)
            dates = ("--timezone","Asia/Shanghai","--date-from",when,"--date-to",when,"--json")
            result = cli("cash","list","--start-index","0","--hide-zero-amount","false",*dates)["page"]
            assert result["total_count"] == 1 and Decimal(result["items"][0]["amount"]) == returned - amount, result
        for doc in [wx,bank]:
            assert cli("import","run",str(doc),"--account-id",account)["confirm"]["inserted"] == 0

        if order == "same" and joined:
            anchor = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND source_type='wechat' AND record_type='consumption'")
            choice = next(it for it in removals(anchor) if it["kind"] == "payment_mirror")
            assert len(choice["relation_ids"]) == 2
            detached = preview(decide(anchor, choice["suggestion_id"], "remove"))
            assert save(detached, "remove-payment-mirrors-"+day)["summary"]["relations_removed"] == 2
            restored = cli("cash","list","--start-index","0","--hide-zero-amount","false",*dates)["page"]
            assert restored["total_count"] == 2 and all(Decimal(i["amount"]) == returned - amount for i in restored["items"])

    refund_channels("01", "bank")
    refund_channels("02", "platform")
    refund_channels("03", "same")
    refund_channels("04", "bank", different=True, joined=False)
    refund_channels("05", "platform", accept_bank=False, joined=False)
    refund_channels("06", "bank", extra=True, joined=False)
    refund_channels("07", "refund-first")
    refund_channels("08", "same", partial=True)
    refund_channels("09", "bank", partial=True)
    refund_channels("10", "platform", partial=True)
    refund_channels("11", "bank", partial=True, mismatch=True, joined=False)
    refund_channels("12", "platform", partial=True, accept_bank=False, joined=False)
    # 两边退款商户不同，支付凭证相同仍可合并。凭证冲突时相同商户也不能合并。
    refund_channels("13", "bank", partial=True, different=True)
    refund_channels("14", "same", partial=True, conflict=True, joined=False)
    refund_channels("15", "more-refunds", partial=True, joined=False)
    refund_channels("16", "refund-first", accept_bank=False, joined=False)

    def multiple_refunds(day, *, first=None, ambiguous=False, mismatch=False, defer=0, earlier=0, prior_state=None, third=False, reject=False, ignore=False):
        party = "春茶" + day
        when = ("2027-02-" if earlier else "2026-10-") + day
        wx = Path(temp) / f"multiple-{day}-platform.csv"
        second = 30 if ambiguous else 20
        wx.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                      f"{when} 09:30:00,商户消费,{party},商品,支出,100,建设银行储蓄卡(5678),已支付,m-pay-{day},m-shop-{day},\n"
                      f"{when} 09:31:00,退款,{party},退款,收入,30,建设银行储蓄卡(5678),退款成功,m-a-{day},m-shop-{day},\n"
                      f"{when} 09:32:00,退款,{party},退款,收入,{second},建设银行储蓄卡(5678),退款成功,m-b-{day},m-shop-{day},\n")
        bank = Path(temp) / f"multiple-{day}-bank.csv"
        bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号\n"
                        f"1,消费,人民币,钞,{when},-100,200,消费,{party},m-shop-{day}\n"
                        f"2,退款,人民币,钞,{when},{second+int(mismatch)},220,退款,{party},m-shop-{day}\n"
                        f"3,退款,人民币,钞,{when},30,250,退款,{party},m-shop-{day}\n")
        if third:
            with wx.open("a") as out:
                out.write(f"{when} 09:33:00,退款,{party},退款,收入,10,建设银行储蓄卡(5678),退款成功,m-c-{day},m-shop-{day},\n")
            with bank.open("a") as out:
                out.write(f"4,退款,人民币,钞,{when},10,260,退款,{party},m-shop-{day}\n")
        mirror_count = 4 if third else 3
        net = -40 if third else -50
        batches = {None:[[wx,bank]], "bank":[[bank],[wx]], "platform":[[wx],[bank]]}
        if first in ("bank-then-consumption", "bank-then-one-refund"):
            lines = wx.read_text().splitlines(keepends=True)
            purchase = Path(temp) / f"purchase-{day}.csv"
            split = 3 if first == "bank-then-consumption" else 4
            purchase.write_text("".join(lines[:split]))
            wx.write_text("".join(lines[:2]+lines[split:]))
            batches[first] = [[bank],[purchase],[wx]]
        joined = not (ambiguous or mismatch or defer or earlier or ignore)
        previous_ids = set()
        for files in batches[first]:
            prep = cli("import","prepare",*map(str,files))
            args = [arg for s in prep["sources"] for arg in ("--map",s["ref"]+"="+str(account))]
            plan = cli("import","preview","--preparation-id",prep["preparation_id"],*args)
            proposals = {p["suggestion_id"]:p for i in plan["items"] for p in i["relations"]}
            if first == "bank-then-consumption" and files == [purchase]:
                assert not proposals
                cli("import","confirm",plan["batch_id"])
                continue
            split_refund = first == "bank-then-one-refund" and files != [bank]
            refund_count = mirror_count - 1
            if split_refund:
                refund_count = 1 if files == [purchase] else refund_count - 1
            assert len(proposals) == refund_count * len(files)
            assert all(p["action"]=="defer" for p in proposals.values())
            choices = [a for key in proposals for a in ("--decide",key+"=accept")]
            held = defer if files == batches[first][-1] else earlier
            initial = choices[:-2*max(1,held)]
            batch = cli("import","preview","--batch-id",plan["batch_id"],*initial) if initial else plan
            assert not any("payment_mirrors" in p for i in batch["items"] for p in i["relations"])
            if ignore:
                choices[-1] = choices[-1].replace("=accept","=ignore")
            if not held or ignore:
                batch = cli("import","preview","--batch-id",batch["batch_id"],*choices[-2:])
            merged = joined and files == batches[first][-1]
            links = [p for i in batch["items"] for p in i["relations"]]
            mirrors = {json.dumps(m,sort_keys=True) for p in links for m in p.get("payment_mirrors",[])}
            assert len(mirrors) == (mirror_count if merged else 0), (day,len(mirrors))
            if merged:
                amounts_by_ref = {row["row_ref"]:Decimal(row["amount"]) for row in batch["items"]}
                def amount_of(ref):
                    if "row_ref" in ref:
                        return amounts_by_ref[ref["row_ref"]]
                    return Decimal(sql(f"SELECT amount FROM cash_transactions WHERE workspace_id='{workspace}' AND id={int(ref['transaction_id'])}"))
                first_page = cli("import","review",batch["batch_id"],"--limit","1")
                assert first_page["items"] == batch["items"][:1]
                for index, link in enumerate(links):
                    assert link["projection"]["amount"] == str(net)
                    payment, refund, *previous = link["payment_mirrors"]
                    assert [amount_of(r) for r in payment] == [-100,-100]
                    assert [amount_of(r) for r in refund] == [amount_of(link["members"][1])]*2
                    assert [[amount_of(r) for r in pair] for pair in previous] == ([[30,30]] if split_refund and index == 0 else [])
                if first is None:
                    interrupt_mirror_write(batch["batch_id"])
                assert cli("import","review",batch["batch_id"]) == batch
            if previous_ids and not prior_state:
                if not held:
                    assert all(p["action"]=="accept" and p["projection"]["amount"]=="-50" for p in links)
                interrupt_mirror_write(batch["batch_id"])
                assert previous_ids == {r for c in suggestions(old) if "accept" in c["allowed_actions"] for r in c["relation_ids"]}
            saved = cli("import","confirm",batch["batch_id"])
            replay = cli("import","confirm",batch["batch_id"])
            assert replay == saved
            if earlier and files == batches[first][0]:
                old = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND record_type='consumption'")
                previous_ids = {r for c in suggestions(old) if "accept" in c["allowed_actions"] for r in c["relation_ids"]}
                assert len(previous_ids) == earlier
                if prior_state:
                    prior_id = int(min(previous_ids))
                    if prior_state == "stale":
                        sql(f"UPDATE cash_relation_candidates SET validity='stale' WHERE relation_id={prior_id}")
                    elif prior_state == "revised":
                        sql(f"UPDATE cash_transactions SET row_revision=row_revision+1 WHERE id={int(old)}")
                    elif prior_state == "exhausted":
                        sql(f"UPDATE transaction_relations SET row_revision=9223372036854775806 WHERE id={prior_id}")
                    elif prior_state == "grouped":
                        sql(f"UPDATE transaction_relations SET decision_group_id='existing' WHERE id={prior_id}")
                    elif prior_state == "rejected":
                        target = next(c for c in suggestions(old) if str(prior_id) in c["relation_ids"])
                        save(preview(decide(old,target["suggestion_id"],"ignore")),"reject-old-"+day)
            if merged:
                assert sql(f"""SELECT count(*) FROM cash_mutation_results
                    WHERE workspace_id='{workspace}' AND receipt_id='{saved["receipt_id"]}'
                    AND result_kind='relation' AND outcome='confirmed'""") == str(len(proposals)+mirror_count)
        def amounts():
            page = cli("cash","list","--start-index","0","--timezone","Asia/Shanghai","--date-from",when,
                       "--date-to",when,"--json")["page"]
            return sorted(Decimal(row["amount"]) for row in page["items"])
        if joined:
            assert amounts() == [net]
            anchor = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND source_type='wechat' AND record_type='consumption'")
            choice = next(it for it in removals(anchor) if it["kind"]=="payment_mirror")
            assert len(choice["relation_ids"]) == mirror_count
            detached = preview(decide(anchor, choice["suggestion_id"], "remove"))
            assert save(detached, "remove-multiple-"+day)["summary"]["relations_removed"] == mirror_count
            assert amounts() == [net,net]
        elif prior_state:
            assert sql(f"""SELECT count(*) FROM transaction_relations r
                JOIN cash_transactions t ON t.id=r.primary_transaction_id AND t.workspace_id=r.workspace_id
                WHERE t.workspace_id='{workspace}' AND t.counterparty='{party}' AND r.kind='payment_mirror'""") == "0", prior_state
            assert amounts() == [-100,-100,20,20,30,30]
        elif (defer or earlier) and not ignore:
            def pending_count():
                headers = {"Authorization": "Bearer " + token, "x-ft-workspace-id": workspace,
                           "Content-Type": "application/json"}
                filters = {"confirmation_status":"pending", "hide_zero_amount":"false",
                           "import_receipt_id":saved["receipt_id"]}
                conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
                conn.request("POST", "/api/v1/cash-ledger/page",
                             json.dumps({"timezone":"Asia/Shanghai", "filters":filters, "limit":1}), headers)
                response = conn.getresponse()
                body = response.read()
                conn.close()
                assert response.status == 200, (response.status, body[:120])
                return json.loads(body)["pending_relation_count"]
            before = amounts()
            assert pending_count() == (len(before) if first is None else 1+defer), (day,before,pending_count())
            assert len(before) == 2+defer+earlier
            aggregate = "string_agg(id::text,',' ORDER BY id)" if pg else "group_concat(id,',')"
            members = sql(f"SELECT {aggregate} FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}'").split(",")
            assert len(members)==6
            anchor=members[0]
            def pending(member):
                option, = [c for c in suggestions(member) if "accept" in c["allowed_actions"]]
                return option
            group = pending(anchor)
            assert len(group["relation_ids"]) == mirror_count + defer + earlier, group
            assert previous_ids <= set(group["relation_ids"])
            assert {r["transaction_id"] for r in group["member_refs"]} == set(members)
            assert pending(members[-1])["suggestion_id"] == group["suggestion_id"]
            choice = preview(decide(anchor,group["suggestion_id"],"ignore" if reject else "accept"))
            if not reject:
                assert len(choice["items"])==1 and Decimal(choice["items"][0]["display"]["amount"])==net
            assert choice["can_commit"] and amounts()==before
            key = "deferred-joint-"+day
            if defer == 4 and not reject:
                fail_receipt(choice,key)
                assert amounts()==before and pending(anchor)==group
            receipt = save(choice,key)
            assert save(choice,key)==receipt
            assert pending_count() == 0
            if not reject:
                assert amounts()==[net]
                undo = next(c for c in removals(anchor) if set(c["relation_ids"])==set(group["relation_ids"]))
                save(preview(decide(anchor,undo["suggestion_id"],"remove")),key+"-undo")
            assert amounts()==before
        else:
            assert len(amounts()) >= 2
            anchor = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND source_type='wechat' AND record_type='consumption'")
            assert not any(len(c["relation_ids"])>1 for c in suggestions(anchor))
            if ignore:
                assert sql(f"""SELECT count(*) FROM transaction_relations r
                    JOIN cash_transactions t ON t.id=r.primary_transaction_id AND t.workspace_id=r.workspace_id
                    WHERE t.workspace_id='{workspace}' AND t.counterparty='{party}' AND r.state='draft'""") == str(max(defer-1,0))

    multiple_refunds("01",first="bank",earlier=2,defer=2)
    multiple_refunds("02",first="platform",earlier=1,defer=1,reject=True)
    multiple_refunds("03",first="platform",earlier=2)
    for number, state in enumerate(["stale","revised","grouped","rejected","exhausted"],4):
        multiple_refunds(f"{number:02}",first="bank",earlier=2,defer=2,prior_state=state)
    multiple_refunds("17")
    multiple_refunds("18",first="bank")
    multiple_refunds("19",first="platform")
    multiple_refunds("20",ambiguous=True)
    multiple_refunds("21",mismatch=True)
    multiple_refunds("22",defer=1)
    multiple_refunds("26",defer=4)
    multiple_refunds("27",defer=4,reject=True)
    multiple_refunds("28",defer=2,first="bank")
    multiple_refunds("29",defer=2,first="platform",reject=True)
    multiple_refunds("30",ignore=True)
    multiple_refunds("31",defer=2,ignore=True)
    multiple_refunds("24",first="bank-then-one-refund")
    multiple_refunds("25",first="bank-then-one-refund",third=True)
    multiple_refunds("23",first="bank-then-consumption")

    def refunds_after_payment(day, value, *, first=None, pending=False, wait_first=False, conflict=False, accept_one=False, ambiguous=False):
        when = "2026-11-" + day
        party = "面包房" + day
        wx = Path(temp) / f"after-{day}-wx.csv"
        bank = Path(temp) / f"after-{day}-bank.csv"
        wallet_header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        card_header = "卡号：6222020012345678\n"+bank_header.rstrip()+",商户单号,交易单号\n"
        wx.write_text(wallet_header+f"{when} 10:00:00,商户消费,{party},面包,支出,100,建设银行储蓄卡(5678),已支付,late-pay-{day},late-order-{day},\n")
        bank.write_text(card_header+f"1,消费,人民币,钞,{when},-100,200,面包,{party},late-order-{day},late-pay-{day}\n")
        for doc in [wx,bank]:
            cli("import","run",str(doc),"--account-id",account)
        def amount(expected):
            page=cli("cash","list","--start-index","0","--timezone","Asia/Shanghai","--date-from",when,
                     "--date-to",when,"--hide-zero-amount","false","--json")["page"]
            assert page["total_count"] == 1 and Decimal(page["items"][0]["amount"]) == expected, (day,page)
        amount(-100)
        def transaction(kind,source):
            return sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND record_type='{kind}' AND source_type='{source}'")
        anchor = transaction("consumption","wechat")
        original, = removals(anchor)
        wx.write_text(wallet_header+f"{when} 10:20:00,退款,{party},面包,收入,{value},建设银行储蓄卡(5678),退款成功,late-return-{day},late-order-{day},\n")
        reference = "other" if conflict else "late-return"
        bank.write_text(card_header+f"1,退款,人民币,钞,{when},{value},300,退款,{party},late-order-{day},{reference}-{day}\n")
        if ambiguous:
            bank.write_text(bank.read_text().replace(",交易单号",",交易流水号"))
            if first == "platform":
                with wx.open("a") as out:
                    out.write(f"{when} 10:25:00,退款,{party},面包,收入,{value},建设银行储蓄卡(5678),退款成功,extra-return-{day},late-order-{day},\n")
            else:
                with bank.open("a") as out:
                    out.write(f"2,退款,人民币,钞,{when},{value},320,退款,{party},late-order-{day},extra-id-{day}\n")
        batches = {None:[[wx,bank]], "bank":[[bank],[wx]], "platform":[[wx],[bank]]}
        for files in batches[first]:
            prep = cli("import","prepare",*map(str,files))
            args = [arg for s in prep["sources"] for arg in ("--map",s["ref"]+"="+str(account))]
            plan = cli("import","preview","--preparation-id",prep["preparation_id"],*args)
            links = [p for row in plan["items"] for p in row["relations"]]
            last = files == batches[first][-1]
            assert len(links) == len(files) + int(ambiguous and not last) and all(p["kind"]=="refund_offset" for p in links), (day,links)
            if (pending and last) or (wait_first and not last):
                assert all(p["action"]=="defer" for p in links)
                if accept_one and last:
                    plan = cli("import","preview","--batch-id",plan["batch_id"],"--decide",links[0]["suggestion_id"]+"=accept")
            else:
                choices = [a for p in links for a in ("--decide",p["suggestion_id"]+"=accept")]
                plan = cli("import","preview","--batch-id",plan["batch_id"],*choices)
                links = [p for row in plan["items"] for p in row["relations"]]
                for link in links:
                    expected = -100 + value * (2 if conflict else 1)
                    if ambiguous:
                        expected = -100 + value * (2 + int(last))
                    assert Decimal(link["projection"]["amount"]) == expected, (day,link)
                    assert len(link.get("payment_mirrors",[])) == int(not conflict and not ambiguous and last and not wait_first)
            receipt = cli("import","confirm",plan["batch_id"])
            assert cli("import","confirm",plan["batch_id"])["receipt_id"] == receipt["receipt_id"]
        if ambiguous:
            amount(-100 + value * 3)
            return
        returned = transaction("refund","wechat")
        def remaining():
            next_return=Path(temp)/f"remaining-{day}.csv"
            next_return.write_text(wallet_header+f"{when} 10:45:00,退款,{party},面包,收入,30,建设银行储蓄卡(5678),退款成功,late-extra-{day},late-order-{day},\n")
            extra = cli("import","preview",str(next_return),"--account-id",account)
            assert len(extra["items"][0]["relations"]) == int(value <= 70), (day, extra)
        if pending or wait_first:
            remaining()
            option, = [s for s in suggestions(returned) if "accept" in s["allowed_actions"]]
            assert len(option["relation_ids"]) == (2 if (first and not (wait_first and pending)) or accept_one else 3), option
            selected = preview(decide(returned,option["suggestion_id"]))
            assert selected["can_commit"] and Decimal(selected["items"][0]["display"]["amount"]) == value-100
            save(selected,"late-accept-"+day)
        amount(-100 + value * (2 if conflict else 1))
        remaining()
        original_id, = original["relation_ids"]
        assert sql(f"""SELECT count(*) FROM transaction_relations WHERE workspace_id='{workspace}'
            AND id={int(original_id)} AND active AND state='confirmed' AND decision_group_id IS NULL""") == "1"
        if not conflict:
            associated = next(c for c in removals(returned) if len(c["relation_ids"])>1)
            assert len(associated["relation_ids"]) == (2 if (first and not (wait_first and pending)) or accept_one else 3)
            save(preview(decide(returned,associated["suggestion_id"],"remove")),"late-remove-"+day)
            assert any(c["relation_ids"]==original["relation_ids"] for c in removals(anchor))

    refunds_after_payment("13",70,first="bank",wait_first=True,pending=True)
    refunds_after_payment("14",70,first="platform",wait_first=True)
    refunds_after_payment("11",20,first="platform",ambiguous=True)
    refunds_after_payment("12",20,first="bank",ambiguous=True)
    refunds_after_payment("01",30)
    refunds_after_payment("02",70)
    refunds_after_payment("03",70,first="platform")
    refunds_after_payment("04",30,first="bank")
    refunds_after_payment("05",30,conflict=True)
    refunds_after_payment("06",70,pending=True)
    refunds_after_payment("07",100)
    refunds_after_payment("08",70,pending=True,accept_one=True)
    refunds_after_payment("09",100,first="platform")
    refunds_after_payment("10",70,first="bank",pending=True)

    def follow_up(day, name, amounts, expected):
        documents = []
        platform, bank_amount = amounts
        if platform:
            wx = Path(temp) / f"{name}-platform.csv"
            wx.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                          f"2026-10-{day} 11:00:00,退款,茶社{day},退款,收入,{platform},建设银行储蓄卡(5678),退款成功,{name},shop-{day},\n")
            documents.append(str(wx))
        if bank_amount:
            bank = Path(temp) / f"{name}-bank.csv"
            bank.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",商户单号,交易流水号\n" +
                            f"1,退款,人民币,钞,2026-10-{day},{bank_amount},300,退款,茶社{day},shop-{day},{name}-rr\n")
            documents.append(str(bank))
        prepared = cli("import","prepare",*documents)
        mappings = [arg for group in prepared["sources"] for arg in ("--map",group["ref"]+"="+str(account))]
        plan = cli("import","preview","--preparation-id",prepared["preparation_id"],*mappings)
        assert len(plan["items"]) == len(documents)
        suggestions = [p for row in plan["items"] for p in row["relations"]]
        if expected is None:
            assert not suggestions, suggestions
            return
        assert len(suggestions)==len(documents) and all(p["action"]=="defer" for p in suggestions), suggestions
        choices = [arg for p in suggestions for arg in ("--decide",p["suggestion_id"]+"=accept")]
        selected = cli("import","preview","--batch-id",plan["batch_id"],*choices)
        for row in selected["items"]:
            link, = row["relations"]
            assert link["projection"]["amount"]==expected, link
        cli("import","confirm",selected["batch_id"])
        dates = ("--timezone","Asia/Shanghai","--date-from","2026-10-"+day,"--date-to","2026-10-"+day,"--json")
        results = cli("cash","list","--start-index","0","--hide-zero-amount","false",*dates)["page"]
        assert results["total_count"]==1 and Decimal(results["items"][0]["amount"])==Decimal(expected), results

    # 两边合并的 13 只扣一次。随后两笔独立退款共同占用剩下的 66。
    follow_up("09","after-merged", (10,None), "-66")
    follow_up("09","joint-overflow", (40,30), None)
    follow_up("09","joint-partial", (20,21), "-25")
    follow_up("09","remaining", (25,None), "0")

    # 已合并的消费收到原订单退款时，不能借同日另一笔平台消费重复合并。
    other = Path(temp) / "separate-bank-refund.csv"
    other.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",交易流水号\n" +
                     "1,商户消费,人民币,钞,2026-09-02,-28,200,茶水,茶馆02,tx-02-0\n"
                     "2,退款,人民币,钞,2026-09-02,28,228,退款,茶馆02,last-refund\n")
    bank = cli("import","preview",str(other),"--account-id",account)
    assert bank["items"] and bank["items"][0]["relations"], bank
    refund = bank["items"][0]["relations"][0]
    assert refund["kind"] == "refund_offset"
    decision = cli("import","preview","--batch-id",bank["batch_id"],
                   "--decide",refund["suggestion_id"]+"=accept")
    cli("import","confirm",decision["batch_id"])
    import_rows("other-payment", [
        "2026-09-02 10:00:00,商户消费,另一家,茶,支出,28,建设银行储蓄卡(5678),已支付,unrelated,other,",
    ], account)
    last = Path(temp) / "last-refund.csv"
    last.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
                    "2026-09-02 11:00:00,退款,茶馆02,退款,收入,28,建设银行储蓄卡(5678),退款成功,last-refund,mo-02-0,\n")
    plan = cli("import","preview",str(last),"--account-id",account)
    assert plan["items"][0]["relations"], plan
    refund = plan["items"][0]["relations"][0]
    assert refund["kind"] == "refund_offset" and refund["action"] == "accept"
    assert "payment_mirrors" not in refund, refund
    cli("import","confirm",plan["batch_id"])

    unknown = ["1,业务办理,人民币,钞,2026-08-01,-12,200,消费,未分类商家"]
    assert bank_import("unspecified", unknown, account)["drafts"] == 1
    assert bank_import("unspecified", unknown, account)["inserted"] == 0
    tid = sql("SELECT id FROM cash_transactions WHERE state='draft' AND record_type IS NULL AND record_subtype IS NULL AND amount='-12'")
    draft = cli("cash","record",tid,"--json")["record"]
    assert draft["state"] == "draft" and not draft["fields"]["record_type"]
    for intent,patch in [("save_draft",dict(note="手填")),("finalize_draft",dict(record_type="consumption",record_subtype="not_applicable"))]:
        change = dict(intent=intent,transaction_id=tid,expected_revision=int(draft["row_revision"]),patch=patch)
        save(preview(change), "type-"+intent)
        draft = cli("cash","record",tid,"--json")["record"]
    assert draft["state"] == "posted" and not draft["issues"]
    print("缺类型草稿、原文件重传和补齐转正式通过")

    def suggested(party):
        return sql(f"""SELECT count(*) FROM transaction_relations r JOIN cash_transactions t
            ON r.workspace_id=t.workspace_id AND r.primary_transaction_id=t.id
            WHERE t.counterparty='{party}' AND r.active AND r.state='draft'""")

    # 同一对的拒绝记录需保留。新来的转入、转出都能单独交给用户核对。
    def transfer_after_ignore(amount, fresh, *, blocked=None):
        bill = Path(temp) / f"ignored-transfer-{amount}.csv"
        party = f"转账复核{amount}"
        def plan(*items, note="网银", suffix=""):
            rows = [f"{i},转账,人民币,钞,2027-11-{i:02},{value},200,{note},{party},pair-{amount}-{i}{suffix}"
                    for i,value in items]
            bill.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",交易流水号\n" +
                            "\n".join(rows) + "\n")
            return preview_files(bill)
        def commit(current, action=None):
            if action:
                pair, = current["items"][0]["relations"]
                current = cli("import","preview","--batch-id",current["batch_id"],
                              "--decide",pair["suggestion_id"]+"="+action)
            return cli("import","confirm",current["batch_id"])

        original = [(2,-amount), (3,amount)]
        competing = fresh == "in" and not blocked
        if fresh == "out":
            commit(plan(*original))
            origin = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='{party}' AND CAST(amount AS NUMERIC)<0")
            option, = suggestions(origin)
            save(preview(decide(origin,option["suggestion_id"],"ignore")),f"reject-transfer-{amount}")
        else:
            rows = [*original, (4,amount)] if competing else original
            commit(plan(*rows), blocked if blocked in ("accept","defer") else "ignore")
        scope = f"""FROM transaction_relations r JOIN cash_transactions t
            ON t.workspace_id=r.workspace_id AND t.id=r.primary_transaction_id
            WHERE r.workspace_id='{workspace}' AND t.counterparty='{party}' AND r.active"""
        first = sql(f"SELECT r.id {scope}")
        if blocked == "manual":
            sql(f"UPDATE transaction_relations SET decision_source='manual' WHERE id={first}")
        if blocked == "group":
            sql(f"UPDATE transaction_relations SET decision_group_id='kept-{amount}' WHERE id={first}")
        if blocked == "options":
            sql(f"""INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,
                    candidate_component_id,expected_row_revision,evidence,validity)
                    SELECT workspace_id,{first},cash_transaction_id,id,1,'{{}}','stale' FROM cash_transaction_components
                    WHERE workspace_id='{workspace}' AND cash_transaction_id NOT IN (
                        SELECT id FROM cash_transactions WHERE counterparty='{party}') ORDER BY id LIMIT 1""")
        def proof():
            return sql(f"SELECT state||'-'||row_revision||'-'||decision_reason FROM transaction_relations WHERE id={first} AND active")
        before = proof()
        assert before.startswith({"accept":"confirmed","defer":"draft"}.get(blocked,"ignored")+"-")
        if not blocked:
            revision = plan(*original, note="更正")
            assert not any(row["relations"] for row in revision["items"])
            commit(revision)
            assert sql(f"SELECT count(*) FROM cash_transactions WHERE counterparty='{party}' AND row_revision>1")=="2"
        if competing:
            changed = plan((4,amount), note="改附言")
            assert not changed["items"][0]["relations"]
            later = plan((4,amount), (5,amount), note="改附言")
            assert not later["items"][0]["relations"]
        else:
            later = plan((4,amount) if fresh == "in" else (1,-amount))
        links = later["items"][-1]["relations"]
        assert [(p["kind"],p["action"]) for p in links] == (
            [] if blocked else [("transfer_pair","defer")]), (fresh, blocked, links)
        commit(later)
        assert proof() == before
        assert sql(f"SELECT count(*) {scope}") == ("1" if blocked else "2")
        if not blocked:
            new = sql(f"SELECT r.id {scope} AND r.state='draft'")
            fixed = "primary_transaction_id" if fresh == "in" else "secondary_transaction_id"
            assert sql(f"SELECT count(distinct {fixed}) FROM transaction_relations WHERE id IN ({first},{new})")=="1"
            if fresh == "out":
                added = sql(f"SELECT primary_transaction_id FROM transaction_relations WHERE id={new}")
                option, = suggestions(added)
                save(preview(decide(added,option["suggestion_id"])),"accept-after-ignore")
                assert sql(f"SELECT count(*) FROM transaction_relations WHERE id={new} AND state='confirmed' AND CAST(applied_amount AS NUMERIC)=0")=="1"
            other = plan((5,amount) if fresh == "in" else (1,-amount), suffix="-other")
            assert not other["items"][0]["relations"]
            assert proof() == before

    transfer_after_ignore(171,"in")
    transfer_after_ignore(172,"out")
    for value, protected in enumerate(("accept","defer","group","options","manual"), 173):
        transfer_after_ignore(value,"in",blocked=protected)

    # 忽略过的微信转账在重导时显示已退回。普通转账的例外不放宽原路退回。
    returned = Path(temp) / "ignored-then-returned.csv"
    header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
    sent = "2027-11-07 08:00:00,转账,被拒原转账,转出,支出,179,零钱,已支付,return-A,return-R,\n"
    returned.write_text(header + sent + "2027-11-07 08:00:01,转账,曾建议转入,转入,收入,179,零钱,已收款,return-B,BM,\n")
    initial = preview_files(returned)
    candidate, = initial["items"][0]["relations"]
    ignored = cli("import","preview","--batch-id",initial["batch_id"],"--decide",candidate["suggestion_id"]+"=ignore")
    cli("import","confirm",ignored["batch_id"])
    returned.write_text(header + sent.replace("已支付","已退回") +
                        "2027-11-07 08:05:00,转账退回,被拒原转账,退回,收入,179,零钱,已退回,return-R,RM,\n")
    plan = preview_files(returned)
    assert not any(row["relations"] for row in plan["items"])
    cli("import","confirm",plan["batch_id"])

    import_rows("different-names",[
        "2026-08-01 08:00:00,转账,异名转出,转账,支出,117,零钱,已支付,AX11,M11,",
        "2026-08-04 08:00:00,转账,异名入账,转账,收入,117,零钱,已收款,AX12,M12,",
    ], account)
    assert suggested("异名转出")=="1"
    def post_alias(payload, expected):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        headers = {"Authorization":"Bearer "+token,"Content-Type":"application/json","x-ft-workspace-id":workspace}
        conn.request("POST", "/api/v1/relations/aliases",
            json.dumps(payload),headers)
        response = conn.getresponse()
        body = json.load(response)
        conn.close()
        assert response.status == expected, response.status
        return body

    version = int(sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'"))
    def register_alias(kind, value, expected=200):
        return post_alias(dict(account_id=int(card),alias_type=kind,alias_value=value),expected)

    post_alias([int(card),"card_tail","9876"],400)
    invalid = post_alias(dict(account_id="sensitive-number",alias_type="card_tail",alias_value="9876"),400)
    assert "sensitive-number" not in json.dumps(invalid)
    assert int(sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'")) == version
    register_alias("card_tail","123",400)
    register_alias("account_identifier","12**3456",400)
    assert register_alias("account_identifier","1234567812345678")["created"]
    assert not register_alias("account_identifier","1234567812345678")["created"]
    assert int(sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'")) == version + 1
    bank_import("out-bank",[
        "1,转账,人民币,钞,2026-08-01,-118,199,网银,1234567812345678/跨币种转出",
        "2,转账,人民币,钞,2026-08-01,-119,80,网银,1234567812349999/已知不符",
    ],account)
    cli("account","add-currency",card,"--currency","USD")
    bank_import("in-bank",[
        "1,转账,美元,钞,2026-08-08,17,201,网银,收款人",
        "2,转账,人民币,钞,2026-08-02,119,320,网银,已知不符",
    ],card)
    assert suggested("跨币种转出")=="1" and suggested("已知不符")=="0"
    assert sql("SELECT count(*) FROM transaction_relations WHERE CAST(evidence AS TEXT) LIKE '%1234567812345678%'")=="0"
    print("短窗口异名、唯一账号跨币种和已登记不匹配通过")

    # 已登记完整账号不等于登记了尾号。提现只可使用显式登记的到账卡尾号。
    def cash_out(label, value, method):
        path = Path(temp) / f"account-{label}.csv"
        path.write_text("微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号\n"
                        f"2027-12-01 09:00:00,零钱提现,{label},提现,支出,{value},{method},提现已到账,wx-{value}\n")
        return preview_files(path)

    def apply(plan):
        return cli("import","confirm",plan["batch_id"])

    apply(cash_out("只登记全号",181,"工行(5678)"))
    bank_import("only-full",["1,转账,人民币,钞,2027-12-02,181,800,网银,本人"],card)
    assert suggested("只登记全号") == "0"
    assert register_alias("card_tail","0026")["created"]
    bank_import("in-tail",["1,转账,人民币,钞,2027-12-07,182,982,网银,本人"],card)
    first = cash_out("更新后匹配",182,"建设银行储蓄卡(9081)")
    assert not first["items"][0]["relations"]
    apply(first)
    latest = cash_out("更新后匹配",182,"工行(0026)")
    links = latest["items"][0]["relations"]
    assert [(p["kind"],p["action"]) for p in links] == [("transfer_pair","defer")], links
    assert all(tail not in json.dumps(latest["items"][0]["changes"]) for tail in ("0026","9081"))
    apply(latest)
    assert suggested("更新后匹配") == "1"
    remove = cash_out("更新后匹配",182,"/")
    assert not remove["items"][0]["relations"]
    apply(remove)
    assert suggested("更新后匹配") == "0"
    assert sql(f"SELECT count(*) FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='更新后匹配' AND counterparty_account=''")=="1"
    assert sql(f"SELECT count(*) FROM account_aliases WHERE workspace_id='{workspace}' AND alias_type='card_tail'")=="1"

    # 复导更正后按新完整账号评估 7 天窗口。确认后来源移除账号不会拆开已确认转账。
    bank_import("receive-correction",["1,转账,人民币,钞,2027-12-07,183,1165,网银,本人"],card)
    def correction(number):
        path = Path(temp) / "bank-correction.csv"
        path.write_text("卡号：6222020012345678\n" + bank_header.rstrip() + ",交易流水号\n"
                        f"1,转账,人民币,钞,2027-12-01,-183,300,网银,{number}/更正收款方,bank-out-183\n")
        return preview_files(path)

    apply(correction("0000"))
    changed = correction("1234567812345678")
    pair, = changed["items"][0]["relations"]
    assert pair["kind"] == "transfer_pair" and "1234567812345678" not in json.dumps(changed)
    scoped = f"WHERE workspace_id='{workspace}' AND counterparty='更正收款方'"
    apply(cli("import","preview","--batch-id",changed["batch_id"],"--decide",pair["suggestion_id"]+"=accept"))
    assert sql(f"SELECT counterparty_account FROM cash_transactions {scoped}")=="1234567812345678"
    assert json.loads(sql(f"SELECT counterparty_account_attrs FROM cash_transactions {scoped}")) == ["full"]
    saved = f"""FROM transaction_relations WHERE workspace_id='{workspace}' AND state='confirmed' AND active
        AND kind='transfer_pair' AND primary_transaction_id IN (SELECT id FROM cash_transactions {scoped})"""
    revision = sql(f"SELECT id||'-'||row_revision {saved}")
    apply(correction(""))
    assert sql(f"SELECT count(*) {saved}") == "1"
    assert sql(f"SELECT id||'-'||row_revision {saved}") == revision
    assert sql(f"SELECT counterparty_account FROM cash_transactions {scoped}")==""
    # 用户在收支详情清空过到账账号。原文仍含原卡，后续账单不能用它选中 7 天窗口的转入。
    apply(cash_out("手动清空到账卡",184,"工行(0026)"))
    cleared_id = sql(f"SELECT id FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='手动清空到账卡'")
    record = cli("cash","record",cleared_id,"--json")["record"]
    edit = dict(intent="edit_entry",transaction_id=cleared_id,expected_revision=int(record["row_revision"]),
                entry_id=record["entry"]["entry_id"],expected_entry_revision=int(record["entry"]["revision"]),
                patch=dict(counterparty_account="",counterparty_account_attrs=[]))
    save(preview(edit),"clear-wallet-card")
    bank_import("after-manual",["1,转账,人民币,钞,2027-12-07,184,1422,网银,本人"],card)
    assert suggested("手动清空到账卡") == "0"
    replaced = cash_out("手动清空到账卡",184,"建设银行(0026)")
    assert not replaced["items"][0]["relations"]
    apply(replaced)
    after = cli("cash","record",cleared_id,"--json")["record"]
    assert after["entry"]["fields"]["counterparty_account"] == ""
    assert after["entry"]["fields"]["counterparty_account_attrs"] == []
    assert after["fields"]["source_payload"]["支付方式"] == "建设银行(0026)"

    def updated_csv(header, row):
        path = Path(temp) / "account-fields.csv"
        path.write_text(header + "\n" + row + "\n")
        return preview_files(path)

    combined = "卡号：6222020012345678\n" + bank_header.replace("对方账号与户名\n","交易流水号,对方账号与户名")
    prefix = "1,转账,人民币,钞,2027-12-01,-185,166,网银,bank-out-185"
    apply(updated_csv(combined, prefix + ",0123/保留户名"))
    missing = updated_csv(combined, prefix)
    assert not missing["items"] or "changes" not in missing["items"][0], "缺少合列不应清空户名"
    partial = updated_csv(combined, prefix.replace("网银","柜面"))
    assert partial["items"][0]["counterparty"] == "保留户名"
    apply(partial)
    assert sql(f"SELECT counterparty_account FROM cash_transactions WHERE workspace_id='{workspace}' AND counterparty='保留户名'")=="0123"

    # 户名备用列与缺失合列同时出现。原列未提供，不能清空已有户名。
    extra_name = combined.replace("交易流水号,对方账号与户名","交易流水号,对方,对方账号与户名")
    extra_row = prefix.replace("-185","-190")+",备用户名"
    apply(updated_csv(extra_name,extra_row+",0123/备用户名"))
    assert not updated_csv(extra_name,extra_row)["items"]

    protected = ["1122334455667788","2122334455667788","3122334455667788","4122334455667788"]
    for header, template in [
        ("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方账号与户名,摘要,交易流水号",
         "2027-12-01 09:00:00,6222020012345678,借,人民币,186,800,{}/测试户名,消费,privacy-1"),
        ("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方账号,对方账号与户名,摘要,交易流水号",
         "2027-12-01 09:00:00,6222020012345678,借,人民币,187,613,{},{}/测试户名,消费,privacy-2"),
        ("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,收/付款方式",
         "2027-12-01 09:00:00,零钱提现,测试户名,提现,支出,188,工行({}),提现已到账,privacy-3,建行({})"),
    ]:
        for i in (0,2):
            plan = updated_csv(header, template.format(*protected[i:]))
            item, = plan["items"]
            assert all(digits not in json.dumps(plan) for digits in protected), template
            assert item["counterparty"] == "测试户名"
            if i:
                assert item["changes"], template
            apply(plan)

    protected = ("６２２２０３００１２３４５６７８", "62XXXXXX3377")
    for value in protected:
        plan = updated_csv(
            "入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方账号与户名,摘要,交易流水号",
            f"2027-12-01 09:00:00,6222020012345678,借,人民币,191,800,{value}／测试户名,消费,privacy-4")
        payload = json.dumps(plan, ensure_ascii=False)
        assert all(number not in payload for number in protected)
        assert plan["items"][0]["counterparty"] == "测试户名"
        apply(plan)

    for name in ("X1/东店", "X1"):
        plan = updated_csv(
            "入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要,交易流水号",
            f"2027-12-01 09:00:00,6222020012345678,借,人民币,192,800,{name},消费,privacy-5")
        assert plan["items"][0]["counterparty"] == name
        apply(plan)

    # 预览时关闭导入自动配对，确认前重新打开，仍不撤回既有转账建议。
    apply(cash_out("关闭配对",189,"工行(0026)"))
    bank_import("disabled",["1,转账,人民币,钞,2027-12-07,189,1611,网银,本人"],card)
    assert suggested("关闭配对") == "1"
    for enabled in (False, True):
        sql(f"UPDATE workspace_memberships SET import_auto_pairing={enabled},import_pairing_revision=import_pairing_revision+1 WHERE workspace_id='{workspace}'")
        if not enabled:
            off = cash_out("关闭配对",189,"工行(7777)")
            assert not off["items"][0]["relations"]
    apply(off)
    assert suggested("关闭配对") == "1", "关闭自动配对时应保留已有建议"
    print("转账更正、提现尾号、原确认保留和终端脱敏通过")

    # 多笔全退各自成组，单笔依据只包含本组的消费和退款。
    def check_refund_evidence():
        if pg:
            # 模拟已有其他工作区的统计信息，本次导入的工作区尚未采样。
            sql("""ANALYZE cash_transactions, cash_transaction_components, accounts, cash_entries,
                   cash_entry_members, transaction_relations, cash_relation_candidates""")
        cli("workspace", "create", "--name", "退款依据")
        wallet = str(cli("account", "create", "--name", "零钱")["id"])
        count = 3500
        rows = []
        for i in range(1, count + 1):
            rows.extend([
                f"2026-06-01 08:00:00,商户消费,店铺{i},购物,支出,{i},零钱,已支付,P{i},M{i},",
                f"2026-06-02 08:00:00,退款,店铺{i},退款,收入,{i},零钱,退款成功,R{i},M{i},",
            ])
        # 后一批要查前面各批的抵扣。每次导入和单笔详情都受现有的命令超时约束。
        for start in range(0, len(rows), 1000):
            import_rows("evidence", rows[start:start + 1000], wallet)
        page = cli("cash", "list", "--start-index", "0", "--limit", "1", "--hide-zero-amount", "false", "--json")["page"]
        assert page["total_count"] == count
        item, = page["items"]
        started = time.monotonic()
        view = cli("cash", "show", item["projection_id"], "--json")["evidence"]
        assert view["projection"]["amount"] == item["amount"] == "0"
        assert all(len(m["components"]) == 1 and m["counterparty"] == item["counterparty"] for m in view["members"])
        relation, = view["accepted_relations"]
        assert relation["kind"] == "refund_offset" and not view["inactive_relation_hints"]
        assert sorted(m["id"] for m in view["members"]) == sorted([
            relation["primary_record"]["id"], relation["secondary_record"]["id"],
        ])
        print(count, "组全退中查询单笔依据耗时 ms", round((time.monotonic() - started) * 1000, 2))

    check_refund_evidence()
