"""在独立空库通过真实 CLI 准备数据，验证 Compose 收支读取。"""
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
from decimal import Decimal
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse
import uuid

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


def lost_add_response(account, hide_receipt, blank=False):
    """真实写入后切断响应，必要时也屏蔽按键查询。"""
    from http.server import BaseHTTPRequestHandler, HTTPServer
    import threading
    calls = []
    class Drop(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass
        def forward(self):
            assert self.headers["x-ft-workspace-id"] == workspace
            assert self.headers["Authorization"] == "Bearer "+token
            key = self.headers.get("Idempotency-Key")
            calls.append((self.command,self.path,key))
            if hide_receipt and self.path.startswith("/api/v1/cash-mutations/receipts/"):
                self.send_error(404)
                return
            length = int(self.headers.get("Content-Length",0))
            conn = http.client.HTTPConnection(server.hostname, server.port,timeout=10)
            conn.request(self.command,self.path,self.rfile.read(length),dict(self.headers))
            response = conn.getresponse()
            data = response.read()
            conn.close()
            if self.command == "POST":
                assert response.status == 200
                self.close_connection = True
                if blank:
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(json.dumps(dict(json.loads(data),receipt_id="   ")).encode())
                return
            self.send_response(response.status)
            self.send_header("Content-Length",str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        do_POST = do_GET = forward
    with HTTPServer(("127.0.0.1",0),Drop) as proxy:
        url = "http://127.0.0.1:"+str(proxy.server_port)
        state = Path(temp)/"interrupted.json"
        state.write_text(json.dumps(dict(token=token,server=url,active_workspace_id=workspace)))
        thread = threading.Thread(target=proxy.serve_forever)
        thread.start()
        before = int(sql("SELECT ledger_seq FROM workspaces"))
        try:
            result = subprocess.run(["target/debug/ft-cli","--server",url,"cash","add","--account",account,
                    "--amount=-12.50","--currency","CNY","--occurred-at","2026-10-01T01:00:00Z",
                    "--type","consumption","--counterparty","小店","--note","中断测试","--json"],
                    env=dict(os.environ,FT_CLI_STATE=str(state)),capture_output=True,text=True,timeout=15)
        finally:
            proxy.shutdown()
            thread.join()
        value = json.loads(result.stdout)
        key = calls[1][2]
        assert key and calls == [("GET","/api/v1/cash-ledger/catalog",None),
                    ("POST","/api/v1/cash-records/commands",key),
                    ("GET","/api/v1/cash-mutations/receipts/by-key?key="+key,None)]
        assert int(sql("SELECT ledger_seq FROM workspaces")) == before+1
        if hide_receipt:
            assert result.returncode and value["error"] == dict(code="result_unknown",operation_id=key,commit_state="unknown")
        else:
            assert result.returncode == 0 and value["operation_id"] == key
            assert value["receipt"]["receipt_id"] == sql(f"SELECT id FROM cash_mutation_receipts WHERE idempotency_key='{key}'")
        return key


def capture_response(name, **values):
    if os.environ.get("FT_PAGE_FIXTURES"):
        backend = "postgresql" if pg else "sqlite"
        directory = Path(os.environ["FT_PAGE_FIXTURES"]) / backend
        directory.mkdir(parents=True, exist_ok=True)
        (directory / (name + ".json")).write_text(json.dumps(dict(backend=backend, workspace=workspace, **values)))


def deny_during_read(table, read):
    import hashlib
    digest = hashlib.sha256(token.encode()).hexdigest()
    error = change_during_read(table, read,
        f"UPDATE user_sessions SET active_workspace_id=NULL WHERE token_digest='{digest}'",
        f"UPDATE user_sessions SET active_workspace_id='{workspace}' WHERE token_digest='{digest}'")
    assert error["error"]["code"] == "workspace_access_denied"


def role_during_read(table, read, role="viewer"):
    import hashlib
    digest = hashlib.sha256(token.encode()).hexdigest()
    member = (f"workspace_id='{workspace}' AND user_id="
              f"(SELECT user_id FROM user_sessions WHERE token_digest='{digest}')")
    original = sql(f"SELECT role FROM workspace_memberships WHERE {member}")
    assert original in ("admin", "editor", "viewer") and original != role
    return change_during_read(table, read,
        f"UPDATE workspace_memberships SET role='{role}' WHERE {member}",
        f"UPDATE workspace_memberships SET role='{original}' WHERE {member}")


def change_during_read(table, read, change, restore):
    with subprocess.Popen(["psql","-XAtq","-v","ON_ERROR_STOP=1",url],stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE,text=True) as writer, ThreadPoolExecutor(1) as pool:
        writer.stdin.write(f"BEGIN; LOCK TABLE {table} IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
        writer.stdin.flush()
        assert writer.stdout.readline().strip()=="1"
        racing = pool.submit(read)
        try:
            for _ in range(100):
                if sql(f"SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%{table}%'")!="0":
                    break
                time.sleep(0.02)
            else:
                raise AssertionError("未等到账本读取")
            assert sql(change + " RETURNING 1") == "1"
            writer.stdin.write("COMMIT;\n")
            writer.stdin.close()
            return racing.result()
        finally:
            if not writer.stdin.closed:
                writer.stdin.close()
            sql(restore)


def members(projection, status=200, scope=True, path="members", capture=None):
    conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if scope:
        headers["x-ft-workspace-id"] = workspace
    key = "transaction_id" if path == "record" else "projection_id"
    conn.request("POST", "/api/v1/cash-ledger/" + path, json.dumps({key: projection}), headers)
    response = conn.getresponse()
    body = response.read()
    conn.close()
    assert response.status == status, (response.status, body[:150])
    if capture:
        capture_response(capture, body=body.decode())
    if path == "sources" and status == 200 and b'9876543210' in body:
        capture_response("precise-sources", body=body.decode())
        assert b'0.123456789012345678901' in body
        if os.environ.get("FT_PAGE_FIXTURES"):
            dest = Path(os.environ["FT_PAGE_FIXTURES"]) / ("pg" if pg else "sqlite")
            dest.mkdir(parents=True, exist_ok=True)
            (dest / "sources.json").write_bytes(body)
    if path not in ("sources", "record") or status != 200:
        assert b'source_payload' not in body
    return json.loads(body)


def record(transaction, status=200, scope=True, capture=None):
    return members(transaction, status, scope, "record", capture)


def sources(projection, status=200, scope=True):
    return members(projection, status, scope, "sources")


def catalog(status=200, scoped=True, path="cash-ledger/catalog"):
    conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    headers = {"Authorization": "Bearer " + token}
    if scoped:
        headers["x-ft-workspace-id"] = workspace
    conn.request("GET", "/api/v1/" + path, headers=headers)
    response = conn.getresponse()
    body = response.read()
    conn.close()
    assert response.status == status, (response.status, body[:150])
    return json.loads(body)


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
    catalog(403, False)
    first_catalog = catalog()
    assert first_catalog["categories"] == {"revision": 0, "items": []}
    # 独立服务启用 RUST_LOG=sqlx::query=debug，将日志和进程号传给测试。
    if os.environ.get("FT_CATEGORY_PERF_LOG"):
        log = Path(os.environ["FT_CATEGORY_PERF_LOG"])
        pid = int(os.environ["FT_CATEGORY_SERVER_PID"])
        def rss_kib():
            return int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(pid)]))
        def insert_tree():
            fixtures = []
            for i in range(1000):
                depth = i % 5 + 1
                parent = f"'perf-{i-1}'" if depth > 1 else "NULL"
                path = "/" + "".join(f"perf-{j}/" for j in range(i-depth+1, i+1))
                fixtures.append(f"('perf-{i}','{workspace}',{parent},COALESCE({parent},''),'n{i}','n{i}','{path}',{depth},{i},1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
            sql("""INSERT INTO cash_categories(id,workspace_id,parent_id,parent_scope_key,name,normalized_name,
                category_path,depth,sort_order,revision,created_at,updated_at) VALUES """ + ",".join(fixtures))
        insert_tree()
        times, queries, rss = [], [], [rss_kib()]
        for _ in range(20):
            offset = log.stat().st_size
            start = time.perf_counter()
            tree = catalog(path="cash-categories")
            times.append((time.perf_counter()-start)*1000)
            rss.append(rss_kib())
            assert len(tree["items"]) == 1000 and tree["items"][-1]["path"] == [f"n{i}" for i in range(995,1000)]
            with log.open("rb") as stream:
                stream.seek(offset)
                queries.append(sum(b"sqlx::query" in row and b"SELECT" in row for row in stream))
        print(database if pg else "sqlite", "categories 1000, queries", max(queries),
              "P95 ms", round(sorted(times)[18], 2), "RSS delta KiB", max(rss)-rss[0])
        assert min(queries) >= 2 and max(queries) <= 5, queries
        for level in range(5,0,-1):
            sql(f"DELETE FROM cash_categories WHERE depth={level} AND workspace_id='{workspace}' AND id LIKE 'perf-%'")
    assert [a["id"] for a in first_catalog["accounts"]] == [int(account)]
    account_path = f"accounts/by-id/{account}"
    summary = catalog(path=account_path)
    assert catalog(path="accounts") == {"items":[summary],"count":1}
    assert summary["active"] is True and summary["revision"] == 1 and summary["currencies"] == ["CNY"]
    assert summary["id"] == int(account) and summary["name"] == "零钱" and summary["type"] == "cash"
    assert summary["created_at"] and summary["updated_at"]
    sql(f"UPDATE accounts SET currencies=NULL,active=false WHERE id={int(account)}")
    try:
        inactive = dict(summary, active=False, currencies=None)
        assert catalog(path=account_path) == inactive
        assert catalog(path="accounts") == {"items":[inactive],"count":1}
        assert catalog(path="accounts?active=true") == {"items":[],"count":0}
        sql(f"UPDATE accounts SET active=true,currencies='{{}}' WHERE id={int(account)}")
        for path in ("accounts", account_path):
            assert catalog(500, path=path)["error"]["code"] == "storage_decode_failed"
    finally:
        sql(f"""UPDATE accounts SET active=true,currencies='["CNY"]' WHERE id={int(account)}""")
    assert catalog(path=account_path) == summary
    if pg:
        deny_during_read("accounts", lambda: catalog(403))
        deny_during_read("cash_categories", lambda: catalog(403, path="cash-categories"))
        for path in (account_path+"?view=cash", account_path+"?view=cash-details",
                     "accounts?view=cash", "accounts", account_path):
            deny_during_read("accounts", lambda: catalog(403, path=path))
        for view in ("cash", "cash-details"):
            response = role_during_read("accounts", lambda: catalog(409, path=account_path+"?view="+view))
            assert response["error"]["code"] == "workspace_conflict"
    for path in (account_path, "accounts"):
        for query in ("view=typo", "view=", "view=cash&view=cash", "view=wrong&view=cash"):
            assert catalog(400, path=path+"?"+query)["error"]["code"] == "invalid_filter"
    print("账户列表、详情与余额查询边界通过")
    options = first_catalog["options"]
    try:
        for role in ("viewer","editor","admin"):
            sql(f"UPDATE workspace_memberships SET role='{role}'")
            actual = catalog()
            assert actual["options"] == options
            capture_response("ledger-options-"+role,role=role,catalog=actual)
    finally:
        sql("UPDATE workspace_memberships SET role='admin'")
    types = {t["value"]: [s["value"] for s in t["subtypes"]] for t in options["record_types"]}
    assert len(types) == 17 and types["transfer_in"] == [
        "ordinary_transfer", "cross_border_remittance", "internal_account_transfer"]
    assert len(options["relation_types"]) == 3
    assert page(start_index=0)["total_count"] == 0
    assert int(sql("SELECT ledger_seq FROM workspaces")) == 1
    def write(path, data, method="POST", status=200, key=None):
        if path.startswith("cash-categories") and method != "DELETE" and "expected_revision" not in data:
            data = dict(data, expected_revision=catalog()["categories"]["revision"])
        before = page(start_index=0)
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        conn.request(method, "/api/v1/" + path, json.dumps(data),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                      "x-ft-workspace-id": workspace, **({"Idempotency-Key": key or "fixture-"+str(before["projection_version"])}
                                                       if key or path=="cash-records" else {})})
        res = conn.getresponse()
        payload = res.read()
        conn.close()
        assert res.status == status, (path, res.status, payload)
        current = page(start_index=0)
        assert current["projection_version"] == before["projection_version"] + (status == 200), path
        page(409 if status == 200 else 200, start_index=0, expected_snapshot=before["snapshot"])
        return json.loads(payload)

    def create_account(name, currencies=("CNY",), status=200):
        saved = write("accounts", dict(name=name, type="cash", currencies=currencies),
                      status=status, key=str(uuid.uuid4()))
        if status == 200:
            return int(saved["account_id"])

    def edit_account(ref, patch, status=200, revision=None):
        if revision is None:
            revision = int(sql(f"SELECT revision FROM accounts WHERE id={int(ref)}"))
        body = dict(expected_revision=revision)
        if patch is not None:
            body["patch"] = patch
        return write(f"accounts/by-id/{ref}", body, "DELETE" if patch is None else "PATCH", status, str(uuid.uuid4()))

    edit_account(account, {"name": "零钱账户", "active": True})
    edit_account(account, {"name": "零钱"})
    edit_account(99999, {"name": "不存在"}, 404, revision=1)
    commands = []
    empty = catalog(path="cash-categories")
    def category_command(path, method="POST", **fields):
        request = dict(fields, expected_revision=catalog()["categories"]["revision"])
        response = write(path,request,method)
        commands.append(dict(method=method,path="/api/v1/"+path,request=request,
                             body=response,directory=catalog(path="cash-categories")))
        return response
    root = category_command("cash-categories",name="餐饮",parent_id=None,description=" 日常 ")
    category = root["id"]
    assert root["path"] == ["餐饮"] and root["revision"] == 1 and root["description"] == "日常"
    write("cash-categories", {"name":"过期", "expected_revision":0}, status=409)
    branch = write("cash-categories", {"name":"早餐", "parent_id":category})
    child = branch["id"]
    assert branch["path"] == ["餐饮","早餐"] and branch["revision"] == 2 and branch["description"] is None
    endpoint = "cash-categories/" + category
    expired = write(endpoint, {"name":"未保存","expected_revision":1}, "PATCH", 409)
    assert expired["error"]["code"] == "category.revision_conflict"
    for invalid in [{"name":" "}, {"description":"长"*501}, {"parent_id":category}, {"parent_id":child}]:
        write(endpoint, invalid, "PATCH", 400)
    renamed = write(endpoint, {"name": "吃饭", "sort_order": 2, "description":""}, "PATCH")
    assert renamed["path"] == ["吃饭"] and renamed["revision"] == 3 and renamed["description"] is None
    assert sql("SELECT category_path FROM cash_categories WHERE name='早餐'") == f"/{category}/{child}/"
    other_category = write("cash-categories", {"name":"交通", "sort_order":1})["id"]
    directory = catalog()["categories"]
    standalone = catalog(path="cash-categories")
    capture_response("category-directories",empty=empty,nested=standalone)
    assert standalone["revision"] == directory["revision"]
    assert [item["id"] for item in standalone["items"]] == [other_category, category, child]
    assert standalone["items"][-1]["path"] == ["吃饭","早餐"]
    assert directory["revision"] == 4 and all(c["revision"] == 4 for c in directory["items"])
    assert [c["id"] for c in directory["items"]] == [other_category, category, child]
    assert directory["items"][-1]["ancestors"] == [{"id": category, "name": "吃饭"}]
    assert directory["items"][1]["ancestors"] == []
    option = next(c for c in page()["filter_options"]["categories"] if c["id"] == category)
    assert option["name"] == "吃饭" and option["sort_order"] == 2
    sql("""CREATE FUNCTION abort_publish() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'publish failed'; END; $$;
           CREATE TRIGGER abort_publish BEFORE UPDATE OF ledger_seq ON workspaces
           FOR EACH ROW EXECUTE FUNCTION abort_publish();""" if pg else
        """CREATE TRIGGER abort_publish BEFORE UPDATE OF ledger_seq ON workspaces
           BEGIN SELECT RAISE(ABORT,'publish failed'); END;""")
    try:
        edit_account(account, {"name": "未提交", "active": False}, 503)
        assert sql("SELECT name FROM accounts") == "零钱"
        write("cash-categories/" + category, {"name":"未提交", "sort_order": 6}, "PATCH", 503)
        assert sql("SELECT category_path FROM cash_categories WHERE name='早餐'") == f"/{category}/{child}/"
        assert catalog()["categories"] == directory
        assert sql("SELECT sort_order FROM cash_categories WHERE name='吃饭'") == "2"
    finally:
        sql("DROP TRIGGER abort_publish ON workspaces; DROP FUNCTION abort_publish();" if pg
            else "DROP TRIGGER abort_publish;")
    page(403, scope=False)
    page(403, scope="wrong")
    page(400, limit=0)
    page(400, filters={"unknown": 1})
    # 已配置账户币种。原临时命令不再接受写入参数。
    assert first_catalog["accounts"][0]["currencies"] == ["CNY"]
    seq_before = int(sql("SELECT ledger_seq FROM workspaces"))
    bad = subprocess.run(["target/debug/ft-cli","--server",base,"cash","record","--account-id",account,
                          "--currency","CNY","--amount=-1","--type","consumption","--occurred-at","2023-01-01T00:00:00Z",
                          "--json"],capture_output=True,text=True,timeout=12)
    assert bad.returncode and "error" in json.loads(bad.stdout) and int(sql("SELECT ledger_seq FROM workspaces")) == seq_before
    for i, (amount, day) in enumerate([("-28", "2023-06-30T16:00:00Z"), ("7", "2023-06-30T15:59:59Z")]):
        saved = cli("cash", "add", "--account", account, "--currency", "CNY", "--amount=" + amount,
            "--occurred-at", day, "--type", "consumption" if i == 0 else "income", "--subtype","not_applicable",
            "--note", "门店" if i == 0 else "入账", "--workspace", workspace,"--json")
        assert set(saved) == {"operation_id","receipt"}
        receipt = saved["receipt"]
        assert receipt["committed"] and receipt["operation_kind"] == "cash_create_manual"
        assert receipt["status"] == "success" and receipt["ledger_seq"] == str(seq_before+i+1)
        assert receipt["receipt_id"] == sql(f"SELECT id FROM cash_mutation_receipts WHERE idempotency_key='{saved['operation_id']}'")
        assert receipt["plan_id"] is None and receipt["summary"] == {} and receipt["commit_outcome"] is None
        lookup = cli("cash","record",receipt["retained_transaction_id"],"--json")
        assert set(lookup) == {"record","workspace_id","ledger_seq"}
        assert lookup["workspace_id"] == workspace and lookup["ledger_seq"] == receipt["ledger_seq"]
        one = lookup["record"]
        assert one["fields"]["amount"] == amount and one["transaction_id"] == receipt["retained_transaction_id"]
        assert one["row_revision"] == one["entry"]["revision"] == "1"
        assert one["projection_ref"]["projection_version"] == receipt["ledger_seq"]
        assert "unavailable_reason" not in one and "component_choices" not in one
    grandchild = write("cash-categories", {"name":"面条","parent_id":child})["id"]
    cousin = write("cash-categories", {"name":"早餐","parent_id":other_category})["id"]
    sql(f"UPDATE cash_entries SET category_id='{grandchild}' WHERE note='门店'")
    def by_parent():
        return page(filters={"category_id":category})["items"]
    original = by_parent()
    assert len(original) == 1
    def rename_parent(name,status=200):
        return write("cash-categories/"+category,{"name":name},"PATCH",status)
    assert sql(f"SELECT category_path FROM cash_categories WHERE id='{grandchild}'") == f"/{category}/{child}/{grandchild}/"
    sql(f"UPDATE cash_categories SET category_path='/吃饭/早餐/面条' WHERE id='{grandchild}'")
    category_command(endpoint,"PATCH",name="餐",parent_id=None,description="")
    assert by_parent()[0]["category"]["path"][0] == dict(id=category,name="餐")
    impact = catalog(path=f"cash-categories/{grandchild}/deletion-impact")
    if pg:
        deny_during_read("cash_categories", lambda: catalog(403, path=f"cash-categories/{grandchild}/deletion-impact"))
    assert impact["transactions"] == 1, impact
    assert impact["direct_usage_count"] == 1, impact
    leaf_revision = sql(f"SELECT revision FROM cash_categories WHERE id='{grandchild}'")
    rename_parent(" 餐饮 ")
    assert sql(f"SELECT revision FROM cash_categories WHERE id='{grandchild}'") == leaf_revision
    expected_path = [dict(id=category,name="餐饮"),dict(id=child,name="早餐"),dict(id=grandchild,name="面条")]
    changed_item = by_parent()[0]
    assert changed_item["category"]["path"] == expected_path
    assert changed_item["transaction_id"] == original[0]["transaction_id"]
    assert record(changed_item["transaction_id"])["entry"]["fields"]["category_id"] == grandchild
    assert sql(f"SELECT category_path FROM cash_categories WHERE id='{grandchild}'") == f"/{category}/{child}/{grandchild}/"
    assert sql(f"SELECT category_path FROM cash_categories WHERE id='{cousin}'") == f"/{other_category}/{cousin}/"
    assert next(c for c in page()["filter_options"]["categories"] if c["id"] == grandchild)["path"] == expected_path
    write(endpoint, {"parent_id":"unknown"}, "PATCH", 404)
    write("cash-categories/"+child, {"parent_id":other_category}, "PATCH", 409)
    write(endpoint+"/reorder", {"direction":"before_target", "target_id":child}, status=400)
    write(endpoint+"/reorder", {"direction":"last", "expected_revision":0}, status=409)
    moved = category_command(endpoint+"/reorder",direction="before_target",target_id=other_category)
    capture_response("category-commands",responses=commands)
    assert moved["path"] == ["餐饮"] and moved["revision"] == catalog()["categories"]["revision"]
    assert catalog()["categories"]["items"][0]["id"] == category
    write(endpoint+"/reorder", {"direction":"last"})
    assert catalog()["categories"]["items"][0]["id"] == other_category
    write(endpoint+"/reorder", {"direction":"after"}, status=400)
    write(endpoint+"/reorder", {"direction":"before"})
    assert catalog()["categories"]["items"][0]["id"] == category
    write(endpoint+"/reorder", {"direction":"before"}, status=400)
    write(endpoint+"/reorder", {"direction":"after"})
    assert catalog()["categories"]["items"][0]["id"] == other_category
    moved = write(endpoint, {"parent_id":cousin}, "PATCH")
    assert moved["path"] == ["交通","早餐","餐饮"] and moved["depth"] == 3
    assert len(by_parent()[0]["category"]["path"]) == 5
    assert sql(f"SELECT depth FROM cash_categories WHERE id='{grandchild}'") == "5"
    one = write("cash-categories", {"name":"衣"})
    assert catalog()["categories"]["items"][-1]["id"] == one["id"]
    write("cash-categories/"+other_category, {"parent_id":one["id"]}, "PATCH", 400)
    write(endpoint, {"parent_id":None}, "PATCH")
    assert by_parent()[0]["category"]["path"] == expected_path
    assert sql(f"SELECT depth FROM cash_categories WHERE id='{grandchild}'") == "3"
    assert one["category_path"] == "/"+one["id"]+"/"
    write("cash-categories", {"name":" 衣 "}, status=409)
    write("cash-categories/"+one["id"],{},"DELETE")
    directory_before = catalog()["categories"]
    assert rename_parent(" 交通 ",409)["error"]["code"] == "category.duplicate_name"
    assert write("cash-categories/"+category,{},"DELETE",409)["error"]["code"] == "category_has_children"
    assert catalog()["categories"] == directory_before
    sql("UPDATE cash_entries SET category_id=NULL WHERE note='门店'")
    for unused in (grandchild,cousin):
        write("cash-categories/"+unused,{},"DELETE")
    directory = catalog()["categories"]
    seq = int(sql("SELECT ledger_seq FROM workspaces"))
    sql("UPDATE workspace_memberships SET role='viewer'")
    assert catalog()["categories"] == directory
    first = page(start_index=0)
    entry = first["items"][0]
    def show(item):
        detail = cli("cash","show",item["projection_id"],"--workspace",workspace,"--json")
        assert set(detail) == {"workspace_id","ledger_seq","evidence"}
        assert detail["workspace_id"] == workspace and detail["ledger_seq"] == str(item["projection_version"])
        evidence = detail["evidence"]
        assert evidence["projection_version"] == detail["ledger_seq"]
        assert evidence["projection"]["projection_id"] == item["projection_id"]
        assert evidence["root_record"]["id"] == item["transaction_id"]
        assert "source_payload" not in str(evidence) and "component_accounts" not in evidence["projection"]
        return evidence
    single = show(entry)
    members(entry["projection_id"],403,False,"evidence")
    members("cash-entry:unknown",404,True,"evidence")
    member, = single["members"]
    assert member == dict(single["root_record"],roles=["root"])
    assert single["root_record"]["account_id"] == account and single["root_record"]["row_revision"] == "1"
    assert single["root_record"]["account"] == dict(id=account,name="零钱",type="cash",active=True)
    assert single["refund_timeline"] == single["accepted_relations"] == single["inactive_relation_hints"] == []
    assert single["funding_relation"] is None and member["components"][0]["amount"] == "-28"
    members(entry["projection_id"], 403, False)
    members("cash-entry:unknown", 404)
    assert members(entry["projection_id"]) == {"projection_version": seq, "members": [
        {"transaction_id": entry["transaction_id"], "row_revision": 1, "confirmation_status": "confirmed"}]}
    transaction = entry["transaction_id"]
    if os.environ.get("FT_PAGE_FIXTURES"):
        maximum = 9223372036854775807
        sql(f"UPDATE cash_transactions SET row_revision={maximum} WHERE id={int(transaction)};"
            f"UPDATE workspaces SET ledger_seq={maximum};")
        try:
            capture_response("confirmed-members", projection=entry["projection_id"], body=members(entry["projection_id"]))
        finally:
            sql(f"UPDATE cash_transactions SET row_revision=1 WHERE id={int(transaction)};"
                f"UPDATE workspaces SET ledger_seq={seq};")
    record(transaction, 403, False)
    for invalid in ["", "0", "-1", "abc", "9223372036854775808"]:
        record(invalid, 404)
    detail = record(transaction)
    assert detail["entry"]["editable_fields"] == detail["editable_fields"] == []
    assert detail["entry"]["fields"]["note"] == "门店" and detail["record_origin"] == "manual"
    assert detail["projection_ref"] == {"transaction_id": transaction, "projection_version": seq,
            "projection_id": entry["projection_id"], "attention_count": 0}
    assert detail["fields"]["amount"] == "-28" and detail["confirmation_status"] == "confirmed"
    sources(entry["projection_id"], 403, False)
    sources("cash-entry:unknown", 404)
    sql("""UPDATE cash_transactions SET source_payload=CASE WHEN amount LIKE '-%' THEN '{"商品":"咖啡","订单":98765432101234567890123456789,"汇率":0.123456789012345678901}' ELSE '{"商品":"其他条目"}' END""" +
        ("::jsonb" if pg else ""))
    source = sources(entry["projection_id"])
    if os.environ.get("FT_PAGE_FIXTURES"):
        record(transaction, capture="precise-record")
    assert "其他条目" not in str(source)
    payload = source["members"][0]["fields"]["source_payload"]
    assert payload["商品"] == "咖啡" and payload["订单"] == 98765432101234567890123456789
    raw = subprocess.check_output(["target/debug/ft-cli","--server",base,"cash","record",transaction,"--json"],timeout=12)
    original = json.loads(raw,parse_float=Decimal)["record"]["fields"]["source_payload"]
    assert original["订单"] == payload["订单"] and original["汇率"] == Decimal("0.123456789012345678901")
    assert source["projection"] == entry and source["projection_version"] == seq
    row, = source["members"]
    assert row["id"] == entry["transaction_id"] and row["row_revision"] == 1
    assert row["fields"]["note"] == "门店" and row["fields"]["amount"] == "-28"
    assert row["fields"]["components"][0]["account_id"] == account and row["relations"] == []
    assert row["components"][0]["account_name"] == "零钱"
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
    manual = record(transaction)
    assert "amount" in manual["editable_fields"] and "amount" in manual["entry"]["editable_fields"]
    assert "source_payload" not in manual["editable_fields"]
    if pg:
        assert role_during_read("cash_entries", lambda: record(transaction,409))["error"]["code"] == "workspace_conflict"
        assert role_during_read("cash_entries", lambda: record(transaction), "editor") == manual
    bill = Path(temp) / "refund.csv"
    bill.write_text("""微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,R1,M1," 仅保存原文 "
2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,R2,M2,
""", encoding="utf-8")
    if pg:
        # 读取账单期间切换工作区，CLI 批次查询不能返回先前的内容。
        frozen = cli("import", "preview", str(bill), "--account-id", account)["batch_id"]
        def batch_read(suffix):
            conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
            headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
            conn.request("GET", "/api/v1/cash-import/batches/" + frozen + suffix, headers=headers)
            result = conn.getresponse()
            data = result.read()
            conn.close()
            assert result.status == 403 and "星巴克" not in data.decode(), (suffix, result.status)
            return json.loads(data)
        for suffix in ("", "/sources", "/mapping", "/processing", "/review"):
            deny_during_read("cash_import_batches", lambda: batch_read(suffix))
    def preview_files(files):
        prepared = cli("import", "prepare", *files)
        mappings = [arg for source in prepared["sources"] for arg in ("--map", f"{source['ref']}={account}")]
        return cli("import", "preview", "--preparation-id", prepared["preparation_id"], *mappings)

    def preview_pair(files, kind):
        before = sql("SELECT count(*) FROM transaction_relations")
        preview = preview_files(files)
        assert cli("import", "review", preview["batch_id"])["items"] == preview["items"]
        assert sql("SELECT count(*) FROM transaction_relations") == before
        pair = preview["items"][0]["relations"][0]
        assert all(item["relations"][0] == pair for item in preview["items"])
        assert pair["kind"] == kind and pair["action"] == "defer" and pair["suggestion_id"]
        assert {item["row_ref"] for item in preview["items"]} == {
            member["row_ref"] for member in pair["members"] if "row_ref" in member}
        return preview
    preview_pair([str(bill)], "refund_offset")

    def fail_relation_result():
        # 单独让关联结果写入失败，确认流水、建议、版本与收据都回滚。
        before = sql("SELECT ledger_seq FROM workspaces")
        def counts():
            return [sql("SELECT count(*) FROM " + table) for table in
                    ("cash_transactions", "transaction_relations", "cash_mutation_receipts")]
        original = counts()
        sql("""CREATE FUNCTION fail_relation() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'relation result'; END; $$;
               CREATE TRIGGER fail_relation BEFORE INSERT ON cash_mutation_results
               FOR EACH ROW WHEN (NEW.result_kind='relation') EXECUTE FUNCTION fail_relation();"""
            if pg else """CREATE TRIGGER fail_relation BEFORE INSERT ON cash_mutation_results
               WHEN NEW.result_kind='relation' BEGIN SELECT RAISE(ABORT,'relation result'); END;""")
        try:
            failed = subprocess.run(["target/debug/ft-cli","--server",base,"import","run",str(bill),
                                     "--account-id",account],capture_output=True,text=True,timeout=15)
            assert failed.returncode and json.loads(failed.stdout)["error"]["code"] == "result_unknown"
        finally:
            sql("DROP TRIGGER fail_relation ON cash_mutation_results; DROP FUNCTION fail_relation();" if pg
                else "DROP TRIGGER fail_relation;")
        assert counts() == original and sql("SELECT ledger_seq FROM workspaces") == before
    fail_relation_result()
    imported = cli("import", "run", str(bill), "--account-id", account)
    assert "仅保存原文" not in str(imported)
    assert "wechat_status" not in str(imported) and "relation_metadata" not in str(imported)
    def source_info(provider, order):
        raw = sql(f"SELECT relation_metadata FROM cash_transactions WHERE source_type='{provider}' AND CAST(source_payload AS TEXT) LIKE '%{order}%'")
        assert raw and raw not in ("null","None"), (provider,order)
        return json.loads(raw)
    charge, refund = (source_info("wechat",order) for order in ("R1","R2"))
    assert charge["payment_method"] == "零钱" and charge["merchant_order_id"] == "M1" and "_refund_signal" not in charge
    assert refund["txn_id"] == "R2" and refund["_refund_signal"] == "wechat_status"
    assert "仅保存原文" not in str(charge)
    assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE CAST(result_summary AS TEXT) LIKE '%wechat_status%'") == "0"

    def pending_batch(receipt_id, status=200, **options):
        return page(status, start_index=0,
            filters={"confirmation_status":"pending","hide_zero_amount":"false","import_receipt_id":receipt_id}, **options)
    relation_receipt = sql("SELECT id FROM cash_mutation_receipts WHERE operation_kind='import_confirm' ORDER BY created_at DESC LIMIT 1")
    def relation_result(receipt):
        where = f"FROM cash_mutation_results WHERE receipt_id='{receipt}' AND result_kind='relation'"
        assert sql("SELECT count(*) " + where) == "1"
        row = sql("SELECT relation_id " + where)
        assert row == sql("SELECT id FROM transaction_relations WHERE state='draft'")
        return row
    relation_history = [(relation_receipt, relation_result(relation_receipt))]
    related = pending_batch(relation_receipt,limit=20)
    suggestions = page(start_index=0, filters={"state":"relation_pending"})
    assert suggestions["total_count"] >= 2
    assert all("relation_pending" in row["attention_codes"] for row in suggestions["items"])
    assert related["total_count"] == related["pending_relation_count"] == 2 and related["filters"]["import_receipt_id"] == relation_receipt
    pending = page(start_index=0, limit=20, filters={"confirmation_status": "pending"})
    for item in pending["items"]:
        current = record(item["transaction_id"])
        assert current["confirmation_status"] == "pending" and current["relations"][0]["state"] == "draft"
        assert current["entry"]["original_note"] == current["fields"]["source_payload"]["商品"]
        assert members(item["projection_id"])["members"][0]["confirmation_status"] == "pending"
    assert pending["total_count"] == pending["pending_item_count"] == 2
    capture_response("pending-members", projection=item["projection_id"], body=members(item["projection_id"]))
    for pending_item in pending["items"]:
        hint, = show(pending_item)["inactive_relation_hints"]
        assert hint["status"] == "pending_review" and hint["kind"] == "refund_offset"
    # 只有关联另一端实际参与的组成项才能影响这笔收支的来源分类。
    primary = sql("SELECT primary_transaction_id FROM transaction_relations")
    component_id = sql("SELECT secondary_component_id FROM transaction_relations")
    shown = next(item for item in pending["items"] if item["transaction_id"] == primary)
    sql(f"""UPDATE cash_entries SET category_id='{child}' WHERE root_transaction_id={primary};
        UPDATE cash_transactions SET category_id='{child}' WHERE id=(SELECT secondary_transaction_id FROM transaction_relations)""")
    assert show(shown)["projection"]["category"]["id"] == child
    sql("UPDATE transaction_relations SET secondary_component_id=NULL")
    assert show(shown)["projection"]["category"] is None
    sql(f"""UPDATE transaction_relations SET secondary_component_id={int(component_id)};
        UPDATE cash_transactions SET category_id=NULL WHERE id=(SELECT secondary_transaction_id FROM transaction_relations);
        UPDATE cash_entries SET category_id=NULL WHERE root_transaction_id={primary}""")
    assert all(row["attention_codes"] == ["relation_pending"] for row in pending["items"])
    assert pending["monthly_summaries"][0]["currencies"] == [{"currency": "CNY", "income": "28", "expense": "-28"}]
    if os.environ.get("FT_PAGE_FIXTURES"):
        dest = Path(os.environ["FT_PAGE_FIXTURES"]) / ("pg" if pg else "sqlite")
        dest.mkdir(parents=True, exist_ok=True)
        for name, response in [("catalog", catalog()), ("first", first), ("beyond", beyond), ("pending", pending)]:
            (dest / (name + ".json")).write_text(json.dumps(response))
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

    def relation_input(relation):
        row = sql(f"SELECT primary_transaction_id FROM transaction_relations WHERE id={relation}")
        revision = int(sql(f"SELECT row_revision FROM cash_transactions WHERE id={row}"))
        command = dict(intent="maintain_relations", transaction_id=row, expected_revision=revision, patch={})
        plan = mutation("plans", command)
        item, = plan["items"]
        view = mutation(f"plans/{plan['plan_id']}/items/{item['preview_item_id']}")
        choice, = view["relation_choices"]
        return dict(command, relation_choices=[dict(suggestion_id=choice["suggestion_id"], action="accept")])

    def confirm_relation(plan, key, status=200):
        return mutation(f"plans/{plan['plan_id']}/commit",
                        dict(expected_plan_revision=plan["plan_revision"]), key, status)

    def finish_relation(relation, action):
        command = relation_input(relation)
        command["relation_choices"][0]["action"] = action
        confirm_relation(mutation("plans", command), "selection-"+str(relation))
        assert sql(f"SELECT state FROM transaction_relations WHERE id={relation}") == (
            "ignored" if action == "ignore" else "confirmed")

    relation = int(sql("SELECT id FROM transaction_relations"))
    seq = pending["projection_version"]
    accept = relation_input(relation)
    ignore = dict(accept, relation_choices=[dict(accept["relation_choices"][0], action="ignore")])
    selected = mutation("plans", accept)
    sql("UPDATE workspace_memberships SET role='viewer'")
    confirm_relation(selected, "viewer-merge", 403)
    sql("UPDATE workspace_memberships SET role='admin'")
    sql("UPDATE transaction_relations SET decision_group_id='joint'")
    mutation("plans", accept, status=409)
    mutation("plans", ignore, status=409)
    sql("UPDATE transaction_relations SET decision_group_id=NULL")
    sql("UPDATE cash_transactions SET record_origin='manual' WHERE record_origin='import'")
    mutation("plans", accept, status=409)
    sql("UPDATE cash_transactions SET record_origin='import' WHERE source_type IS NOT NULL")
    sql("UPDATE cash_relation_candidates SET expected_row_revision=2")
    mutation("plans", accept, status=409)
    sql("UPDATE cash_relation_candidates SET expected_row_revision=1")
    sql("""CREATE FUNCTION abort_merge() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'merge failed'; END; $$;
           CREATE TRIGGER abort_merge BEFORE UPDATE ON cash_entry_members
           FOR EACH ROW EXECUTE FUNCTION abort_merge();""" if pg else
        """CREATE TRIGGER abort_merge BEFORE UPDATE ON cash_entry_members
           BEGIN SELECT RAISE(ABORT,'merge failed'); END;""")
    try:
        confirm_relation(selected, "abort-merge", 503)
        assert sql("SELECT state FROM transaction_relations") == "draft"
        assert sql("SELECT count(*) FROM cash_relation_candidates WHERE validity='valid'") == "2"
        assert int(sql("SELECT ledger_seq FROM workspaces")) == seq
        assert sql("SELECT count(*) FROM cash_entries") == "4"
    finally:
        sql("DROP TRIGGER abort_merge ON cash_entry_members; DROP FUNCTION abort_merge();" if pg
            else "DROP TRIGGER abort_merge;")
    sql("""UPDATE cash_entries SET manual_fields='["note"]',note=id
        WHERE root_transaction_id IN (SELECT candidate_transaction_id FROM cash_relation_candidates)""")
    conflict = mutation("plans", accept)
    assert not conflict["can_commit"]
    confirm_relation(conflict, "conflicting-notes", 409)
    sql("""UPDATE cash_entries SET note='手工备注' WHERE manual_fields IS NOT NULL AND CAST(manual_fields AS TEXT)<>'[]'""")
    selected = mutation("plans", accept)
    rejected = mutation("plans", ignore)
    with ThreadPoolExecutor(max_workers=6) as workers:
        results = list(workers.map(lambda _: confirm_relation(selected, "merge-refund"), range(6)))
    assert all(r == results[0] for r in results)
    assert sql("SELECT state FROM transaction_relations") == "confirmed"
    confirm_relation(rejected, "late-ignore", 409)
    assert int(sql("SELECT ledger_seq FROM workspaces")) == seq + 1
    page(409, start_index=1, filters={"confirmation_status": "pending"}, expected_snapshot=pending["snapshot"])
    merged = page(start_index=0, limit=20, filters={"hide_zero_amount": "false"})
    assert merged["total_count"] == 3 and merged["pending_item_count"] == 0
    assert pending_batch(relation_receipt)["pending_relation_count"] == 0
    refund = next(i for i in merged["items"] if i["composition"] == ["refund_offset"])
    group = members(refund["projection_id"])
    capture_response("merged-members", projection=refund["projection_id"], body=group)
    assert group["projection_version"] == merged["projection_version"]
    assert len(group["members"]) == 2
    root = refund["transaction_id"]
    linked = show(refund)
    assert [r["id"] for r in linked["members"]] == [r["transaction_id"] for r in group["members"]]
    accepted, = linked["accepted_relations"]
    assert accepted["kind"] == "refund_offset" and accepted["id"] == str(relation)
    assert accepted["primary_record"]["id"] == root
    assert accepted["primary_component_id"] == accepted["primary_record"]["component"]["id"]
    assert accepted["secondary_record"]["amount"] == "28"
    refund_row, = linked["refund_timeline"]
    assert refund_row["amount"] == "28" and refund_row["record_id"] == sql("SELECT record_id FROM cash_transactions WHERE id="+accepted["secondary_record"]["id"])
    assert linked["inactive_relation_hints"] == []
    assert [r["transaction_id"] for r in group["members"]] == [
        root, next(row["transaction_id"] for row in pending["items"] if row["transaction_id"] != root)]
    assert all(r["confirmation_status"] == "confirmed" for r in group["members"])
    evidence = sources(refund["projection_id"])
    assert evidence["projection"] == refund
    assert [m["id"] for m in evidence["members"]] == [m["transaction_id"] for m in group["members"]]
    import hashlib
    original = record(root)
    note = original["fields"]["source_payload"]["商品"]
    expected = f'[{root}, {original["row_revision"]}, {json.dumps(note, ensure_ascii=False)}]'
    for m in evidence["members"]:
        detail = record(m["id"], capture="purchase-record" if m["id"] == root else "refund-record")
        assert detail["entry"]["fields"]["note"] == "手工备注"
        assert detail["fields"] == m["fields"] and detail["relations"] == m["relations"]
        assert detail["entry"]["original_note"] == note
        assert detail["entry"]["original_note_token"] == hashlib.sha256(expected.encode()).hexdigest()
        assert not detail["editable_fields"] and "amount" not in detail["entry"]["editable_fields"]
        assert detail["confirmation_status"] == "confirmed"
        assert m["fields"]["note"] != "手工备注"
        payload = m["fields"]["source_payload"]
        if m["fields"]["amount"] == "-28":
            assert payload["商品"] == "咖啡" and payload["备注"] == " 仅保存原文 "
            assert payload["金额(元)"] == "¥28.00" and payload["交易单号"] == "R1"
        else:
            assert payload["商品"] == "退款" and payload["备注"] == "" and payload["交易单号"] == "R2"
        assert any(r["state"] == "confirmed" for r in m["relations"])
    assert refund["note"] == "手工备注"
    assert refund["member_count"] == 2 and refund["amount"] == "0"
    assert sql("SELECT count(*) FROM cash_entries") == "3"
    assert sql("SELECT count(*) FROM cash_entry_members") == "4"
    # 合并退款与单笔收支共用分类入口，只有单成员同步独立恢复值。
    classifications = []
    def classify(ids, version, category_id, status=200, single=False):
        payload = dict(projection_version=version, category_id=category_id)
        endpoint = "cash-projections/categories"
        if single:
            endpoint = "cash-projections/" + ids[0] + "/category"
        else:
            payload["projection_ids"] = ids
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        conn.request("PUT", "/api/v1/" + endpoint, json.dumps(payload),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                      "x-ft-workspace-id": workspace})
        response = conn.getresponse()
        result = json.loads(response.read())
        conn.close()
        assert response.status == status, (response.status, result)
        if status==200 and not single and len(classifications)<5:
            classifications.append(dict(request=payload,body=result))
        return result

    selected = [entry["projection_id"],refund["projection_id"]]
    version = merged["projection_version"]
    assert version == int(sql("SELECT ledger_seq FROM workspaces"))
    before_source = sources(refund["projection_id"])["members"]
    key = selected[0].split(":",1)[1]
    assigned = classify(selected,version,child)
    assert assigned == dict(projection_version=version+1, projection_count=2,
                            updated_transaction_count=3,category_id=child)
    version += 1
    assert classify(selected,version,child) == assigned
    assert sql("SELECT count(*) FROM cash_transactions WHERE category_id IS NOT NULL") == "0"
    assert sources(refund["projection_id"])["members"] == before_source
    assert record(transaction)["entry"]["fields"]["category_id"] == child
    assert sql(f"SELECT count(*) FROM cash_entry_members WHERE standalone_values ->> 'category_id'='{child}'") == "1"
    assert sql(f"SELECT standalone_values ->> 'category_id' FROM cash_entry_members WHERE entry_id='{key}'") == child
    assert page(start_index=0, filters={"category_id":category, "hide_zero_amount":"false"})["total_count"] == 2
    for targets,base_version in [(selected,version-1), (selected+["cash-entry:missing"],version)]:
        assert classify(targets,base_version,None,409)["error"]["code"] == "projection.version_conflict"
    classify(selected,version,"missing",404)
    classify([],version,None,400)
    sql("UPDATE workspace_memberships SET role='viewer'")
    classify(selected,version,None,403)
    sql("UPDATE workspace_memberships SET role='admin'")
    sql("""CREATE FUNCTION abort_classify() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'abort'; END; $$;
           CREATE TRIGGER abort_classify BEFORE UPDATE ON cash_entry_members
           FOR EACH ROW EXECUTE FUNCTION abort_classify();""" if pg else
        """CREATE TRIGGER abort_classify BEFORE UPDATE ON cash_entry_members
           BEGIN SELECT RAISE(ABORT,'abort'); END;""")
    try:
        classify(selected,version,None,503)
    finally:
        sql("DROP TRIGGER abort_classify ON cash_entry_members; DROP FUNCTION abort_classify();" if pg
            else "DROP TRIGGER abort_classify;")
    assert int(sql("SELECT ledger_seq FROM workspaces")) == version
    assert sql(f"SELECT count(*) FROM cash_entries WHERE category_id='{child}'") == "2"
    write("cash-projections/categories",dict(projection_ids=selected,projection_version=version),"PUT",400)
    write("cash-projections/categories",dict(assignments=[dict(projection_id=1,category_id=None)]),"PUT",400)
    write("cash-projections/1/category",dict(projection_version=version,category_id=None),"PUT",409)
    for field in ("root_transaction_id","identity_transaction_id"):
        old = sql(f"SELECT {field} FROM cash_entries WHERE id='{key}'")
        sql(f"UPDATE cash_entries SET {field}=-1 WHERE id='{key}'")
        try:
            classify(selected,version,None,409)
        finally:
            sql(f"UPDATE cash_entries SET {field}={old} WHERE id='{key}'")
    sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id={transaction}")
    try:
        classify(selected,version,None,409)
    finally:
        sql(f"UPDATE cash_transactions SET deleted_at=NULL WHERE id={transaction}")
    assert int(sql("SELECT ledger_seq FROM workspaces")) == version
    saved_revision = sql(f"SELECT revision FROM cash_entries WHERE id='{key}'")
    sql(f"UPDATE cash_entries SET revision=9223372036854775807 WHERE id='{key}'")
    try:
        classify(selected,version,None,409)
        assert sql(f"SELECT count(*) FROM cash_entries WHERE category_id='{child}'") == "2"
    finally:
        sql(f"UPDATE cash_entries SET revision={saved_revision} WHERE id='{key}'")
    assert classify(selected,version,None,single=True) == dict(
        projection_version=version+1,projection_count=1,updated_transaction_count=1,category_id=None)
    assert classify(selected,version+1,None)["projection_version"] == version+2
    for _ in range(2):
        assert classify(selected,version+2,None)["projection_version"]==version+2
    capture_response("classifications",responses=classifications)
    assert "category_id" in json.loads(sql(f"SELECT manual_fields FROM cash_entries WHERE id='{key}'"))
    assert "category_id" in json.loads(sql(f"SELECT standalone_manual_fields FROM cash_entry_members WHERE entry_id='{key}'"))
    assert json.loads(sql(f"SELECT standalone_values FROM cash_entry_members WHERE entry_id='{key}'"))["category_id"] is None

    def check_merged_edit():
        secondary = accepted["secondary_record"]["id"]
        source = record(secondary)
        common = source["entry"]
        assert source["fields"]["source_payload"]["商品"] == "退款"
        assert common["original_note"] == "咖啡"
        def command(member,**patch):
            return dict(intent="edit_entry",transaction_id=member["transaction_id"],expected_revision=member["row_revision"],
                entry_id=member["entry"]["entry_id"],expected_entry_revision=member["entry"]["revision"],patch=patch)
        def save_merged(plan,status=200):
            return mutation("plans/"+plan["plan_id"]+"/commit",dict(expected_plan_revision=plan["plan_revision"]),"merged-note",status)
        def saved_members():
            return (sources(refund["projection_id"])["members"],
                    [sql(f"SELECT CAST({field} AS TEXT) FROM cash_entry_members WHERE transaction_id={tid}")
                     for field in ("standalone_values","standalone_manual_fields") for tid in (root,secondary)])
        saved = saved_members()
        cmd = dict(command(source,note=common["original_note"],counterparty="咖啡馆"),restore_note_token=common["original_note_token"])
        plan = mutation("plans",cmd)
        item, = plan["items"]
        assert item["display"]["note"] == "咖啡" and item["display"]["counterparty"] == "咖啡馆"
        assert item["display"]["amount"] == "0" and item["display"]["record_type"] == original["fields"]["record_type"]
        assert item["detail_available"] and item["statistics_eligible"]
        assert {m["transaction_id"] for m in item["member_refs"]} == {root,secondary}
        parts = mutation("plans/"+plan["plan_id"]+"/items/"+secondary)["members"]
        assert len(parts) == 2
        for part in parts:
            assert not part["editable_fields"] and "source_payload" not in part["fields"]
            parent = record(part["transaction_id"])
            assert part["fields"]["amount"] == parent["fields"]["amount"]
            assert part["fields"]["components"] == parent["fields"]["components"]
            assert part["row_revision"] == parent["row_revision"]
        mutation("plans",command(source,amount="35"),status=422)
        mutation("plans",command(source,source_payload={}),status=422)
        mutation("plans",dict(cmd,restore_note_token="wrong"),status=409)
        mutation("plans",dict(cmd,member_patches=[dict(transaction_id=root,patch=dict(amount="40"))]),status=400)
        for table,col,target in [("cash_transactions","row_revision",root),("transaction_relations","row_revision",relation)]:
            sql(f"UPDATE {table} SET {col}={col}+1 WHERE id={target}")
            try:
                save_merged(plan,409)
            finally:
                sql(f"UPDATE {table} SET {col}={col}-1 WHERE id={target}")
        sql(f"UPDATE cash_entries SET root_transaction_id={secondary} WHERE id='{common['entry_id']}'")
        try:
            save_merged(plan,409)
        finally:
            sql(f"UPDATE cash_entries SET root_transaction_id={root} WHERE id='{common['entry_id']}'")
        sql(f"UPDATE cash_entry_members SET entry_id='{common['entry_id']}' WHERE transaction_id={transaction}")
        try:
            save_merged(plan,409)
        finally:
            sql(f"UPDATE cash_entry_members SET entry_id='{key}' WHERE transaction_id={transaction}")
        assert saved_members() == saved
        before = int(sql("SELECT ledger_seq FROM workspaces"))
        receipt = save_merged(plan)
        assert receipt == save_merged(plan) == mutation("receipts/by-key?key=merged-note")
        assert receipt["retained_transaction_id"] == secondary and receipt["summary"] == {"updated_posted":1}
        assert int(sql("SELECT ledger_seq FROM workspaces")) == before+1
        after = record(root)
        assert record(secondary)["entry"] == after["entry"]
        assert after["entry"]["entry_id"] == common["entry_id"] and after["entry"]["revision"] == common["revision"]+1
        assert after["entry"]["fields"]["note"] == "咖啡" and after["entry"]["fields"]["counterparty"] == "咖啡馆"
        assert sources(refund["projection_id"])["projection"]["note"] == "咖啡"
        assert saved_members() == saved
        mutation("plans",cmd,status=409)
        clear = mutation("plans",command(after,note=""))
        def save_clear(status):
            return mutation("plans/"+clear["plan_id"]+"/commit",dict(expected_plan_revision=1),"merged-clear",status)
        sql(f"UPDATE cash_transactions SET row_revision=row_revision+1 WHERE id={secondary}")
        try:
            save_clear(409)
        finally:
            sql(f"UPDATE cash_transactions SET row_revision=row_revision-1 WHERE id={secondary}")
        save_clear(200)
        final = record(secondary)["entry"]
        assert final["fields"]["note"] == "" and "note" in final["manual_fields"] and saved_members() == saved
        def refund_amount(value):
            sql(f"""UPDATE cash_transactions SET amount='{value}' WHERE id={secondary};
                    UPDATE cash_transaction_components SET amount='{value}' WHERE cash_transaction_id={secondary};
                    UPDATE transaction_relations SET applied_amount='{value}' WHERE id={relation}""")
        refund_amount("8.25")
        try:
            partial = mutation("plans",command(record(secondary),note="部分退款"))
            assert partial["items"][0]["display"]["amount"] == "-19.75"
        finally:
            refund_amount("28")
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
            VALUES('{workspace}',{secondary},'refund-update','source_update_pending','{{"note":"更新"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        try:
            for parent,expected in [(root,0),(secondary,1)]:
                pending_plan = mutation("plans",command(record(parent),note="保留退款事项"+parent))
                assert pending_plan["item_counts"] == dict(confirmed=0,pending=1)
                result = mutation("plans/"+pending_plan["plan_id"]+"/commit",dict(expected_plan_revision=1),"merged-pending-"+parent)
                assert result["pending_item_count"] == 1 and result["needs_attention_count"] == expected, result
            member = record(secondary)
            issue, = member["issues"]
            keep = dict(intent="resolve_issue",transaction_id=secondary,expected_revision=member["row_revision"],
                        patch={},issue_resolutions=[dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="keep_existing")])
            mutation("plans",dict(keep,transaction_id=root,expected_revision=record(root)["row_revision"]),status=409)
            plan = mutation("plans",keep)
            result = mutation("plans/"+plan["plan_id"]+"/commit",dict(expected_plan_revision=1),"merged-keep")
            assert result["summary"] == dict(duplicate=1,resolved_issues=1)
            assert record(secondary)["issues"] == [] and record(secondary)["entry"] == member["entry"]
            assert saved_members() == saved
        finally:
            sql("DELETE FROM cash_transaction_issues WHERE issue_key='refund-update'")
        print("合并收支从退款端恢复消费备注、成员保护和旧计划拒绝通过")
    check_merged_edit()

    for kind, value in [("transfer_out", -400), ("transfer_in", 400)]:
        write("cash-records",dict(account_id=int(account),currency="CNY",amount=str(value),
                                  occurred_at="2023-07-01T00:00:00Z",record_type=kind), status=400)
    assert page(start_index=0)["pending_item_count"] == 0
    assert sql("SELECT count(*) FROM transaction_relations WHERE state='draft'") == "0"
    for pair, action in [(500, "ignore"), (600, "accept")]:
        bill.write_text(f"""微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-07-01 08:00:00,转账,银行,转账,支出,{pair}.00,零钱,已支付,T{pair}a,M3,
2023-07-02 09:00:00,转账,银行,转账,收入,{pair}.00,零钱,已收款,T{pair}b,M4,
""", encoding="utf-8")
        header, columns, outgoing, incoming = bill.read_text().splitlines()
        bill.write_text("\n".join((header, columns, outgoing)) + "\n")
        inbound = Path(temp) / "incoming.csv"
        incoming = incoming.replace("转账,银行,", "转账,收款人,")
        def incoming_at(time):
            inbound.write_text("\n".join((header, columns, incoming.replace("2023-07-02 09:00:00", time))) + "\n")
        incoming_at("2023-07-04 08:00:01")
        outside = preview_files([str(bill),str(inbound)])
        assert outside["total"] == 2 and all(not item["relations"] for item in outside["items"])
        incoming_at("2023-07-04 08:00:00")
        preview_pair([str(bill),str(inbound)], "transfer_pair")
        cli("import", "run", str(bill), "--account-id", account)
        sql("UPDATE cash_transactions SET row_revision=3 WHERE id=(SELECT max(id) FROM cash_transactions)")
        bill.write_text("\n".join((header, columns, incoming)) + "\n")
        preview = preview_pair([str(bill)], "transfer_pair")
        existing, = [m["transaction_id"] for m in preview["items"][0]["relations"][0]["members"] if "transaction_id" in m]
        assert existing == sql("SELECT max(id) FROM cash_transactions")
        # 独立验证对侧变化的重验路径，保持账本版本不变。
        before = sql("SELECT ledger_seq FROM workspaces")
        sql(f"UPDATE cash_transactions SET row_revision=4 WHERE id={existing}")
        stale = subprocess.run(["target/debug/ft-cli", "--server", base, "import", "confirm", preview["batch_id"]],
                               capture_output=True, text=True, timeout=15)
        assert stale.returncode and "plan_changed" in stale.stderr
        assert existing == sql("SELECT max(id) FROM cash_transactions")
        assert before == sql("SELECT ledger_seq FROM workspaces")
        assert sql("SELECT count(*) FROM transaction_relations WHERE state='draft'") == "0"
        sql(f"UPDATE cash_transactions SET row_revision=3 WHERE id={existing}")
        cli("import","confirm",preview["batch_id"])
        transfer_receipt = sql("SELECT id FROM cash_mutation_receipts WHERE operation_kind='import_confirm' ORDER BY created_at DESC LIMIT 1")
        relation_history.append((transfer_receipt, relation_result(transfer_receipt)))
        assert preview["items"][0]["row_ref"] == sql(f"""SELECT item_ref FROM cash_mutation_results
            WHERE receipt_id='{transfer_receipt}' AND result_kind='row'""")
        assert sql("SELECT max(expected_row_revision) FROM cash_relation_candidates WHERE validity='valid'") == "3"
        before = page(start_index=0, filters={"hide_zero_amount": "false"})
        assert before["pending_item_count"] == 2
        relation = int(sql("SELECT id FROM transaction_relations WHERE state='draft'"))
        finish_relation(relation, action)
        page(409, start_index=0, filters={"hide_zero_amount": "false"}, expected_snapshot=before["snapshot"])
        after = page(start_index=0, limit=20, filters={"hide_zero_amount": "false"})
        assert after["projection_version"] == before["projection_version"] + 1
        assert after["pending_item_count"] == 0
        assert after["total_count"] == before["total_count"] - (action == "accept")
        if action == "accept":
            assert Decimal(sql("SELECT applied_amount FROM transaction_relations WHERE kind='transfer_pair' AND state='confirmed'")) == 0
            transfer = next(i for i in after["items"] if i["composition"] == ["transfer_pair"])
            assert transfer["transfer"]["from_amount"] == "-600"
            assert transfer["transfer"]["to_amount"] == "600"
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
    print("pg" if pg else "sqlite", "cash page OK, 1010 records, max ms", round(max(durations)*1000, 2))
    write("cash-records",dict(account_id=int(account),currency="CNY",amount="-1000",
                              occurred_at="2023-08-01T02:00:00Z",record_type="investment_out"))
    component = int(sql("SELECT max(id) FROM cash_transaction_components"))
    broker = write("accounts", {"name": "证券", "account_type": "investment"})["id"]
    security_account = write("accounts", {"name":"证券筛选","account_type":"security"})["id"]
    for view in ("cash","investment"):
        accounts = catalog(path="accounts?view="+view)
        ids = {str(row["id"]) for row in accounts["items"]}
        assert str(broker) not in ids and (str(security_account) in ids) == (view=="investment") and (str(account) in ids) == (view=="cash")
        capture_response("accounts-"+view,view=view,body=accounts)
    event = write("investment-events", {"account_id": broker, "record_type": "funding",
                  "record_subtype": "external", "occurred_at": "2023-08-01T02:00:00Z",
                  "currency": "CNY", "to_ticker": "CNY", "to_amount": "1000"})["id"]
    write(f"investment-events/{event}", {"note": "转入"}, "PATCH")
    link = write("investment-funding-relations", {"cash_transaction_component_id": component,
                 "investment_event_id": event, "direction": "cash_to_investment", "expected_revision": 1})["id"]
    path = f"investment-funding-relations/{link}/decision"
    write(path, {"decision": "accept", "expected_revision": 2}, status=409)
    write(path, {"decision": "accept", "expected_revision": 1})
    funding = page(start_index=0, filters={"hide_zero_amount": "false", "business_label": "bank_security_transfer"})
    assert funding["total_count"] == 1
    assert funding["items"][0]["transfer"]["to_account"]["id"] == broker
    assert funding["items"][0]["transfer"]["to_amount"] == "1000"
    sql("""UPDATE cash_investment_funding_relations SET evidence='{"secret":"private","candidate_count":2,"business_day_window":123}'""")
    movement = show(funding["items"][0])["funding_relation"]
    assert movement["investment_event_id"] == str(event) and movement["evidence"] == {"candidate_count":2}
    write("cash-categories/" + category + "/reorder", {"sort_order": 7})
    assert next(c for c in page()["filter_options"]["categories"] if c["id"] == category)["sort_order"] == 7
    write("cash-categories/" + child, {}, "DELETE")
    write("cash-categories/" + category, {}, "DELETE")
    assert catalog()["categories"]["revision"] == directory["revision"] + 3
    write("cash-categories/" + category, {}, "DELETE", 404)
    write("investment-events", {"account_id": 99999, "record_type": "funding", "record_subtype": "external",
          "occurred_at": "2023-08-01T02:00:00Z", "currency": "CNY", "to_amount": "1000"}, status=404)
    write(f"funding-relations/{link}", {}, status=400)
    write(f"accounts/{broker}", {"active": False}, "PATCH")
    write(f"accounts/by-id/{broker}", {}, "DELETE", 409)
    spare = create_account("备用")
    edit_account(spare, None, 409)
    edit_account(spare, {"active": False})
    edit_account(spare, None)
    edit_account(spare, None, 404, revision=2)
    guarded = write("cash-categories", {"name": "历史"})["id"]
    path = "cash-categories/" + guarded
    sql("""UPDATE cash_transactions SET category_id=(SELECT id FROM cash_categories WHERE name='历史')
            WHERE record_id IN ('perf-1','perf-2');
           UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE record_id='perf-2';""")
    assert write(path, {}, "DELETE", 409)["error"]["details"]["transactions"] == 1
    sql("""UPDATE cash_transactions SET category_id=NULL WHERE record_id IN ('perf-1','perf-2');
           UPDATE cash_entry_members SET standalone_values=""" +
        ("json_build_object('category_id',(SELECT id FROM cash_categories WHERE name='历史'))" if pg else
         "json_object('category_id',(SELECT id FROM cash_categories WHERE name='历史'))") + " WHERE entry_id='perf-1'")
    assert write(path, {}, "DELETE", 409)["error"]["details"]["transactions"] == 0
    for n in [-2147483649, 2147483648]:
        write("cash-categories", {"name": "越界", "sort_order": n}, status=400)
        write(path, {"sort_order": n}, "PATCH", 400)
        write(path + "/reorder", {"sort_order": n}, status=400)


    # 来源、当前收支与拆分恢复值可能分别指向同一分类。
    def confirmation(impact):
        return dict(confirmed=True, expected_revision=impact["revision"],
                    expected_category_revision=impact["category_revision"],
                    expected_usage_count=impact["direct_usage_count"])

    def history_impact():
        return catalog(path=path+"/deletion-impact")

    old = history_impact()
    assert old["direct_usage_count"] == 0 and not old["deletable"]
    for invalid in [None, [], {"confirmed":True}, dict(confirmation(old),confirmed=False),
                    dict(confirmation(old),extra=True)]:
        write(path,invalid,"DELETE",400)
    sql(f"""UPDATE cash_transactions SET category_id='{guarded}', manual_overrides='{{"note":"保留"}}'
            WHERE record_id IN ('perf-1','perf-2');
           UPDATE cash_entries SET category_id='{guarded}', manual_fields='["note","category_id"]'
            WHERE id IN ('perf-1','perf-2','perf-5');
           UPDATE cash_entry_members SET standalone_manual_fields='["note"]'
            WHERE entry_id='perf-1';""")
    sql(f"""UPDATE cash_transactions SET category_id='{other_category}',
            manual_overrides='{{"category_id":"{guarded}","note":"保留"}}' WHERE record_id='perf-6'""")
    current = history_impact()
    assert current["direct_usage_count"] == 2, current
    for stale in [confirmation(old), dict(confirmation(current),expected_revision=0),
                  dict(confirmation(current),expected_category_revision=0)]:
        err = write(path, stale, "DELETE", 409)["error"]
        assert err["code"] == "category.revision_conflict" and err["details"] == current
    sql("""CREATE FUNCTION abort_category() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'abort'; END; $$;
           CREATE TRIGGER abort_category BEFORE UPDATE OF ledger_seq ON workspaces
           FOR EACH ROW EXECUTE FUNCTION abort_category();""" if pg else
        """CREATE TRIGGER abort_category BEFORE UPDATE OF ledger_seq ON workspaces
           BEGIN SELECT RAISE(ABORT,'abort'); END;""")
    try:
        write(path, confirmation(current), "DELETE", 503)
        assert history_impact() == current
        assert sql(f"SELECT count(*) FROM cash_transactions WHERE category_id='{guarded}'") == "2"
        assert sql(f"SELECT count(*) FROM cash_entries WHERE category_id='{guarded}'") == "3"
        assert sql("SELECT standalone_values ->> 'category_id' FROM cash_entry_members WHERE entry_id='perf-1'") == guarded
    finally:
        sql("DROP TRIGGER abort_category ON workspaces; DROP FUNCTION abort_category();" if pg
            else "DROP TRIGGER abort_category;")
    result = write(path, confirmation(current), "DELETE")
    capture_response("category-delete",impact=current,request=confirmation(current),body=result)
    assert result["category_id"] == guarded and result["cleared_transaction_count"] == 2
    assert result["revision"] == current["revision"] + 1 == catalog()["categories"]["revision"]
    catalog(404,path=path+"/deletion-impact")
    for key in ["perf-1","perf-2"]:
        assert json.loads(sql(f"SELECT manual_overrides FROM cash_transactions WHERE record_id='{key}' AND category_id IS NULL AND row_revision=2")) == dict(note="保留",category_id=None)
        assert json.loads(sql(f"SELECT manual_fields FROM cash_entries WHERE id='{key}' AND category_id IS NULL AND revision=2")) == ["note","category_id"]
    assert json.loads(sql("SELECT standalone_values FROM cash_entry_members WHERE entry_id='perf-1'")) == dict(category_id=None)
    assert json.loads(sql("SELECT standalone_manual_fields FROM cash_entry_members WHERE entry_id='perf-1'")) == ["note","category_id"]
    assert sql("SELECT category_id FROM cash_transactions WHERE record_id='perf-6'") == other_category
    assert json.loads(sql("SELECT manual_overrides FROM cash_transactions WHERE record_id='perf-6'")) == dict(note="保留",category_id=None)
    sql("UPDATE cash_transactions SET category_id=NULL,manual_overrides=NULL WHERE record_id='perf-6'")
    assert record(sql("SELECT id FROM cash_transactions WHERE record_id='perf-5'"))["entry"]["fields"].get("category_id") is None

    # 同一笔收支包含消费和退款。消费还直接引用分类，已删流水只参与清理。
    def merged_category_impact():
        leaf = write("cash-categories", {"name": "合并分类"})["id"]
        entry = record(root)["entry"]["entry_id"]
        members = sql(f"SELECT count(*) FROM cash_entry_members WHERE entry_id='{entry}'")
        assert members == "2"
        sql(f"""UPDATE cash_entries SET category_id='{leaf}' WHERE id='{entry}';
                UPDATE cash_transactions SET category_id='{leaf}' WHERE id={root} OR record_id='perf-2'""")
        impact = cli("category","impact",leaf,"--json")
        assert impact["direct_usage_count"] == 2
        cleared = cli("category","delete",leaf,"--revision",impact["revision"],
                      "--category-revision",impact["category_revision"],"--usage","2","--confirm","--json")
        assert cleared["cleared_transaction_count"] == 2
        assert sql(f"SELECT count(*) FROM cash_transactions WHERE category_id='{leaf}'") == "0"
        assert sql(f"SELECT count(*) FROM cash_entries WHERE id='{entry}' AND category_id IS NULL") == "1"
    merged_category_impact()

    sql('''WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<1003)
           INSERT INTO accounts (workspace_id,name,type,active,metadata_json,created_at,updated_at,currencies)
           SELECT w.id,'fixture-' || i, CASE WHEN i=1 THEN 'security' WHEN i=2 THEN 'lend' ELSE 'loan' END,
               false,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'["hkd","usd"]'
           FROM workspaces w CROSS JOIN n WHERE w.name='page';''')
    extra = [a for a in catalog()["accounts"] if a["name"].startswith("fixture-")]
    assert len(extra) == 1002 and all(a["type"] in ("loan", "lend") for a in extra)
    assert all(not a["active"] and a["currencies"] == ["HKD", "USD"] for a in extra)
    assert [a["id"] for a in extra] == sorted(a["id"] for a in extra)

    sql("UPDATE cash_transactions SET amount='0' WHERE record_id='perf-3'")
    record(sql("SELECT id FROM cash_transactions WHERE record_id='perf-2'"), 404)
    sources("cash-entry:perf-2", 404)
    sources("cash-entry:perf-3", 404)
    members("cash-entry:perf-2", 404)
    members("cash-entry:perf-3", 404)
    hidden = cli("cash","show","cash-entry:perf-3","--json")["evidence"]["projection"]
    assert not hidden["visible"] and hidden["hidden_reason"] == "balance_adjustment"
    assert members("cash-entry:perf-2",404,True,"evidence")["error"]["code"] == "not_found"
    durations = []
    for _ in range(10):
        start = time.monotonic()
        assert len(members("cash-entry:perf-1")["members"]) == 1
        durations.append(time.monotonic() - start)
    print("pg" if pg else "sqlite", "cash members OK, max ms", round(max(durations)*1000, 2))
    durations = []
    for _ in range(10):
        start = time.monotonic()
        assert len(sources("cash-entry:perf-1")["members"]) == 1
        durations.append(time.monotonic() - start)
    print("pg" if pg else "sqlite", "cash sources OK, max ms", round(max(durations)*1000, 2))
    sql("""INSERT INTO cash_transaction_components(workspace_id,cash_transaction_id,account_id,amount,currency,ordinal)
        SELECT t.workspace_id,t.id,a.id,'-14','USD',CASE WHEN a.name='fixture-2' THEN 0 ELSE 1 END
        FROM cash_transactions t JOIN accounts a ON t.workspace_id=a.workspace_id
        WHERE t.record_id='perf-4' AND a.name IN ('fixture-2','fixture-3') ORDER BY a.name DESC;
        INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,pending_fields,created_at,updated_at)
        SELECT workspace_id,id,'fixture','source_identity_ambiguous','{}',
        '{"_source_payload_present":true,"_source_explanation":{},"note":"修改"}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
        FROM cash_transactions WHERE record_id='perf-1';
        INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
        SELECT t.workspace_id,i.id,t.id,t.row_revision FROM cash_transactions t JOIN cash_transaction_issues i
        ON i.workspace_id=t.workspace_id WHERE t.record_id IN ('perf-2','perf-4') AND i.issue_key='fixture';
        UPDATE workspaces SET ledger_seq=ledger_seq+1""")
    detail = record(sql("SELECT id FROM cash_transactions WHERE record_id='perf-1'"), capture="ambiguous-record")
    assert detail["confirmation_status"] == "pending"
    issue, = detail["issues"]
    assert issue["pending_fields"] == {"note": "修改"}
    assert issue["pending_source_payload_present"] is True and issue["pending_source_payload"] is None
    assert issue["next_action"] == "open_record"
    candidate, = issue["candidates"]
    assert candidate["display"]["accounts"] == ["fixture-2", "fixture-3"]
    shown, = cli("cash","record",detail["transaction_id"],"--json")["record"]["issues"]
    target, = shown["candidates"]
    assert isinstance(target["row_revision"],str) and "after_import_action" not in shown
    assert set(target["display"]) == {"occurred_at","amount","currency","counterparty","note","accounts"}
    assert candidate["transaction_id"] == sql("SELECT id FROM cash_transactions WHERE record_id='perf-4'")
    if os.environ.get("FT_PAGE_FIXTURES"):
        (dest / "record.json").write_text(json.dumps(detail))
    cli("account", "create", "--name", "花呗")
    credit = sql("SELECT id FROM accounts WHERE name='花呗'")
    bill.write_text("""支付宝账号：test@example.invalid
交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
2025-01-01 12:00:00,购物,商户,组合,支出,100,余额&花呗,交易成功,mixed01,,
""", encoding="utf-8")
    def import_call(path, body, status=200, scoped=True, multipart=False, command_key=None, auth=None):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=60)
        headers = {"Authorization":"Bearer "+(auth or token)}
        if scoped:
            headers["x-ft-workspace-id"] = workspace
        if command_key is not None:
            headers["idempotency-key"] = command_key
        elif path.endswith("/confirm"):
            headers["idempotency-key"] = "cancel-" + path.split("/")[1]
        if isinstance(body, bytes):
            headers["Content-Type"] = "multipart/form-data; boundary=ftBoundary" if multipart else "application/octet-stream"
        else:
            headers["Content-Type"] = "application/json"
            body = json.dumps(body)
        conn.request("POST", "/api/v1/cash-import/"+path, body, headers)
        res = conn.getresponse()
        data = res.read()
        conn.close()
        assert res.status in (status if isinstance(status, tuple) else (status,)), (path, res.status, data[:140])
        if path == "context":
            assert not any(word in data for word in [b"staged_key", b"example.invalid", b"mixed01", b"private.csv"])
        return json.loads(data)

    session = import_call("batches", {})["batch_id"]
    request = {"session_id":session}
    import_call("context", request, 403, False)
    empty = import_call("context", request)
    assert empty["session_revision"] == 1 and not empty["files"] and not empty["can_preview"]
    upload_path = "batches/"+session+"/files?filename=private.csv&client_file_ref="
    import_call(upload_path+"front", bill.read_bytes())
    first = import_call("context", request)
    assert first["session_revision"] == 2 and first["can_preview"]
    assert first["files"][0]["client_file_ref"] == "front"
    assert len(first["source_accounts"]) == 2
    assert all(group["suggested_account_id"] is None for group in first["source_accounts"])
    with ThreadPoolExecutor(5) as pool:
        def repeated_context():
            for _ in range(10):
                snapshot = import_call("context", request)
                assert len(snapshot["files"]) == snapshot["session_revision"] - 1
        readers = [pool.submit(repeated_context) for _ in range(4)]
        more = import_call(upload_path+"back&append=true", bill.read_bytes().replace(b"mixed01",b"mixed02"))
        for reader in readers:
            reader.result()
    assert more["batch_id"] != session
    both = import_call("context", request)
    assert both["session_revision"] == 3 and both["session_id"] == session
    assert [file["client_file_ref"] for file in both["files"]] == ["front","back"]
    assert all(group["currencies"] == ["CNY"] and group["row_count"] == 2 for group in both["source_accounts"])
    assert first["source_accounts"][0]["source_account_ref"] == both["source_accounts"][0]["source_account_ref"]
    import_call("context", {"session_id":more["batch_id"]},404)
    race_id = import_call("batches", {})["batch_id"]
    race_path = "batches/"+race_id+"/files?filename=race.csv"
    paused = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
    paused.putrequest("POST", "/api/v1/cash-import/" + race_path)
    for header, value in {"Authorization":"Bearer "+token,"x-ft-workspace-id":workspace,
                          "Content-Length":str(bill.stat().st_size),"Expect":"100-continue"}.items():
        paused.putheader(header,value)
    paused.endheaders()
    with paused.sock.makefile("rb", buffering=0) as interim:
        assert b"100 Continue" in interim.readline()
        while interim.readline().strip():
            pass
    import_call(race_path+"&client_file_ref=winner",bill.read_bytes())
    paused.send(bill.read_bytes())
    assert paused.getresponse().status == 409
    paused.close()
    assert import_call("context",dict(session_id=race_id))["files"][0]["client_file_ref"] == "winner"
    editable = import_call("batches", {})["batch_id"]
    def add_file(ref, revision=1, replace=None, payload=None, status=200, scoped=True, extension="csv", password=None, session=None, **order):
        meta = dict(session_id=session or editable, client_file_ref=ref, expected_session_revision=revision, extension=extension,
                    replacing_file_ref=replace,password=password,**order)
        content = bill.read_bytes().replace(b"mixed01", ref.encode()) if payload is None else payload
        body = (b'--ftBoundary\r\nContent-Disposition: form-data; name="metadata"\r\n\r\n' + json.dumps(meta).encode()
                + b'\r\n--ftBoundary\r\nContent-Disposition: form-data; name="file"; filename="statement.csv"\r\n'
                  b'Content-Type: text/csv\r\n\r\n' + content + b'\r\n--ftBoundary--\r\n')
        return import_call("files", body, status, scoped, True)

    def remove_file(ref, revision, status=200):
        return import_call("files/remove", dict(session_id=editable, expected_session_revision=revision, file_ref=ref), status)

    def current_files():
        return import_call("context", dict(session_id=editable))

    def diagnostic(failed,stage,scope):
        info = failed["error"]["diagnostic"]
        assert set(info) == {"error_id","stage","scope","locations","total_locations"}
        assert info["stage"] == stage and info["scope"] == scope
        assert len(info["error_id"]) == 32 and all(c in "0123456789abcdef" for c in info["error_id"])
        return info
    def fail_staging(action,stage):
        sql("""CREATE FUNCTION fail_staging() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'private-staging-error'; END $$;
               CREATE TRIGGER fail_staging BEFORE UPDATE ON cash_import_batches
               FOR EACH ROW EXECUTE FUNCTION fail_staging();""" if pg else
            """CREATE TRIGGER fail_staging BEFORE UPDATE ON cash_import_batches
               BEGIN SELECT RAISE(ABORT,'private-staging-error'); END;""")
        try:
            failed = action()
        finally:
            sql("DROP TRIGGER fail_staging ON cash_import_batches; DROP FUNCTION fail_staging()" if pg else "DROP TRIGGER fail_staging")
        assert "private-staging-error" not in str(failed) and "commit_state" not in str(failed)
        info = diagnostic(failed,stage,"request")
        assert not info["locations"] and info["total_locations"] == 0
        print("staging diagnostic",info["error_id"])
    empty_batch = editable
    editable = import_call("batches", {})["batch_id"]
    bad = add_file("bad",payload=b"not-a-statement")
    invalid_file = bad["files"][0]
    assert invalid_file["status"] == "failed" and invalid_file["issue_code"] == "import_channel_unrecognized"
    assert not invalid_file.get("source_type") and invalid_file["recognized_row_count"] == 0
    assert not bad["can_preview"] and not bad["source_accounts"]
    mixed = add_file("good")
    good = mixed["files"][1]
    assert good["status"] == "ready" and not good.get("issue_code") and mixed["source_accounts"]
    assert add_file("bad",payload=b"not-a-statement") == mixed == current_files()
    assert not mixed["can_preview"] and mixed["session_revision"] == 3
    import_call("plans",dict(session_id=editable,expected_session_revision=3,account_selections=[]),400)
    assert current_files() == mixed
    fixed = add_file("bad",3,invalid_file["file_ref"])
    assert fixed["can_preview"] and fixed["files"][1] == good and fixed["files"][0]["status"] == "ready"
    again = add_file("bad2",payload=b"invalid",extension="xlsx")
    assert again["files"][-1]["status"] == "failed" and not again["can_preview"]
    cleared = remove_file(again["files"][-1]["file_ref"],5)
    assert cleared["can_preview"] and cleared["files"] == fixed["files"]
    import_call("cancel",dict(session_id=editable))
    if os.environ.get("FT_TEST_PDF") == "1":
        editable = import_call("batches", {})["batch_id"]
        from synthetic_pdf import CREDIT, DEBIT, statement
        contents = statement(CREDIT, "synthetic-only")
        first_good = add_file("plain")["files"][0]
        def send_pdf(rev,replace=None,password=None):
            view = add_file("encrypted",rev,replace,contents,extension="pdf",password=password)
            assert view["files"][0] == first_good and view == current_files()
            assert "synthetic-only" not in str(view) and "wrong-example" not in str(view)
            return view
        locked = send_pdf(2)
        assert locked["files"][1]["issue_code"] == "import_password_required",locked["files"][1]
        assert not locked["can_preview"] and locked["files"][1]["status"] == "password_required"
        wrong = send_pdf(3,locked["files"][1]["file_ref"],"wrong-example")
        assert wrong["files"][1]["issue_code"] == "import_password_invalid"
        correct = send_pdf(4,wrong["files"][1]["file_ref"],"synthetic-only")
        assert correct["can_preview"] and correct["files"][1]["recognized_row_count"] == 1
        assert correct["files"][1]["source_type"] == "icbc_credit"
        unknown = add_file("missing",payload=statement(DEBIT),extension="pdf")
        issue = unknown["files"][-1]
        assert issue["status"] == "failed" and issue["issue_code"] == "import_source_account_invalid",issue
        last = add_file("last")
        assert not last["can_preview"] and last["files"][-1]["status"] == "ready"
        assert last["files"][:2] == correct["files"]
        replaced = add_file("missing",last["session_revision"],issue["file_ref"])
        assert replaced["can_preview"] and replaced["files"][-1] == last["files"][-1]
        import_call("cancel",dict(session_id=editable))
    editable = empty_batch
    fail_staging(lambda: add_file("one",status=500),"file_read")
    assert current_files()["session_revision"] == 1
    add_file("one", scoped=False, status=403)
    for revision in (0, 2):
        assert add_file("future", revision=revision, status=409)["error"]["code"] == "session_changed"
    unchanged = current_files()
    assert unchanged["session_revision"] == 1 and not unchanged["files"]
    with ThreadPoolExecutor(4) as pool:
        additions = list(pool.map(add_file, ["one","two","three","four"]))
    combined = current_files()
    assert combined["session_revision"] == 5 and max(v["session_revision"] for v in additions) == 5
    refs = {f["client_file_ref"]:f["file_ref"] for f in combined["files"]}
    assert set(refs) == {"one","two","three","four"}
    assert add_file("one") == combined
    assert add_file("one", modified_at_ms=123, status=400)["error"]["code"] == "import_files_invalid"
    assert current_files() == combined
    assert add_file("one", extension="pdf") == combined
    assert add_file("one", payload=b"broken", status=400)["error"]["code"] == "import_files_invalid"
    import_call("files/remove", {"file_ref":"x"*20000},413)
    add_file("one", payload=bill.read_bytes(), status=400)
    add_file("new", revision=4, replace=refs["one"], status=409)
    remove_file(refs["one"], 4, 409)
    assert current_files() == combined
    replaced = add_file("new", revision=5, replace=refs["one"])
    assert replaced["session_revision"] == 6
    assert {f["client_file_ref"] for f in replaced["files"]} == {"new","two","three","four"}
    remove_file(refs["one"], 6, 404)
    revision = 6
    for row in replaced["files"]:
        updated = remove_file(row["file_ref"], revision)
        revision += 1
        assert updated["session_revision"] == revision
    assert not updated["files"] and not updated["can_preview"] and not updated["source_accounts"]
    assert add_file("again", revision)["session_revision"] == revision + 1
    for i in range(19):
        add_file("extra"+str(i))
    full = current_files()
    assert len(full["files"]) == 20 and full["expires_at"] == combined["expires_at"]
    assert add_file("over", status=422)["error"]["code"] == "import_files_too_many"
    assert current_files() == full
    sql("UPDATE workspace_memberships SET role='viewer'")
    add_file("again", status=403)
    remove_file(full["files"][0]["file_ref"], full["session_revision"],403)
    close = {"session_id": editable}
    import_call("cancel", close, 403)
    sql("UPDATE workspace_memberships SET role='admin'")
    assert current_files() == full
    source_request = dict(session_id=race_id)
    source_accounts = import_call("context", source_request)["source_accounts"]
    assert len(source_accounts) == 2 and all(group["currencies"] == ["CNY"] for group in source_accounts)
    own_state, owner_token = os.environ["FT_CLI_STATE"], token
    os.environ["FT_CLI_STATE"] = temp + "/other-state.json"
    cli("auth", "register", "--email", "editor@example.invalid", "--password", "password-123456")
    token = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())["token"]
    editor = sql("SELECT id FROM users WHERE email='editor@example.invalid'")
    sql(f"INSERT INTO workspace_memberships (workspace_id,user_id,role,created_at) VALUES ('{workspace}','{editor}','editor',CURRENT_TIMESTAMP)")
    sql(f"UPDATE user_sessions SET active_workspace_id='{workspace}' WHERE user_id='{editor}'")
    import_call("cancel", close, 404)
    import_call("context", close, 404)
    import_call("context", source_request, 404)
    blank = dict(session_id=import_call("batches", {})["batch_id"])
    assert import_call("cancel", blank) == import_call("cancel", blank) == dict(**blank, state="closed", session_revision=2)
    os.environ["FT_CLI_STATE"], token = own_state, owner_token
    assert current_files() == full
    assert import_call("context", source_request)["source_accounts"] == source_accounts
    sql("UPDATE cash_import_batches SET expires_at='2000-01-01T00:00:00' WHERE session_id='"+race_id+"'")
    import_call("context", source_request, 410)
    import_call("cancel", {"session_id":race_id})
    import_call("context", source_request, 410)
    import_call("cancel", close, 403, False)
    import_call("cancel", {**close, "expected_session_revision":1}, 400)
    import_call("cancel", {"session_id":"other"}, 404)
    independent = str(cli("account","create","--name","独立账户","--currency","USD")["id"])
    cli("account","add-currency",independent,"--currency","CNY")
    seq = sql("SELECT ledger_seq FROM workspaces")
    closed = import_call("cancel", close)
    assert closed == dict(session_id=editable, session_revision=full["session_revision"]+1, state="closed")
    assert import_call("cancel", close) == closed
    import_call("context", close, 410)
    add_file("after", status=410)
    assert sql("SELECT count(*) FROM cash_import_batches WHERE staged_key IS NULL AND status='expired' AND row_count=0 AND session_id='"+editable+"'") == "1"
    assert sql("SELECT ledger_seq FROM workspaces") == seq
    surviving = cli("account","show",independent,"--json")["account"]
    assert surviving["account_id"] == independent and set(surviving["currencies"]) == {"USD","CNY"}
    prepared = cli("import", "prepare", str(bill))
    cli("import", "run", "--preparation-id", prepared["preparation_id"], "--map", f"s1={account}", "--map", f"s2={credit}")
    composite = source_info("alipay","mixed01")
    assert composite["payment_method"] == "余额&花呗" and composite["txn_id"] == "mixed01"
    assert composite["platform_status"] == "交易成功" and "_source_account_identifier" not in composite
    committed = sql("SELECT session_id FROM cash_import_batches WHERE status='committed' ORDER BY created_at DESC LIMIT 1")
    sql("UPDATE cash_import_batches SET expires_at='2000-01-01T00:00:00' WHERE session_id='"+committed+"'")
    assert import_call("cancel", {"session_id":committed}, 409)["error"]["code"] == "import_batch_already_committed"
    disposable = import_call("batches", {})["batch_id"]
    upload = import_call("batches/"+disposable+"/files?filename=test.csv", bill.read_bytes())
    plan = import_call("batches/"+upload["batch_id"]+"/preview", {})["batch_id"]
    assert import_call("cancel", {"session_id":disposable})["state"] == "closed"
    import_call("batches/"+plan+"/confirm", {}, 410)
    contender = import_call("batches", {})["batch_id"]
    uploaded = import_call("batches/"+contender+"/files?filename=test.csv", bill.read_bytes().replace(b"mixed01",b"race03"))
    race_plan = import_call("batches/"+uploaded["batch_id"]+"/preview", {})["batch_id"]
    before = int(sql("SELECT ledger_seq FROM workspaces"))
    with ThreadPoolExecutor(2) as executor:
        cancel = executor.submit(import_call, "cancel", {"session_id":contender}, (200,409))
        confirm = executor.submit(import_call, "batches/"+race_plan+"/confirm", {}, (200,410))
    if "error" in cancel.result():
        assert cancel.result()["error"]["code"] == "import_batch_already_committed"
        assert "error" not in confirm.result()
        assert int(sql("SELECT ledger_seq FROM workspaces")) == before + 1
    else:
        assert cancel.result()["state"] == "closed"
        assert confirm.result()["error"]["code"] == "import_batch_expired"
        assert int(sql("SELECT ledger_seq FROM workspaces")) == before
    # The online preview binds opaque source references to this revision, independent of CLI ordering.
    online = import_call("batches", {})["batch_id"]
    path = "batches/"+online+"/files?filename=online.csv&client_file_ref="
    online_bill = bill.read_bytes().replace(b"mixed01",b"online-1")
    upload = import_call(path+"one", online_bill)
    import_call("batches/"+upload["batch_id"]+"/files?filename=online.csv&append=true&client_file_ref=two", online_bill)
    def online_context():
        return import_call("context", {"session_id":online})
    base_context = online_context()
    assert len(base_context["files"]) == 2
    def target(source, identity=None):
        return dict(source_account_ref=source["source_account_ref"],account_id=identity,
                    expected_account_revision=1 if identity else None)
    source1,source2 = base_context["source_accounts"]
    selections = [target(source2,credit), target(source1,account)]
    def make_plan(choices, revision=3, previous=None, status=200):
        return import_call("plans",dict(session_id=online,expected_session_revision=revision,
                    previous_plan_id=previous,account_selections=choices),status)
    make_plan(selections,2,status=409)
    make_plan(selections,previous="foreign",status=409)
    make_plan(selections+[selections[0]],status=400)
    make_plan([dict(selections[0], source_account_ref="s1")],status=400)
    make_plan([dict(selections[0], account_id="99999999")],status=422)
    import_call("context",[online],400)
    import_call("plans",[online,3,None,selections,None,None],400)
    make_plan([list(s.values()) for s in selections],status=400)
    assert online_context() == base_context
    def set_currencies(identity,codes):
        sql(f"UPDATE accounts SET currencies='{json.dumps(codes)}', revision=revision+1 WHERE id={int(identity)}")
    set_currencies(account, ["CNY"])
    set_currencies(credit, ["USD"])
    make_plan(selections,status=422)
    assert online_context()["session_revision"] == 3
    set_currencies(credit, ["CNY","USD"])
    before = sql("SELECT ledger_seq FROM workspaces")
    def queued_plan():
        prep = cli("import","prepare",str(bill))["preparation_id"]
        import_call("preview-jobs",{"job_id":"x"*1025},413)
        import_call(f"batches/{prep}/preview",{"mappings":{"x"*1048576:1}},413)
        with subprocess.Popen(["psql","-XAtq","-v","ON_ERROR_STOP=1",url], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE,text=True) as writer, ThreadPoolExecutor(7) as pool:
            writer.stdin.write("BEGIN; LOCK TABLE cash_import_batches IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
            writer.stdin.flush()
            assert writer.stdout.readline().strip() == "1"
            try:
                busy = [pool.submit(make_plan,selections,2,None,409) for _ in range(4)]
                for _ in range(100):
                    if sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%cash_import_batches%'")=="4":
                        break
                    time.sleep(0.02)
                else:
                    raise AssertionError("未等到四个并行预览")
                ticket = pool.submit(make_plan,selections,3,None,202).result(3)
                assert list(ticket)==["job_id"] and import_call("preview-jobs",ticket,202)==ticket
                other = json.loads(Path(temp + "/other-state.json").read_text())["token"]
                import_call("preview-jobs",ticket,404,auth=other)
                import_call("preview-jobs",{"job_id":"unknown"},404)
                pending = pool.submit(cli,"import","preview","--preparation-id",prep,"--map",f"s1={account}","--map",f"s2={credit}")
                time.sleep(.3)
                assert not pending.done()
            finally:
                writer.stdin.write("ROLLBACK;\n")
                writer.stdin.flush()
            for task in busy:
                task.result()
            assert pending.result()["batch_id"]
            for _ in range(100):
                result = import_call("preview-jobs",ticket,(200,202))
                if result != ticket:
                    import_call("preview-jobs",[ticket["job_id"]],400)
                    assert import_call("preview-jobs",ticket) == result
                    return result
                time.sleep(.05)
            raise AssertionError("预览任务没有完成")
    plan = queued_plan() if pg else make_plan(selections)
    fail_staging(lambda: make_plan(selections,4,plan["plan_id"],status=500),"row_planning")
    assert online_context()["last_plan_id"] == plan["plan_id"]
    assert plan["session_id"] == online and plan["session_revision"] == 4 and plan["expires_at"] == base_context["expires_at"]
    assert plan["posted_count"] == 0 and plan["draft_count"] == 1 and plan["processing_count"] == 2
    assert [s["selected_account_id"] for s in online_context()["source_accounts"]] == [account,credit]
    def online_page(preview, kind="items", status=200, scoped=True, **options):
        data = dict(session_id=preview["session_id"], plan_id=preview["plan_id"], limit=1)
        if kind == "items":
            data["confirmation_status"] = "all"
        return import_call("plans/"+kind,dict(data,**options),status,scoped)
    def summary(preview,zone="Asia/Shanghai",status=200,scoped=True):
        return import_call("plans/summary",dict(session_id=preview["session_id"],
            plan_id=preview["plan_id"],timezone=zone),status,scoped)
    totals = summary(plan)
    assert totals["can_commit"] is True
    assert totals["duplicate_count"] == 1 and totals["skipped_count"] == 0
    assert totals["pending"] == totals["all"] and totals["pending"]["count"] == 1
    assert totals["pending"]["months"][0]["currencies"] == []
    assert totals["confirmed"] == dict(count=0,months=[])
    summary(plan,"Unknown/Place",400)
    summary(plan,"",400)
    summary(plan,scoped=False,status=403)
    preview_page = online_page(plan)
    assert preview_page["total_count"] == 1 and preview_page["next_cursor"] is None
    item = preview_page["items"][0]
    assert {"counterparty_account", "counterparty_account_attrs"}.isdisjoint(item)
    assert item["occurred_at"] == "2025-01-01T04:00:00+00:00", item["occurred_at"]
    def detail(preview,row,status=200,scoped=True):
        return import_call("plans/detail",dict(session_id=preview["session_id"],plan_id=preview["plan_id"],
            preview_item_id=row["preview_item_id"]),status,scoped)
    # 模拟并发上传，选择靠后的文件先到达。修改时间优先于选择顺序。
    def check_versions(first_time, second_time, expected):
        session = import_call("batches", {})["batch_id"]
        data = online_bill.replace(b"online-1", b"online-versions")
        def version(order, stamp, status=200, **options):
            payload = data.replace("商户".encode(), f"vendor{order}".encode())
            return add_file(f"v{order}", session=session, payload=payload, selection_order=order, modified_at_ms=stamp, status=status, **options)
        initial = version(2, second_time)
        version(2, 8888, 400)
        version(2, 8888, revision=2, replace=initial["files"][0]["file_ref"])
        files = version(1, first_time)
        assert [f["selection_order"] for f in files["files"]] == [2, 1]
        sources = files["source_accounts"]
        result = import_call("plans", dict(session_id=session, expected_session_revision=files["session_revision"],
            account_selections=[target(sources[0],account),target(sources[1],credit)]))
        page = online_page(result)
        assert page["total_count"] == 1
        payload = detail(result, page["items"][0])["source_payload"]
        assert f"vendor{expected}" in payload.values()
        import_call("cancel", dict(session_id=session))
    check_versions(None, None, 2)
    check_versions(2000, None, 2)
    check_versions(2000, 1000, 1)
    parts = detail(plan,item)
    assert parts["item"] == item and parts["session_id"] == online and parts["plan_id"] == plan["plan_id"]
    assert parts["editable_fields"] == ["components"]
    assert parts["entry"]["edit_ref"] and parts["planned_action"] == "save_draft"
    assert [(p["account_id"],p["amount"]) for p in parts["components"]] == [(account,None),(credit,None)]
    assert all(p["currency"] == "CNY" for p in parts["components"])
    assert "online-1" in parts["source_payload"].values()
    assert "staged_key" not in json.dumps(parts)
    detail(plan,item,403,False)
    detail(plan,dict(preview_item_id=item["row_ref"]),404)
    detail(plan,dict(preview_item_id=item["preview_item_id"]+"x"),404)
    assert item["anticipated_state"] == "draft" and item["issue_codes"] == ["allocation_amount_missing"]
    assert item["accounts"] == ["零钱","花呗"] and item["amount"] == "-100" and not item["statistics_eligible"]
    assert not any(field in json.dumps(preview_page) for field in ["online-1","staged_key","source_payload","example.invalid"])
    assert not online_page(plan,confirmation_status="confirmed")["items"]
    assert online_page(plan,confirmation_status="pending")["items"] == [item]
    assert online_page(plan,"processing")["items"][0]["planned_action"] == "duplicate_in_batch"
    duplicate, = online_page(plan, "processing", group="duplicate")["items"]
    assert not duplicate.get("source_payload")
    original, = online_page(plan, "processing", group="duplicate", original_row_ref=duplicate["row_ref"])["items"]
    assert original["source_payload"]
    online_page(plan, "processing", group="duplicate", original_row_ref="wrong", status=400)
    online_page(plan, "processing", group="duplicate", limit=2, original_row_ref=duplicate["row_ref"], status=400)
    online_page(plan, "processing", group="unknown", status=400)
    online_page(plan,limit=201,status=400)
    online_page(plan,start_index=2,status=400)
    online_page(plan,confirmation_status="unknown",status=400)
    online_page(plan,scoped=False,status=403)
    online_page(plan,session_id="other",status=404)
    make_plan([],4,status=409)
    revised = make_plan([target(source1)],4,plan["plan_id"])
    detail(plan,item,409)
    detail(revised,item,404)
    changed_detail = detail(revised,online_page(revised)["items"][0])
    assert changed_detail["entry"]["edit_ref"] == parts["entry"]["edit_ref"]
    assert all(p["account_id"] is None for p in changed_detail["components"])
    summary(plan,status=409)
    online_page(plan,status=409)
    online_page(plan,"processing",status=409)
    assert revised["draft_count"] == 1 and revised["plan_id"] != plan["plan_id"]
    assert all(s["selected_account_id"] is None for s in online_context()["source_accounts"])
    import_call("batches/"+revised["plan_id"]+"/confirm", {},409)
    assert sql("SELECT ledger_seq FROM workspaces") == before
    # A mapped, single-source purchase must become a draft if the user clears that choice.
    single = import_call("batches", {})["batch_id"]
    atomic = online_bill.replace("余额&花呗".encode(),"余额".encode()).replace(b"online-1",b"online-2")
    import_call("batches/"+single+"/files?filename=online.csv",atomic)
    one = import_call("context", {"session_id":single})["source_accounts"][0]
    assert one["suggested_account_id"] == account and not one["selection_recorded"]
    one_body = dict(session_id=single,expected_session_revision=2,previous_plan_id=None,
                    account_selections=[target(one,account)])
    import_call("plans", one_body,403,False)
    with ThreadPoolExecutor(2) as pool:
        attempts = list(pool.map(lambda _:import_call("plans", one_body,(200,409)),range(2)))
    winners = [r for r in attempts if "plan_id" in r]
    assert len(winners) == 1 and winners[0]["posted_count"] == 1 and winners[0]["draft_count"] == 0
    posted = detail(winners[0],online_page(winners[0])["items"][0])
    assert posted["planned_action"] == "create_posted"
    assert posted["components"][0]["account_id"] == account
    assert posted["components"][0]["amount"] == posted["item"]["amount"]
    import_call("batches/"+winners[0]["plan_id"]+"/confirm", {}, 409)
    cleared = import_call("plans",dict(one_body,expected_session_revision=3,
        previous_plan_id=winners[0]["plan_id"],account_selections=[]))
    assert cleared["posted_count"] == 0 and cleared["draft_count"] == 1
    cleared_source = import_call("context",{"session_id":single})["source_accounts"][0]
    assert cleared_source["selected_account_revision"] is None
    assert cleared_source["selection_recorded"] and cleared_source["selected_account_id"] is None
    assert cleared_source["suggested_account_id"] == account
    assert sql("SELECT ledger_seq FROM workspaces") == before
    conflict = import_call("batches", {})["batch_id"]
    import_call("batches/"+conflict+"/files?filename=online.csv",atomic)
    import_call("batches/"+conflict+"/files?filename=online.csv&append=true",atomic.replace("余额".encode(),"花呗".encode()))
    conflict_sources = import_call("context",{"session_id":conflict})["source_accounts"]
    collision = import_call("plans",dict(session_id=conflict,expected_session_revision=3,
        previous_plan_id=None,account_selections=[target(conflict_sources[0],account),target(conflict_sources[1],credit)]))
    assert (collision["posted_count"],collision["draft_count"],collision["processing_count"]) == (0,0,2)
    assert online_page(collision)["total_count"] == 0
    assert summary(collision)["skipped_count"] == 2
    dropped = online_page(collision,"processing")
    assert dropped["total_count"] == 2 and dropped["items"][0]["planned_action"] == "skip"
    skip_group = online_page(collision, "processing", group="skip")
    assert skip_group["total_count"] == 2 and not skip_group["items"][0].get("source_payload")
    online_page(collision, "processing", group="duplicate", cursor=skip_group["next_cursor"], status=400)
    online_page(collision, "processing", group="skip", start_index=1, original_row_ref=skip_group["items"][0]["row_ref"], status=400)
    dropped2 = online_page(collision,"processing",cursor=dropped["next_cursor"])
    assert dropped2["next_cursor"] is None and dropped2["items"][0]["row_ref"] != dropped["items"][0]["row_ref"]
    assert dropped["items"][0]["file_ref"] != dropped2["items"][0]["file_ref"]
    assert [part["items"][0].get("row_number") for part in [dropped, dropped2]] == [3, 3]
    online_page(collision,cursor=dropped["next_cursor"],status=400)
    unknown = """微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-06-12 08:00:00,商户消费,商户,咖啡,支出,0.00,,已支付,N01,M01,
"""
    invalid = unknown.rsplit("\n",2)[0] + "\n" + "2023-01-31 18:47:09,转账,朋友,午饭,,7.40,银行卡,转账成功,WX01,M01,\n"
    for mixed in (False, True):
        wx_session = import_call("batches", {})["batch_id"]
        data = '"说明第一行\n第二行"\n' + invalid + ("2023-02-01 12:00:00,商户消费,商户,午餐,支出,18,零钱,已支付,WX01,M02,\n" if mixed else "")
        import_call("batches/"+wx_session+"/files?filename=direction.csv",data.encode())
        ready = import_call("context",dict(session_id=wx_session))
        assert ready["can_preview"] and len(ready["source_accounts"]) == int(mixed)
        checked = import_call("plans",dict(session_id=wx_session,expected_session_revision=2,
            previous_plan_id=None,account_selections=[target(s,account) for s in ready["source_accounts"]]))
        assert (checked["posted_count"],checked["draft_count"]) == (int(mixed),0)
        skipped, = online_page(checked,"processing")["items"]
        assert skipped["planned_action"] == "skip" and skipped["code"] == "direction_unrecognized"
        assert (skipped.get("position_kind"), skipped.get("row_number")) == ("csv_record", 4)
        display_keys = {"occurred_at", "amount", "currency", "counterparty", "source_payload"}
        assert set(skipped) - display_keys == {"row_ref", "file_ref", "planned_action", "code", "message", "position_kind", "row_number"}
        assert all(skipped.get(field) is None for field in display_keys)
        assert all(value not in json.dumps(skipped, ensure_ascii=False) for value in ["WX01", "朋友", "午饭", "direction.csv"])
        totals = summary(checked)
        assert totals["skipped_count"] == 1 and totals["all"]["count"] == int(mixed)
        assert [m["month"] for m in totals["all"]["months"]] == (["2023-02"] if mixed else [])
    monthly = import_call("batches", {})["batch_id"]
    rows = unknown + """2023-07-01 00:30:00,商户消费,商户,午餐,支出,28.00,零钱,已支付,MONTH02,M02,
2023-07-01 00:31:00,退款,商户,午餐,收入,8.00,零钱,退款成功,MONTH03,M03,
2023-07-01 00:32:00,转账,友人,转账,支出,60.00,零钱,已支付,MONTH04,M04,
2023-07-01 09:01:00,其他,商户,工资,收入,7.05,零钱,已支付,MONTH05,M05,
"""
    import_call("batches/"+monthly+"/files?filename=months.csv",rows.encode())
    month_source, = import_call("context",dict(session_id=monthly))["source_accounts"]
    frozen = import_call("plans",dict(session_id=monthly,expected_session_revision=2,
        previous_plan_id=None,account_selections=[target(month_source,account)]))
    assert online_page(frozen)["next_cursor"]
    def month(key,income,expense):
        return dict(month=key,currencies=[dict(currency="CNY",income=income,expense=expense)])
    local = summary(frozen)
    june = dict(month="2023-06",currencies=[])
    july = month("2023-07","15.05","-88")
    assert local["all"] == dict(count=5,months=[july,june]),local
    assert local["confirmed"] == dict(count=4,months=[july])
    assert local["pending"] == dict(count=1,months=[june])
    assert summary(frozen,"UTC")["all"]["months"] == [month("2023-07","7.05","0"),month("2023-06","8","-88")]
    bank = import_call("batches", {})["batch_id"]
    fees = """卡号：6222123456781112
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
1,结息,人民币,钞,2023-07-04,10.01,210.01,结息,银行
2,利息,人民币,钞,2023-07-05,-1.11,208.90,利息,银行
3,手续费,人民币,钞,2023-07-06,-2.22,206.68,手续费,银行
4,手续费冲正,人民币,钞,2023-07-07,2.22,208.90,手续费冲正,银行
"""
    import_call("batches/"+bank+"/files?filename=bank.csv",fees.encode())
    card, = import_call("context",dict(session_id=bank))["source_accounts"]
    bank_plan = import_call("plans",dict(session_id=bank,expected_session_revision=2,
        previous_plan_id=None,account_selections=[target(card,account)]))
    bank_totals = summary(bank_plan)
    assert bank_totals["confirmed"] == dict(count=4,months=[month("2023-07","12.23","-3.33")]),bank_totals
    for mixed in (False, True):
        session_unknown = import_call("batches", {})["batch_id"]
        csv = unknown + ("2023-06-12 08:00:00,商户消费,商户,午餐,支出,28.00,零钱,已支付,N02,M02,\n" if mixed else "")
        import_call("batches/"+session_unknown+"/files?filename=unknown.csv",csv.encode())
        prepared_context = import_call("context",dict(session_id=session_unknown))
        assert prepared_context["can_preview"] and len(prepared_context["source_accounts"]) == int(mixed)
        unassigned = import_call("batches/"+session_unknown+"/preview",{})
        assert unassigned["total"] == 1 + int(mixed)
        assert all(row["state"] == "draft" and row.get("account_id") is None for row in unassigned["items"])
        assert sorted(row["issue"] for row in unassigned["items"]) == (
            ["funding_unrecognized"] + (["import_account_required"] if mixed else []))
        current = import_call("context",dict(session_id=session_unknown))
        partial = import_call("plans",dict(session_id=session_unknown,expected_session_revision=current["session_revision"],
            previous_plan_id=unassigned["batch_id"],account_selections=[target(s,account) for s in current["source_accounts"]]))
        assert (partial["posted_count"],partial["draft_count"],partial["processing_count"]) == (int(mixed),1,1+int(mixed))
        draft_page = online_page(partial,confirmation_status="pending")
        assert draft_page["items"][0]["issue_codes"] == ["funding_unrecognized"]
        assert detail(partial,draft_page["items"][0])["components"] == []
        assert not online_page(partial,"processing")["items"]
        if mixed:
            first_page = online_page(partial)
            assert first_page["total_count"] == 2 and first_page["items"][0]["note"] == "午餐"
            cursor = first_page["next_cursor"]
            assert cursor and first_page["items"][0]["accounts"] == ["零钱"]
            assert online_page(partial,cursor=cursor) == online_page(partial,start_index=1)
            online_page(partial,confirmation_status="pending",cursor=cursor,status=400)
            online_page(partial,start_index=1,cursor=cursor,status=400)
            online_page(partial,cursor=cursor+"x",status=400)
            online_page(revised,cursor=cursor,status=400)
    already = import_call("batches", {})["batch_id"]
    import_call("batches/"+already+"/files?filename=online.csv",bill.read_bytes())
    a,b = import_call("context",{"session_id":already})["source_accounts"]
    known = import_call("plans",dict(session_id=already,expected_session_revision=2,
            account_selections=[target(a,account),target(b,credit)]))
    assert online_page(known)["items"] == []
    assert online_page(known,"processing")["items"][0]["planned_action"] == "duplicate"
    suggested = import_call("context", request)
    if os.environ.get("FT_PAGE_FIXTURES"):
        (dest / "context.json").write_text(json.dumps(suggested))
    assert [item["suggested_account_id"] for item in suggested["source_accounts"]] == [str(account),str(credit)]
    assert all(item["expected_account_revision"] > 0 and item["basis"] == "confirmed_mapping" for item in suggested["source_accounts"])
    preview = import_call("batches/"+more["batch_id"]+"/preview", {})
    reviewed = import_call("context",request)
    assert reviewed["last_plan_id"] == preview["batch_id"] and reviewed["session_revision"] == 4
    assert [item["selected_account_id"] for item in reviewed["source_accounts"]] == [str(account),str(credit)]
    editable = session
    assert add_file("back",payload=bill.read_bytes().replace(b"mixed01",b"mixed02")) == reviewed
    assert current_files() == reviewed
    # One parsed row retains both normalized fields and the original document.
    oversized = bill.read_bytes().replace("组合".encode(), b"x" * (13 * 1024 * 1024))
    assert add_file("oversized", 4, payload=oversized, status=422)["error"]["code"] == "import_session_draft_too_large"
    assert current_files() == reviewed
    edited = remove_file(reviewed["files"][0]["file_ref"],4)
    assert not edited["row_choices"] and not edited["entry_choices"]
    assert edited["last_plan_id"] is None and edited["session_revision"] == 5
    assert [item["selected_account_id"] for item in edited["source_accounts"]] == [str(account),str(credit)]
    import_call("batches/"+preview["batch_id"]+"/preview",{"reselect":True,"mappings":[["s1",int(credit)]]},409)
    sql("UPDATE cash_import_batches SET staged_key='missing' WHERE session_id='"+session+"'")
    import_call("context", request, 410)
    sql("UPDATE cash_import_batches SET expires_at='2000-01-01T00:00:00' WHERE session_id='"+session+"'")
    import_call("context", request, 410)
    assert import_call("cancel", request)["state"] == "closed"
    draft_id = sql("SELECT id FROM cash_transactions WHERE state='draft' ORDER BY id LIMIT 1")
    sql("UPDATE workspace_memberships SET role='editor'")
    draft = record(draft_id)
    assert draft["state"] == "draft" and draft["confirmation_status"] == "pending"
    shown = cli("cash","record",draft_id,"--json")["record"]
    assert all("candidates" not in issue and "after_import_action" not in issue for issue in shown["issues"])
    assert "components" in draft["editable_fields"] and len(draft["fields"]["components"]) == 2
    def draft_accounts():
        split_row = next(row for row in page(filters={"state":"draft"}, limit=20)["items"]
                         if row["transaction_id"] == str(draft_id))
        assert split_row["account"] is None and not split_row["statistics_eligible"]
        return [a["name"] for a in split_row["component_accounts"]]
    assert draft_accounts() == ["零钱", "花呗"]
    assert all(part["amount"] is None for part in draft["fields"]["components"])
    second_part = f"WHERE cash_transaction_id={draft_id} AND ordinal=(SELECT MAX(ordinal) FROM cash_transaction_components WHERE cash_transaction_id={draft_id})"
    for value in (account, "NULL"):
        sql(f"UPDATE cash_transaction_components SET account_id={value} {second_part}")
        assert draft_accounts() == ["零钱"]
    sql(f"UPDATE cash_transaction_components SET account_id={credit} {second_part}")
    assert draft_accounts() == ["零钱", "花呗"]
    sql("UPDATE workspace_memberships SET role='viewer'")
    readonly = record(draft_id)
    assert not readonly["entry"]["editable_fields"] and not readonly["editable_fields"]
    sql("UPDATE workspace_memberships SET role='admin'")
    def submit(preview,key,action="confirm",status=200,scoped=True,**extra):
        body = dict(session_id=preview["session_id"],plan_id=preview["plan_id"],
                    expected_session_revision=preview["session_revision"])
        return import_call("plans/"+action,dict(body,**extra),status,scoped,command_key=key)
    before = int(sql("SELECT ledger_seq FROM workspaces"))
    positional = [partial["session_id"],partial["plan_id"],partial["session_revision"]]
    import_call("plans/confirm",positional,400,command_key="positional")
    import_call("plans/resolve",positional,400,command_key="positional")
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before
    assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='positional'") == "0"
    assert submit(known,"zero","resolve")["status"] == "retryable"
    conflicts = submit(collision,"conflicts")
    assert conflicts["status"] == "failed" and conflicts["skipped_count"] == 2 and conflicts["committed"]
    assert conflicts["commit_outcome"] == dict(has_new_failures=False,has_business_writes=False,reason_codes=[])
    assert submit(collision,"conflicts","resolve")["receipt"] == conflicts
    zero = submit(known,"zero")
    assert zero["status"] == "no_changes" and zero["commit_outcome"] == conflicts["commit_outcome"]
    assert zero["duplicate_count"] == 1 and zero["posted_count"] == zero["draft_count"] == 0
    assert int(zero["ledger_seq"]) == before and submit(known,"zero") == zero
    assert submit(known,"zero","resolve")["receipt"] == zero
    assert submit(plan,"prior","resolve")["status"] == "not_committed"
    assert submit(revised,"fresh","resolve")["status"] == "retryable"
    no_scope = submit(revised,"fresh",status=403,scoped=False)
    submit(revised,"zero",status=409)
    submit(revised,"fresh",status=409,expected_session_revision=4)
    stale = submit(plan,"prior",status=409)
    assert stale["commit_state"] == "not_committed"
    conflict_info = diagnostic(stale,"submit_revalidation","request")
    assert not conflict_info["locations"] and not conflict_info["total_locations"]
    sql("UPDATE workspace_memberships SET role='viewer'")
    submit(revised,"fresh",status=403)
    sql("UPDATE workspace_memberships SET role='admin'")
    if pg:
        with subprocess.Popen(["psql","-XAtq","-v","ON_ERROR_STOP=1",url], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True) as writer, ThreadPoolExecutor(1) as pool:
            writer.stdin.write(f"BEGIN; UPDATE accounts SET revision=revision+1,currencies='{json.dumps(['USD'])}' WHERE id={account}; SELECT 1;\n")
            writer.stdin.flush()
            assert writer.stdout.readline().strip() == "1"
            racing = pool.submit(submit,partial,"mixed","confirm",409)
            try:
                for attempt in range(100):
                    if sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%accounts%'") != "0":
                        break
                    time.sleep(0.02)
                else:
                    raise AssertionError("account row was not locked")
            finally:
                writer.stdin.write("COMMIT;\n")
                writer.stdin.close()
            assert racing.result()["error"]["code"] == "plan_changed"
    set_currencies(account,["USD"])
    assert submit(partial,"mixed",status=409)["commit_state"] == "not_committed"
    set_currencies(account,["CNY"])
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before
    original_size = sql("SELECT count(*) FROM cash_transactions")
    sql("""CREATE FUNCTION fail_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'claim failure'; END $$;
            CREATE TRIGGER fail_claim BEFORE UPDATE OF status ON cash_import_batches
            FOR EACH ROW WHEN (NEW.status='committed') EXECUTE FUNCTION fail_claim();"""
        if pg else """CREATE TRIGGER fail_claim BEFORE UPDATE OF status ON cash_import_batches
            WHEN NEW.status='committed' BEGIN SELECT RAISE(ABORT,'claim failure'); END;""")
    claim = submit(partial,"mixed",status=500)
    sql("DROP TRIGGER fail_claim ON cash_import_batches; DROP FUNCTION fail_claim()" if pg else "DROP TRIGGER fail_claim")
    diagnostic(claim,"submit_revalidation","request")
    assert (claim["commit_state"], set(no_scope["error"])) == ("not_committed", {"code"}), (claim,no_scope)
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before
    assert submit(partial,"mixed","resolve")["status"] == "retryable"
    if pg:
        sql("""CREATE FUNCTION fail_import_result() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'simulated'; END $$;
               CREATE TRIGGER fail_result BEFORE INSERT ON cash_mutation_results FOR EACH ROW EXECUTE FUNCTION fail_import_result();""")
    else:
        sql("CREATE TRIGGER fail_result BEFORE INSERT ON cash_mutation_results BEGIN SELECT RAISE(ABORT, 'simulated'); END;")
    failed = submit(partial,"mixed",status=500)
    assert failed["commit_state"] == "not_committed" and "simulated" not in str(failed)
    info = diagnostic(failed,"row_write","row")
    assert info["total_locations"] == len(info["locations"]) == 1
    assert info["error_id"] != conflict_info["error_id"]
    row = draft_page["items"][0]
    assert info["locations"][0] == dict(row_ref=row["row_ref"],file_ref=row["file_ref"],
                                       position_kind="csv_record",row_number=3)
    sql("DROP TRIGGER fail_result ON cash_mutation_results; DROP FUNCTION fail_import_result()" if pg else "DROP TRIGGER fail_result")
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before
    assert sql("SELECT count(*) FROM cash_transactions") == original_size
    assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='mixed'") == "0"
    assert submit(partial,"mixed","resolve")["status"] == "retryable"
    with ThreadPoolExecutor(2) as pool:
        first,second = pool.map(lambda _: submit(partial,"mixed"),range(2))
    assert first == second and first["committed"] and first["posted_count"] == first["draft_count"] == 1
    assert first["status"] == "completed"
    assert first["commit_outcome"] == dict(has_new_failures=False,has_business_writes=True,reason_codes=[])
    assert first["ledger_seq"] == str(before+1)
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before+1
    receipt = first["receipt_id"]
    assert int(sql(f"SELECT count(*) FROM cash_mutation_results WHERE receipt_id='{receipt}' AND result_kind='row' AND transaction_id IS NOT NULL")) == 2
    assert sql(f"SELECT count(*) FROM cash_transaction_issues i JOIN cash_mutation_results r ON CAST(i.transaction_id AS TEXT)=r.transaction_id WHERE r.receipt_id='{receipt}' AND i.code='funding_unrecognized'") == "1"
    conflict = submit(partial,"zero","resolve",409)
    assert conflict["error"]["code"] == "mutation_idempotency_conflict"
    assert "commit_state" not in conflict and "commit_state" not in (conflict["error"].get("details") or {})
    assert submit(known,"zero","resolve")["receipt"] == zero
    assert submit(partial,"mixed","resolve")["receipt"] == first
    submit(partial,"mixed",status=409,session_id=online)
    submit(partial,"mixed",status=409,expected_session_revision=99)
    submit(partial,"other",status=409)
    import_call("batches/"+partial["plan_id"]+"/confirm",{},409,command_key="mixed")
    assert submit(partial,"other","resolve")["receipt"] == first
    submit(partial,"other","resolve",409,expected_session_revision=99)
    submit(partial,"other","resolve",409,plan_id="not-earlier")
    assert submit(revised,"fresh","resolve")["status"] == "not_committed"
    assert submit(revised,"fresh",status=409)["commit_state"] == "not_committed"
    partial_id = partial["plan_id"]
    sql(f"UPDATE cash_import_batches SET expires_at='2000-01-01T00:00:00' WHERE id='{partial_id}'")
    assert submit(partial,"mixed") == first
    assert submit(partial,"mixed","resolve")["receipt"] == first
    def restore(status=200,scoped=True,**lookup):
        return import_call("receipt", lookup, status, scoped)
    restore(400)
    restore(400,receipt_id=receipt,idempotency_key="mixed")
    restore(400,idempotency_key="")
    restore(403,False,receipt_id=receipt)
    restore(404,receipt_id="missing")
    restore(404,idempotency_key="fresh")
    assert restore(receipt_id=receipt) == first
    assert restore(idempotency_key="mixed") == first
    assert restore(idempotency_key=" mixed ") == first
    restore(404,receipt_id=" "+receipt+" ")
    sql("UPDATE workspace_memberships SET role='viewer'")
    assert restore(receipt_id=receipt) == first
    sql("UPDATE workspace_memberships SET role='admin'")
    def results(saved, after="0", kind="row", limit=1, status=200, scoped=True):
        return import_call("results",dict(receipt_id=saved["receipt_id"],result_kind=kind,
            after=after,limit=limit),status,scoped)
    for rid, expected_relation in relation_history:
        history = results(dict(receipt_id=rid),kind="relation")
        result, = history["items"]
        assert result["relation_id"] == expected_relation and result["outcome"] == "draft"
        assert history["next_after"] is None and history["projection_refs"] == []
        assert result["transaction_id"] is None
    pending = pending_batch(receipt)
    assert page(start_index=0, filters={"confirmation_status":"confirmed"})["pending_item_count"] == 0
    assert pending["pending_item_count"] == pending["total_count"] == 1
    assert pending["pending_relation_count"] == 0
    assert pending["items"][0]["projection_id"] == results(first)["projection_refs"][0]["projection_id"]
    assert pending_batch(zero["receipt_id"])["total_count"] == 0
    pending_batch(zero["receipt_id"],409,expected_snapshot=pending["snapshot"])
    pending_batch("missing",404)
    page(400,filters={"import_receipt_id":receipt})
    page(400,filters={"import_receipt_id":receipt,"confirmation_status":"pending","import_transaction_ids":[]})
    results(first,scoped=False,status=403)
    results(dict(receipt_id="missing"),status=404)
    results(first,limit=201,status=400)
    results(first,kind="file",status=400)
    results(first,after="-1",status=400)
    results(first,after="01",status=400)
    r1 = results(first)
    assert r1["receipt_id"] == receipt and r1["result_kind"] == "row"
    assert r1["items"][0]["outcome"] == "draft" and r1["next_after"] == r1["items"][0]["result_id"]
    assert r1["projection_version"] == before + 1
    r2 = results(first,r1["next_after"])
    assert r2["next_after"] is None and r2["items"][0]["outcome"] == "posted"
    assert results(first,limit=200)["items"] == r1["items"] + r2["items"]
    assert not results(first,kind="relation")["items"]
    for result in (r1,r2):
        row, = result["items"]
        ref, = result["projection_refs"]
        assert ref["transaction_id"] == row["transaction_id"]
        entry_id = sql("SELECT entry_id FROM cash_entry_members WHERE transaction_id="+str(int(row["transaction_id"])))
        assert ref["projection_id"] == "cash-entry:"+entry_id
    results(first,r1["next_after"],kind="relation",status=400)
    results(zero,r1["next_after"],status=400)
    dup = results(zero)
    assert not dup["projection_refs"] and dup["items"][0]["transaction_id"] is None
    assert dup["items"][0]["outcome"] == "duplicate"
    assert "source_payload" not in json.dumps(r1)
    newer = make_plan(selections,5,revised["plan_id"])
    saved = submit(newer,"newer")
    assert saved["draft_count"] == 1 and saved["duplicate_count"] == 1
    assert saved["posted_count"] == 0 and saved["status"] == "completed"
    assert saved["commit_outcome"] == first["commit_outcome"]
    assert submit(plan,"prior","resolve")["receipt"] == saved
    assert submit(revised,"fresh","resolve")["receipt"] == saved
    assert int(sql("SELECT ledger_seq FROM workspaces")) == before+2
    assert results(first)["projection_version"] == before + 2
    reset = import_call("batches/"+cleared["plan_id"]+"/files?filename=cross.csv",atomic)
    rebound = import_call("batches/"+reset["batch_id"]+"/preview",{"account_id":int(account)})
    crossed = import_call("batches/"+rebound["batch_id"]+"/confirm",{},command_key="cross-cli")
    recovered = submit(cleared,"old-online","resolve")["receipt"]
    assert recovered["status"] == ("completed" if crossed["inserted"] else "no_changes")
    assert recovered["commit_outcome"]["has_business_writes"] == bool(crossed["inserted"])
    assert recovered["receipt_id"] == crossed["receipt_id"] and recovered["plan_id"] == rebound["batch_id"]
    assert recovered["posted_count"] + recovered["draft_count"] == crossed["inserted"]
    assert recovered["duplicate_count"] + recovered["skipped_count"] + crossed["inserted"] == 1
    assert restore(receipt_id=recovered["receipt_id"]) == recovered
    assert restore(idempotency_key="cross-cli") == recovered
    token = json.loads(Path(temp + "/other-state.json").read_text())["token"]
    restore(404,receipt_id=receipt)
    restore(404,idempotency_key="mixed")
    results(first,status=404)
    pending_batch(receipt,404)
    token = owner_token
    large_session = import_call("batches", {})["batch_id"]
    labels, row_text = bill.read_text().rstrip().rsplit("\n",1)
    many = (labels+"\n"+(row_text+"\n")*501).encode()
    import_call("batches/"+large_session+"/files?filename=repeat.csv",many)
    large_sources = import_call("context",dict(session_id=large_session))["source_accounts"]
    large_plan = import_call("plans",dict(session_id=large_session,expected_session_revision=2,
        account_selections=[target(large_sources[0],account),target(large_sources[1],credit)]))
    sql("""CREATE FUNCTION fail_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'receipt failure'; END $$;
            CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts FOR EACH ROW EXECUTE FUNCTION fail_receipt();"""
        if pg else """CREATE TRIGGER fail_receipt BEFORE INSERT ON cash_mutation_receipts
            BEGIN SELECT RAISE(ABORT, 'receipt failure'); END;""")
    batch_failure = submit(large_plan,"large-result",status=500)
    sql("DROP TRIGGER fail_receipt ON cash_mutation_receipts; DROP FUNCTION fail_receipt()" if pg else "DROP TRIGGER fail_receipt")
    batch_info = diagnostic(batch_failure,"batch_write","related")
    assert batch_info["total_locations"] == 501 and len(batch_info["locations"]) == 100
    assert len({row["row_ref"] for row in batch_info["locations"]}) == 100
    assert batch_failure["commit_state"] == "not_committed"
    sql("""CREATE FUNCTION fail_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RAISE EXCEPTION 'commit failure'; END $$;
            CREATE CONSTRAINT TRIGGER fail_commit AFTER INSERT ON cash_mutation_receipts
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_commit();"""
        if pg else """CREATE TABLE commit_parent(id INTEGER PRIMARY KEY);
            CREATE TABLE commit_child(parent INTEGER REFERENCES commit_parent(id) DEFERRABLE INITIALLY DEFERRED);
            CREATE TRIGGER fail_commit AFTER INSERT ON cash_mutation_receipts BEGIN INSERT INTO commit_child VALUES (1); END;""")
    commit_failure = submit(large_plan,"large-result",status=500)
    sql("DROP TRIGGER fail_commit ON cash_mutation_receipts; DROP FUNCTION fail_commit()" if pg else
        "DROP TRIGGER fail_commit; DROP TABLE commit_child; DROP TABLE commit_parent;")
    assert commit_failure["commit_state"] == "unknown"
    assert not diagnostic(commit_failure,"database_commit","request")["locations"]
    assert submit(large_plan,"large-result","resolve")["status"] == "retryable"
    large_receipt = submit(large_plan,"large-result")
    assert large_receipt["duplicate_count"] == 501
    seen, after = set(), "0"
    for expected in (200,200,101):
        chunk = results(large_receipt,after,limit=200)
        assert not chunk["projection_refs"] and len(chunk["items"]) == expected
        seen.update(item["item_ref"] for item in chunk["items"])
        after = chunk["next_after"]
    assert len(seen) == 501 and after is None
    # 实际来源的零元记录参与收据和详情。筛选只影响列表，不影响账户和已保存身份。
    business_session = import_call("batches", {})["batch_id"]
    business_csv = """交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号
2026-03-01 09:00:00,交通出行,租车,免押预授权,不计收支,0,账户余额,芝麻免押下单成功,online-deposit
2026-03-01 09:01:00,购物,商家,优惠支付,支出,0,账户余额,交易成功,online-zero
2026-03-01 09:02:00,其他,网商银行,转出到网商银行,不计收支,12.34,账户余额,交易成功,online-transfer
"""
    import_call("batches/"+business_session+"/files?filename=zero.csv",business_csv.encode())
    source, = import_call("context",dict(session_id=business_session))["source_accounts"]
    business_plan = import_call("plans",dict(session_id=business_session,expected_session_revision=2,
        account_selections=[target(source,account)]))
    assert summary(business_plan)["all"] == dict(count=3,months=[dict(month="2026-03",currencies=[])])
    def business_balance():
        rows = cli("account", "show", str(account), "--json")["balances"]
        return sum(Decimal(row["balance"]) for row in rows if row["currency"] == "CNY")

    balance_before = business_balance()
    business_receipt = submit(business_plan,"zero-and-internal")
    assert business_balance() == balance_before - Decimal("12.34")
    business_page = results(business_receipt,limit=10)
    assert len(business_page["projection_refs"]) == 3
    for item in business_page["items"]:
        assert item["outcome"] == "posted" and record(item["transaction_id"])["projection_ref"]
    filters = {"date_from":"2026-03-01", "date_to":"2026-03-01"}
    filtered = page(start_index=0,limit=10,filters=dict(filters,hide_zero_amount="true"))
    assert filtered["total_count"] == 1
    internal, = filtered["items"]
    assert internal["economic_type"] == "internal_transfer" and internal["amount"] == "-12.34"
    assert internal["record_subtype"] == "internal_account_transfer" and not internal.get("transfer")
    visible = page(start_index=0,limit=10,filters=dict(filters,hide_zero_amount="false"))
    assert visible["total_count"] == 3
    zeros = [r for r in visible["items"] if Decimal(r["amount"]) == 0]
    assert filtered["monthly_summaries"] == visible["monthly_summaries"] == [dict(month="2026-03",currencies=[])]
    assert {r["record_type"] for r in zeros} == {"other","consumption"}
    assert all(not r.get("business_label") and not r.get("economic_type") for r in zeros)
    bulk_labels, purchase = atomic.decode().rstrip().rsplit("\n",1)
    mixed_session = import_call("batches", {})["batch_id"]
    conflicting = purchase.replace("online-2","conflict-record")
    mixed_csv = "\n".join([bulk_labels, conflicting, conflicting.replace(",100,",",102,"),
        purchase.replace("online-2","valid-record"),""]).encode()
    import_call("batches/"+mixed_session+"/files?filename=partial.csv",mixed_csv)
    source, = import_call("context",dict(session_id=mixed_session))["source_accounts"]
    mixed_plan = import_call("plans",dict(session_id=mixed_session,expected_session_revision=2,
        account_selections=[target(source,account)]))
    mixed_result = submit(mixed_plan,"partial-receipt")
    assert mixed_result["posted_count"] == 1 and mixed_result["skipped_count"] == 2, mixed_result
    assert mixed_result["status"] == "partial" and mixed_result["commit_outcome"] == first["commit_outcome"]
    assert submit(mixed_plan,"partial-receipt","resolve")["receipt"] == mixed_result
    repeat_session = import_call("batches", {})["batch_id"]
    import_call("batches/"+repeat_session+"/files?filename=partial.csv",mixed_csv)
    source, = import_call("context",dict(session_id=repeat_session))["source_accounts"]
    repeat_plan = import_call("plans",dict(session_id=repeat_session,expected_session_revision=2,
        account_selections=[target(source,account)]))
    repeated = submit(repeat_plan,"partial-receipt-repeat")
    assert repeated["duplicate_count"] == 1 and repeated["skipped_count"] == 2
    assert repeated["status"] == "partial" and repeated["commit_outcome"] == zero["commit_outcome"]
    assert repeated["ledger_seq"] == mixed_result["ledger_seq"]
    edit_session = import_call("batches", {})["batch_id"]
    edit_csv = atomic.replace(b"online-2",b"edited-record")
    import_call("batches/"+edit_session+"/files?filename=edit.csv",edit_csv)
    source, = import_call("context",dict(session_id=edit_session))["source_accounts"]
    edit_body = dict(session_id=edit_session,expected_session_revision=2,account_selections=[target(source,account)])
    original = import_call("plans",edit_body)
    if pg:
        deny_during_read("cash_import_batches",lambda: import_call("context",dict(session_id=edit_session),403))
        deny_during_read("cash_import_batches",lambda: online_page(original,status=403))
        deny_during_read("cash_import_batches",lambda: summary(original,status=403))
        deny_during_read("cash_import_batches",lambda: online_page(original,"processing",403))
        preview_row = online_page(original)["items"][0]
        deny_during_read("cash_import_batches",lambda: detail(original,preview_row,403))
        for read in (lambda: summary(original,status=409), lambda: detail(original,preview_row,409)):
            assert role_during_read("cash_import_batches", read)["error"]["code"] == "workspace_conflict"
        deny_during_read("cash_mutation_receipts",lambda: restore(403,receipt_id=receipt))
        deny_during_read("cash_mutation_results",lambda: results(first,status=403))
        projection = pending_batch(receipt)["items"][0]["projection_id"]
        deny_during_read("cash_entries",lambda: pending_batch(receipt,403))
        deny_during_read("cash_entries",lambda: members(projection,403))
        deny_during_read("cash_entries",lambda: members(projection,403,path="evidence"))
        deny_during_read("cash_entries",lambda: sources(projection,403))
        deny_during_read("cash_entries",lambda: record(r1["items"][0]["transaction_id"],403))
    def only_detail(p):
        return detail(p,online_page(p)["items"][0])
    initial = only_detail(original)
    ref = initial["entry"]["edit_ref"]
    fields = dict(category_id=other_category,note=" 手工备注 ",counterparty="对方",
                  counterparty_account="1234",counterparty_account_attrs=["tail"])
    assert set(initial["entry"]["editable_fields"]) == set(fields)
    sql("UPDATE workspace_memberships SET role='viewer'")
    readonly_detail = only_detail(original)
    assert summary(original)["can_commit"] is False
    assert readonly_detail["entry"]["editable_fields"] == [] and readonly_detail["allowed_actions"] == []
    if pg:
        response = role_during_read("cash_import_batches", lambda: summary(original,status=409), "editor")
        assert response["error"]["code"] == "workspace_conflict"
    sql("UPDATE workspace_memberships SET role='admin'")
    choice = dict(edit_ref=ref,patch=fields)
    def replan(base,edits,status=200):
        return import_call("plans",dict(edit_body,expected_session_revision=base["session_revision"],
            previous_plan_id=base["plan_id"],entry_choices=edits),status)
    replan(original,[dict(choice,edit_ref=parts["entry"]["edit_ref"])],409)
    replan(original,[choice,choice],400)
    replan(original,[[ref,fields]],400)
    for patch in ({"amount":"99"},{"note":None},{"counterparty_account_attrs":[123]},
                  {"counterparty_account":123},{"note":"abc"+chr(0)},{"note":"x"*4097}):
        assert replan(original,[dict(choice,patch=patch)],400)["error"]["code"] == "plan_input_invalid"
    replan(original,[dict(choice,patch={"category_id":"missing"})],400)
    assert only_detail(original) == initial
    attrs_only = replan(original,[dict(choice,patch={"counterparty_account_attrs":["tail"]})])
    assert only_detail(attrs_only)["entry"]["counterparty_account_attrs"] == ["tail"]
    account_only = replan(attrs_only,[dict(choice,patch={"counterparty_account":"555"})])
    assert only_detail(account_only)["entry"]["counterparty_account"] == "555"
    cleared_account = replan(account_only,[dict(choice,patch={"counterparty_account":"","counterparty_account_attrs":["tail"]})])
    assert only_detail(cleared_account)["entry"]["counterparty_account_attrs"] == ["tail"]
    edited_plan = replan(cleared_account,[choice])
    revised_detail = only_detail(edited_plan)
    assert revised_detail["source_payload"] == initial["source_payload"]
    assert revised_detail["source_note"] == initial["item"]["note"]
    assert revised_detail["source_counterparty"] == initial["item"]["counterparty"]
    assert {"counterparty_account", "counterparty_account_attrs"}.isdisjoint(revised_detail["item"])
    for key in ("counterparty", "category_id", "note"):
        assert revised_detail["item"][key] == fields[key]
    assert all(revised_detail["entry"][key] == value for key,value in fields.items())
    cleared_edit = replan(edited_plan,[dict(choice,patch={"note":"","category_id":None})])
    assert only_detail(cleared_edit)["entry"]["note"] == ""
    assert import_call("context",dict(session_id=edit_session))["entry_choices"] == [
        dict(edit_ref=ref,patch={"note":"","category_id":None})]
    restored = replan(cleared_edit,[])
    assert only_detail(restored)["entry"] == initial["entry"]
    final_edit = replan(restored,[choice])
    continued = import_call("plans",dict(edit_body,expected_session_revision=final_edit["session_revision"],
        previous_plan_id=final_edit["plan_id"]))
    assert only_detail(continued)["entry"] == revised_detail["entry"]
    assert import_call("context",dict(session_id=edit_session))["entry_choices"] == [choice]
    sql(f"UPDATE cash_categories SET id='removed-for-check' WHERE id='{other_category}'")
    try:
        refused = submit(continued,"edited-entry",status=409)
        assert refused["commit_state"] == "not_committed" and refused["error"]["code"] == "plan_changed"
    finally:
        sql(f"UPDATE cash_categories SET id='{other_category}' WHERE id='removed-for-check'")
    edited_receipt = submit(continued,"edited-entry")
    edit_id = results(edited_receipt)["items"][0]["transaction_id"]
    actual = record(edit_id)
    assert actual["entry"]["fields"] == fields, actual["entry"]
    assert actual["fields"]["source_payload"] == initial["source_payload"]
    assert actual["fields"]["note"] == initial["item"]["note"]
    standalone = sql("SELECT CAST(standalone_values AS TEXT) FROM cash_entry_members WHERE transaction_id="+str(int(edit_id)))
    assert json.loads(standalone) == fields
    manual = sql("SELECT CAST(standalone_manual_fields AS TEXT) FROM cash_entry_members WHERE transaction_id="+str(int(edit_id)))
    assert set(json.loads(manual)) == set(fields)
    editable = import_call("batches", {})["batch_id"]
    first_file = add_file("initial",payload=atomic.replace(b"online-2",b"clear-both"))
    source, = first_file["source_accounts"]
    file_plan = dict(session_id=editable,expected_session_revision=2,account_selections=[target(source,account)])
    clean_plan = import_call("plans",file_plan)
    before_clear = only_detail(clean_plan)
    changes = dict(entry_choices=[dict(edit_ref=before_clear["entry"]["edit_ref"],patch=dict(note="clear"))],
                   row_choices=[dict(row_ref=before_clear["item"]["row_ref"],action="defer",patch={})])
    dirty_plan = import_call("plans",dict(file_plan,expected_session_revision=3,previous_plan_id=clean_plan["plan_id"],**changes))
    snapshot_before = current_files()
    assert all(snapshot_before[key] == value for key,value in changes.items())
    after_clear = add_file("replaced",dirty_plan["session_revision"],first_file["files"][0]["file_ref"],
                           payload=atomic.replace(b"online-2",b"clear-next"))
    assert after_clear == current_files() and after_clear["last_plan_id"] is None
    assert not after_clear["entry_choices"] and not after_clear["row_choices"]
    assert after_clear["source_accounts"][0]["selected_account_id"] == account
    row_session = import_call("batches", {})["batch_id"]
    later = purchase.replace("online-2","later")
    row_csv = "\n".join([bulk_labels,later,later,purchase.replace("online-2","edited-record"),""]).encode()
    import_call("batches/"+row_session+"/files?filename=rows.csv",row_csv)
    source, = import_call("context",dict(session_id=row_session))["source_accounts"]
    row_body = dict(session_id=row_session,expected_session_revision=2,account_selections=[target(source,account)])
    base_rows = import_call("plans",row_body)
    primary = online_page(base_rows)["items"][0]["row_ref"]
    dropped_rows = {r["planned_action"]:r["row_ref"] for r in online_page(base_rows,"processing",limit=5)["items"]}
    hold = dict(row_ref=primary,action="defer",patch={})
    alias = dict(hold,row_ref=dropped_rows["duplicate_in_batch"])
    keep = dict(hold,row_ref=dropped_rows["duplicate"],action="keep_existing")
    def rows_plan(p,status=200,**kw):
        return import_call("plans",dict(row_body,previous_plan_id=p["plan_id"],
            expected_session_revision=p["session_revision"],**kw),status)
    for decisions in ([dict(keep,action="apply")],[dict(keep,action="defer")],[hold,alias],[hold,hold],[dict(hold,action="keep_existing")],
                      [dict(hold,row_ref="other")],[dict(hold,action="omit")],[dict(hold,patch={"invalid":1})]):
        assert rows_plan(base_rows,400,row_choices=decisions)["error"]["code"] == "plan_input_invalid"
    rows_plan(base_rows,400,row_choices=[[primary,"defer",{}]])
    paused = rows_plan(base_rows,row_choices=[alias,keep])
    assert only_detail(paused)["allowed_actions"] == ["apply","defer"]
    assert paused["draft_count"] == 1 and paused["posted_count"] == 0
    assert online_page(paused)["items"][0]["issue_codes"] == ["posting_incomplete"]
    assert summary(paused)["duplicate_count"] == 2
    assert import_call("context",dict(session_id=row_session))["row_choices"] == [hold,keep]
    restored_rows = rows_plan(paused,row_choices=[])
    assert restored_rows["posted_count"] == 1
    assert not import_call("context",dict(session_id=row_session))["row_choices"]
    again = rows_plan(restored_rows,row_choices=[hold])
    adopted = rows_plan(again,row_choices=[dict(hold,action="apply")])
    assert adopted["posted_count"] == 1
    old_choice = rows_plan(adopted,row_choices=[hold])
    missing = rows_plan(old_choice,account_selections=[])
    assert "account_missing" in online_page(missing)["items"][0]["issue_codes"]
    same_choice = rows_plan(missing)
    assert online_page(same_choice)["items"][0]["issue_codes"] == ["posting_incomplete"]
    assert summary(same_choice)["pending"]["count"] == 1
    held_receipt = submit(same_choice,"defer-order")
    assert held_receipt["draft_count"] == 1 and held_receipt["duplicate_count"] == 2
    saved_row, = [r for r in results(held_receipt,limit=10)["items"] if r["outcome"]=="draft"]
    assert saved_row["code"] == "posting_incomplete"
    assert sql("SELECT state FROM cash_transactions WHERE id="+str(int(saved_row["transaction_id"]))) == "draft"
    cli("account","create","--name","外币卡")
    foreign_card = sql("SELECT id FROM accounts WHERE name='外币卡'")
    set_currencies(foreign_card,["USD"])
    split_session = import_call("batches", {})["batch_id"]
    import_call("batches/"+split_session+"/files?filename=split.csv",bill.read_bytes().replace(b"mixed01",b"manual-split"))
    split_base = dict(session_id=split_session,expected_session_revision=2,account_selections=[])
    unallocated = import_call("plans",split_base)
    split_detail = only_detail(unallocated)
    split_ref = split_detail["item"]["row_ref"]
    def allocate(base,components,status=200,action="apply",**extra):
        choice = dict(row_ref=split_ref,action=action,patch=dict(components=components))
        return import_call("plans",dict(split_base,previous_plan_id=base["plan_id"],row_choices=[choice],
            expected_session_revision=base["session_revision"],**extra),status)
    left = dict(ordinal=0,amount="-30.05",currency="CNY",account_id=credit)
    right = dict(ordinal=1,amount="-69.95",currency="CNY",account_id=account)
    positional_part = [0,None,None,"CNY","-30.05",credit]
    assert allocate(unallocated,[positional_part,right],400)["error"]["code"] == "plan_input_invalid"
    assert only_detail(unallocated) == split_detail
    for bad in ([left],[left,left],[left,dict(right,ordinal=-1)],[dict(left,account_id="9999999"),right],
                [dict(left,currency="USD"),right],[dict(left,amount="30.05"),dict(right,amount="-130.05")],
                [dict(left,amount="-30.0500000000000000001"),right],[dict(left,amount="-30"),right],
                [dict(left,amount=123),right],[dict(left,source_account_ref="foreign"),right],
                [dict(left,unknown=1),right],[dict(left,label="foreign"),right]):
        assert allocate(unallocated,bad,400)["error"]["code"] == "plan_input_invalid"
    incomplete = allocate(unallocated,[dict(left,amount=None),right])
    assert only_detail(incomplete)["item"]["issue_codes"] == ["allocation_amount_missing"]
    assert split_detail["editable_fields"] == ["components"]
    assert [p["ordinal"] for p in split_detail["components"]] == [0,1]
    deferred = allocate(incomplete,[left,right],action="defer")
    assert only_detail(deferred)["item"]["issue_codes"] == ["posting_incomplete"]
    complete = allocate(deferred,list(reversed(only_detail(deferred)["components"])))
    assert complete["posted_count"] == 1 and summary(complete)["confirmed"]["count"] == 1
    assert only_detail(complete)["item"]["issue_codes"] == []
    reset_split = import_call("plans",dict(split_base,previous_plan_id=complete["plan_id"],
        expected_session_revision=complete["session_revision"],row_choices=[]))
    assert only_detail(reset_split)["components"] == split_detail["components"]
    split_sources = import_call("context",dict(session_id=split_session))["source_accounts"]
    reverse = [target(split_sources[0],foreign_card),target(split_sources[1],account)]
    blocked = allocate(reset_split,[dict(left,account_id=foreign_card),right],422)["error"]
    assert blocked["code"] == "import_account_currency_required"
    assert blocked["details"]["missing_currencies"] == [dict(account_id=int(foreign_card),name="外币卡",currencies=["CNY"])]
    assert only_detail(reset_split)["components"] == split_detail["components"]
    complete = allocate(reset_split,[left,right],account_selections=reverse)
    complete = import_call("plans",dict(split_base,previous_plan_id=complete["plan_id"],
        expected_session_revision=complete["session_revision"]))
    set_currencies(credit,["USD"])
    assert submit(complete,"save-split",status=409)["commit_state"] == "not_committed"
    set_currencies(credit,["CNY","USD"])
    mappings = "SELECT source_account_key,account_id,revision FROM statement_account_mappings ORDER BY 1"
    prior_maps = sql(mappings)
    # 使用与已保存映射相反的来源选择，手工分摊不能改变来源映射。
    complete = import_call("plans",dict(split_base,previous_plan_id=complete["plan_id"],
        expected_session_revision=complete["session_revision"],account_selections=reverse))
    recovered = import_call("context",dict(session_id=split_session))
    assert recovered["row_choices"][0]["patch"]["components"] == [left,right]
    source = recovered["source_accounts"][0]
    assert source["selected_account_id"] == foreign_card and source["suggested_account_id"] != foreign_card
    assert source["selected_account_revision"] == int(sql(f"SELECT revision FROM accounts WHERE id={int(foreign_card)}"))
    sql(f"UPDATE accounts SET active=false WHERE id={int(foreign_card)}")
    split_receipt = submit(complete,"save-split")
    assert split_receipt["posted_count"] == 1 and prior_maps == sql(mappings)
    split_id = results(split_receipt)["items"][0]["transaction_id"]
    written = record(split_id)
    assert written["fields"]["source_payload"] == split_detail["source_payload"]
    assert [(c["account_id"],c["amount"]) for c in written["fields"]["components"]] == [(credit,"-30.05"),(account,"-69.95")]
    repayment_bill = bill.read_text().replace("购物,商户,组合,支出", "信用借还,商户,组合,不计收支").replace("mixed01","manual-repay")
    split_session = import_call("batches", {})["batch_id"]
    import_call("batches/"+split_session+"/files?filename=repay.csv",repayment_bill.encode())
    split_base = dict(session_id=split_session,expected_session_revision=2,account_selections=[])
    repayment_plan = import_call("plans",split_base)
    split_ref = only_detail(repayment_plan)["item"]["row_ref"]
    zero = [dict(left,amount="0"), dict(right,amount="-100")]
    assert allocate(repayment_plan,zero,400)["error"]["code"] == "plan_input_invalid"
    assert allocate(repayment_plan,[left,right])["posted_count"] == 1
    bulk_session = import_call("batches", {})["batch_id"]
    purchases = (bulk_labels+"\n"+"".join(purchase.replace("online-2",f"multi-{i}")+"\n" for i in range(501))).encode()
    import_call("batches/"+bulk_session+"/files?filename=purchases.csv",purchases)
    source, = import_call("context",dict(session_id=bulk_session))["source_accounts"]
    bulk_plan = import_call("plans",dict(session_id=bulk_session,expected_session_revision=2,
        account_selections=[target(source,account)]))
    bulk_receipt = submit(bulk_plan,"bulk-posted")
    assert bulk_receipt["posted_count"] == 501
    seen, after, durations = set(), "0", []
    for expected in (200,200,101):
        start = time.monotonic()
        chunk = results(bulk_receipt,after,limit=200)
        durations.append(time.monotonic()-start)
        ids = {row["transaction_id"] for row in chunk["items"]}
        assert len(ids) == expected and ids == {ref["transaction_id"] for ref in chunk["projection_refs"]}
        seen.update(ids)
        after = chunk["next_after"]
    assert len(seen) == 501 and after is None
    print("pg" if pg else "sqlite","import results, 501 posted, max ms",round(max(durations)*1000,2))
    deleted = int(r2["items"][0]["transaction_id"])
    sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id={deleted}")
    prior = results(first,r1["next_after"])
    assert prior["items"] == r2["items"] and prior["projection_refs"] == []
    draft_id = int(r1["items"][0]["transaction_id"])
    sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id={draft_id}")
    assert pending_batch(receipt)["total_count"] == 0
    def check_statement_changes():
        payload = bill.read_text().replace("mixed01","amend-source").replace("余额&花呗","余额")
        def start(text, selected=account):
            session = import_call("batches", {})["batch_id"]
            upload = add_file("amend",session=session,payload=text.encode())
            source, = upload["source_accounts"]
            return import_call("plans",dict(session_id=session,expected_session_revision=upload["session_revision"],
                account_selections=[target(source,selected)]))
        def later(preview, selected=account):
            choice = dict(row_ref=only_detail(preview)["item"]["row_ref"],action="defer",patch={})
            source, = import_call("context",dict(session_id=preview["session_id"]))["source_accounts"]
            return import_call("plans",dict(session_id=preview["session_id"],expected_session_revision=preview["session_revision"],
                previous_plan_id=preview["plan_id"],account_selections=[target(source,selected)],row_choices=[choice]))
        tid = results(submit(start(payload),"amend-first"))["items"][0]["transaction_id"]
        sql(f"""UPDATE cash_entries SET manual_fields='["note"]',note='手填' WHERE root_transaction_id={tid}""")
        incoming = payload.replace("商户,组合","咖啡店,咖啡两杯")
        preview = start(incoming)
        proposed = only_detail(preview)
        assert proposed["entry"]["note"] == "手填" and proposed["entry"]["counterparty"] == "咖啡店"
        assert {c["field"] for c in proposed["changes"]} == {"counterparty","source_payload"}
        assert summary(preview)["all"]["months"][0]["currencies"] == []
        deferred = later(preview)
        assert only_detail(deferred)["planned_action"] == "defer_update"
        submit(preview,"amend-old",status=409)
        saved = submit(deferred,"amend-later")
        assert saved["deferred_count"] == 1 and saved["posted_count"] == saved["updated_count"] == 0
        assert results(saved)["items"][0]["transaction_id"] == tid
        pending = pending_batch(saved["receipt_id"])
        assert pending["pending_item_count"] == 1 and pending["pending_relation_count"] == 0
        assert sql(f"SELECT counterparty FROM cash_transactions WHERE id={tid}") == "商户"
        again = submit(later(start(incoming)),"amend-again")
        assert sql(f"SELECT count(*) FROM cash_transaction_issues WHERE transaction_id={tid}") == "1"
        assert again["posted_count"] == 0
        apply = start(incoming)
        updated = submit(apply,"amend-apply")
        assert updated["updated_count"] == 1 and updated["posted_count"] == updated["deferred_count"] == 0
        assert submit(apply,"amend-apply") == updated
        assert results(updated)["items"][0]["transaction_id"] == tid
        assert sql(f"SELECT counterparty FROM cash_transactions WHERE id={tid}") == "咖啡店"
        assert sql(f"SELECT note FROM cash_entries WHERE root_transaction_id={tid}") == "手填"
        assert sql(f"SELECT count(*) FROM cash_transaction_issues WHERE transaction_id={tid}") == "0"
        assert summary(start(incoming))["duplicate_count"] == 1

        # 到账卡只有尾号，付款侧始终是零钱。空单元格和缺失单元格是两次不同的决定。
        def withdrawal(method, item="提现", identity="WX-out", column="支付方式"):
            header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),当前状态,交易单号"
            row = f"2027-05-11 11:01:00,零钱提现,本人,{item},支出,142,提现已到账,{identity}"
            if column:
                header += "," + column
            if method is not None:
                row += "," + method
            return header+"\n"+row+"\n"

        def check_pair(target_id, value, attrs):
            current = record(target_id)
            member = json.loads(sql(f"SELECT CAST(standalone_values AS TEXT) FROM cash_entry_members WHERE transaction_id={target_id}"))
            for level in (current["fields"], current["entry"]["fields"], member):
                assert (level["counterparty_account"],level["counterparty_account_attrs"]) == (value,attrs)
            assert current["fields"]["record_type"] == "withdrawal_out"
            return current

        def review(target_id, decision):
            current = record(target_id)
            issue, = current["issues"]
            return mutation("plans",dict(intent="resolve_issue",transaction_id=target_id,expected_revision=current["row_revision"],
                patch={},issue_resolutions=[dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],
                                                resolution=decision)]))

        def resolve(target_id, decision, key):
            plan = review(target_id, decision)
            commit = dict(expected_plan_revision=plan["plan_revision"])
            result = mutation("plans/"+plan["plan_id"]+"/commit",commit,key)
            assert result == mutation("plans/"+plan["plan_id"]+"/commit",commit,key)
            return result

        original_card = withdrawal("工商银行(0123)")
        first = submit(start(original_card),"wallet-card")
        target_id = results(first)["items"][0]["transaction_id"]
        check_pair(target_id,"0123",["tail"])
        card_update = withdrawal("建行储蓄卡(9876)")
        changed = start(card_update)
        change = only_detail(changed)
        assert change["entry"]["counterparty_account"] == "9876"
        assert dict(field="counterparty_account",source_field=None,before="0123",after="9876") in change["changes"]
        assert {d["source_field"] for d in change["changes"]} == {None, "支付方式"}
        only_tail = only_detail(start(withdrawal("工商银行(9781)")))
        assert only_tail["changes"] == [dict(field="counterparty_account",source_field=None,before="0123",after="9781")]
        postponed = later(changed)
        assert only_detail(postponed)["entry"]["counterparty_account"] == "0123"
        submit(postponed,"wallet-later")
        issue_before, = record(target_id)["issues"]
        # 模拟旧版本暂缓的同一原文。再次暂缓应补齐问题里的来源字段，使旧计划失效。
        old_fields = json.dumps({k:v for k,v in issue_before["pending_fields"].items() if not k.startswith("counterparty_account")})
        sql(f"UPDATE cash_transaction_issues SET pending_fields='{old_fields}' WHERE transaction_id={target_id}")
        submit(later(start(card_update)),"wallet-later-again")
        refreshed, = record(target_id)["issues"]
        assert refreshed["issue_id"] == issue_before["issue_id"]
        assert refreshed["revision"] == issue_before["revision"] + 1
        submit(later(start(card_update)),"wallet-later-identical")
        waiting = check_pair(target_id,"0123",["tail"])
        pending, = waiting["issues"]
        assert pending["revision"] == refreshed["revision"]
        assert pending["pending_fields"]["counterparty_account"] == "9876"
        assert pending["pending_fields"]["counterparty_account_attrs"] == ["tail"]
        resolve(target_id,"apply_source","wallet-use-card")
        assert not check_pair(target_id,"9876",["tail"])["issues"]
        assert summary(start(card_update))["duplicate_count"] == 1

        for missing_column in (None, "支付方式"):
            assert summary(start(withdrawal(None,column=missing_column)))["duplicate_count"] == 1
        missing = withdrawal(None,item="补充说明",column=None)
        change = start(missing)
        assert only_detail(change)["entry"]["counterparty_account"] == "9876"
        submit(change,"wallet-missing-method")
        saved = check_pair(target_id,"9876",["tail"])
        assert saved["entry"]["fields"]["note"] == "补充说明"
        assert "支付方式" not in saved["fields"]["source_payload"]
        empty = withdrawal("",item="补充说明")
        clear = start(empty)
        assert only_detail(clear)["entry"]["counterparty_account_attrs"] == []
        assert only_detail(clear)["changes"] == [dict(field="counterparty_account",source_field=None,before="9876",after="")]
        assert submit(clear,"wallet-empty")["updated_count"] == 1
        check_pair(target_id,"",[])
        submit(start(original_card),"wallet-return")
        submit(later(start(empty)),"wallet-keep")
        resolve(target_id,"keep_existing","keep-wallet-card")
        assert not check_pair(target_id,"0123",["tail"])["issues"]
        invalid = withdrawal("工商银行(12 34)")
        submit(start(invalid),"wallet-no-proof")
        check_pair(target_id,"",[])
        assert summary(start(withdrawal("",column="未识别列")))["updated_count"] == 0

        # 只手填属性时，新的数字也不能自动替换。延后期间的人工选择按采用时的状态保护。
        pending_id = results(submit(start(withdrawal("工行(0012)", identity="attrs")),"attrs-first"))["items"][0]["transaction_id"]
        submit(later(start(withdrawal("建行(2211)",identity="attrs"))),"attrs-defer")
        initial = record(pending_id)
        entry = initial["entry"]
        edited = mutation("plans",dict(intent="edit_entry",transaction_id=pending_id,expected_revision=initial["row_revision"],
            entry_id=entry["entry_id"],expected_entry_revision=entry["revision"],patch=dict(counterparty_account_attrs=["full"])))
        mutation("plans/"+edited["plan_id"]+"/commit",dict(expected_plan_revision=edited["plan_revision"]),"only-attrs")
        resolve(pending_id,"apply_source","attrs-apply")
        for expected in ("建行(2211)","工行(8901)"):
            if expected != "建行(2211)":
                direct = start(withdrawal(expected,identity="attrs"))
                assert [c["field"] for c in only_detail(direct)["changes"]] == ["source_payload"]
                submit(direct,"protected-attrs")
            result = record(pending_id)
            assert result["fields"]["source_payload"]["支付方式"] == expected
            member = json.loads(sql(f"SELECT CAST(standalone_values AS TEXT) FROM cash_entry_members WHERE transaction_id={pending_id}"))
            assert result["entry"]["manual_fields"] == ["counterparty_account_attrs"]
            for level in (result["entry"]["fields"], member):
                assert (level["counterparty_account"],level["counterparty_account_attrs"])==("0012",["full"])

        # 详情只核对现有转账建议。仍指向同一账户时，旧建议在新修订上仍可核实。
        bank = str(cli("account","create","--name","提现核对账户")["id"])
        def register(tail):
            sql(f"""INSERT INTO account_aliases(workspace_id,account_id,alias_type,alias_value,created_at,updated_at)
                VALUES('{workspace}',{bank},'card_tail','{tail}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        register("7415")
        register("7416")
        def evidence(tail):
            return start(withdrawal(f"工行({tail})",identity="deferred-transfer").replace("支出,142","支出,178.26"))
        txid = results(submit(evidence("7415"),"transfer-1"))["items"][0]["transaction_id"]
        file = Path(temp) / "deferred-transfer.csv"
        file.write_text("卡号：1234567812345678\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n"
                        "1,转账,人民币,钞,2027-05-17,178.26,888,网银,本人\n")
        cli("import","run",str(file),"--account-id",bank)
        rel = f"FROM transaction_relations WHERE workspace_id='{workspace}' AND primary_transaction_id={txid} AND kind='transfer_pair' AND active AND state='draft'"
        relation = sql(f"SELECT id {rel}")
        peer = sql(f"SELECT secondary_transaction_id {rel}")
        def current_proof():
            return sql(f"""SELECT count(*) FROM cash_relation_candidates c JOIN cash_transactions t ON
                t.workspace_id=c.workspace_id AND t.id=c.candidate_transaction_id AND t.row_revision=c.expected_row_revision
                WHERE c.workspace_id='{workspace}' AND c.relation_id={relation} AND c.validity='valid'""")
        assert current_proof() == "2"
        submit(later(evidence("7416")),"transfer-2")
        assert review(txid,"apply_source")["additional_effects"] == []
        resolve(txid,"apply_source","transfer-adopt")
        assert sql(f"SELECT id {rel}") == relation and current_proof() == "2"
        submit(later(evidence("7417")),"transfer-3")
        assert review(txid,"keep_existing")["additional_effects"] == []
        outdated = review(txid,"apply_source")
        assert current_proof() == "2" and sql(f"SELECT id {rel}") == relation
        effect, = outdated["additional_effects"]
        assert effect["kind"] == "relation_changed" and effect["reference"] == relation
        detail = mutation("plans/"+outdated["plan_id"]+"/items/"+txid)
        removed, = detail["relation_effects"]
        assert removed["relation_id"] == relation and removed["effect"] == "removed"
        assert {x["transaction_id"] for x in removed["member_refs"]} == {txid,peer}
        assert not any(x["code"]=="relation_pending" for x in detail["issues"])
        sql(f"""UPDATE cash_relation_candidates SET evidence='{{"test_changed":true}}' WHERE relation_id={relation} AND candidate_transaction_id={peer}""")
        commit = dict(expected_plan_revision=outdated["plan_revision"])
        mutation("plans/"+outdated["plan_id"]+"/commit",commit,"transfer-different-proof",409)
        outdated = review(txid,"apply_source")
        sql(f"UPDATE cash_transactions SET row_revision=row_revision+1 WHERE id={peer}")
        mutation("plans/"+outdated["plan_id"]+"/commit",dict(expected_plan_revision=outdated["plan_revision"]),"transfer-stale",409)
        check_pair(txid,"7416",["tail"])
        sql(f"UPDATE cash_relation_candidates SET expected_row_revision=expected_row_revision+1 WHERE relation_id={relation} AND candidate_transaction_id={peer}")
        receipt = resolve(txid,"apply_source","transfer-remove")
        assert receipt["pending_item_count"] == receipt["needs_attention_count"] == 0
        assert sql(f"SELECT count(*) {rel}") == current_proof() == "0"
        check_pair(txid,"7417",["tail"])
        assert sql(f"SELECT outcome FROM cash_mutation_results WHERE receipt_id='{receipt['receipt_id']}' AND relation_id='{relation}'")=="removed"

        # 采用转入侧的账单更正时，也必须使用转出侧实际生效的账号。
        second_wallet = withdrawal("工行(7415)",identity="transfer-peer").replace("支出,142","支出,179.25")
        outbound = results(submit(start(second_wallet),"peer-wallet"))["items"][0]["transaction_id"]
        peer_bill = ("卡号：1234567812345678\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名,交易流水号\n"
                     "1,转账,人民币,钞,2027-05-17,179.25,990,网银,2211/本人,peer-bank\n")
        inbound = results(submit(start(peer_bill,bank),"peer-bank"))["items"][0]["transaction_id"]
        submit(later(start(peer_bill.replace("2211/","8822/"),bank),bank),"peer-later")
        prepared = review(inbound, "apply_source")
        assert not prepared["additional_effects"]
        out = record(outbound)
        edit = mutation("plans",dict(intent="edit_entry",transaction_id=outbound,expected_revision=out["row_revision"],
            entry_id=out["entry"]["entry_id"],expected_entry_revision=out["entry"]["revision"],
            patch=dict(counterparty_account="",counterparty_account_attrs=[])))
        mutation("plans/"+edit["plan_id"]+"/commit",dict(expected_plan_revision=edit["plan_revision"]),"clear-peer-card")
        mutation("plans/"+prepared["plan_id"]+"/commit",dict(expected_plan_revision=prepared["plan_revision"]),"prior-peer",409)
        changed, = review(inbound,"apply_source")["additional_effects"]
        assert changed["kind"] == "relation_changed"
        assert resolve(inbound,"apply_source","peer-apply")["summary"]["relations_removed"] == 1
        assert record(outbound)["entry"]["fields"]["counterparty_account"] == ""
        assert record(inbound)["entry"]["fields"]["counterparty_account"] == "8822"
    check_statement_changes()
    def check_alipay_components():
        data = """交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号
2026-03-04 11:01:00,购物,付款金额不完整,支出,20,余额(2元)&未知钱包(18元),交易成功,pay-1
2026-03-04 11:02:00,购物,两项支付,支出,20,花呗¥12&余额【8元】,交易成功,pay-2
2026-03-04 11:03:00,购物,金额矛盾,支出,20,余额宝¥3,交易成功,pay-3
2026-03-04 11:04:00,购物,错误千分位,支出,20,"花呗¥1,2&余额¥8",交易成功,pay-4
2026-03-04 11:05:00,购物,无效金额,支出,20,"余额宝¥2,0",交易成功,pay-5
2026-03-04 11:06:00,购物,分摊不等,支出,20,花呗¥4&余额¥8,交易成功,pay-6
"""
        session = import_call("batches", {})["batch_id"]
        import_call("batches/"+session+"/files?filename=payments.csv",data.encode())
        ctx = import_call("context",dict(session_id=session))
        balance, huabei = ctx["source_accounts"]
        assert [s["display_name"] for s in (balance,huabei)] == ["支付宝余额","花呗"]
        req = dict(session_id=session,expected_session_revision=ctx["session_revision"],
            account_selections=[target(balance,account),target(huabei,credit)])
        plan = import_call("plans",req)
        totals = summary(plan)
        assert (totals["posted_count"], totals["draft_count"], totals["skipped_count"]) == (1,3,2)
        assert totals["all"]["months"] == [month("2026-03","0","-20")]
        excluded = online_page(plan,"processing",limit=10)["items"]
        assert {i["code"]:i["row_number"] for i in excluded} == {"payment_amount_invalid":6, "payment_amount_mismatch":4}
        mismatch, broken, paid, unknown = online_page(plan,limit=10)["items"]
        assert mismatch["issue_codes"] == ["allocation_amount_mismatch"]
        assert broken["issue_codes"] == ["allocation_amount_missing"]
        assert paid["anticipated_state"] == "posted" and not paid["issue_codes"]
        assert unknown["issue_codes"] == ["account_missing"]
        assert [p["amount"] for p in detail(plan,paid)["components"]] == ["-12","-8"]
        assert [p["amount"] for p in detail(plan,broken)["components"]] == [None,"-8"]
        first, last = detail(plan,unknown)["components"]
        assert first["account_id"] == account and first["amount"] == "-2"
        assert last["account_id"] is None and last["source_account_ref"] is None and last["amount"] == "-18"
        changed = dict(row_ref=unknown["row_ref"],action="apply",
            patch=dict(components=[first,dict(last,source_account_ref=first["source_account_ref"])]))
        import_call("plans",dict(req,previous_plan_id=plan["plan_id"],
            expected_session_revision=plan["session_revision"],row_choices=[changed]),400)
        saved = submit(plan,"kept-payments")
        assert saved["draft_count"] == 3 and saved["posted_count"] == 1 and saved["skipped_count"] == 2
        assert submit(plan,"kept-payments") == saved
        tid = sql("""SELECT t.id FROM cash_transaction_components c JOIN cash_transactions t
            ON c.cash_transaction_id=t.id WHERE t.state='draft' AND c.account_id IS NULL
            AND CAST(c.amount AS NUMERIC)=-18 AND c.source_key=''""")
        before = record(tid)
        known, missing = before["fields"]["components"]
        assert known["account_id"] == account and missing["account_id"] is None
        assert [known["amount"], missing["amount"]] == ["-2","-18"]
        complete = [known,dict(missing,account_id=credit)]
        change = dict(intent="finalize_draft",transaction_id=tid,expected_revision=before["row_revision"],
                      patch=dict(components=complete),member_patches=[],relation_choices=[])
        final = mutation("plans",change)
        path = "plans/"+final["plan_id"]+"/commit"
        body = dict(expected_plan_revision=final["plan_revision"])
        receipt = mutation(path,body,"complete-payment")
        assert receipt["summary"] == {"finalized_draft":1} and mutation(path,body,"complete-payment") == receipt
        after = record(tid)
        assert after["state"] == "posted" and after["fields"]["components"] == complete
        assert after["fields"]["source_payload"] == before["fields"]["source_payload"]
        assert not after["issues"]
        print("支付宝付款项保留、异常行隔离、草稿补账户及入账重放通过")
    check_alipay_components()
    def check_draft_reasons():
        data = """交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号
2026-03-05 11:01:00,其他,未分类的付款,不计收支,20,余额(3元)&未知钱包(16元),交易成功,draft-fields
"""
        session = import_call("batches", {})["batch_id"]
        import_call("batches/"+session+"/files?filename=fields.csv",data.encode())
        ctx = import_call("context",dict(session_id=session))
        balance, = ctx["source_accounts"]
        plan = import_call("plans",dict(session_id=session,expected_session_revision=ctx["session_revision"],
            account_selections=[target(balance,account)]))
        initial = only_detail(plan)
        expected = {"incomplete_record":"record_type","account_missing":"account_id","allocation_amount_mismatch":"components"}
        assert set(initial["item"]["issue_codes"]) == set(expected), initial["item"]["issue_codes"]
        def replan(base, choices):
            return import_call("plans",dict(session_id=session,previous_plan_id=base["plan_id"],
                expected_session_revision=base["session_revision"],account_selections=[target(balance,account)],
                row_choices=choices))
        first, last = initial["components"]
        choice = dict(row_ref=initial["item"]["row_ref"], action="apply",
            patch=dict(components=[first,dict(last,amount="17")]))
        corrected = replan(plan,[choice])
        assert set(only_detail(corrected)["item"]["issue_codes"]) == {"incomplete_record","account_missing"}
        plan = replan(corrected,[])
        assert set(only_detail(plan)["item"]["issue_codes"]) == set(expected)
        tid = results(submit(plan,"draft-reasons"))["items"][0]["transaction_id"]
        before = record(tid)
        assert {issue["code"]:issue["field_path"] for issue in before["issues"]} == expected, before["issues"]
        first, last = before["fields"]["components"]
        change = dict(intent="finalize_draft",transaction_id=tid,expected_revision=before["row_revision"],
            patch=dict(components=[first,dict(last,account_id=credit,amount="17")],
                record_type="other",record_subtype="not_applicable"),member_patches=[],relation_choices=[])
        final = mutation("plans", change)
        body = dict(expected_plan_revision=final["plan_revision"])
        receipt = mutation("plans/"+final["plan_id"]+"/commit",body,"finish-draft-reasons")
        assert receipt["summary"] == {"finalized_draft":1}
        after = record(tid)
        assert after["state"] == "posted" and not after["issues"]
        print("类型、账户、分摊合计同时提示及补齐通过")
    check_draft_reasons()
    def check_pending_pair():
        header = """微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
"""
        purchase = "2025-02-12 08:00:00,商户消费,图书馆,图书,支出,¥18.00,零钱,已支付,paired01,P01,书\n"
        refund = "2025-02-14 09:00:00,退款,图书馆,退款,收入,18.00,零钱,已退款,paired02,P02,\n"
        session = import_call("batches", {})["batch_id"]
        for revision, text in enumerate([purchase, refund], 1):
            view = add_file(f"pair-{revision}", revision, session=session, payload=(header+text).encode())
        preview = import_call("plans",dict(session_id=session,expected_session_revision=view["session_revision"],
            account_selections=[target(s,account) for s in view["source_accounts"]]))
        assert (preview["posted_count"],preview["draft_count"]) == (2,0)
        totals = summary(preview)
        assert totals["all"] == totals["pending"] and totals["confirmed"]["count"] == 0
        assert totals["all"]["months"] == [month("2025-02","18","-18")]
        assert (totals["posted_count"],totals["draft_count"]) == (2,0)
        rows = online_page(preview,limit=2,confirmation_status="pending")["items"]
        assert len(rows) == 2
        for current in rows:
            assert current["statistics_eligible"] and current["anticipated_state"] == "posted"
            assert current["issue_codes"] == ["relation_pending"] and "relation" not in current
            item = detail(preview,current)
            assert item["planned_action"] == "create_posted"
            peer = item["relations"][0]["peer"]
            assert item["relations"][0]["kind"] == "refund_offset" and item["relations"][0]["action"] == "defer"
            other = next(row for row in rows if row != current)
            assert peer["row_ref"] == other["row_ref"] and peer["occurred_at"] == other["occurred_at"]
            assert peer["account_id"] == account and Decimal(peer["amount"]) == -Decimal(current["amount"])
        saved = submit(preview,"pending-refund")
        assert saved["posted_count"] == 2 and saved["draft_count"] == 0
        assert results(saved,kind="relation")["items"][0]["outcome"] == "draft"
        related = pending_batch(saved["receipt_id"], limit=1)
        assert related["total_count"] == related["pending_relation_count"] == 2
        assert len(related["items"]) == 1
        assert sql("SELECT count(*) FROM cash_transaction_issues WHERE code='relation_pending'") == "0"

        partials = """2025-02-20 08:00:00,商户消费,书店,图书,支出,100,零钱,已支付,split-payment,split-order,
2025-02-21 08:00:00,退款,书店,退款,收入,30,零钱,退款成功,split-one,split-order,
2025-02-22 08:00:00,退款,书店,退款,收入,20,零钱,退款成功,split-two,split-order,
"""
        session = import_call("batches", {})["batch_id"]
        view = add_file("partial-refunds", 1, session=session, payload=(header+partials).encode())
        plan = import_call("plans",dict(session_id=session,expected_session_revision=view["session_revision"],
            account_selections=[target(s,account) for s in view["source_accounts"]]))
        rows = online_page(plan,limit=3,confirmation_status="pending")["items"]
        assert len(rows) == 3 and all(r["statistics_eligible"] and r["net_amount"] is None for r in rows)
        payment, = [row for row in rows if Decimal(row["amount"]) < 0]
        links = detail(plan,payment)["relations"]
        assert len(links) == 2 and all(link["action"] == "defer" and link["is_primary"] for link in links)
        for row in rows:
            if row != payment:
                edge, = detail(plan,row)["relations"]
                assert edge["peer"]["row_ref"] == payment["row_ref"]
                assert [link["suggestion_id"] for link in links if link["peer"]["row_ref"] == row["row_ref"]] == [edge["suggestion_id"]]
        saved = submit(plan,"partial-refunds")
        assert saved == submit(plan,"partial-refunds") and saved["posted_count"] == 3
        assert pending_batch(saved["receipt_id"])["pending_relation_count"] == 3
        assert [item["outcome"] for item in results(saved,kind="relation",limit=5)["items"]] == ["draft","draft"]

        # 已确认关系必须同时改变预览、提交收据及账本，不改变两行来源金额。
        def verify_offset(label, text):
            session = import_call("batches", {})["batch_id"]
            view = add_file(label, 1, session=session, payload=(header + text).encode())
            plan = import_call("plans", dict(session_id=session, expected_session_revision=view["session_revision"],
                account_selections=[target(s, account) for s in view["source_accounts"]]))
            totals = summary(plan)
            assert totals["all"] == totals["confirmed"] and totals["pending"]["count"] == 0, totals
            assert totals["confirmed"]["count"] == 1 and len(totals["all"]["months"]) == 1, totals
            assert totals["folded_count"] == 1 and totals["posted_count"] == 2
            assert totals["all"]["months"][0]["month"] == "2026-01"
            assert all(not month["currencies"] for month in totals["all"]["months"]), totals
            page = online_page(plan, limit=1, confirmation_status="confirmed")
            assert page["total_count"] == 1 and page["next_cursor"] is None
            item, = page["items"]
            assert not item["statistics_eligible"] and not item["issue_codes"]
            assert item["net_amount"] == "0" and Decimal(item["amount"]) < 0
            relation = detail(plan, item)["relations"][0]
            assert relation["action"] == "accept" and relation["kind"] == "refund_offset"
            assert Decimal(item["amount"]) == -Decimal(relation["peer"]["amount"])
            receipt = submit(plan, label)
            assert receipt == submit(plan, label)
            assert results(receipt, kind="relation")["items"][0]["outcome"] == "confirmed"
            assert pending_batch(receipt["receipt_id"])["pending_relation_count"] == 0
            rows = results(receipt, limit=2)
            assert len(rows["items"]) == 2 and len({r["projection_id"] for r in rows["projection_refs"]}) == 1

        verify_offset("auto-order",
            "2026-01-31 19:00:00,商户消费,咖啡店,咖啡,支出,26,零钱,已支付,auto-a,order-a,\n"
            "2026-02-01 13:00:00,退款,咖啡店,退货,收入,26,零钱,已退款,auto-b,order-a,\n")
        verify_offset("auto-return",
            "2026-01-31 19:00:00,微信红包,朋友,红包,支出,71,零钱,已退回,auto-c,auto-d,\n"
            "2026-02-01 13:00:00,红包退回,朋友,红包,收入,71,零钱,已退回,auto-d,auto-c,\n")

        def mirror_plan(day, merchant, confirmed):
            session = import_call("batches", {})["batch_id"]
            wx = header + f"2026-04-{day} 09:00:00,商户消费,青茶,饮品,支出,28,建设银行储蓄卡(5678),已支付,mirror-{day},store-{day},\n"
            bank = ("卡号：6222020012345678\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n"
                    f"1,消费,人民币,钞,2026-04-{day},-28,100,消费,{merchant}\n")
            add_file("platform", 1, session=session, payload=wx.encode())
            view = add_file("bank", 2, session=session, payload=bank.encode())
            plan = import_call("plans", dict(session_id=session, expected_session_revision=view["session_revision"],
                account_selections=[target(s, account) for s in view["source_accounts"]]))
            totals = summary(plan)
            assert totals["posted_count"] == 2 and totals["folded_count"] == int(confirmed), totals
            page = online_page(plan, limit=2)
            assert page["total_count"] == (1 if confirmed else 2)
            assert totals["all"]["months"][0]["currencies"][0]["expense"] == ("-28" if confirmed else "-56")
            for item in page["items"]:
                link = detail(plan, item)["relations"][0]
                assert link["kind"] == "payment_mirror" and link["action"] == ("accept" if confirmed else "defer")
                assert item["statistics_eligible"] and (item["net_amount"] is None) != confirmed
                assert Decimal(item["amount"]) == Decimal(link["peer"]["amount"]) == -28
                if confirmed:
                    assert link["peer"]["folded_source"]["source_payload"] and Decimal(item["net_amount"]) == -28
            receipt = submit(plan, "mirror-" + day)
            assert receipt == submit(plan, "mirror-" + day)
            assert pending_batch(receipt["receipt_id"])["pending_relation_count"] == (0 if confirmed else 2)

        mirror_plan("10", "青茶", True)
        mirror_plan("11", "聚合支付", False)

        def payment_session(name, *files):
            session = import_call("batches", {})["batch_id"]
            for i, text in enumerate(files, 1):
                view = add_file(name + str(i), i, session=session, payload=text.encode())
            return import_call("plans", dict(session_id=session, expected_session_revision=view["session_revision"],
                account_selections=[target(s, account) for s in view["source_accounts"]]))

        credit_header = "入账日期,交易卡号,收支,入账币种,入账金额,账户余额,对方户名,摘要\n"
        # 同批更正原交易或退款的备注时，已抵扣的两笔仍可核对，执行前只读取已有修订。
        def saved_refund_update(day, change, *, concurrent=False):
            shop = "山茶" + day
            date = f"2027-06-{day}"
            payment = f"{date} 08:00:00,商户消费,{shop},茶叶,支出,46,工商银行信用卡(5678),已支付,late-pay-{day},late-{day},\n"
            refund = f"{date} 08:30:00,退款,{shop},退货,收入,46,工商银行信用卡(5678),退款成功,late-return-{day},late-{day},\n"
            first = payment_session("first-" + day, header + payment + refund)
            assert summary(first)["folded_count"] == 1
            submit(first, "initial-" + day)
            bank = credit_header + f"{date} 08:00:01,6222020012345678,借,人民币,46,70,财付通-{shop},消费\n"
            revised = payment.replace("茶叶","红茶") if change == "expense" else refund.replace("退货","退红茶")
            plan = payment_session("update-" + day, bank, header + revised)
            rows = online_page(plan, limit=2)["items"]
            assert len(rows) == 2 and sum(row["is_update"] for row in rows) == 1, rows
            for row in rows:
                item = detail(plan, row)
                if row["is_update"] and change == "refund":
                    assert not item["relations"]
                    continue
                link, = item["relations"]
                assert link["action"] == "defer" and link["kind"] == "payment_mirror"
                pair = link["merged_refund"]
                assert pair[change]["note"] == ("红茶" if change == "expense" else "退红茶")
                assert [Decimal(pair[k]["amount"]) for k in ("expense","refund")] == [-46,46]
            if concurrent:
                another = payment_session("concurrent-" + day, header + revised.replace("红茶","绿茶"))
                assert submit(another,"another-" + day)["updated_count"] == 1
                new_bank, = [row for row in rows if not row["is_update"]]
                assert detail(plan, new_bank, 409)["error"]["code"] == "plan_changed"
                return
            saved = submit(plan,"update-late-"+day)
            assert saved == submit(plan,"update-late-"+day)
            assert saved["updated_count"] == saved["posted_count"] == 1

        saved_refund_update("01", "expense")
        saved_refund_update("02", "refund")
        saved_refund_update("03", "refund", concurrent=True)
        saved_refund_update("04", "expense", concurrent=True)

        def pending_full_group(day, *, saved_bank=False, prior_expense=False):
            shop = "香草茶" + day
            date = f"2027-06-{day}"
            platform = (header + f"{date} 08:00:00,商户消费,{shop},茶,支出,66,工商银行信用卡(5678),已支付,group-pay-{day},group-{day},\n"
                f"{date} 08:05:00,退款,{shop},退货,收入,66,工商银行信用卡(5678),退款成功,group-r-{day},group-{day},\n")
            card = (credit_header + f"{date} 08:00:01,6222020012345678,借,人民币,66,80,财付通-{shop},消费\n"
                f"{date} 08:05:01,6222020012345678,贷,人民币,66,146,财付通-{shop},退货\n")
            if prior_expense:
                first = payment_session("prior-" + day, platform.rsplit("\n", 2)[0] + "\n")
                assert submit(first,"prior-" + day)["posted_count"] == 1
                platform = header + platform.rsplit("\n", 2)[1] + "\n"
            if saved_bank:
                path = Path(temp) / ("saved-card-" + day + ".csv")
                path.write_text(card)
                prepared = cli("import","prepare",str(path))
                source, = prepared["sources"]
                first = cli("import","preview","--preparation-id",prepared["preparation_id"],"--map",source["ref"]+"="+str(account))
                link, = first["items"][0]["relations"]
                approved = cli("import","preview","--batch-id",first["batch_id"],"--decide",link["suggestion_id"]+"=accept")
                cli("import","confirm",approved["batch_id"])
            plan = payment_session("group-" + day, *([platform] if saved_bank else [platform,card]))
            counts = summary(plan)
            assert counts["pending"]["count"] == counts["all"]["count"] == (1 if saved_bank else 3), counts
            rows = online_page(plan, limit=4, confirmation_status="pending")["items"]
            paid, = [row for row in rows if row["net_amount"] == "0"]
            details = [detail(plan, row) for row in rows]
            links = details[rows.index(paid)]["relations"]
            offset, = [link for link in links if link["action"] == "accept"]
            assert offset["kind"] == "refund_offset"
            assert bool(offset["peer"]["folded_source"]) != prior_expense
            for row, page in zip(rows, details):
                link, = [r for r in page["relations"] if r.get("review_together")]
                assert link["action"] == "defer" and link["kind"] == "payment_mirror"
                assert Decimal(row["amount"]) == Decimal(link["peer"]["amount"])
            mirror, = [link for link in links if link["action"] == "defer"]
            assert mirror["kind"] == "payment_mirror" and mirror["review_together"]
            if saved_bank:
                assert mirror["merged_refund"]["expense"] == mirror["peer"]
                assert Decimal(mirror["merged_refund"]["refund"]["amount"]) == 66
            else:
                partner, = [link for d in details for link in d["relations"]
                            if link["suggestion_id"] == mirror["suggestion_id"] and link != mirror]
                assert partner["review_together"] and partner["peer"]["row_ref"] == paid["row_ref"]
            receipt = submit(plan,"pending-group-"+day)
            assert receipt == submit(plan,"pending-group-"+day)
            assert pending_batch(receipt["receipt_id"])["pending_relation_count"] == len(rows)

        pending_full_group("05", saved_bank=True)
        pending_full_group("06")
        pending_full_group("07", prior_expense=True)

        # 同一消费按平台时间计入上月，银行退款待确认。各来源时间仍各自独立。
        platform_time = header + "2027-05-01 07:59:58,商户消费,山茶,茶叶,支出,99,工商银行信用卡(5678),已支付,boundary-pay,boundary-order,\n"
        card_times = (credit_header + "2027-05-01 08:00:01,6222020012345678,借,人民币,99,100,财付通-山茶,消费\n"
                      "2027-05-01 09:00:00,6222020012345678,贷,人民币,99,199,财付通-山茶,退货\n")
        boundary = payment_session("utc-month", platform_time, card_times)
        utc = summary(boundary, "UTC")
        assert utc["all"] == utc["pending"] and utc["folded_count"] == 1
        assert [m["month"] for m in utc["all"]["months"]] == ["2027-05","2027-04"]
        assert utc["all"]["months"][1]["currencies"][0]["expense"] == "-99"
        assert len(summary(boundary)["all"]["months"]) == 1
        credited, paid = online_page(boundary, limit=2)["items"]
        assert paid["occurred_at"] == "2027-04-30T23:59:58+00:00" and paid["net_amount"] == "-99"
        origin = detail(boundary, paid)
        assert origin["source_occurred_at"] == "2027-05-01T00:00:01+00:00"
        assert {r["kind"]: r["action"] for r in origin["relations"]} == {"payment_mirror":"accept","refund_offset":"defer"}
        assert detail(boundary, credited)["relations"][0]["peer"]["folded_source"] is None
        submit(boundary,"month-boundary")

        bank_file = Path(temp) / "paid-and-returned.csv"
        bank_file.write_text("卡号：6222020012345678\n序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n"
                             "1,消费,人民币,钞,2026-04-04,-83,100,消费,书社\n"
                             "2,退款,人民币,钞,2026-04-04,83,183,退款,书社\n")
        initial = cli("import","preview",str(bank_file),"--account-id",account)
        choice = initial["items"][0]["relations"][0]["suggestion_id"]
        accepted = cli("import","preview","--batch-id",initial["batch_id"],"--decide",choice+"=accept")
        cli("import","confirm",accepted["batch_id"])
        sql("""UPDATE cash_entries SET manual_fields='["note"]', note='银行备注'
               WHERE root_transaction_id IN (SELECT id FROM cash_transactions
               WHERE counterparty='书社' AND source_type='ccb_debit' AND amount='-83')""")
        session = import_call("batches", {})["batch_id"]
        platform = header + ("2026-04-04 10:00:00,商户消费,书社,书,支出,83,建设银行储蓄卡(5678),已支付,wx-p,order-83,\n"
                             "2026-04-04 11:00:00,退款,书社,退货,收入,83,建设银行储蓄卡(5678),退款成功,wx-r,order-83,\n")
        view = add_file("both",1,session=session,payload=platform.encode())
        body = dict(session_id=session, account_selections=[target(s,account) for s in view["source_accounts"]])
        together = import_call("plans",dict(body,expected_session_revision=view["session_revision"]))

        def edit_note(plan, note):
            item, = online_page(plan,limit=2)["items"]
            edit = detail(plan,item)["entry"]["edit_ref"]
            return import_call("plans",dict(body,entry_choices=[dict(edit_ref=edit,patch=dict(note=note))],
                previous_plan_id=plan["plan_id"],expected_session_revision=plan["session_revision"]))

        separate = edit_note(together, "平台备注")
        single, = online_page(separate,limit=2)["items"]
        link = detail(separate,single)["relations"][0]
        assert link["action"] == "accept" and link["merged_refund"] is None
        together = edit_note(separate, "银行备注")
        item, = online_page(together,limit=2)["items"]
        assert item["net_amount"] == "0"
        link = detail(together,item)["relations"][0]
        merged = link["merged_refund"]
        assert [merged[k]["note"] for k in ("expense","refund")] == ["消费","退款"], merged
        assert [Decimal(merged[k]["amount"]) for k in ("expense","refund")] == [-83,83]
        assert all(merged[k]["transaction_id"] and merged[k]["account_id"]==account for k in ("expense","refund"))
        saved = submit(together,"merge-channel-refunds")
        assert submit(together,"merge-channel-refunds")==saved
        effects = results(saved,kind="relation",limit=5)["items"]
        assert len(effects)==3 and all(e["outcome"]=="confirmed" for e in effects)
        assert record(merged["expense"]["transaction_id"])["entry"]["fields"]["note"] == "银行备注"

        def manual_conflict(label, existing):
            paid = f"2026-02-16 10:00:00,商户消费,{label},书,支出,32,零钱,已支付,{label}1,{label},\n"
            returned = f"2026-02-17 10:00:00,退款,{label},退货,收入,32,零钱,已退款,{label}2,{label},\n"

            def with_notes(name, text):
                session = import_call("batches", {})["batch_id"]
                view = add_file(name, 1, session=session, payload=(header + text).encode())
                body = dict(session_id=session, account_selections=[target(s, account) for s in view["source_accounts"]])
                plan = import_call("plans", dict(body, expected_session_revision=view["session_revision"]))
                item, = online_page(plan, limit=2)["items"]
                info = detail(plan, item)
                edits = [dict(edit_ref=info["entry"]["edit_ref"], patch=dict(note=item["amount"]))]
                if info["relations"]:
                    peer = info["relations"][0]["peer"]
                    if peer["row_ref"]:
                        source = peer["folded_source"]
                        assert source["source_payload"] and source["edit_ref"] != info["entry"]["edit_ref"]
                        edits.append(dict(edit_ref=source["edit_ref"], patch=dict(note=peer["amount"])))
                    else:
                        assert peer["folded_source"] is None
                if len(edits) == 2:
                    plan = import_call("plans", dict(body, entry_choices=edits[1:], previous_plan_id=plan["plan_id"],
                                                   expected_session_revision=plan["session_revision"]))
                    combined, = online_page(plan, limit=2)["items"]
                    peer = detail(plan, combined)["relations"][0]["peer"]
                    assert peer["note"] == peer["amount"] and peer["folded_source"]["source_note"] == "退货"
                return import_call("plans", dict(body, entry_choices=edits, previous_plan_id=plan["plan_id"],
                                                 expected_session_revision=plan["session_revision"]))

            if existing:
                submit(with_notes(label + "-first", paid), label + "-first")
            plan = with_notes(label, returned if existing else paid + returned)
            assert summary(plan)["pending"]["count"] == (1 if existing else 2), summary(plan)
            for item in online_page(plan, limit=2)["items"]:
                assert item["statistics_eligible"] and detail(plan, item)["relations"][0]["action"] == "defer"
            saved = submit(plan, label)
            assert results(saved, kind="relation")["items"][0]["outcome"] == "draft"

        manual_conflict("edit-both", False)
        manual_conflict("edit-existing", True)

        previous = purchase.replace("paired01","prev01").replace("图书馆","花店").replace("18.00","27.00")
        returned = refund.replace("paired02","prev02").replace("图书馆","花店").replace("18.00","27.00")
        path = Path(temp) / "existing-consumption.csv"
        path.write_text(header+previous,encoding="utf-8")
        assert cli("import","run",str(path),"--account-id",account)["confirm"]["inserted"] == 1
        session = import_call("batches", {})["batch_id"]
        unrelated = purchase.replace("paired01","unrelated").replace("18.00","39.00")
        view = add_file("pending-existing",1,session=session,payload=(header+returned+unrelated).encode())
        preview = import_call("plans",dict(session_id=session,expected_session_revision=view["session_revision"],
            account_selections=[target(s,account) for s in view["source_accounts"]]))
        current, = online_page(preview,limit=2,confirmation_status="pending")["items"]
        peer = detail(preview,current)["relations"][0]["peer"]
        assert peer["transaction_id"].isdigit() and peer["row_ref"] is None
        assert peer["counterparty"] == "花店" and peer["note"] == "图书" and peer["account_id"] == account
        detail(preview,current,status=403,scoped=False)
        other, = online_page(preview,limit=2,confirmation_status="confirmed")["items"]
        mixed = import_call("plans",dict(session_id=session,previous_plan_id=preview["plan_id"],
            expected_session_revision=preview["session_revision"],
            account_selections=[target(s,account) for s in view["source_accounts"]],
            row_choices=[dict(row_ref=other["row_ref"],action="defer",patch={})]))
        saved = submit(mixed,"refund-with-unrelated-draft")
        assert saved["posted_count"] == saved["draft_count"] == 1
        pending = pending_batch(saved["receipt_id"],limit=1)
        assert pending["pending_item_count"] == 2 and pending["pending_relation_count"] == 1
    check_pending_pair()

    def check_relation_decisions():
        def rejected(*args):
            result = subprocess.run(["target/debug/ft-cli","--server",base,"import",*args],
                text=True,capture_output=True,timeout=15)
            assert result.returncode, args[0]
        def decide(batch, suggestion, action):
            return cli("import","preview","--batch-id",batch,"--decide",f"{suggestion}={action}")
        header = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
        def pair(key, amount):
            return (f"2025-02-12 08:00:00,商户消费,书店,图书,支出,{amount},零钱,已支付,{key}01,P01,\n"
                    f"2025-02-14 09:00:00,退款,书店,退款,收入,{amount},零钱,已退款,{key}02,P02,\n")
        file = Path(temp) / "decisions.csv"
        file.write_text(header + pair("aa",33) + pair("bb",34) + pair("cc",35) + pair("dd",36),encoding="utf-8")
        def counts():
            return [sql("SELECT count(*) FROM " + table) for table in
                ("cash_transactions","transaction_relations","cash_entries","cash_mutation_receipts")]
        before, seq = counts(), sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'")
        first = preview_files([str(file)])
        batch = first["batch_id"]
        a,b,c,d = [i["relations"][0]["suggestion_id"] for i in first["items"][::2]]
        for bad in [[a,"accept"],dict(suggestion_id=a,action={"accept":None}),
                    dict(suggestion_id=a,action="accept",transaction_id="123")]:
            import_call(f"batches/{batch}/preview",dict(reselect=True,relation_choices=[bad]),400)
        assert first == cli("import","review",batch)
        accepted = cli("import","preview","--batch-id",batch,"--decide",a+"=accept","--decide",d+"=accept")
        assert accepted["batch_id"] != batch
        rejected("confirm",batch)
        batch = accepted["batch_id"]
        rejected("preview","--batch-id",batch,"--decide","unknown=accept")
        rejected("preview","--batch-id",batch,"--decide",a+"=accept","--decide",a+"=ignore")
        rejected("preview","--batch-id",batch,"--decide",b+"=accept","--account-id",account)
        ignored = decide(batch,b,"ignore")
        revised = decide(ignored["batch_id"],c,"accept")
        final = decide(revised["batch_id"],c,"defer")
        batch = final["batch_id"]
        assert final == cli("import","review",batch)
        actions = {a:"accept", b:"ignore", c:"defer", d:"accept"}
        for row in final["items"]:
            proposal = row["relations"][0]
            assert proposal["action"] == actions[proposal["suggestion_id"]]
            if proposal["action"] == "accept":
                assert proposal["projection"] == {"economic_type":"expense","amount":"0","currency":"CNY"}
            else:
                assert "projection" not in proposal
        assert counts() == before
        assert sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'") == seq
        command = ("confirm",batch,"--idempotency-key","explicit-pairs")
        sql("""CREATE FUNCTION reject_merge() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'relation merge'; END; $$;
               CREATE TRIGGER reject_merge BEFORE UPDATE ON transaction_relations
               FOR EACH ROW WHEN (NEW.state='confirmed') EXECUTE FUNCTION reject_merge();"""
            if pg else """CREATE TRIGGER reject_merge BEFORE UPDATE ON transaction_relations
               WHEN NEW.state='confirmed' BEGIN SELECT RAISE(ABORT,'relation merge'); END;""")
        try:
            rejected(*command)
        finally:
            sql("DROP TRIGGER reject_merge ON transaction_relations; DROP FUNCTION reject_merge();" if pg
                else "DROP TRIGGER reject_merge;")
        assert counts() == before
        assert sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'") == seq
        receipt = cli("import",*command)
        replay = cli("import",*command)
        assert receipt["inserted"] == 8 and replay == receipt
        states = results(receipt,kind="relation",limit=10)["items"]
        assert sorted(item["outcome"] for item in states) == ["confirmed","confirmed","draft","ignored"]
        for item in states:
            if item["outcome"] == "confirmed":
                assert sql(f"""SELECT count(DISTINCT entry_id) FROM cash_entry_members m JOIN transaction_relations r
                    ON m.workspace_id=r.workspace_id AND m.transaction_id IN (r.primary_transaction_id,r.secondary_transaction_id)
                    WHERE r.id={int(item["relation_id"])}""") == "1"
        assert pending_batch(receipt["receipt_id"])["total_count"] == 2
        assert int(sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'")) == int(seq)+1
        file.write_text(header + pair("cc",35).replace("图书","新书").replace("书店,退款","书店,退书"), encoding="utf-8")
        one, two = preview_files([str(file)]), preview_files([str(file)])
        old = one["items"][0]["relations"][0]["suggestion_id"]
        current = two["items"][0]["relations"][0]["suggestion_id"]
        assert current != old
        rejected("preview","--batch-id",two["batch_id"],"--decide",old+"=accept")
        assert two == cli("import","review",two["batch_id"])
        file.write_text(header +
            "2025-03-13 09:00:00,转账,本人,转账,支出,39.00,零钱,已支付,move01,X1,\n"
            "2025-03-14 09:00:00,转账,本人,转账,收入,39.00,零钱,已收款,move02,X2,\n", encoding="utf-8")
        transfer = preview_pair([str(file)],"transfer_pair")
        suggestion = transfer["items"][0]["relations"][0]["suggestion_id"]
        accepted = decide(transfer["batch_id"],suggestion,"accept")
        assert accepted["items"][0]["relations"][0]["projection"] == {
            "economic_type":"internal_transfer","amount":"0","currency":"CNY"}
        receipt = cli("import","confirm",accepted["batch_id"])
        assert results(receipt,kind="relation")["items"][0]["outcome"] == "confirmed"
        assert pending_batch(receipt["receipt_id"])["total_count"] == 0
        rejected("preview","--batch-id",two["batch_id"],"--decide",current+"=accept")
        def manual_conflict():
            # 两个独立条目各自保留手填备注。来源变化会重算建议，不改变人工值。
            file.write_text(header + pair("manual", 48), encoding="utf-8")
            source = cli("import", "run", str(file), "--account-id", account)["confirm"]
            ids = [int(row["transaction_id"]) for row in results(source,limit=2)["items"]]
            assert len(ids) == 2
            purchase, refund = ids
            sql(f"""UPDATE cash_entries SET manual_fields='["note"]',
                note=CASE WHEN root_transaction_id={purchase} THEN '保留手填' ELSE '' END
                WHERE root_transaction_id IN ({purchase},{refund})""")
            update = pair("manual", 48).replace("图书", "书单")
            extra = "2025-02-14 10:00:00,商户消费,菜场,菜,支出,16,零钱,已支付,extra01,P03,\n"
            file.write_text(header + update + extra, encoding="utf-8")
            initial = preview_files([str(file)])
            change, = [row for row in initial["items"] if "changes" in row]
            relation = change["relations"][0]
            assert relation["action"] == "defer" and "projection" not in relation
            assert "保留手填" not in str(relation)
            key = initial["batch_id"]
            blocked = subprocess.run(["target/debug/ft-cli","--server",base,"import","preview","--batch-id",key,
                                      "--decide",relation["suggestion_id"]+"=accept"], capture_output=True, text=True, timeout=15)
            assert blocked.returncode and "common_field_conflict" in blocked.stderr
            assert relation["conflict_fields"] == ["note"]
            assert cli("import","review",key) == initial
            receipt = cli("import","confirm",key)
            assert receipt["inserted"] == receipt["updated"] == 1
            assert results(receipt,kind="relation")["items"][0]["outcome"] == "draft"
            assert sql(f"SELECT note FROM cash_entries WHERE root_transaction_id={purchase}") == "保留手填"
            assert sql(f"SELECT note FROM cash_entries WHERE root_transaction_id={refund}") == ""
            sql(f"UPDATE cash_entries SET note='保留手填' WHERE root_transaction_id={refund}")
            file.write_text(header + update.replace("书单", "书刊"), encoding="utf-8")
            fresh = preview_files([str(file)])
            choice = fresh["items"][0]["relations"][0]
            assert "conflict_fields" not in choice
            accepted = decide(fresh["batch_id"], choice["suggestion_id"], "accept")
            saved = cli("import","confirm",accepted["batch_id"])
            assert results(saved,kind="relation")["items"][0]["outcome"] == "confirmed"
            print("来源更新的手填值冲突、同批其他流水及相同手填值通过")
        manual_conflict()
    check_relation_decisions()

    def check_update_refund():
        header = """微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
"""
        purchase = "2025-02-12 08:00:00,商户消费,门店,咖啡,支出,¥29.00,零钱,已支付,amend01,merch01,咖啡\n"
        refund = "2025-02-14 09:00:00,退款,分店,退款,收入,29.00,零钱,已退款,amend02,merch02,\n"
        path = Path(temp) / "amend-refund.csv"
        def run(rows):
            path.write_text(header+rows,encoding="utf-8")
            return cli("import","run",str(path),"--account-id",account)["confirm"]
        assert run(purchase)["inserted"] == 1
        updated = purchase.replace("门店","分店").replace("咖啡","拿铁")
        other = Path(temp) / "refund-only.csv"
        path.write_text(header+updated,encoding="utf-8")
        other.write_text(header+refund,encoding="utf-8")
        session = import_call("batches", {})["batch_id"]
        view = add_file("update-with-refund",1,session=session,payload=(header+updated+refund).encode())
        preview = import_call("plans",dict(session_id=session,expected_session_revision=view["session_revision"],
            account_selections=[target(s,account) for s in view["source_accounts"]]))
        totals = summary(preview)
        assert totals["updated_count"] == totals["posted_count"] == 1
        assert totals["pending"]["count"] == 2 and totals["deferred_count"] == totals["draft_count"] == 0
        rows = online_page(preview,limit=2,confirmation_status="pending")["items"]
        changed, = [row for row in rows if row["is_update"]]
        assert changed["issue_codes"] == ["relation_pending"]
        assert detail(preview,changed)["planned_action"] == "update_posted"
        plan = preview_files([str(path),str(other)])
        assert plan["items"][0]["relations"][0] == plan["items"][1]["relations"][0]
        saved = cli("import","confirm",plan["batch_id"])
        assert saved["inserted"] == saved["updated"] == 1
        receipt_id = saved["receipt_id"]
        for item in plan["items"]:
            assert sql(f"""SELECT count(*) FROM cash_mutation_results WHERE receipt_id='{receipt_id}'
                AND result_kind='row' AND item_ref='{item["row_ref"]}'""") == "1"
        def suggestion():
            return sql("""SELECT r.id FROM transaction_relations r JOIN cash_transactions t
                ON r.primary_transaction_id=t.id WHERE r.active AND r.state='draft' AND t.counterparty='分店'""")
        assert suggestion(), "updated counterparty not used to match new refund"
        assert "备注" in plan["items"][0]["changes"]["source_payload"]
        # 任一需要写入的修订已到上限，整个确认必须回滚。
        for table,field,where in [
            ("transaction_relations","row_revision",f"id={suggestion()}"),
            ("cash_entries","revision",f"root_transaction_id=(SELECT primary_transaction_id FROM transaction_relations WHERE id={suggestion()})"),
        ]:
            previous = sql(f"SELECT {field} FROM {table} WHERE {where}")
            sql(f"UPDATE {table} SET {field}=9223372036854775807 WHERE {where}")
            incoming = updated.replace("拿铁","美式")
            session = import_call("batches", {})["batch_id"]
            upload = add_file("max-revision",session=session,payload=(header+incoming).encode())
            source, = upload["source_accounts"]
            retry = import_call("plans",dict(session_id=session,expected_session_revision=upload["session_revision"],
                account_selections=[target(source,account)]))
            version = sql("SELECT ledger_seq FROM workspaces")
            submit(retry,"limit-"+table,status=409)
            assert version == sql("SELECT ledger_seq FROM workspaces")
            assert sql("SELECT note FROM cash_transactions WHERE counterparty='分店' AND record_type='consumption'") == "拿铁"
            sql(f"UPDATE {table} SET {field}={previous} WHERE {where}")
        assert run(updated.replace("拿铁","美式"))["updated"] == 1
        finish_relation(suggestion(), "accept")
    check_update_refund()
    # 只改账户名，两个入口的未提交预览都失效。已提交的操作仍能按原键恢复。
    def renamed_account_invalidates_previews():
        path = Path(temp) / "rename.csv"
        path.write_bytes(atomic.replace(b"online-2",b"rename-record"))
        old_cli = cli("import","preview",str(path),"--account-id",account)
        session = import_call("batches", {})["batch_id"]
        import_call(f"batches/{session}/files?filename=rename.csv",path.read_bytes())
        source, = import_call("context",dict(session_id=session))["source_accounts"]
        body = dict(session_id=session,expected_session_revision=2,account_selections=[target(source,account)])
        prior = import_call("plans",body)
        original_name = sql(f"SELECT name FROM accounts WHERE id={account}")
        edit_account(account, {"name":"改名后再预览"})
        version = sql("SELECT ledger_seq FROM workspaces")
        count = sql("SELECT count(*) FROM cash_transactions")
        denied = submit(prior,"rename-old",status=409)
        assert denied["error"]["code"] == "ledger_version_mismatch" and denied["commit_state"] == "not_committed"
        assert submit(prior,"rename-old","resolve")["status"] == "not_committed"
        try:
            cli("import","confirm",old_cli["batch_id"])
        except subprocess.CalledProcessError as failure:
            assert "ledger_version_mismatch" in failure.stderr, failure.stderr
        else:
            raise AssertionError("改名后 CLI 仍提交了旧预览")
        assert submit(partial,"mixed") == first
        assert sql("SELECT ledger_seq FROM workspaces") == version
        assert sql("SELECT count(*) FROM cash_transactions") == count
        renewed = import_call("plans",dict(body,expected_session_revision=prior["session_revision"],
                                         previous_plan_id=prior["plan_id"]))
        assert renewed["plan_id"] != prior["plan_id"] and renewed["posted_count"] == 1
        edit_account(account, {"name":original_name})
    renamed_account_invalidates_previews()
    # 按 Compose 请求保存组合支付草稿。回执不能代替读取实际流水。
    split_target = draft["transaction_id"]
    sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
            VALUES('{workspace}',{split_target},'split-missing','allocation_missing','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);
            INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
            VALUES('{workspace}',{split_target},'waiting-source','source_update_pending','{{"note":"新备注"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);""")
    current = record(split_target)
    assert current["fields"]["amount"] == "-100"
    parts = [dict(part,amount=amount) for part,amount in zip(current["fields"]["components"],("-40","-60"))]
    change = dict(intent="save_draft",transaction_id=current["transaction_id"],expected_revision=current["row_revision"],
                  patch=dict(components=parts,note="两种支付方式"),member_patches=[],relation_choices=[])
    seq = int(sql("SELECT ledger_seq FROM workspaces"))
    sql("UPDATE workspace_memberships SET role='viewer'")
    mutation("plans",change,status=403)
    sql("UPDATE workspace_memberships SET role='admin'")
    mutation("plans",dict(change,patch={"amount":"-10e1"}),status=422)
    mutation("plans",dict(change,patch={"category_id":"missing-category"}),status=422)
    mutation("plans",dict(change,patch={"counterparty_account":"123"}),status=422)
    initial = mutation("plans",change)
    assert initial["can_commit"] and initial["additional_effects"] == []
    assert initial["item_counts"] == {"confirmed":0,"pending":1}
    item, = initial["items"]
    assert item["anticipated_state"] == "draft" and item["display"]["note"] == "两种支付方式"
    assert item["display"]["accounts"] == ["零钱","花呗"] and not item["statistics_eligible"]
    assert [reason["code"] for reason in item["attention_reasons"]] == ["source_update_pending"]
    for patch in (dict(note="仅备注"),dict(components=[parts[0],dict(parts[1],amount=None)])):
        incomplete = mutation("plans",dict(change,patch=patch))
        reasons = [r["code"] for r in incomplete["items"][0]["attention_reasons"]]
        assert "source_update_pending" in reasons and len(reasons) == 2, reasons
        assert any(code in ("allocation_missing", "allocation_amount_missing") for code in reasons), reasons
    def path_of(plan):
        return "plans/"+plan["plan_id"]
    assert mutation(path_of(initial)) == initial
    update = dict(change,edit_context_id=initial["edit_context_id"],previous_plan_id=initial["plan_id"],
                  expected_plan_revision=initial["plan_revision"])
    for bad in (dict(amount="-60.00000000000001"),dict(account_id="9999999"),dict(currency="USD"),
                dict(amount="60"),dict(ordinal=parts[0]["ordinal"]),dict(component_id=parts[0]["component_id"])):
        mutation("plans",dict(update,patch=dict(components=[parts[0],dict(parts[1],**bad)])),status=422)
    assert mutation(path_of(initial)) == initial
    plan = mutation("plans",update)
    assert plan["expires_at"] == initial["expires_at"] and plan["plan_revision"] == 2
    assert mutation("edit-contexts/"+plan["edit_context_id"]+"/plan") == plan
    if pg:
        plan_path = path_of(plan)
        for route in (plan_path, "edit-contexts/"+plan["edit_context_id"]+"/plan",
                      plan_path+"/items", plan_path+"/items/"+plan["items"][0]["preview_item_id"]):
            deny_during_read("cash_mutation_plans", lambda: mutation(route, status=403))
    assert record(current["transaction_id"]) == current and int(sql("SELECT ledger_seq FROM workspaces")) == seq
    mutation("plans",update,status=409)
    def plan_sample(plan, request):
        if not os.environ.get("FT_PAGE_FIXTURES"):
            return {}
        path = path_of(plan)
        view = mutation(path)
        assert view == plan
        page = mutation(path+"/items?limit=50&confirmation_status=all")
        assert page["items"] == view["items"]
        items = [mutation(path+"/items/"+item["preview_item_id"]) for item in page["items"]]
        return dict(plan=view, page=page, items=items, request=request)

    def save(which, key="maintain-draft", status=200):
        return mutation(path_of(which)+"/commit",dict(expected_plan_revision=which["plan_revision"]),key,status)
    def check_save(which):
        return mutation("resolve",dict(plan_id=which["plan_id"],idempotency_key="maintain-draft"))
    save(initial,status=409)
    mutation(path_of(initial)+"/items", status=409)
    assert check_save(initial)["status"] == "not_committed"
    sql("UPDATE workspace_memberships SET role='viewer'")
    save(plan,status=403)
    sql("UPDATE workspace_memberships SET role='admin'")
    sql("""CREATE FUNCTION abort_save() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'save failed'; END; $$;
           CREATE TRIGGER abort_save BEFORE INSERT ON cash_mutation_receipts
           FOR EACH ROW EXECUTE FUNCTION abort_save();""" if pg else
        """CREATE TRIGGER abort_save BEFORE INSERT ON cash_mutation_receipts
           BEGIN SELECT RAISE(ABORT,'save failed'); END;""")
    try:
        save(plan,status=503)
    finally:
        sql("DROP TRIGGER abort_save ON cash_mutation_receipts; DROP FUNCTION abort_save();" if pg
            else "DROP TRIGGER abort_save;")
    assert record(current["transaction_id"]) == current and int(sql("SELECT ledger_seq FROM workspaces")) == seq
    for table,column,where in [
        ("workspaces","ledger_seq","1=1"),
        ("cash_transactions","row_revision","id="+current["transaction_id"]),
        ("cash_entries","revision","root_transaction_id="+current["transaction_id"])]:
        old_version = sql(f"SELECT {column} FROM {table} WHERE {where}")
        limit = 9223372036854775807
        sql(f"UPDATE {table} SET {column}={limit} WHERE {where}")
        try:
            blocked = mutation("plans",dict(change,expected_revision=limit if column=="row_revision" else current["row_revision"]))
            save(blocked,"max-"+column,409)
            assert sql(f"SELECT {column} FROM {table} WHERE {where}") == str(limit)
            assert sql(f"SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='max-{column}'") == "0"
            assert mutation("resolve",dict(plan_id=blocked["plan_id"],idempotency_key="max-"+column))["status"] == "not_committed"
        finally:
            sql(f"UPDATE {table} SET {column}={old_version} WHERE {where}")
        assert record(current["transaction_id"]) == current and int(sql("SELECT ledger_seq FROM workspaces")) == seq
    import re
    assert re.fullmatch(r"mp_[A-Za-z0-9_-]{43}\.[A-Za-z0-9_-]{16}",plan["plan_id"])
    assert plan["plan_id"].split(".")[0][3:] == plan["edit_context_id"]
    assert check_save(plan)["status"] == "retry_original"
    token = json.loads(Path(temp + "/other-state.json").read_text())["token"]
    try:
        assert mutation(path_of(plan)+"/items", status=409)["error"]["code"] == "plan_changed"
    finally:
        token = owner_token
    assert mutation(path_of(plan)+"/items?confirmation_status=pending") == dict(items=plan["items"], next_cursor=None)
    draft_sample = plan_sample(plan, update)
    with ThreadPoolExecutor(max_workers=2) as executor:
        saved, replayed = executor.map(save,[plan,plan])
    assert saved == replayed == mutation("receipts/by-key?key=maintain-draft")
    capture_response("draft-plan", key="maintain-draft", receipt=saved, **draft_sample)
    assert saved["plan_id"] == plan["plan_id"] and saved["operation_kind"] == "mutation" and saved["committed"]
    assert check_save(plan) == dict(status="committed",receipt=saved)
    mutation(path_of(plan)+"/items", status=409)
    save(plan,"other-save",409)
    save(dict(plan,plan_revision=3),status=409)
    mutation("resolve",dict(plan_id=initial["plan_id"],idempotency_key="maintain-draft"),status=409)
    save(initial,status=409)
    assert int(saved["ledger_seq"]) == seq+1 == int(sql("SELECT ledger_seq FROM workspaces"))
    after = record(current["transaction_id"])
    assert after["state"] == "draft" and after["row_revision"] == current["row_revision"]+1
    assert after["fields"]["components"] == parts and after["fields"]["note"] == "两种支付方式"
    assert after["entry"]["fields"]["note"] == after["fields"]["note"]
    assert after["fields"]["source_payload"] == current["fields"]["source_payload"]
    assert after["issues"] == [i for i in current["issues"] if i["code"] == "source_update_pending"]
    assert after["relations"] == current["relations"]
    sql(f"DELETE FROM cash_transaction_issues WHERE transaction_id={split_target} AND issue_key='waiting-source'")
    after = record(split_target)
    assert not after["issues"]
    mutation("plans",change,status=409)
    stale = mutation("plans",dict(change,expected_revision=after["row_revision"]))
    sql(f"UPDATE accounts SET revision=revision+1 WHERE id={parts[0]['account_id']}")
    save(stale,"stale-save",409)
    assert mutation("resolve",dict(plan_id=stale["plan_id"],idempotency_key="stale-save"))["status"] == "not_committed"
    save(stale,"stale-save",409)
    assert record(current["transaction_id"]) == after
    print("草稿预览、保存、回滚与收据恢复通过")
    def verify_direct_draft():
        # 直接保存需要流水修订。重放返回原收据，同时读取最新记录。
        def direct(body, key="direct-save", status=200, scoped=True, record_id=after["transaction_id"]):
            conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
            headers = {"Authorization":"Bearer "+token,"Content-Type":"application/json","Idempotency-Key":key}
            if scoped:
                headers["x-ft-workspace-id"] = workspace
            conn.request("PATCH", "/api/v1/cash-records/"+record_id+"/draft", json.dumps(body), headers)
            res = conn.getresponse()
            payload = res.read()
            conn.close()
            assert res.status == status, (res.status,payload[:110])
            return json.loads(payload)
        body = dict(expected_revision=after["row_revision"],patch=dict(counterparty="商店",counterparty_account="1234",
                        counterparty_account_attrs=["tail"], note="分摊后修改"))
        before_direct = int(sql("SELECT ledger_seq FROM workspaces"))
        direct(body, status=403, scoped=False)
        direct([after["row_revision"],body["patch"]],status=422)
        positional = [[part[k] for k in ("component_id","ordinal","account_id","currency","amount")] for part in parts]
        direct(dict(body,patch=dict(components=positional)),status=422)
        assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='direct-save'") == "0"
        direct(dict(state="posted",note="错误"),status=422)
        assert direct(dict(body,expected_revision=1),status=409)["error"]["code"] == "record_changed"
        direct(dict(body,patch={"note":"无效","state":"posted"}),status=422)
        direct(body,key="maintain-draft",status=409)
        sql("UPDATE workspace_memberships SET role='viewer'")
        direct(body,status=403)
        sql("UPDATE workspace_memberships SET role='admin'")
        sql("""CREATE FUNCTION abort_direct() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'save results failed'; END; $$;
               CREATE TRIGGER abort_direct BEFORE INSERT ON cash_mutation_results
               FOR EACH ROW EXECUTE FUNCTION abort_direct();""" if pg else
            """CREATE TRIGGER abort_direct BEFORE INSERT ON cash_mutation_results
               BEGIN SELECT RAISE(ABORT,'save results failed'); END;""")
        try:
            direct(body,status=503)
        finally:
            sql("DROP TRIGGER abort_direct ON cash_mutation_results; DROP FUNCTION abort_direct();" if pg
                else "DROP TRIGGER abort_direct;")
        assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='direct-save'") == "0"
        assert record(after["transaction_id"]) == after and int(sql("SELECT ledger_seq FROM workspaces")) == before_direct
        with ThreadPoolExecutor(max_workers=2) as executor:
            original,repeated = executor.map(direct,[body,body])
        assert original == repeated and original["current_record_status"] == "available"
        capture_response("draft-save", request=body, key="direct-save", status=200,
                         path="/api/v1/cash-records/"+after["transaction_id"]+"/draft", body=original)
        receipt = original["receipt"]
        assert receipt["committed"] and receipt["operation_kind"] == "save_draft" and receipt.get("plan_id") is None
        assert int(receipt["ledger_seq"]) == before_direct+1 == int(sql("SELECT ledger_seq FROM workspaces"))
        assert mutation("receipts/by-key?key=direct-save") == receipt
        assert sql("SELECT outcome FROM cash_mutation_results WHERE receipt_id='"+receipt["receipt_id"]+"'") == "saved_draft"
        saved_record = record(after["transaction_id"])
        assert original["current_record"] == saved_record and saved_record["row_revision"] == after["row_revision"]+1
        assert saved_record["state"] == "draft" and saved_record["fields"]["components"] == parts
        for field,value in body["patch"].items():
            assert saved_record["fields"][field] == saved_record["entry"]["fields"][field] == value
        direct(dict(body,patch=dict(note="不同请求")),status=409)
        latest = direct(dict(expected_revision=saved_record["row_revision"],patch=dict(note="")),"clear-note")
        assert latest["current_record"]["fields"]["note"] == ""
        assert direct(body) == dict(latest,receipt=receipt)
        target = after["transaction_id"]
        sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id={target}")
        try:
            assert direct(body) == dict(receipt=receipt,current_record_status="deleted",current_record=None)
        finally:
            sql(f"UPDATE cash_transactions SET deleted_at=NULL WHERE id={target}")
        sql(f"UPDATE cash_transactions SET amount='invalid' WHERE id={target}")
        try:
            assert direct(body) == dict(receipt=receipt,current_record_status="unavailable",current_record=None)
        finally:
            sql(f"""UPDATE cash_transactions SET amount='-100' WHERE id={target}""")
        assert direct(body) == dict(latest,receipt=receipt)
        before_clear = record(target)
        cleared = [parts[0],dict(parts[1],amount=None)]
        missing = mutation("plans",dict(change,expected_revision=before_clear["row_revision"],patch=dict(components=cleared)))
        missing_item, = missing["items"]
        assert [i["code"] for i in missing_item["attention_reasons"]] == ["allocation_amount_missing"]
        assert missing_item["detail_available"] and missing["additional_effects"] == [dict(kind="new_attention",reference=target,field="components")]
        detail = mutation(path_of(missing)+"/items/"+missing_item["preview_item_id"])
        assert detail["members"][0]["transaction_id"] == target and detail["members"][0]["fields"]["components"] == cleared
        assert detail["issues"] == missing_item["attention_reasons"]
        assert record(target) == before_clear
        save(missing,"clear-part")
        incomplete = record(target)
        assert [i["code"] for i in incomplete["issues"]] == ["allocation_amount_missing"]
        assert incomplete["fields"]["components"] == cleared
        restored = mutation("plans",dict(change,expected_revision=incomplete["row_revision"],patch=dict(components=parts)))
        assert restored["items"][0]["attention_reasons"] == [] and not restored["additional_effects"]
        save(restored,"refill-part")
        assert not record(target)["issues"]
        def verify_draft_money():
            bill = Path(temp)/"funds.csv"
            bill.write_text("""支付宝账号：test@example.invalid
交易时间,分类,交易对方,商品说明,收支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
2025-04-04 11:00:00,购物,草稿资金测试,购物,支出,42,余额&花呗,交易成功,draft-funds-03,,
2025-04-04 11:01:00,信用借还,还款资金测试,还款,不计收支,43,余额&花呗,还款成功,draft-repay-04,,
""", encoding="utf-8")
            first,second = [part["account_id"] for part in parts]
            cli("import","run",str(bill),"--map","s1="+first,"--map","s2="+second)
            tid = sql("SELECT id FROM cash_transactions WHERE counterparty='草稿资金测试'")
            def current_money():
                result = record(tid)
                assert result["transaction_id"] == tid
                return result
            def body(patch):
                return dict(expected_revision=current_money()["row_revision"],patch=patch)
            def preview(patch,status=200,final=False):
                return mutation("plans",dict(body(patch),transaction_id=tid,intent="finalize_draft" if final else "save_draft"),status=status)
            def patch_money(patch,key,status=200):
                return direct(body(patch),key,status,record_id=tid)
            def expense():
                report = page(start_index=0,filters={"counterparty":"草稿资金测试"})
                return sum(Decimal(v["expense"]) for m in report["monthly_summaries"] for v in m["currencies"])
            source = current_money()
            original = source["fields"]["source_payload"]
            if not source["issues"]:
                sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
                    VALUES('{workspace}',{tid},'existing-missing','allocation_missing','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            sql(f"UPDATE cash_transaction_issues SET field_path=NULL WHERE transaction_id={tid}")
            existing = current_money()["issues"]
            assert existing
            note = preview(dict(note="只改备注"))
            assert note["additional_effects"] == []
            save(note,"funds-note")
            assert current_money()["issues"] == existing
            a,b = source["fields"]["components"]
            split = [dict(a,ordinal=b["ordinal"],amount="-12.01"),dict(b,ordinal=a["ordinal"],amount="-30.99")]
            proposal = preview(dict(amount="-43",components=split))
            assert proposal["items"][0]["display"]["amount"] == "-43" and proposal["items"][0]["attention_reasons"] == []
            result = save(proposal,"funds-reorder")
            assert result["needs_attention_count"] == 0 and result["pending_item_count"] == 1
            changed = current_money()
            assert changed["state"] == "draft" and not changed["issues"] and expense() == 0
            assert changed["fields"]["components"] == list(reversed(split))
            for patch in [dict(amount="-100"),dict(currency="USD"),dict(account_id=first),
                          dict(components=[split[0],dict(split[1],ordinal=b["ordinal"])]),
                          dict(components=[split[0],dict(split[1],component_id=parts[0]["component_id"])]),
                          dict(components=[split[0],dict(split[1],ordinal=2147483648)]),
                          dict(components=[dict(split[0],amount="2"),dict(split[1],amount="-45")]),
                          dict(record_type="unknown"),dict(record_type="fx_in"),dict(occurred_at="2025-02-30T00:00:00Z")]:
                preview(patch,422)
                patch_money(patch,"funds-invalid",422)
            purchase_id = tid
            tid = sql("SELECT id FROM cash_transactions WHERE counterparty='还款资金测试'")
            credit = current_money()
            first_part,second_part = credit["fields"]["components"]
            def repayment(total,left,right):
                return dict(amount=total,components=[dict(first_part,amount=left),dict(second_part,amount=right)])
            for i,invalid in enumerate([repayment("-43","0","-43"),repayment("43","20","23")]):
                preview(invalid,422,final=True)
                patch_money(invalid,"repay-invalid-"+str(i),422)
                assert current_money() == credit
            preview(repayment("-43","-20","-23"),final=True)
            tid = purchase_id
            assert current_money() == changed
            one = dict(a,amount="-43",ordinal=0)
            single = dict(cash_granularity="atomic",account_id=first,components=[one])
            preview(dict(single,components=[dict(one,account_id=second)]),422)
            assert patch_money(single,"funds-atomic")["current_record"]["fields"]["components"] == [one]
            def check_dependencies():
                part = one["component_id"]
                def reject_change():
                    preview(dict(amount="-44"),409)
                    preview(dict(components=[]),409)
                    patch_money(dict(amount="-44"),"funds-linked",409)
                    preview(dict(note="关联不影响备注"))
                sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,primary_component_id,
                    anchor_transaction_id,decision_group_id,state,active)
                    VALUES('{workspace}','refund_offset',{tid},{part},{tid},'draft-link','draft',true)""")
                try:
                    reject_change()
                finally:
                    sql("DELETE FROM transaction_relations WHERE decision_group_id='draft-link'")
                sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,
                    anchor_transaction_id,decision_group_id,state,active)
                    VALUES('{workspace}','refund_offset',{target},{target},'draft-candidate','draft',true);
                    INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                        expected_row_revision,evidence,validity)
                    SELECT '{workspace}',id,{tid},{part},1,'{{}}','stale' FROM transaction_relations WHERE decision_group_id='draft-candidate';""")
                try:
                    reject_change()
                finally:
                    sql("DELETE FROM transaction_relations WHERE decision_group_id='draft-candidate'")
                sql(f"""INSERT INTO investment_events(workspace_id,account_id,occurred_at,record_type,record_subtype,currency,
                            to_ticker,to_amount,payload,created_at,record_id)
                    VALUES('{workspace}',{first},CURRENT_TIMESTAMP,'funding','external','CNY','CNY','43','{{}}',CURRENT_TIMESTAMP,'blocked-draft');
                    INSERT INTO cash_investment_funding_relations(workspace_id,cash_transaction_component_id,investment_event_id,
                        direction,status,rule_id)
                    SELECT '{workspace}',{part},id,'cash_to_investment','pending_review','blocked-draft' FROM investment_events
                    WHERE workspace_id='{workspace}' AND record_id='blocked-draft'""")
                try:
                    reject_change()
                finally:
                    sql("DELETE FROM cash_investment_funding_relations WHERE rule_id='blocked-draft'; DELETE FROM investment_events WHERE record_id='blocked-draft'")
            check_dependencies()
            incomplete = preview(dict(amount=None,account_id=None,occurred_at=None))
            assert incomplete["additional_effects"]
            save(incomplete,"funds-clear")
            cleared = current_money()
            assert cleared["state"] == "draft" and cleared["issues"]
            missing = {i["field_path"] for i in cleared["issues"] if i["code"] == "incomplete_record"}
            assert missing == {"amount", "occurred_at"}, missing
            assert cleared["fields"]["occurred_at"] is None and cleared["fields"]["amount"] is None
            assert cleared["fields"]["components"] == [dict(one,amount=None,account_id=None)]
            preview({},422,True)
            for wrong in (dict(account_id="999999999"),dict(account_id=first,currency="JPY"),dict(currency="cny"),
                          dict(amount="1e30"),dict(occurred_at="2026-02-01T00:00:00.1234567Z")):
                patch_money(wrong,"funds-invalid",422)
            assert current_money() == cleared
            partial = preview(dict(amount="-42"))
            assert [r["field_path"] for r in partial["items"][0]["attention_reasons"] if r["code"]=="incomplete_record"] == ["occurred_at"]
            save(partial,"funds-amount")
            cleared = current_money()
            assert [r["field_path"] for r in cleared["issues"] if r["code"]=="incomplete_record"] == ["occurred_at"]
            restore = dict(account_id=second,amount="-40.50000000000001",occurred_at="2025-07-01T08:00:00.123456+08:00")
            proposal = preview(restore)
            sql(f"UPDATE accounts SET active=false WHERE id={second}")
            try:
                save(proposal,"funds-inactive",409)
                patch_money(restore,"funds-inactive",422)
            finally:
                sql(f"UPDATE accounts SET active=true WHERE id={second}")
            assert current_money() == cleared
            replay = body(restore)
            filled = direct(replay,"funds-repaired",record_id=tid)
            assert direct(replay,"funds-repaired",record_id=tid) == filled
            repaired = filled["current_record"]
            assert not repaired["issues"] and repaired["state"] == "draft" and expense() == 0
            assert repaired["fields"]["occurred_at"] == "2025-07-01T00:00:00.123456+00:00"
            assert repaired["fields"]["components"] == [dict(one,amount=restore["amount"],account_id=second)]
            assert set(repaired["entry"]["manual_fields"]).isdisjoint(restore)
            empty = patch_money(dict(components=[],account_id=None,amount=None,currency=None,record_type=None,
                               record_subtype=None),"funds-no-parts")["current_record"]
            assert empty["fields"]["components"] == [] and empty["state"] == "draft"
            assert all(empty["fields"][field] is None for field in ("currency","account_id","amount","record_type","record_subtype"))
            reset = dict(account_id=first,amount="-12.50",currency="CNY",record_type="consumption",record_subtype="not_applicable")
            fresh = patch_money(reset,"funds-create")["current_record"]
            new_part, = fresh["fields"]["components"]
            assert new_part["component_id"] not in [a["component_id"],b["component_id"]] and new_part["amount"] == "-12.5"
            assert fresh["fields"]["source_payload"] == original and not fresh["issues"]
            end = dict(cash_granularity="aggregate",account_id=None,components=[
                dict(new_part,amount="-10"),dict(ordinal=1,account_id=second,currency="CNY",amount="-2.50")])
            final = preview(end,final=True)
            sql("""CREATE FUNCTION fail_parts() RETURNS trigger LANGUAGE plpgsql AS $$
                   BEGIN RAISE EXCEPTION 'test insert'; END; $$;
                   CREATE TRIGGER fail_parts BEFORE INSERT ON cash_transaction_components FOR EACH ROW EXECUTE FUNCTION fail_parts();""" if pg else
                """CREATE TRIGGER fail_parts BEFORE INSERT ON cash_transaction_components BEGIN SELECT RAISE(ABORT,'test'); END;""")
            seq_before_failure = int(sql("SELECT ledger_seq FROM workspaces"))
            try:
                save(final,"funds-final",503)
            finally:
                sql("DROP TRIGGER fail_parts ON cash_transaction_components; DROP FUNCTION fail_parts();" if pg else "DROP TRIGGER fail_parts;")
            assert int(sql("SELECT ledger_seq FROM workspaces")) == seq_before_failure
            assert current_money() == fresh
            assert save(final,"funds-final")["summary"] == {"finalized_draft":1}
            posted = current_money()
            assert posted["state"] == "posted" and posted["fields"]["source_payload"] == original and expense() == Decimal("-12.5")
            assert [p["amount"] for p in posted["fields"]["components"]] == ["-10","-2.5"]
            print("草稿资金、单账户联动、支付项重排、增删及转正式回滚通过")
        verify_draft_money()
        def verify_refund_draft():
            bank = Path(temp) / "refund-draft.csv"
            bank.write_text("""卡号：6222000100005678
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
1,退款,人民币,钞,20260202,11,131,面馆,9527/草稿退款测试
""", encoding="utf-8")
            cli("import","run",str(bank),"--account-id",account)
            tid=sql("SELECT id FROM cash_transactions WHERE source_type='ccb_debit' AND CAST(source_payload AS TEXT) LIKE '%草稿退款测试%'")
            # 模拟已有的银行草稿，原文中的高精度数字不应被金额编辑改变。
            initial=json.loads(sql(f"SELECT source_payload FROM cash_transactions WHERE id={tid}"))
            raw=json.dumps(initial,ensure_ascii=False)[:-1]+',"汇率":0.12345678901234567891}'
            sql(f"""UPDATE cash_transactions SET state='draft',source_payload='{raw}' WHERE id={tid}""")
            def get(field):
                return sql(f"SELECT {field} FROM cash_transactions WHERE id={tid}")
            def evidence():
                return json.loads(get("relation_metadata"))
            def update(patch,key,status=200):
                return direct(dict(expected_revision=int(get("row_revision")),patch=patch),key,status,record_id=tid)
            def plan(amount):
                return mutation("plans",dict(transaction_id=tid,expected_revision=int(get("row_revision")),intent="save_draft",patch=dict(amount=amount)))
            source=get("source_payload")
            positive=evidence()
            assert positive["_refund_signal"]=="ccb_debit_refund"
            update(dict(note="保留此备注"),"refund-note")
            assert evidence()==positive
            negative=plan("-11")
            save(negative,"refund-negative")
            assert not any(k in evidence() for k in ("_refund_signal","_ccb_refund_signal"))
            assert evidence()["_source_account_identifier"]=="6222000100005678"
            original=evidence()
            stale=plan("11")
            sql(f"""UPDATE cash_transactions SET relation_metadata='{{"card_number":"9999"}}' WHERE id={tid}""")
            try:
                save(stale,"refund-stale",409)
            finally:
                sql(f"""UPDATE cash_transactions SET relation_metadata='{json.dumps(original)}' WHERE id={tid}""")
            seq=sql("SELECT ledger_seq FROM workspaces")
            sql("""CREATE FUNCTION deny_signal() RETURNS trigger LANGUAGE plpgsql AS $$
                   BEGIN RAISE EXCEPTION 'signal'; END; $$;
                   CREATE TRIGGER deny_signal BEFORE UPDATE OF relation_metadata ON cash_transactions FOR EACH ROW EXECUTE FUNCTION deny_signal();""" if pg else
                """CREATE TRIGGER deny_signal BEFORE UPDATE OF relation_metadata ON cash_transactions BEGIN SELECT RAISE(ABORT,'signal'); END;""")
            try:
                update(dict(amount="11"),"refund-positive",503)
            finally:
                sql("DROP TRIGGER deny_signal ON cash_transactions; DROP FUNCTION deny_signal();" if pg else "DROP TRIGGER deny_signal;")
            assert evidence()==original and Decimal(get("amount"))==-11 and sql("SELECT ledger_seq FROM workspaces")==seq
            assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='refund-positive'")=="0"
            update(dict(amount="11"),"refund-positive")
            assert evidence()==positive
            update(dict(amount=None),"refund-clear")
            assert evidence()==original
            sql(f"""UPDATE cash_transactions SET relation_metadata='{json.dumps(dict(original,unrelated=True))}' WHERE id={tid}""")
            update(dict(record_type=get("record_type")),"refund-type")
            assert evidence()==original
            assert get("source_payload")==source and record(tid)["entry"]["fields"]["note"]=="保留此备注"
            received='{"摘要":"退货","交易地点/附言":"新门店","_source_account_identifier":"非本方"}'
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_source_payload,origin,created_at,updated_at)
              VALUES('{workspace}',{tid},'refund-new-source','source_update_pending','{received}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            issue=next(i for i in record(tid)["issues"] if i["code"]=="source_update_pending")
            action=dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="apply_source")
            both=mutation("plans",dict(transaction_id=tid,expected_revision=int(get("row_revision")),intent="resolve_issue",
                                      patch=dict(amount="13"),issue_resolutions=[action]))
            save(both,"refund-combined")
            assert evidence()["location"]=="新门店" and evidence()["_refund_signal"]=="ccb_debit_refund"
            assert evidence()["_source_account_identifier"]=="6222000100005678"
            assert record(tid)["entry"]["fields"]["note"]=="保留此备注"
            assert get("record_origin") == "import"
            update(dict(amount=None),"refund-import-clear")
            assert "_refund_signal" not in evidence()
            final=mutation("plans",dict(transaction_id=tid,expected_revision=int(get("row_revision")),
                                        intent="finalize_draft",patch=dict(amount="15")))
            save(final,"refund-import-final")
            assert get("state")=="posted" and evidence()["_refund_signal"]=="ccb_debit_refund"
            assert evidence()["location"]=="新门店" and get("note")=="保留此备注"
            print("金额变动重算退款标记、来源原文保护和回滚通过")
        verify_refund_draft()
        print("直接保存草稿、原键重试与当前详情通过")
    verify_direct_draft()
    def verify_keep(tid,other,label):
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                VALUES ('{workspace}',{tid},'first-update','source_update_pending','{{"note":"账单更新甲"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
                       ('{workspace}',{tid},'second-update','source_update_pending',NULL,'{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        current = record(tid)
        first,second = [i for i in current["issues"] if i["code"]=="source_update_pending"]
        assert "keep_existing" in first["allowed_resolutions"] and second["allowed_resolutions"] == ["keep_existing"]
        def choose(issue):
            return dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="keep_existing")
        selected = choose(first)
        request = dict(intent="resolve_issue",transaction_id=tid,expected_revision=current["row_revision"],
                       patch={},issue_resolutions=[selected])
        key = "keep-"+label
        sql("UPDATE workspace_memberships SET role='viewer'")
        try:
            assert not any(i["allowed_resolutions"] for i in record(tid)["issues"])
            mutation("plans",request,status=403)
        finally:
            sql("UPDATE workspace_memberships SET role='admin'")
        mutation("plans",dict(request,issue_resolutions=[selected,selected]),status=400)
        mutation("plans",dict(request,issue_resolutions=[dict(selected,expected_issue_revision=33)]),status=409)
        mutation("plans",dict(request,transaction_id=other,expected_revision=record(other)["row_revision"]),status=409)
        multiple = mutation("plans",dict(request,issue_resolutions=[selected,choose(second)]))
        assert multiple["summary"] == dict(duplicate=1,resolve_issue=2),multiple["summary"]
        if label == "draft":
            edited = mutation("plans",dict(request,patch=dict(note="一并修改")))
            assert edited["summary"] == dict(update_draft=1,resolve_issue=1)
            member, = mutation("plans/"+edited["plan_id"]+"/items/"+tid)["members"]
            assert member["planned_action"] == "update_draft" and member["fields"]["note"] == "一并修改"
        plan = mutation("plans",request)
        assert not plan["additional_effects"] and plan["items"][0]["confirmation_status"] == "pending"
        assert len([i for i in plan["items"][0]["attention_reasons"] if i["code"]=="source_update_pending"]) == 1
        before = int(sql("SELECT ledger_seq FROM workspaces"))
        issue = selected["issue_id"]
        for field,bad,old in [("origin",'{"file":2}','{}'),("pending_fields",'{"note":"改动"}','{"note":"账单更新甲"}'),
                              ("pending_source_payload",'{"备注":"换单"}',None),("revision","2","1")]:
            sql(f"UPDATE cash_transaction_issues SET {field}='{bad}' WHERE id={issue}")
            try:
                save(plan,key,409)
            finally:
                value = "NULL" if old is None else f"'{old}'"
                sql(f"UPDATE cash_transaction_issues SET {field}={value} WHERE id={issue}")
        sql("""CREATE FUNCTION abort_keep() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'test keep'; END; $$;
               CREATE TRIGGER abort_keep BEFORE INSERT ON cash_mutation_results FOR EACH ROW EXECUTE FUNCTION abort_keep();""" if pg else
             """CREATE TRIGGER abort_keep BEFORE INSERT ON cash_mutation_results BEGIN SELECT RAISE(ABORT,'test'); END;""")
        try:
            save(plan,key,503)
        finally:
            sql("DROP TRIGGER abort_keep ON cash_mutation_results; DROP FUNCTION abort_keep();" if pg else "DROP TRIGGER abort_keep;")
        assert current == record(tid) and int(sql("SELECT ledger_seq FROM workspaces")) == before
        receipt = save(plan,key)
        assert receipt == save(plan,key) == mutation("receipts/by-key?key="+key)
        assert receipt["status"]=="completed" and receipt["summary"] == {"duplicate":1,"resolved_issues":1}
        assert receipt["pending_item_count"] == receipt["needs_attention_count"] == 1 and int(receipt["ledger_seq"]) == before+1
        assert "账单更新甲" not in str(receipt)
        save(multiple,key+"-stale",409)
        result = record(tid)
        assert result["issues"] == [i for i in current["issues"] if i!=first]
        for field in ["row_revision","entry","fields","relations","state"]:
            assert result[field] == current[field]
        request["issue_resolutions"] = [choose(second)]
        if current["state"]=="draft":
            together = mutation("plans",dict(request,intent="finalize_draft"))
            assert together["items"][0]["anticipated_state"] == "posted"
        receipt = save(mutation("plans",request),key+"-other")
        assert receipt["needs_attention_count"] == 0 and receipt["pending_item_count"] == int(current["state"]=="draft")
        assert not record(tid)["issues"] and record(tid)["row_revision"] == current["row_revision"]
        print(label,"按事项保留当前信息、旧计划、无字段变更与故障恢复通过")
    verify_keep(after["transaction_id"],sql("SELECT id FROM cash_transactions WHERE counterparty='草稿资金测试'"),"draft")
    def verify_apply(tid):
        def add(name,fields):
            body = json.dumps(fields,ensure_ascii=False)
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                VALUES('{workspace}',{tid},'{name}','source_update_pending','{body}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            return record(tid)["issues"][-1]
        def request(*issues,**patch):
            return dict(intent="resolve_issue",transaction_id=tid,expected_revision=record(tid)["row_revision"],
                        patch=patch,issue_resolutions=[dict(issue_id=i["issue_id"],expected_issue_revision=i["revision"],
                                                          resolution="apply_source") for i in issues])
        for bad in [dict(note=1),dict(note="不完整",counterparty_account_attrs=["tail"]),dict(note="异常",amount="8"),
                    dict(note="未知",_source_payload_present=1),dict(note="其他字段",user_id="1"),
                    dict(category_id="gone"),{},dict(note="无效",_source_payload_present=True,source_payload={"备注":"不一致"})]:
            issue = add("invalid-update",bad)
            assert issue["allowed_resolutions"] == ["keep_existing"]
            mutation("plans",request(issue,note="覆盖"),status=422)
            sql(f"DELETE FROM cash_transaction_issues WHERE id={issue['issue_id']}")
        one = add("first",dict(note="账单甲",counterparty="新的商户"))
        two = add("second",dict(note="账单乙",counterparty="新的商户"))
        assert one["allowed_resolutions"] == two["allowed_resolutions"] == ["apply_source","keep_existing"]
        mutation("plans",request(one,two),status=422)
        mutation("plans",request(one,amount="12"),status=422)
        before = record(tid)
        auto = mutation("plans",request(one))
        assert auto["items"][0]["display"]["note"] == "账单甲"
        assert auto["summary"] == dict(update_posted=1,resolve_issue=1)
        submit = mutation("plans",request(one,two,note=""))
        assert submit["items"][0]["display"]["note"] == ""
        assert submit["items"][0]["display"]["counterparty"] == "新的商户"
        assert record(tid)==before
        sql("""CREATE FUNCTION abort_source() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'abort'; END; $$;
               CREATE TRIGGER abort_source BEFORE INSERT ON cash_mutation_results FOR EACH ROW EXECUTE FUNCTION abort_source();"""
            if pg else """CREATE TRIGGER abort_source BEFORE INSERT ON cash_mutation_results BEGIN SELECT RAISE(ABORT,'abort'); END;""")
        try:
            save(submit,"apply-two",503)
        finally:
            sql("DROP TRIGGER abort_source ON cash_mutation_results; DROP FUNCTION abort_source();" if pg else "DROP TRIGGER abort_source;")
        assert record(tid)==before
        receipt = save(submit,"apply-two")
        assert receipt == save(submit,"apply-two") and receipt["summary"] == dict(updated_posted=1,resolved_issues=2)
        assert "新的商户" not in str(receipt)
        save(auto,"old-apply",409)
        changed = record(tid)
        entry = changed["entry"]
        assert not changed["issues"] and changed["row_revision"] == before["row_revision"]+1
        assert entry["revision"] == before["entry"]["revision"]+1 and entry["fields"]["note"] == ""
        assert "note" in entry["manual_fields"] and "counterparty" not in entry["manual_fields"]
        assert changed["fields"]["counterparty"] == entry["fields"]["counterparty"] == "新的商户"
        assert json.loads(sql(f"SELECT standalone_values FROM cash_entry_members WHERE transaction_id={tid}"))["note"] == ""
        for field in ("amount","currency","occurred_at","components","source_payload","record_type"):
            assert changed["fields"][field]==before["fields"][field]
        third = add("third",dict(note="不要填回",counterparty="第三家"))
        protected = mutation("plans",request(third))
        assert protected["additional_effects"] == [dict(kind="field_value_changed",reference=tid,field="note")]
        detail = mutation("plans/"+protected["plan_id"]+"/items/"+tid)
        item = cli("cash", "plan", protected["plan_id"], "--item", tid, "--json")
        assert item["entry"] == detail["entry"] and item["field_diffs"] == detail["field_diffs"]
        diff, = [d for d in item["field_diffs"] if d["field"]=="note"]
        assert diff == dict(transaction_id=tid,field="note",current="",effective="",incoming="不要填回",resolution="protected")
        receipt = save(protected,"apply-auto")
        assert receipt["summary"] == dict(updated_posted=1,resolved_issues=1)
        end = record(tid)
        assert end["entry"]["fields"]["note"]=="" and end["entry"]["fields"]["counterparty"]=="第三家"
        assert end["entry"]["manual_fields"]==entry["manual_fields"]
        pair = add("pair",dict(counterparty_account="**1234",counterparty_account_attrs=["masked"],note="仍保留"))
        corrected = mutation("plans",request(pair,counterparty_account="**5678"))
        diffs = mutation("plans/"+corrected["plan_id"]+"/items/"+tid)["field_diffs"]
        assert any(d["field"]=="counterparty_account" and d["effective"]=="**5678" for d in diffs)
        save(corrected,"apply-account")
        result = record(tid)
        assert result["fields"]["counterparty_account"] == "**1234" and result["fields"]["counterparty_account_attrs"]==["masked"]
        assert result["entry"]["fields"]["counterparty_account"] == "**5678"
        assert "counterparty_account" in result["entry"]["manual_fields"] and "counterparty_account_attrs" not in result["entry"]["manual_fields"]
        clear = add("clear-account",dict(counterparty_account="",counterparty_account_attrs=[]))
        assert "apply_source" in clear["allowed_resolutions"]
        choice = mutation("plans",request(clear))
        assert {effect["field"] for effect in choice["additional_effects"]}=={"counterparty_account","counterparty_account_attrs"}
        assert save(choice,"keep-manual-account")["summary"] == dict(duplicate=1,resolved_issues=1)
        assert record(tid)["entry"] == result["entry"]
        print("账单更新、冲突、人工清空、自动取值和回滚通过")
    def verify_public_edit(before,other):
        tid = before["transaction_id"]
        entry = before["entry"]
        seq = int(sql("SELECT ledger_seq FROM workspaces"))
        sql(f"""INSERT INTO cash_categories(id,workspace_id,parent_scope_key,name,normalized_name,
            category_path,depth,sort_order,revision,created_at,updated_at) VALUES
            ('public-edit','{workspace}','','交通充值','交通充值','/public-edit/',1,1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        patch = dict(note="公交卡充值",counterparty="新的商店",category_id="public-edit",counterparty_account="1234",
                     counterparty_account_attrs=["tail"])
        cmd = dict(intent="edit_entry",transaction_id=tid,expected_revision=before["row_revision"],
                   entry_id=entry["entry_id"],expected_entry_revision=entry["revision"],patch=patch,
                   member_patches=[],relation_choices=[])
        plan = mutation("plans",cmd)
        assert plan["summary"] == {"update_posted":1}
        assert plan["item_counts"] == {"confirmed":1,"pending":0}
        item, = plan["items"]
        assert item["anticipated_state"] == "posted" and item["display"]["note"] == patch["note"]
        assert item["statistics_eligible"] and record(tid) == before
        for bad in (dict(amount="-70"),dict(components=[]),dict(source_payload={}),dict(category_id="unknown"),
                    dict(counterparty_account_attrs=["invalid"]),dict(record_type="income")):
            mutation("plans",dict(cmd,patch=bad),status=422)
        mutation("plans",dict(cmd,expected_entry_revision=None),status=400)
        mutation("plans",dict(cmd,entry_id="other"),status=409)
        mutation("plans",dict(cmd,expected_entry_revision=entry["revision"]+1),status=409)
        mutation("plans",dict(cmd,expected_revision=before["row_revision"]+1),status=409)
        older = mutation("plans",dict(cmd,patch=dict(note="旧版本")))
        assert int(sql("SELECT ledger_seq FROM workspaces")) == seq
        sql("UPDATE workspace_memberships SET role='viewer'")
        save(plan,"edit-public",403)
        sql("UPDATE workspace_memberships SET role='admin'")
        sql("""CREATE FUNCTION abort_edit() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'edit failed'; END; $$;
               CREATE TRIGGER abort_edit BEFORE INSERT ON cash_mutation_results
               FOR EACH ROW EXECUTE FUNCTION abort_edit();""" if pg else
            """CREATE TRIGGER abort_edit BEFORE INSERT ON cash_mutation_results
               BEGIN SELECT RAISE(ABORT,'edit failed'); END;""")
        try:
            save(plan,"edit-public",503)
        finally:
            sql("DROP TRIGGER abort_edit ON cash_mutation_results; DROP FUNCTION abort_edit();" if pg
                else "DROP TRIGGER abort_edit;")
        assert record(tid) == before and int(sql("SELECT ledger_seq FROM workspaces")) == seq
        receipt = save(plan,"edit-public")
        assert receipt == save(plan,"edit-public") == mutation("receipts/by-key?key=edit-public")
        assert receipt["summary"] == {"updated_posted":1} and int(receipt["ledger_seq"]) == seq+1
        save(older,"stale-public",409)
        mutation("plans",cmd,status=409)
        after = record(tid)
        assert after["fields"] == before["fields"] and before["row_revision"] == after["row_revision"]
        updated = after["entry"]
        assert updated["entry_id"] == entry["entry_id"] and updated["revision"] == entry["revision"]+1
        assert updated["original_note_token"] == entry["original_note_token"]
        assert all(updated["fields"][k] == v and k in updated["manual_fields"] for k,v in patch.items())
        cmd["expected_entry_revision"] = updated["revision"]
        duplicate = save(mutation("plans",cmd),"edit-unchanged")
        assert duplicate["summary"] == {"duplicate":1} and int(duplicate["ledger_seq"]) == seq+1
        assert record(tid) == after
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
            VALUES('{workspace}',{tid},'public-source','source_update_pending','{{"note":"来源备注"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        pending = record(tid)
        empty = mutation("plans",dict(cmd,patch=dict(note="",category_id=None,counterparty_account="",counterparty_account_attrs=[])))
        assert empty["item_counts"] == {"confirmed":0,"pending":1}
        assert empty["items"][0]["anticipated_state"] == "posted" and empty["items"][0]["statistics_eligible"]
        assert save(empty,"clear-public")["pending_item_count"] == 1
        final = record(tid)
        assert final["entry"]["fields"]["note"] == "" and "note" in final["entry"]["manual_fields"]
        assert final["entry"]["fields"]["category_id"] is None and "category_id" in final["entry"]["manual_fields"]
        assert final["issues"] == pending["issues"] and final["fields"] == before["fields"]
        assert json.loads(sql(f"SELECT standalone_values FROM cash_entry_members WHERE transaction_id={tid}"))["note"] == ""
        sql(f"DELETE FROM cash_transaction_issues WHERE transaction_id={tid} AND issue_key='public-source'")
        sql("DELETE FROM cash_categories WHERE id='public-edit'")
        restore = dict(cmd,expected_entry_revision=final["entry"]["revision"],patch=dict(note=entry["original_note"]),
                       restore_note_token=entry["original_note_token"])
        assert restore["patch"]["note"] == "组合"
        original_plan = mutation("plans",restore)
        mutation("plans",dict(restore,restore_note_token="other"),status=409)
        mutation("plans",dict(restore,patch=dict(note="手写值")),status=409)
        mutation("plans",dict(restore,patch=dict(category_id=None)),status=409)
        for src,dst in [("组合","来源更新"),("来源更新","组合")]:
            payload = f"replace(CAST(source_payload AS TEXT),'{src}','{dst}')" + ("::json" if pg else "")
            sql(f"UPDATE cash_transactions SET source_payload={payload} WHERE id={tid}")
            if src == "组合":
                save(original_plan,"stale-source",409)
                assert record(tid)["entry"]["fields"]["note"] == ""
        restored = save(mutation("plans",restore),"restore-note")
        assert restored["summary"] == {"updated_posted":1}
        assert record(tid)["entry"]["fields"]["note"] == "组合"
        sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
            anchor_transaction_id,decision_group_id,state,active) VALUES
            ('{workspace}','refund_offset',{tid},{other},{tid},'public-pair','draft',true)""")
        for endpoint in [tid,other]:
            linked = record(endpoint)
            assert linked["confirmation_status"] == "pending" and not linked["issues"]
            request = dict(cmd,transaction_id=endpoint,entry_id=linked["entry"]["entry_id"],
                           expected_revision=linked["row_revision"],expected_entry_revision=linked["entry"]["revision"],
                           patch=dict(note="修改备注，保留关联"))
            plan = mutation("plans",request)
            assert plan["item_counts"] == {"confirmed":0,"pending":1}
            assert [reason["code"] for reason in plan["items"][0]["attention_reasons"]] == ["relation_pending"]
            key = "pending-public-"+str(endpoint)
            result = save(plan,key)
            assert result["pending_item_count"] == result["needs_attention_count"] == 1
            assert result == save(plan,key)
            assert record(endpoint)["relations"] == linked["relations"]
        sql("DELETE FROM transaction_relations WHERE decision_group_id='public-pair'")
        assert duplicate["status"] == "no_changes" and duplicate == mutation("receipts/by-key?key=edit-unchanged")
        print("正式收支公共属性、人工清空和来源保留通过")
    def verify_clear_source(tid,label):
        meta = '{"card_number":"1234","_source_account_identifier":"source-user","_is_refund":true,"txn_id":"旧号"}'
        sql(f"""UPDATE cash_transactions SET relation_metadata='{meta}' WHERE id={tid}""")
        def add():
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
                 VALUES('{workspace}',{tid},'clear-raw','source_update_pending','{{"_source_payload_present":true}}','null','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            current = record(tid)
            issue, = [i for i in current["issues"] if i["code"]=="source_update_pending"]
            assert issue["pending_source_payload_present"] is True and issue["pending_source_payload"] is None
            assert issue["allowed_resolutions"]==["apply_source","keep_existing"]
            return dict(intent="resolve_issue",transaction_id=tid,expected_revision=current["row_revision"],patch={},
                        issue_resolutions=[dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="apply_source")])
        request=add()
        issue_id=request["issue_resolutions"][0]["issue_id"]
        lengthy=json.dumps({"商品说明":"长"*4097},ensure_ascii=False)
        sql(f"""UPDATE cash_transaction_issues SET pending_fields=NULL,pending_source_payload='{lengthy}' WHERE id={issue_id}""")
        shown, = [i for i in record(tid)["issues"] if i["issue_id"]==issue_id]
        if label=="posted":
            assert shown["allowed_resolutions"]==["apply_source","keep_existing"]
            assert mutation("plans",request)["items"][0]["display"]["note"]==record(tid)["entry"]["fields"]["note"]
        else:
            assert shown["allowed_resolutions"]==["keep_existing"]
            mutation("plans",request,status=422)
        for fields,payload in [('[]','{"商品说明":"无效备注"}'),('["x"]','{"备注":"无效"}'),('{}','[]'),
                               ('{"source_payload":[]}','null'),('{"source_payload":null}','{"备注":"冲突"}'),
                               ('{}','null'),('{"_source_payload_present":false}','{"备注":"不应清空"}'),
                               ('{"_source_payload_present":true,"amount":"12"}','{"备注":"另一份原文"}')]:
            sql(f"""UPDATE cash_transaction_issues SET pending_fields='{fields}',pending_source_payload='{payload}' WHERE id={issue_id}""")
            shown, = [i for i in record(tid)["issues"] if i["issue_id"]==issue_id]
            assert shown["allowed_resolutions"]==["keep_existing"]
            mutation("plans",request,status=422)
        sql(f"""UPDATE cash_transaction_issues SET pending_fields='{{"_source_payload_present":true}}',pending_source_payload='null' WHERE id={issue_id}""")
        sql(f"""UPDATE cash_transaction_issues SET pending_fields='{{"source_payload":null}}' WHERE id={issue_id}""")
        legacy = mutation("plans",request)
        sql(f"""UPDATE cash_transaction_issues SET pending_fields='{{"_source_payload_present":true}}' WHERE id={issue_id}""")
        save(legacy,"stale-legacy-"+label,409)
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
             VALUES('{workspace}',{tid},'with-remark','source_update_pending','{{"note":"单独备注"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        note_id=sql("SELECT id FROM cash_transaction_issues WHERE issue_key='with-remark'")
        choices=request["issue_resolutions"]+[dict(issue_id=note_id,expected_issue_revision=1,resolution="apply_source")]
        for selected in (choices,choices[::-1]):
            combined=mutation("plans",dict(request,issue_resolutions=selected))
            expected_note=record(tid)["entry"]["fields"]["note"] if label=="posted" else "单独备注"
            assert combined["items"][0]["display"]["note"]==expected_note
        sql(f"DELETE FROM cash_transaction_issues WHERE id={note_id}")
        before=record(tid)
        expected=before["entry"]["fields"]["note"] if label=="posted" else ""
        assert before["fields"]["source_payload"] and before["entry"]["fields"]["note"]
        if label=="draft":
            split=[dict(p,amount=value) for p,value in zip(before["fields"]["components"],["-30","-70"])]
            final=mutation("plans",dict(request,intent="finalize_draft",patch=dict(components=split,note="手动保留")))
            assert final["items"][0]["display"]["note"]=="手动保留" and final["items"][0]["anticipated_state"]=="posted"
        key="clear-raw-"+label
        plan=mutation("plans",request)
        assert plan["items"][0]["display"]["note"]==expected
        assert bool(plan["additional_effects"]) == (label=="posted")
        identifier=sql(f"SELECT record_id FROM cash_transactions WHERE id={tid}")
        for field in ("source_payload","relation_metadata"):
            raw=sql(f"SELECT CAST({field} AS TEXT) FROM cash_transactions WHERE id={tid}")
            sql(f"UPDATE cash_transactions SET {field}='{{}}' WHERE id={tid}")
            try:
                save(plan,key,409)
            finally:
                sql(f"UPDATE cash_transactions SET {field}='{raw}' WHERE id={tid}")
            assert record(tid)==before
        sql("""CREATE FUNCTION abort_raw() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'abort'; END; $$;
               CREATE TRIGGER abort_raw BEFORE DELETE ON cash_transaction_issues FOR EACH ROW EXECUTE FUNCTION abort_raw();"""
            if pg else """CREATE TRIGGER abort_raw BEFORE DELETE ON cash_transaction_issues BEGIN SELECT RAISE(ABORT,'abort'); END;""")
        try:
            save(plan,key,503)
        finally:
            sql("DROP TRIGGER abort_raw ON cash_transaction_issues; DROP FUNCTION abort_raw();" if pg else "DROP TRIGGER abort_raw;")
        assert record(tid)==before
        receipt=save(plan,key)
        assert receipt==save(plan,key) and "旧号" not in str(receipt) and "source-user" not in str(receipt)
        after=record(tid)
        assert after["entry"]["fields"]["note"]==expected and after["entry"]["original_note"]==""
        assert after["entry"]["manual_fields"]==before["entry"]["manual_fields"]
        assert after["row_revision"]==before["row_revision"]+1 and after["fields"]["source_payload"] is None
        for field in ("record_type","amount","occurred_at","components","currency"):
            assert before["fields"][field]==after["fields"][field]
        assert sql(f"SELECT record_id FROM cash_transactions WHERE id={tid}")==identifier
        assert json.loads(sql(f"SELECT relation_metadata FROM cash_transactions WHERE id={tid}"))==dict(card_number="1234",_source_account_identifier="source-user")
        again=save(mutation("plans",add()),key+"-again")
        assert again["summary"]==dict(duplicate=1,resolved_issues=1) and record(tid)["row_revision"]==after["row_revision"]
        print(label,"明确清空账单原文、解释、人工保护和回滚通过")
        replacement='{"商品说明":"  新商品  ","交易订单号":"订单甲","交易状态":"退款成功","收/付款方式":"中国银行(尾号1234)","card_number":"伪造","_source_account_identifier":"另一人","汇率":0.12345678901234567891,"订单":98765432109876543210987654321}'
        def replace_raw(name,raw):
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_source_payload,origin,created_at,updated_at)
                    VALUES('{workspace}',{tid},'{name}','source_update_pending','{raw}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            current = record(tid)
            selected = current["issues"][-1]
            assert selected["pending_source_payload_present"] is True
            assert selected["allowed_resolutions"]==["apply_source","keep_existing"]
            return dict(issue_id=selected["issue_id"],resolution="apply_source",expected_issue_revision=selected["revision"])
        choice=replace_raw("replace-raw",replacement)
        different=replace_raw("other-raw",'{"商品说明":"其他"}')
        new=dict(request,expected_revision=after["row_revision"],issue_resolutions=[choice])
        for selected in ([choice,different],[different,choice]):
            mutation("plans",dict(new,issue_resolutions=selected,patch=dict(note="不能掩盖冲突")),status=422)
        sql("DELETE FROM cash_transaction_issues WHERE issue_key='other-raw'")
        apply=mutation("plans",new)
        assert apply["items"][0]["display"]["note"]==(expected if label=="posted" else "  新商品  ")
        assert bool(apply["additional_effects"])==(label=="posted")
        sql(f"UPDATE cash_transactions SET source_type='wechat' WHERE id={tid}")
        try:
            save(apply,key+"-wrong-source",409)
        finally:
            sql(f"UPDATE cash_transactions SET source_type='alipay' WHERE id={tid}")
        result=save(apply,key+"-replace")
        assert result==save(apply,key+"-replace") and "订单甲" not in str(result)
        updated=record(tid)
        assert updated["entry"]["original_note"]=="  新商品  "
        assert updated["entry"]["fields"]["note"]==apply["items"][0]["display"]["note"]
        assert updated["entry"]["manual_fields"]==after["entry"]["manual_fields"]
        assert updated["row_revision"]==after["row_revision"]+1
        assert updated["fields"]["components"]==after["fields"]["components"]
        assert updated["fields"]["record_type"]==after["fields"]["record_type"]
        assert sql(f"SELECT record_id FROM cash_transactions WHERE id={tid}")==identifier
        stored=json.loads(sql(f"SELECT source_payload FROM cash_transactions WHERE id={tid}"),parse_float=Decimal)
        assert stored==json.loads(replacement,parse_float=Decimal)
        evidence=json.loads(sql(f"SELECT relation_metadata FROM cash_transactions WHERE id={tid}"))
        assert evidence["card_number"]=="1234" and evidence["_source_account_identifier"]=="source-user"
        assert evidence["_refund_signal"]=="alipay_status" and evidence["txn_id"]=="订单甲"
        assert evidence["payment_method"]=="中国银行(1234)"
        same=replace_raw("same-raw",replacement)
        replay=save(mutation("plans",dict(new,expected_revision=updated["row_revision"],issue_resolutions=[same])),key+"-same")
        assert replay["summary"]==dict(duplicate=1,resolved_issues=1)
        assert record(tid)["row_revision"]==updated["row_revision"]
        print(label,"原文替换、身份保留、精确数字和来源解释通过")
    def verify_source_notes(tid):
        sql(f"""UPDATE cash_entries SET manual_fields='[]' WHERE root_transaction_id={tid};
                UPDATE cash_entry_members SET standalone_manual_fields='[]' WHERE transaction_id={tid};""")
        for name, explicit, expected in [
            ("auto", None, "来源新原文"),
            ("manual", "和朋友喝咖啡", "和朋友喝咖啡"),
            ("protected", None, "和朋友喝咖啡"),
            ("clear", "", ""),
            ("protected-clear", None, ""),
        ]:
            note = "来源新原文" if name == "auto" else "来源新原文-"+name
            incoming = dict(counterparty="来源新商店", _source_payload_present=True)
            if explicit is None:
                incoming["note"] = note
            payload = {"备注":note,"序号":name}
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
                VALUES('{workspace}',{tid},'change-note','source_update_pending','{json.dumps(incoming, ensure_ascii=False)}',
                       '{json.dumps(payload, ensure_ascii=False)}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            before = record(tid)
            issue, = before["issues"]
            patch = {} if explicit is None else dict(note=explicit)
            change_note = dict(intent="resolve_issue", transaction_id=tid, expected_revision=before["row_revision"],
                               patch=patch, issue_resolutions=[dict(issue_id=issue["issue_id"],
                               expected_issue_revision=issue["revision"], resolution="apply_source")])
            plan = mutation("plans", change_note)
            item = mutation(path_of(plan)+"/items/"+tid)
            assert plan["items"][0]["display"]["note"] == expected
            assert item["entry"]["fields"]["note"] == expected
            assert item["members"][0]["fields"]["note"] == note
            assert record(tid) == before
            key = "source-"+name
            receipt = save(plan, key)
            assert receipt == save(plan, key)
            after = record(tid)
            assert not after["issues"] and after["fields"]["source_payload"] == payload
            assert after["fields"]["note"] == note
            assert after["entry"]["fields"]["note"] == expected
            assert ("note" in after["entry"]["manual_fields"]) == (name != "auto")
            capture_response("source-"+name, before=before, request=change_note, plan=plan, item=item,
                             receipt=receipt, after=after, key=key, expected_note=expected)

    def verify_independent(tid, other):
        def issue(key):
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
                VALUES('{workspace}',{tid},'{key}','source_identity_ambiguous','{{"proof":"private-origin"}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            return sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={tid} AND issue_key='{key}'")

        def choose(identifier):
            return dict(issue_id=identifier, expected_issue_revision=1, resolution="create_independent")

        def bind(parent, scope, kind="provider_id", evidence="stable-a"):
            sql(f"""INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,
                source_scope_key,identity_kind,identity_key,identity_strength,stable_evidence_key,
                strategy_version,coverage,created_at,updated_at)
                VALUES('{workspace}',{parent},'alipay','account','{scope}','{kind}','order-{parent}','provider',
                       '{evidence}','v1','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")

        initial = record(tid)
        assert not initial["issues"] and initial["state"] == "draft"
        current = dict(intent="resolve_issue", transaction_id=tid, expected_revision=initial["row_revision"], patch={})
        first = issue("unknown")
        second = issue("second")
        command = dict(current, issue_resolutions=[choose(first)])
        assert all("create_independent" in i["allowed_resolutions"] for i in record(tid)["issues"])
        mutation("plans",dict(command,intent="finalize_draft"),status=422)
        mutation("plans",dict(current,issue_resolutions=[dict(choose(first),resolution="keep_existing")]),status=422)
        multiple = mutation("plans",dict(current,issue_resolutions=[choose(first),choose(second)]))
        assert multiple["summary"]["create_independent"] == 1 and multiple["summary"]["resolve_issue"] == 2
        unbound = mutation("plans",command)
        save(unbound,"independent-partial")
        assert sql(f"SELECT count(*) FROM cash_source_bindings WHERE transaction_id={tid}") == "0"
        assert [i["issue_id"] for i in record(tid)["issues"]] == [second]
        save(multiple,"independent-stale",409)
        command = dict(current,issue_resolutions=[choose(second)])
        stale = mutation("plans",command)
        bind(tid, "verified-user")
        save(stale,"independent-binding",409)
        stale = mutation("plans",command)
        sql(f"UPDATE cash_source_bindings SET created_at='2019-01-01 00:00:00' WHERE transaction_id={tid}")
        save(stale,"independent-recreated",409)
        stale = mutation("plans",command)
        bind(other, "other-user")
        assert not record(tid)["issues"][0]["allowed_resolutions"]
        mutation("plans",command,status=422)
        save(stale,"independent-taken",409)
        sql(f"DELETE FROM cash_source_bindings WHERE transaction_id={other} AND source_scope_key='other-user'")
        stale = mutation("plans",command)
        sql(f"""INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
                VALUES('{workspace}',{second},{other},1)""")
        save(stale,"independent-candidates",409)
        doc = "a"*64
        pages = dict(document_key=doc, page_total=2, page_fingerprints={"1":"b"*64})
        def change_pages(value):
            body = json.dumps(value)
            sql(f"UPDATE cash_source_bindings SET coverage='{body}' WHERE transaction_id={tid} AND identity_kind='provider_id'")
        change_pages(pages)
        file_scope = hashlib.sha256(json.dumps(["source-document-v1","alipay","v1",doc],separators=(",",":")).encode()).hexdigest()
        sql(f"""INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,
            source_scope_key,identity_kind,identity_key,identity_strength,strategy_version,coverage,created_at,updated_at)
            VALUES('{workspace}',{tid},'alipay','file_local','{file_scope}','file_occurrence','occurrence','file_local','v1',
                   '{json.dumps(pages)}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        stale = mutation("plans",command)
        for bad in (dict(pages,page_fingerprints={"1":"c"*64}),dict(pages,page_total=0),{"unrecognized":True},
                    {"filters":[]}, {"filters":{"status":1}}, {"complete":123}, {"start_inclusive":{}},
                    dict(pages,end_inclusive=[])):
            change_pages(bad)
            assert not record(tid)["issues"][0]["allowed_resolutions"]
            mutation("plans",command,status=422)
            save(stale,"independent-pages",409)
        change_pages(pages)
        def expense():
            values = page(start_index=0,filters={"counterparty":"待选草稿"})
            return sum(Decimal(c["expense"]) for m in values["monthly_summaries"] for c in m["currencies"])
        assert expense()==0
        for finalize in (False, True):
            if finalize:
                command = dict(current,intent="finalize_draft",issue_resolutions=[choose(issue("new-proof"))])
            before = record(tid)
            key = "independent-posted" if finalize else "independent-draft"
            plan = mutation("plans",command)
            assert plan["can_commit"] and plan["summary"]["create_independent"]==1
            item = mutation(path_of(plan)+"/items/"+tid)
            assert item["members"][0]["transaction_id"] == tid and record(tid)==before
            seq = sql("SELECT ledger_seq FROM workspaces")
            sql("""CREATE FUNCTION abort_identity() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'receipt failure'; END; $$;
                    CREATE TRIGGER abort_identity BEFORE INSERT ON cash_mutation_receipts FOR EACH ROW EXECUTE FUNCTION abort_identity();"""
                if pg else """CREATE TRIGGER abort_identity BEFORE INSERT ON cash_mutation_receipts
                    BEGIN SELECT RAISE(ABORT,'receipt failure'); END;""")
            try:
                save(plan,key,503)
            finally:
                sql("DROP TRIGGER abort_identity ON cash_mutation_receipts; DROP FUNCTION abort_identity()" if pg else "DROP TRIGGER abort_identity;")
            assert record(tid)==before and sql("SELECT ledger_seq FROM workspaces")==seq and expense()==0
            receipt = save(plan,key)
            assert receipt==save(plan,key) and receipt["summary"]["resolved_issues"]==1
            assert expense()==(-100 if finalize else 0)
            assert "private-origin" not in str(receipt) and "verified-user" not in str(receipt)
            result = record(tid)
            assert not result["issues"] and result["state"] == ("posted" if finalize else "draft")
            assert result["fields"]["components"] == initial["fields"]["components"]
            assert sql(f"SELECT source_scope_key FROM cash_source_bindings WHERE transaction_id={tid} AND source_scope_kind='account'")=="verified-user"
            assert sql(f"SELECT source_scope_key FROM cash_source_bindings WHERE transaction_id={tid} AND source_scope_kind='file_local'")==file_scope
            capture_response(key, before=before, request=command, plan=plan, item=item, key=key,
                             receipt=receipt, after=result, finalize=finalize)
        print("身份草稿保留原流水、绑定、问题、重放及转正式通过")

    def verify_receipt_pages(receipt,key,tid):
        rid = receipt["receipt_id"]
        root = "receipts/"+rid
        assert mutation(root)==receipt
        assert mutation("receipts/by-key?key="+key)==receipt
        sql(f"""INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,transaction_id,relation_id,code)
               VALUES('{workspace}','{rid}','row','ignored','skipped',NULL,NULL,'source_update_pending'),
                     ('{workspace}','{rid}','row','another','updated','{tid}',NULL,NULL),
                     ('{workspace}','{rid}','relation','linked','confirmed','{tid}','9007199254740993',NULL),
                     ('{workspace}','{rid}','relation','unlinked','removed',NULL,'9007199254740994',NULL)""")
        projection = sql(f"SELECT entry_id FROM cash_entry_members WHERE transaction_id={tid}")
        refs = [dict(transaction_id=tid,projection_id="cash-entry:"+projection)]
        seq = int(sql("SELECT ledger_seq FROM workspaces"))
        pages = []
        for kind in ("rows","relations"):
            after = "0"
            first = mutation(root+"/"+kind)
            assert first["next_after"] is None and first["projection_refs"]==refs
            items = []
            while True:
                page = mutation(f"{root}/{kind}?after={after}&limit=1")
                pages.append(dict(kind=kind,after=after,page=page))
                row, = page["items"]
                assert row["result_kind"]==kind[:-1] and int(row["result_id"])>int(after)
                assert page["projection_version"]==seq
                assert page["projection_refs"]==(refs if row["transaction_id"] else [])
                if row["code"]:
                    assert row["message"]
                items.append(row)
                if page["next_after"] is None:
                    break
                assert page["next_after"]==row["result_id"]
                after = row["result_id"]
            assert len(items)==(3 if kind=="rows" else 2) and items==first["items"]
        for query in ("limit=0","limit=201","limit=2&limit=2","after=-1","after=01","after=9223372036854775808","before=1"):
            mutation(root+"/rows?"+query,status=400)
        assert mutation(root+"/rows?after=9223372036854775807")["items"]==[]
        mutation("receipts/unavailable/rows",status=404)
        original = sql(f"SELECT user_id FROM cash_mutation_receipts WHERE id='{rid}'")
        sql(f"UPDATE cash_mutation_receipts SET user_id='another-user' WHERE id='{rid}'")
        try:
            mutation(root,status=403)
            mutation(root+"/rows",status=403)
            mutation(root+"/relations",status=403)
        finally:
            sql(f"UPDATE cash_mutation_receipts SET user_id='{original}' WHERE id='{rid}'")
        if pg:
            for path, table in [(root,"cash_mutation_receipts"),("receipts/by-key?key="+key,"cash_mutation_receipts"),
                                (root+"/rows","cash_mutation_results"),(root+"/relations","cash_mutation_results")]:
                deny_during_read(table,lambda: mutation(path,status=403))
        large = dict(receipt,summary=dict(merged_draft=2147483648))
        def replace(summary):
            sql(f"UPDATE cash_mutation_receipts SET result_summary='{json.dumps(summary)}' WHERE id='{rid}'")
        replace(large)
        try:
            large_response = mutation(root)
            assert large_response==large
        finally:
            replace(receipt)
        capture_response("receipt-pages",key=key,receipt=receipt,large=large_response,pages=pages)

    def verify_merge(template, posted, uncertain=False):
        label = ("merge-posted" if posted else "merge-draft") + ("-uncertain" if uncertain else "")

        def create(role, finalize):
            order = label+"-"+role
            template_path = Path(temp)/(order+".csv")
            template_path.write_text(template.replace("separate-04",order).replace("待选草稿",order))
            cli("import","run",str(template_path),"--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
            tid = sql(f"SELECT id FROM cash_transactions WHERE counterparty='{order}'")
            item = record(tid)
            split = [dict(p,amount=v) for p,v in zip(item["fields"]["components"],["-40","-60"])]
            cmd = dict(intent="finalize_draft" if finalize else "save_draft",transaction_id=tid,
                       expected_revision=item["row_revision"],patch=dict(components=split,note=role))
            save(mutation("plans",cmd),order)
            return record(tid)

        target = create("target",posted)
        source = create("source",False)
        tid, sid = target["transaction_id"], source["transaction_id"]
        revision = target["row_revision"]
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
            VALUES('{workspace}',{sid},'ambiguous','source_identity_ambiguous','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        issue = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={sid} AND issue_key='ambiguous'")
        sql(f"""INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
            VALUES('{workspace}',{issue},{tid},{revision})""")
        sql(f"""INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,
            identity_kind,identity_key,identity_strength,stable_evidence_key,strategy_version,coverage,created_at,updated_at)
            VALUES('{workspace}',{sid},'alipay','account','buyer','provider_id','{label}','provider','{label}','v1',
                   '{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        before = record(sid)
        choice = dict(issue_id=issue,expected_issue_revision=1,resolution="merge_into",
                      target_transaction_id=tid,expected_target_revision=revision)
        assert "merge_into" in before["issues"][0]["allowed_resolutions"], before["issues"]
        command = dict(intent="resolve_issue",transaction_id=sid,expected_revision=source["row_revision"],
                       patch=dict(note=""),issue_resolutions=[choice])
        mutation("plans",dict(command,patch={}),status=422)
        mutation("plans",dict(command,intent="finalize_draft"),status=400)
        mutation("plans",dict(command,issue_resolutions=[dict(choice,expected_target_revision=revision-1)]),status=409)
        mutation("plans",dict(command,issue_resolutions=[dict(choice,target_transaction_id=sid)]),status=400)
        stale = mutation("plans",command)
        sql(f"UPDATE cash_source_bindings SET revision=revision+1 WHERE transaction_id={sid}")
        save(stale,label+"-changed",409)
        sql(f"UPDATE cash_transactions SET amount='-101' WHERE id={sid}")
        mutation("plans",command,status=422)
        sql(f"UPDATE cash_transactions SET amount='-100' WHERE id={sid}")
        sql(f"UPDATE cash_source_bindings SET revision=9223372036854775807 WHERE transaction_id={sid}")
        mutation("plans",command,status=422)
        sql(f"UPDATE cash_source_bindings SET revision=2 WHERE transaction_id={sid}")
        part = source["fields"]["components"][0]
        cid = part["component_id"]
        if uncertain:
            if posted:
                sql(f"UPDATE cash_transaction_components SET amount=NULL WHERE id={cid}")
            else:
                sql(f"""UPDATE cash_transaction_components SET amount='-50',account_id={part['account_id']}
                        WHERE cash_transaction_id IN ({sid},{tid})""")
            parent = sql("SELECT id FROM cash_transactions WHERE counterparty='待选草稿'")
            sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id,decision_group_id)
                    VALUES('{workspace}','refund_offset',{parent},{parent},'{label}');
                    INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                        expected_row_revision,evidence,validity)
                    SELECT '{workspace}',id,{sid},{cid},{source['row_revision']},'{{}}','valid'
                    FROM transaction_relations WHERE decision_group_id='{label}'""")
            if posted:
                second = source["fields"]["components"][1]["component_id"]
                sql(f"""INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                          expected_row_revision,evidence,validity)
                        SELECT '{workspace}',id,{sid},{second},{source['row_revision']},'{{}}','valid'
                        FROM transaction_relations WHERE decision_group_id='{label}'""")
            source, target = record(sid), record(tid)
            original = source["fields"]["components"]
            assert "merge_into" in source["issues"][0]["allowed_resolutions"]
            assert target["fields"]["components"] and len(original)==2
            plan = mutation("plans",command)
            assert plan["can_commit"] and plan["items"][0]["confirmation_status"]=="pending"
            detail = mutation(path_of(plan)+"/items/"+tid)
            assert detail["members"][0]["fields"]["components"]==target["fields"]["components"]
            assert any(i["code"]=="source_update_pending" for i in detail["issues"])
            receipt = save(plan,label)
            assert receipt["retained_transaction_id"]==tid and save(plan,label)==receipt
            record(sid,404)
            after = record(tid)
            assert after["fields"]==target["fields"] and after["state"]==target["state"]
            pending, = [i for i in after["issues"] if "components" in i["pending_fields"]]
            assert pending["allowed_resolutions"]==["keep_existing"]
            assert pending["pending_fields"]["components"]==[{k:v for k,v in p.items() if k!="component_id"} for p in original]
            assert sql(f"""SELECT count(*) FROM cash_relation_candidates c JOIN transaction_relations r ON r.id=c.relation_id
                      WHERE r.decision_group_id='{label}' AND c.candidate_transaction_id={tid}
                        AND c.candidate_component_id IS NULL AND c.validity='stale'""")=="1"
            if posted:
                expected = target["fields"]["components"][1]["component_id"]
                assert sql(f"""SELECT count(*) FROM cash_relation_candidates c JOIN transaction_relations r ON r.id=c.relation_id
                          WHERE r.decision_group_id='{label}' AND c.candidate_transaction_id={tid}
                            AND c.candidate_component_id={expected} AND c.validity='stale'""")=="1"
            keep = dict(issue_id=pending["issue_id"],expected_issue_revision=pending["revision"],resolution="keep_existing")
            resolve = dict(intent="resolve_issue",transaction_id=tid,expected_revision=after["row_revision"],
                           issue_resolutions=[keep],patch={})
            save(mutation("plans",resolve),label+"-keep")
            kept = record(tid)
            assert kept["state"]==target["state"] and kept["fields"]==target["fields"]
            assert all(i["issue_id"]!=pending["issue_id"] for i in kept["issues"])
            sql(f"DELETE FROM transaction_relations WHERE decision_group_id='{label}'")
            print("无法唯一对应时保留父引用、原支付项及目标分摊通过",label)
            return
        sql(f"UPDATE cash_transaction_components SET amount='-41' WHERE id={cid}")
        mutation("plans",command,status=422)
        sql(f"UPDATE cash_transaction_components SET amount='{part['amount']}' WHERE id={cid}")
        for parent,number in ((sid,"1234"),(tid,"8888")):
            sql(f"""UPDATE cash_transactions SET counterparty_account='{number}',counterparty_account_attrs='["tail"]'
                    WHERE id={parent}""")
        outsider = sql("SELECT id FROM cash_transactions WHERE counterparty='待选草稿'")
        digest = sql(f"SELECT substr(record_id,13) FROM cash_transactions WHERE id={sid}")
        stale = mutation("plans",command)
        sql(f"""INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,
                 identity_kind,identity_key,identity_strength,strategy_version,coverage,created_at,updated_at)
                 VALUES('{workspace}',{outsider},'alipay','file_local','import-record-v1','file_occurrence','{digest}',
                        'file_local','import-record-v1','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        mutation("plans",command,status=422)
        save(stale,label+"-alias",409)
        sql(f"DELETE FROM cash_source_bindings WHERE transaction_id={outsider} AND identity_key='{digest}'")
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
            VALUES('{workspace}',{outsider},'{label}','source_identity_ambiguous','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        reverse = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={outsider} AND issue_key='{label}'")
        def attach(parent):
            sql(f"""INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
                VALUES('{workspace}',{reverse},{parent},1)""")
        stale = mutation("plans",command)
        attach(sid)
        save(stale,label+"-reverse",409)
        if posted:
            attach(tid)
        stale = mutation("plans",command)
        sql(f"UPDATE cash_issue_candidates SET candidate_transaction_id={outsider} WHERE issue_id={issue}")
        save(stale,label+"-choice",409)
        mutation("plans",command,status=409)
        sql(f"UPDATE cash_issue_candidates SET candidate_transaction_id={tid} WHERE issue_id={issue}")
        target = record(tid)
        for parent in (sid,tid):
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                VALUES('{workspace}',{parent},'same','source_update_pending','{{"note":"{parent}"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        group = label+"-external"
        sibling = sql(f"SELECT min(id) FROM cash_transactions WHERE deleted_at IS NULL AND id NOT IN ({sid},{tid},{outsider})")
        sql(f"""INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id,decision_group_id)
                VALUES('{workspace}','refund_offset',{outsider},{outsider},'{group}'),
                      ('{workspace}','refund_offset',{sibling},{sibling},'{group}')""")
        relation = sql(f"SELECT id FROM transaction_relations WHERE decision_group_id='{group}' AND primary_transaction_id={outsider}")
        target_cid = next(item["component_id"] for item in target["fields"]["components"] if item["amount"]==part["amount"])
        def candidate(parent,component):
            sql(f"""INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,candidate_component_id,
                    expected_row_revision,evidence,validity) VALUES('{workspace}',{relation},{parent},{component},1,'{{"proof":1}}','valid')""")
            return sql(f"SELECT MAX(id) FROM cash_relation_candidates WHERE relation_id={relation}")
        moved_id = candidate(sid,cid)
        parent_id = candidate(sid,"NULL")
        stale = mutation("plans",command)
        sql(f"UPDATE transaction_relations SET row_revision=row_revision+1 WHERE decision_group_id='{group}' AND primary_transaction_id={sibling}")
        save(stale,label+"-group",409)
        stale = mutation("plans",command)
        sql(f"""UPDATE cash_relation_candidates SET evidence='{{"proof":2}}' WHERE id={moved_id}""")
        save(stale,label+"-proof",409)
        kept_id = candidate(tid,target_cid)
        mutation("plans",command,status=422)
        sql(f"""UPDATE cash_relation_candidates SET evidence='{{"proof":1}}' WHERE id={moved_id}""")
        if posted:
            sql(f"""UPDATE cash_relation_candidates SET evidence='{{"proof": [1, {{"key":9007199254740993.000000000000000001}}], "checked":true}}'
                     WHERE id={kept_id};
                    UPDATE cash_relation_candidates SET evidence='{{"checked":true,"proof":[1.0,{{"key":9007199254740993.000000000000000002}}]}}'
                     WHERE id={moved_id}""")
            mutation("plans",command,status=422)
            sql(f"""UPDATE cash_relation_candidates SET evidence='{{"checked":true,"proof":[1.0,{{"key":9007199254740993.000000000000000001}}]}}'
                     WHERE id={moved_id}""")
        if not posted:
            sql(f"DELETE FROM cash_relation_candidates WHERE id={kept_id}")
            kept_id = moved_id
        def reverse_state():
            return sql(f"SELECT COUNT(*) FROM cash_relation_candidates WHERE relation_id={relation} AND candidate_transaction_id={sid} AND validity='valid'")
        sql(f"UPDATE cash_relation_candidates SET expected_row_revision={source['row_revision']} WHERE id={moved_id}")
        inspect = dict(intent="maintain_relations",transaction_id=sid,expected_revision=source["row_revision"],
                       patch={},member_patches=[],relation_choices=[])
        view = mutation("plans",inspect)
        assert not view["can_commit"] and not view["summary"]
        current, = view["items"]
        assert current["anticipated_state"]=="draft" and not current["statistics_eligible"]
        assert not current["detail_available"]
        save(view,label+"-inspection",409)
        mutation("plans",dict(inspect,expected_revision=source["row_revision"]+1),status=409)
        assert reverse_state()=="2"
        if not posted:
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                    VALUES('{workspace}',{sid},'selected','source_update_pending','{{"note":"excluded"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            selected = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={sid} AND issue_key='selected'")
            other_issue = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={tid} AND issue_key='same'")
            keep = dict(issue_id=selected,expected_issue_revision=1,resolution="keep_existing")
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                    VALUES('{workspace}',{sid},'selected-second','source_update_pending','{{"note":"excluded too"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            second_issue = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={sid} AND issue_key='selected-second'")
            second_keep = dict(keep,issue_id=second_issue)
            command = dict(command,issue_resolutions=[keep,choice,second_keep])
            view = mutation("plans",command)
            assert view["summary"]["resolve_issue"]==3
            patches=[dict(transaction_id=parent,patch=dict(amount="-101")) for parent in (sid,tid)]
            mutation("plans",dict(command,member_patches=patches),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice],member_patches=patches),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice,dict(keep,resolution="create_independent")]),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice,choice]),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice,dict(choice,issue_id=selected)]),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice,keep,keep]),status=400)
            mutation("plans",dict(command,issue_resolutions=[choice,dict(keep,issue_id=other_issue)]),status=409)
            mutation("plans",dict(command,issue_resolutions=[choice,dict(keep,expected_issue_revision=2)]),status=409)
            sql(f"""UPDATE cash_transaction_issues SET pending_fields='{{"note":"changed"}}' WHERE id={selected}""")
            save(view,label+"-modified",409)
            adopt = dict(keep,resolution="apply_source")
            command = dict(command,issue_resolutions=[adopt,choice,second_keep])
            def change_update(data):
                sql(f"UPDATE cash_transaction_issues SET pending_fields='{json.dumps(data)}' WHERE id={selected}")
            change_update(dict(counterparty="new merchant"))
            first = mutation("plans",command)
            assert first["items"][0]["display"]["counterparty"]=="new merchant"
            for bad in [dict(amount="-101"),dict(components=[]),dict(counterparty_account="alone"),
                        dict(category_id="missing"),dict(note="new",_source_payload_present=True)]:
                change_update(bad)
                mutation("plans",command,status=422)
            change_update(dict(counterparty="updated merchant"))
            save(first,label+"-adopt-modified",409)
            mutation("plans",dict(command,issue_resolutions=[choice,dict(adopt,issue_id=other_issue)]),status=409)
            both = dict(command,issue_resolutions=[choice,adopt,dict(second_keep,resolution="apply_source")])
            sql(f"""UPDATE cash_transaction_issues SET pending_fields='{{"counterparty":"other"}}' WHERE id={second_issue}""")
            mutation("plans",both,status=422)
            fixed = mutation("plans",dict(both,patch=dict(note="",counterparty="explicit")))
            assert fixed["items"][0]["display"]["counterparty"]=="explicit"
            manual = sql(f"SELECT manual_fields FROM cash_entries WHERE root_transaction_id={tid}")
            sql(f"""UPDATE cash_entries SET manual_fields='["note","counterparty"]' WHERE root_transaction_id={tid}""")
            protected = mutation("plans",command)
            original_party = target["entry"]["fields"]["counterparty"]
            assert protected["items"][0]["display"]["counterparty"]==original_party
            diff, = [d for d in mutation(path_of(protected)+"/items/"+tid)["field_diffs"] if d["field"]=="counterparty"]
            assert diff==dict(transaction_id=tid,field="counterparty",current=original_party,incoming="updated merchant",
                              effective=original_party,resolution="protected")
            assert dict(kind="field_value_changed",reference=tid,field="counterparty") in protected["additional_effects"]
            sql(f"UPDATE cash_entries SET manual_fields='{manual}' WHERE root_transaction_id={tid}")
            save(protected,label+"-protection",409)
            sql(f"""UPDATE cash_entries SET counterparty_account='**0001',counterparty_account_attrs='["masked"]',
                    manual_fields='["note","counterparty_account"]' WHERE root_transaction_id={sid}""")
        else:
            fields=dict(counterparty_account="**1234",counterparty_account_attrs=["masked"],counterparty="merchant")
            sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
                    VALUES('{workspace}',{sid},'account-change','source_update_pending','{json.dumps(fields)}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
            sql(f"""UPDATE cash_entries SET counterparty='',manual_fields='["note","counterparty"]' WHERE root_transaction_id={sid}""")
            selected = sql(f"SELECT id FROM cash_transaction_issues WHERE transaction_id={sid} AND issue_key='account-change'")
            adopt = dict(issue_id=selected,expected_issue_revision=1,resolution="apply_source")
            command = dict(command,patch=dict(note="",counterparty_account="**5678"),issue_resolutions=[choice,adopt])
            # 仅有一侧保护账号时，明确清空和沿用受保护账号都应保持属性成对。
            def account_state(parent,account,attrs,manual):
                sql(f"""UPDATE cash_entries SET counterparty_account='{account}',counterparty_account_attrs='{json.dumps(attrs)}',
                      manual_fields='{json.dumps(manual)}' WHERE root_transaction_id={parent}""")
            clear = dict(counterparty_account="",counterparty_account_attrs=[])
            sql(f"UPDATE cash_transaction_issues SET pending_fields='{json.dumps(clear)}' WHERE id={selected}")
            source_flags = ["note","counterparty"]
            account_state(sid,"**5678",["masked"],source_flags+["counterparty_account"])
            inherited = mutation("plans",dict(command,patch=dict(note="")))
            saved = inherited["items"][0]["display"]
            assert saved["counterparty_account"]=="**5678" and saved["counterparty_account_attrs"]==["masked"]
            account_state(sid,"",[],source_flags)
            account_state(tid,"**5678",["masked"],["note","counterparty_account"])
            cleared = mutation("plans",dict(command,patch=dict(note="",counterparty_account="")))
            saved = cleared["items"][0]["display"]
            assert saved["counterparty_account"]=="" and saved["counterparty_account_attrs"]==[]
            account_state(tid,"",[],["note"])
            sql(f"UPDATE cash_transaction_issues SET pending_fields='{json.dumps(fields)}' WHERE id={selected}")
            corrected = mutation("plans",command)
            shown, = corrected["items"]
            assert shown["display"]["counterparty_account"]=="**5678"
            assert shown["display"]["counterparty_account_attrs"]==["masked"]
            assert shown["display"]["counterparty"]==""
        before, original = record(sid), record(tid)
        seq = int(sql("SELECT ledger_seq FROM workspaces"))
        plan = mutation("plans",command)
        assert plan["can_commit"] and plan["summary"]["merge_draft"] == 1
        item, = plan["items"]
        assert item["display"]["note"] == "" and item["anticipated_state"] == target["state"]
        assert any(e["kind"]=="new_attention" and e["reference"]==tid for e in plan["additional_effects"])
        detail = mutation(path_of(plan)+"/items/"+item["preview_item_id"])
        merged = cli("cash", "plan", plan["plan_id"], "--item", item["preview_item_id"], "--json")
        assert merged["entry"] == detail["entry"]
        member, = detail["members"]
        assert merged["members"][0]["row_revision"] == str(member["row_revision"])
        assert member["transaction_id"] == tid and record(sid)==before and record(tid)==original
        assert item["display"]["occurred_at"]==member["fields"]["occurred_at"]==target["fields"]["occurred_at"]
        sql("""CREATE FUNCTION abort_merge() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'receipt failure'; END; $$;
                CREATE TRIGGER abort_merge BEFORE INSERT ON cash_mutation_receipts FOR EACH ROW EXECUTE FUNCTION abort_merge();"""
            if pg else """CREATE TRIGGER abort_merge BEFORE INSERT ON cash_mutation_receipts
                BEGIN SELECT RAISE(ABORT,'receipt failure'); END;""")
        try:
            save(plan,label,503)
        finally:
            sql("DROP TRIGGER abort_merge ON cash_mutation_receipts; DROP FUNCTION abort_merge()" if pg else "DROP TRIGGER abort_merge;")
        assert record(sid)==before and record(tid)==original and seq==int(sql("SELECT ledger_seq FROM workspaces"))
        assert reverse_state()=="2"
        receipt = save(plan,label)
        assert receipt["summary"]["resolved_issues"]==len(command["issue_resolutions"])==plan["summary"]["resolve_issue"]
        if not posted:
            assert sql(f"SELECT count(*) FROM cash_transaction_issues WHERE id IN ({selected},{second_issue})")=="0"
        assert receipt["retained_transaction_id"] == tid and receipt["summary"]["merged_draft"]==1
        assert save(plan,label)==receipt and seq+1==int(sql("SELECT ledger_seq FROM workspaces"))
        record(sid,404)
        result = record(tid)
        assert result["row_revision"]==revision+1 and result["state"]==target["state"]
        assert result["fields"] == target["fields"] and result["entry"]["fields"]["note"]==""
        assert result["entry"]["fields"] == detail["entry"]["fields"]
        if not posted:
            assert result["entry"]["fields"]["counterparty"]=="updated merchant"
            assert not any("counterparty" in i["pending_fields"] for i in result["issues"])
            assert result["entry"]["fields"]["counterparty_account"]=="**0001"
            assert result["entry"]["fields"]["counterparty_account_attrs"]==["masked"]
            assert set(result["entry"]["manual_fields"])=={"note","counterparty_account"}
        assert {i["pending_fields"].get("note") for i in result["issues"] if i["code"]=="source_update_pending"} >= {sid,tid}
        accounts = [i for i in result["issues"] if "counterparty_account" in i["pending_fields"]]
        if posted:
            assert not accounts
            saved_entry = result["entry"]
            assert saved_entry["fields"]["counterparty"]==""
            assert saved_entry["fields"]["counterparty_account"]=="**5678"
            assert saved_entry["fields"]["counterparty_account_attrs"]==["masked"]
            assert set(saved_entry["manual_fields"])=={"counterparty_account","note","counterparty"}
            assert sql(f"SELECT count(*) FROM cash_transaction_issues WHERE id={selected}")=="0"
        else:
            pending, = accounts
            assert pending["pending_fields"]["counterparty_account_attrs"]==["tail"] and "apply_source" in pending["allowed_resolutions"]
        assert sql(f"SELECT COUNT(*) FROM cash_issue_candidates WHERE issue_id={reverse}")== "1"
        assert sql(f"SELECT candidate_transaction_id FROM cash_issue_candidates WHERE issue_id={reverse}")==tid
        assert sql(f"SELECT revision FROM cash_transaction_issues WHERE id={reverse}")=="2"
        assert sql(f"SELECT manual_fields FROM cash_entries WHERE root_transaction_id={tid}").find('"note"')>=0
        assert sql(f"SELECT transaction_id FROM cash_source_bindings WHERE identity_key='{label}'")==tid
        assert sql(f"SELECT COUNT(*) FROM cash_entry_members WHERE transaction_id={sid}")=="0"
        assert sql(f"SELECT count(*) FROM cash_relation_candidates WHERE relation_id={relation}")=="2"
        assert sql(f"SELECT count(*) FROM cash_relation_candidates WHERE relation_id={relation} AND candidate_transaction_id={tid} AND validity='stale'")=="2"
        assert sql(f"SELECT candidate_component_id FROM cash_relation_candidates WHERE id={kept_id}")==target_cid
        assert sql(f"SELECT count(*) FROM cash_relation_candidates WHERE id={parent_id} AND candidate_component_id IS NULL AND expected_row_revision={revision}")=="1"
        assert sql(f"SELECT count(*) FROM transaction_relations WHERE decision_group_id='{group}' AND active AND state='draft'")=="2"
        capture_response(label,before=before,request=command,plan=plan,item=detail,key=label,receipt=receipt,after=result)
        if posted:
            verify_receipt_pages(receipt,label,tid)
        repeated = cli("import","preview",str(Path(temp)/(label+"-source.csv")),
                       "--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
        assert repeated["total"]==0 and not repeated["items"],repeated
        processed, = cli("import","processing",repeated["batch_id"])["items"]
        # 原文件缺少分摊金额，当前流水已填金额，两者不能视为逐项相同。
        assert processed["issue"]=="existing_identity_conflict",processed
        sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE id={tid}")
        try:
            if posted:
                deleted = mutation("receipts/"+receipt["receipt_id"]+"/relations")
                assert deleted["items"] and deleted["projection_refs"]==[]
            available = cli("import","preview",str(Path(temp)/(label+"-source.csv")),
                            "--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
            assert available["total"]==1
        finally:
            sql(f"UPDATE cash_transactions SET deleted_at=NULL WHERE id={tid}")
        if not posted:
            choices=[dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="keep_existing")
                     for issue in result["issues"] if issue["code"]=="source_update_pending"]
            finish=dict(intent="finalize_draft",transaction_id=tid,expected_revision=result["row_revision"],
                        issue_resolutions=choices,patch={})
            sql(f"UPDATE cash_relation_candidates SET validity='valid' WHERE id={kept_id}")
            mutation("plans",finish,status=409)
            sql(f"UPDATE cash_relation_candidates SET validity='stale' WHERE id={kept_id}")
            save(mutation("plans",finish),label+"-finish")
            assert record(tid)["state"]=="posted"
            assert sql(f"SELECT candidate_component_id FROM cash_relation_candidates WHERE id={kept_id}")==target_cid
        sql(f"DELETE FROM transaction_relations WHERE decision_group_id='{group}'")
        print("身份草稿合并、保留目标、失败恢复及重放通过",label)

    def verify_finalization():
        target = after["transaction_id"]
        saved_draft = record(target)
        revision = saved_draft["row_revision"]
        before_seq = int(sql("SELECT ledger_seq FROM workspaces"))
        final = dict(change,intent="finalize_draft",expected_revision=revision,patch={})
        def invalid_parts(part1,part2):
            return dict(final,patch=dict(components=[dict(parts[0],amount=part1),dict(parts[1],amount=part2)]))
        for invalid in (invalid_parts("-130","30"),invalid_parts("-40",None),invalid_parts("-40","-59.999999999999999999")):
            mutation("plans",invalid,status=422)
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,created_at,updated_at)
               VALUES('{workspace}',{target},'blocked-source','source_update_pending','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        try:
            mutation("plans",final,status=422)
        finally:
            sql(f"DELETE FROM cash_transaction_issues WHERE transaction_id={target} AND issue_key='blocked-source'")
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
               VALUES('{workspace}',{target},'source-fields','allocation_missing','{{"note":"账单备注"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        try:
            mutation("plans",final,status=422)
        finally:
            sql(f"DELETE FROM cash_transaction_issues WHERE transaction_id={target} AND issue_key='source-fields'")
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
               VALUES('{workspace}',{target},'empty-fields','allocation_missing','{{ }}','null','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        saved_draft = record(target)
        proposal = mutation("plans",invalid_parts("-50","-50"))
        preview, = proposal["items"]
        assert preview["anticipated_state"] == "posted" and preview["statistics_eligible"] and preview["attention_reasons"] == []
        assert proposal["summary"] == {"finalize_draft":1} and proposal["item_counts"] == {"confirmed":1,"pending":0}
        assert not proposal["additional_effects"] and proposal["can_commit"]
        sql(f"UPDATE accounts SET active=false WHERE id={parts[1]['account_id']}")
        try:
            save(proposal,"unavailable-account",409)
            assert mutation("resolve",dict(plan_id=proposal["plan_id"],idempotency_key="unavailable-account"))["status"] == "not_committed"
        finally:
            sql(f"UPDATE accounts SET active=true WHERE id={parts[1]['account_id']}")
        save(proposal,"unavailable-account",409)
        plan = mutation("plans",final)
        def expense():
            report = page(start_index=0,filters={"counterparty":"商店"})
            return sum(Decimal(curr["expense"]) for month in report["monthly_summaries"] for curr in month["currencies"])
        old_expense = expense()
        assert record(target) == saved_draft and int(sql("SELECT ledger_seq FROM workspaces")) == before_seq
        sql("""CREATE FUNCTION abort_final() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'final results failed'; END; $$;
               CREATE TRIGGER abort_final BEFORE INSERT ON cash_mutation_results
               FOR EACH ROW EXECUTE FUNCTION abort_final();""" if pg else
            """CREATE TRIGGER abort_final BEFORE INSERT ON cash_mutation_results
               BEGIN SELECT RAISE(ABORT,'final results failed'); END;""")
        try:
            save(plan,"finalize",503)
        finally:
            sql("DROP TRIGGER abort_final ON cash_mutation_results; DROP FUNCTION abort_final();" if pg
                else "DROP TRIGGER abort_final;")
        assert record(target) == saved_draft and int(sql("SELECT ledger_seq FROM workspaces")) == before_seq
        posted = save(plan,"finalize")
        assert posted == save(plan,"finalize") == mutation("receipts/by-key?key=finalize")
        assert posted["pending_item_count"] == posted["needs_attention_count"] == 0
        assert posted["summary"] == {"finalized_draft":1} and posted["retained_transaction_id"] == target
        assert int(posted["ledger_seq"]) == before_seq+1 == int(sql("SELECT ledger_seq FROM workspaces"))
        current = record(target)
        assert current["state"] == "posted" and current["confirmation_status"] == "confirmed" and not current["issues"]
        assert current["row_revision"] == revision+1 and current["fields"]["components"] == parts
        assert current["fields"]["source_payload"] == saved_draft["fields"]["source_payload"]
        assert expense() == old_expense-100
        mutation("plans",dict(final,expected_revision=revision+1),status=409)
        assert sql("SELECT outcome FROM cash_mutation_results WHERE receipt_id='"+posted["receipt_id"]+"'") == "finalized_draft"
        another = Path(temp)/"another.csv"
        another.write_text("""支付宝账号：test@example.invalid
交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
2025-01-03 12:00:00,购物,新分摊商店,组合,支出,100,余额&花呗,交易成功,final-split-02,,
""",encoding="utf-8")
        cli("import","run",str(another),"--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
        next_target = sql("SELECT id FROM cash_transactions WHERE counterparty='新分摊商店'")
        sql(f"""INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,origin,created_at,updated_at)
               VALUES('{workspace}',{next_target},'final-source','source_update_pending','{{"note":"账单备注"}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""")
        second = record(next_target, capture="draft-record")
        issue, = [i for i in second["issues"] if i["code"] == "source_update_pending"]
        keep = dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="keep_existing")
        assert second["state"] == "draft"
        adopt = dict(keep,resolution="apply_source")
        assert "apply_source" in issue["allowed_resolutions"]
        split = [dict(part,amount=value,account_id=parts[1-index]["account_id"])
                 for index,(part,value) in enumerate(zip(second["fields"]["components"],["-33.1","-66.9"]))]
        together = mutation("plans",dict(final,transaction_id=next_target,expected_revision=second["row_revision"],
                                         patch=dict(components=split),issue_resolutions=[keep]))
        assert together["items"][0]["display"]["accounts"] == ["花呗","零钱"]
        together = mutation("plans",dict(final,transaction_id=next_target,expected_revision=second["row_revision"],
                                         patch=dict(components=split),issue_resolutions=[adopt]))
        assert together["items"][0]["display"]["note"] == "账单备注"
        assert save(together,"post-split")["summary"] == {"finalized_draft":1,"resolved_issues":1}
        updated = record(next_target)
        assert updated["entry"]["fields"]["note"] == "账单备注" and "note" not in updated["entry"]["manual_fields"]
        assert updated["state"] == "posted" and updated["fields"]["components"] == split and not updated["issues"]
        assert expense() == old_expense-200
        verify_keep(next_target,target,"posted")
        verify_apply(next_target)
        verify_public_edit(record(next_target),target)
        verify_clear_source(next_target,"posted")
        verify_source_notes(next_target)
        another.write_text(another.read_text().replace("新分摊商店","原文草稿").replace("final-split-02","clear-raw-03"))
        cli("import","run",str(another),"--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
        verify_clear_source(sql("SELECT id FROM cash_transactions WHERE counterparty='原文草稿'"),"draft")
        assert expense() == old_expense-200
        print("分摊草稿转正式、事项和汇总通过")
        another.write_text(another.read_text().replace("原文草稿","待选草稿").replace("clear-raw-03","separate-04"))
        cli("import","run",str(another),"--map","s1="+parts[0]["account_id"],"--map","s2="+parts[1]["account_id"])
        draft = record(sql("SELECT id FROM cash_transactions WHERE counterparty='待选草稿'"))
        split = [dict(p,amount=v) for p,v in zip(draft["fields"]["components"],["-40","-60"])]
        complete = dict(intent="save_draft", transaction_id=draft["transaction_id"],
                        expected_revision=draft["row_revision"],patch=dict(components=split))
        save(mutation("plans",complete), "complete-before-decision")
        verify_independent(draft["transaction_id"], next_target)
        for posted in (True, False):
            verify_merge(another.read_text(),posted)
            verify_merge(another.read_text(),posted,uncertain=True)
    verify_finalization()
    def verify_manual_edit():
        sql(f"""UPDATE accounts SET active=true,currencies='["CNY"]' WHERE id={account}""")
        other = sql("SELECT id FROM accounts WHERE name='花呗'")
        sql(f"""UPDATE accounts SET active=true,currencies='["CNY","USD"]' WHERE id={other}""")
        add = cli("cash","add","--account",account,"--currency","CNY","--amount=-12.34",
                  "--occurred-at","2025-06-30T15:59:59Z","--type","consumption","--note","跨月手工收支","--json")
        tid = add["receipt"]["retained_transaction_id"]
        current = record(tid)
        entry = current["entry"]
        part, = current["fields"]["components"]
        seq = int(sql("SELECT ledger_seq FROM workspaces"))
        patch = dict(account_id=other,currency="USD",amount="15.8001",record_type="income",
                     record_subtype="not_applicable",occurred_at="2025-06-30T16:00:00.001234Z")
        cmd = dict(intent="edit_entry",transaction_id=tid,expected_revision=current["row_revision"],
                   entry_id=entry["entry_id"],expected_entry_revision=entry["revision"],patch=patch)
        plan = mutation("plans",cmd)
        display = plan["items"][0]["display"]
        assert display["amount"] == "15.8001" and display["currency"] == "USD"
        assert display["accounts"] == ["花呗"] and display["record_type"] == "income"
        for bad in [dict(account_id=account),dict(account_id=None),dict(account_id="99999999"),
                    dict(amount="-15.8"),dict(amount="1e100"),dict(amount="0."+"0"*38+"1"),dict(amount=None),
                    dict(currency="usd"),dict(record_type="invalid"),dict(record_subtype="currency_exchange"),
                    dict(occurred_at="2025-02-29T00:00:00Z"),dict(occurred_at="2025-06-30T16:00:00.0000001Z"),
                    dict(record_origin="import"),dict(components=[part]),
                    dict(occurred_at="2025-06-30T16:00:00.0000010001Z"),
                    dict(components=[[part["component_id"],part["ordinal"],other,"USD","15.8001"]]),
                    dict(components=[dict(part,account_id=other,currency="USD",amount="158001e-4")])]:
            mutation("plans",dict(cmd,patch=dict(patch,**bad)),status=422)
        assert record(tid) == current and int(sql("SELECT ledger_seq FROM workspaces")) == seq
        sql(f"""UPDATE accounts SET currencies='["CNY"]' WHERE id={other}""")
        save(plan,"manual-change",409)
        assert record(tid) == current
        sql(f"""UPDATE accounts SET currencies='["CNY","USD"]' WHERE id={other}""")
        receipt = save(plan,"manual-change")
        assert receipt == save(plan,"manual-change") and int(receipt["ledger_seq"]) == seq+1
        updated = record(tid)
        fields = updated["fields"]
        assert updated["row_revision"] == current["row_revision"]+1
        new_token = updated["entry"]["original_note_token"]
        assert new_token != entry["original_note_token"]
        assert updated["entry"] == dict(entry,original_note_token=new_token)
        assert fields["components"] == [dict(part,account_id=other,currency="USD",amount="15.8001")]
        assert fields["occurred_at"].startswith("2025-06-30T16:00:00.001234")
        assert all(fields[k] == v for k,v in patch.items() if k != "occurred_at")
        assert cli("cash","record",tid,"--json")["record"]["fields"]["amount"] == "15.8001"
        assert not updated["relations"]
        mutation("plans",cmd,status=409)
        cmd.update(expected_revision=updated["row_revision"])
        assert save(mutation("plans",cmd),"manual-repeat")["status"] == "no_changes"
        same = dict(cmd,patch=dict(components=fields["components"]))
        assert save(mutation("plans",same),"manual-same-part")["status"] == "no_changes"
        assert record(tid) == updated
        report = page(start_index=0,filters={"counterparty":"跨月手工收支"})
        assert report["total_count"] == 1
        month, = report["monthly_summaries"]
        assert month["currencies"] == [dict(currency="USD",income="15.8001",expense="0")]
        assert month["month"] == "2025-07"
        together = mutation("plans",dict(cmd,patch=dict(amount="16",note="更改金额和备注")))
        sql("""CREATE FUNCTION abort_money() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'test'; END; $$;
               CREATE TRIGGER abort_money BEFORE UPDATE ON cash_entries FOR EACH ROW EXECUTE FUNCTION abort_money();""" if pg else
            """CREATE TRIGGER abort_money BEFORE UPDATE ON cash_entries BEGIN SELECT RAISE(ABORT,'test'); END;""")
        try:
            save(together,"manual-together",503)
        finally:
            sql("DROP TRIGGER abort_money ON cash_entries; DROP FUNCTION abort_money();" if pg else "DROP TRIGGER abort_money;")
        assert record(tid) == updated and int(sql("SELECT ledger_seq FROM workspaces")) == seq+1
        assert save(together,"manual-together")["summary"] == {"updated_posted":1}
        final = record(tid)
        assert final["entry"]["fields"]["note"] == "更改金额和备注"
        assert final["row_revision"] == updated["row_revision"]+1 and final["entry"]["revision"] == entry["revision"]+1
        assert final["fields"]["components"] == [dict(part,account_id=other,currency="USD",amount="16")]
        print("单账户手工收支财务修改、跨月统计和共同回滚通过")
    verify_manual_edit()
    sql(f"""UPDATE accounts SET active=true, currencies='["CNY"]' WHERE id={account}""")
    assert len({lost_add_response(account,False),lost_add_response(account,True),lost_add_response(account,False,blank=True)}) == 3
    # 来源身份只从文件中已识别的本方账户读取，不能采用对方账号或自带的同名列。
    bank = Path(temp) / "bank.csv"
    bank.write_text("""卡号：6222000100001234
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名,card_number,_source_account_identifier
1,退款,人民币,钞,20260102,28,128,茶馆,6222000100004321/饮品店,9999,other
""", encoding="utf-8")
    saved = cli("import","run",str(bank),"--account-id",account)
    assert saved["confirm"]["inserted"] == 1
    assert all(value not in str(saved) for value in ("6222000100001234","6222000100004321","ccb_debit_refund"))
    info = source_info("ccb_debit","6222000100004321")
    assert info["_source_account_identifier"] == "6222000100001234"
    assert info["source_display_name"] == "建设银行(1234)" and info["card_number"] == "1234"
    assert info["_refund_signal"] == "ccb_debit_refund"
    if os.environ.get("FT_TEST_PDF") == "1":
        from synthetic_pdf import CREDIT, statement
        refund_pdf = Path(temp) / "refund.pdf"
        refund_pdf.write_bytes(statement([*CREDIT[:2],CREDIT[2].replace("借人民币","贷人民币").replace("消费小店","退货小店")]))
        result = cli("import","run",str(refund_pdf),"--account-id",account)
        assert result["confirm"]["inserted"] == 1 and "0000000000000101" not in str(result)
        card = source_info("icbc_credit","0000000000000101")
        assert card["_source_account_identifier"] == card["file_account_key"] == "0000000000000101"
        assert card["source_display_name"] == "工商银行信用卡(0101)" and card["card_number"] == "0101"
        assert card["_is_refund"] is True and card["_refund_signal"] == "icbc_credit_return"
    print("首次导入本方账户、支付方式和退款标记通过")

    def credit_settlement():
        card = str(cli("account","create","--name","信用卡结算")["id"])
        path = Path(temp)/"credit.csv"
        path.write_text("""入账日期,交易卡号,收支,交易币种,交易金额,入账币种,入账金额,账户余额,对方户名,对方账号,摘要,交易场所
2025-01-03 10:00:00,0000000000000101,贷,美元,1.00,人民币,1$2,0,,,退货,甲
2025-01-03 10:xx:01,0000000000000101,贷,美元,1.00,人民币,7.00,0,,,退货,甲
2025-01-03 10:00:01,0000000000000101,,美元,1.00,人民币,7.00,-7.00,,,消费,甲
2025-01-03 10:00:02,0000000000000101,贷,美元,2.00,人民币,-14.00,-21.00,,,退货,乙
2025-01-04 10:00:01,0000000000000202,借,人民币,70.07,美元,10.01,-10.01,,,消费,测试甲
2025-01-05 10:00:01,0000000000000202,贷,美元,2.50,人民币,17.51,17.51,,,退货,测试乙
""",encoding="utf-8")
        out = subprocess.run(["target/debug/ft-cli","--server",base,"import","preview",str(path),"--account-id",card],
                             capture_output=True,text=True,timeout=15)
        assert out.returncode and json.loads(out.stdout)["missing_currencies"] == [
            dict(account_id=int(card),name="信用卡结算",currencies=["USD"])],out.stdout
        cli("account","add-currency",card,"--currency","USD")
        preview = cli("import","preview",str(path),"--account-id",card)
        assert [(i["amount"],i["currency"]) for i in preview["items"]] == [("-10.01","USD"),("17.51","CNY")]
        details = cli("import","processing",preview["batch_id"])["items"]
        assert len(details)==6 and all("account_id" not in r for r in details[:4])
        assert [r["issue"] for r in details if r["state"]=="skipped"] == ["amount_invalid","import_row_time_invalid","direction_unrecognized","direction_conflict"]
        saved = cli("import","confirm",preview["batch_id"],"--idempotency-key","credit-settlement")
        assert (saved["inserted"], saved["drafts"]) == (2,0), saved
        balances = cli("account","show",card,"--json")["balances"]
        assert [(b["currency"],b["balance"]) for b in balances] == [("CNY","17.51"),("USD","-10.01")]
        original = json.loads(sql(f"SELECT source_payload FROM cash_transactions WHERE account_id={card} AND currency='USD'"))
        assert [original[k] for k in ("交易币种","交易金额","入账币种","入账金额")] == ["人民币","70.07","美元","10.01"]
        if os.environ.get("FT_TEST_PDF") == "1":
            from synthetic_pdf import CREDIT, statement
            pdf = Path(temp)/"settled.pdf"
            pdf.write_bytes(statement([*CREDIT[:2],
                "2025-01-0610:00:010000000000000202借人民币70.07美元10.01-20.02消费测试甲"]))
            session = import_call("batches",{})["batch_id"]
            import_call(f"batches/{session}/files?filename=settled.pdf",pdf.read_bytes())
            source, = import_call("context",dict(session_id=session))["source_accounts"]
            assert source["currencies"] == ["USD"]
            result = cli("import","run",str(pdf),"--account-id",card)
            assert result["confirm"]["inserted"] == 1
            balances = cli("account","show",card,"--json")["balances"]
            assert [(b["currency"],b["balance"]) for b in balances] == [("CNY","17.51"),("USD","-20.02")]
        print("工行信用卡双币消费、退款、账户余额与两组原文通过")
    credit_settlement()

    def bank_occurrences():
        path = Path(temp) / "occurrences.csv"
        text = """卡号：6222000100015555
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
1,消费,人民币,钞,20260103,-28,,茶馆,99000001/重复笔数
2,消费,人民币,钞,20260103,-28,,茶馆,99000001/重复笔数
"""
        path.write_text(text, encoding="utf-8")
        preview = cli("import","preview",str(path),"--account-id",account)
        assert preview["total"] == 2 and len({i["identity"] for i in preview["items"]}) == 2
        first_item, = cli("import","review",preview["batch_id"],"--limit","1")["items"]
        assert first_item == preview["items"][0]
        session = import_call("batches", {})["batch_id"]
        import_call(f"batches/{session}/files?filename=bank.csv",path.read_bytes())
        source, = import_call("context",dict(session_id=session))["source_accounts"]
        body = dict(session_id=session,account_selections=[target(source,account)])
        plan = import_call("plans",dict(body,expected_session_revision=2))
        assert plan["posted_count"] == 2 and summary(plan)["duplicate_count"] == 0
        first_row, second_row = online_page(plan,limit=2)["items"]
        assert first_row["row_ref"] != second_row["row_ref"]
        choice = dict(row_ref=second_row["row_ref"],action="defer",patch={})
        revised = import_call("plans",dict(body,previous_plan_id=plan["plan_id"],
            expected_session_revision=plan["session_revision"],row_choices=[choice]))
        assert revised["posted_count"] == revised["draft_count"] == 1
        assert online_page(revised,confirmation_status="pending")["items"][0]["row_ref"] == second_row["row_ref"]
        receipt = submit(revised,"bank-occurrences")
        assert receipt["posted_count"] == receipt["draft_count"] == 1
        assert submit(revised,"bank-occurrences","resolve")["receipt"] == receipt
        assert cli("import","run",str(path),"--account-id",account)["confirm"]["inserted"] == 0
        stored = "FROM cash_transactions WHERE counterparty='重复笔数'"
        assert sql("SELECT count(*) " + stored) == "2"
        for selected, expected in ((first_row, "posted"), (second_row, "draft")):
            assert sql(f"""SELECT t.state FROM cash_mutation_results r
                JOIN cash_transactions t ON t.workspace_id=r.workspace_id AND CAST(t.id AS TEXT)=r.transaction_id
                WHERE r.receipt_id='{receipt["receipt_id"]}' AND r.item_ref='{selected["row_ref"]}'""") == expected
        path.write_text(text.replace("00015555","00025555"), encoding="utf-8")
        other = cli("import","preview",str(path),"--account-id",account)
        assert other["total"] == 2
        assert cli("import","confirm",other["batch_id"])["inserted"] == 2
        assert cli("import","run",str(path),"--account-id",account)["confirm"]["inserted"] == 0
        def make_statement(card, names, complete=False):
            header = (f"中国建设银行个人活期账户全部交易明细\n卡号/账号：{card} 起始日期：20260101 结束日期：20260131\n"
                      if complete else f"卡号：{card}\n")
            rows = "".join(f"{i},消费,人民币,钞,20260103,-28,,茶馆,99000001/{name}\n"
                           for i,name in enumerate(names,1))
            path.write_text(header + text.splitlines()[1] + "\n" + rows,encoding="utf-8")

        def run_bank():
            return cli("import","run",str(path),"--account-id",account)["confirm"]

        for i, (before, after, complete) in enumerate((
            (["饮品"]*2, ["饮品"]*3, False),
            (["饮品"]*2, ["饮品"]*3, True),
            (["甲","乙"], ["乙","丙"], True),
        )):
            card = f"62220001000{i}6777"
            make_statement(card,before,complete)
            original = run_bank()
            assert (original["inserted"],original["drafts"]) == (2,0)
            make_statement(card,after,complete)
            preview = cli("import","preview",str(path),"--account-id",account)
            item, = preview["items"]
            assert preview["total"] == 1
            ambiguous = i != 1
            if ambiguous:
                assert item["state"] == "draft" and item["issue"] == "source_identity_ambiguous", item
            else:
                assert item["state"] == "posted" and "issue" not in item
            saved = cli("import","confirm",preview["batch_id"])
            assert (saved["inserted"],saved["drafts"]) == (1,int(ambiguous)), saved
            assert run_bank()["inserted"] == 0
            if not ambiguous:
                continue
            tid = sql(f"SELECT id FROM cash_transactions WHERE record_id='{item['identity']}'")
            current = record(tid)
            issue, = current["issues"]
            assert current["state"] == "draft" and issue["code"] == "source_identity_ambiguous"
            assert len(issue["candidates"]) == 2 and "create_independent" in issue["allowed_resolutions"], issue
            choice = dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],resolution="create_independent")
            command = dict(intent="resolve_issue",transaction_id=tid,expected_revision=current["row_revision"],
                           patch={},issue_resolutions=[choice])
            save(mutation("plans",command),f"bank-independent-{i}")
            assert not record(tid)["issues"]
            assert run_bank()["inserted"] == 0
        make_statement("6222000100046777",["饮品"]*2)
        run_bank()
        make_statement("6222000100046777",["饮品"]*4)
        expanded = cli("import","preview",str(path),"--account-id",account)
        assert cli("import","confirm",expanded["batch_id"])["drafts"] == 2
        for item in expanded["items"]:
            tid = sql(f"SELECT id FROM cash_transactions WHERE record_id='{item['identity']}'")
            issue, = record(tid)["issues"]
            assert [c["state"] for c in issue["candidates"]] == ["posted","posted"], issue

        # 从 Compose 的在线预览打开草稿，合并到已有流水后用 CLI 再次提交同文件。
        make_statement("6222000100056777",["茶馆"]*2)
        assert run_bank()["inserted"] == 2
        make_statement("6222000100056777",["茶馆"]*3)
        session = import_call("batches", {})["batch_id"]
        import_call(f"batches/{session}/files?filename=bank.csv",path.read_bytes())
        source, = import_call("context",dict(session_id=session))["source_accounts"]
        body = dict(session_id=session,account_selections=[target(source,account)])
        plan = import_call("plans",dict(body,expected_session_revision=2))
        pending, = online_page(plan,confirmation_status="pending")["items"]
        assert pending["issue_codes"] == ["source_identity_ambiguous"] and not pending["statistics_eligible"], pending
        assert summary(plan)["confirmed"] == dict(count=0,months=[])
        assert summary(plan)["duplicate_count"] == 2
        receipt = submit(plan,"bank-repeat-online")
        assert receipt["posted_count"] == 0 and receipt["draft_count"] == 1
        tid = sql(f"""SELECT transaction_id FROM cash_mutation_results
            WHERE receipt_id='{receipt["receipt_id"]}' AND item_ref='{pending["row_ref"]}'""")
        current = record(tid)
        issue, = current["issues"]
        assert "merge_into" in issue["allowed_resolutions"],issue
        old = issue["candidates"][0]
        choice = dict(issue_id=issue["issue_id"],expected_issue_revision=issue["revision"],
                      resolution="merge_into",target_transaction_id=old["transaction_id"],expected_target_revision=old["row_revision"])
        command = dict(intent="resolve_issue",transaction_id=tid,expected_revision=current["row_revision"],
                       patch={},issue_resolutions=[choice])
        save(mutation("plans",command),"bank-merge")
        assert run_bank()["inserted"] == 0
        assert record(old["transaction_id"])["state"] == "posted"

        short = path.with_name("short.csv")
        for index,(complete,reverse) in enumerate(((False,False),(False,True),(True,False),(True,True))):
            card = f"622200010009{index}777"
            make_statement(card,["饮品"]*2,complete)
            short.write_bytes(path.read_bytes())
            make_statement(card,["饮品"]*3,complete)
            paths = [str(short),str(path)]
            prepared = cli("import","prepare",*(paths[::-1] if reverse else paths))
            result = cli("import","run","--preparation-id",prepared["preparation_id"],"--account-id",account)["confirm"]
            assert (result["inserted"],result["drafts"]) == (3,int(not complete)), result
        for reverse in (False,True):
            card = "622200010006677"+str(int(reverse))
            make_statement(card,["甲"],True)
            run_bank()
            make_statement(card,["甲","乙"],True)
            short.write_bytes(path.read_bytes())
            make_statement(card,["丙","乙"],True)
            prepared = cli("import","prepare",*(paths[::-1] if reverse else paths))
            result = cli("import","run","--preparation-id",prepared["preparation_id"],"--account-id",account)["confirm"]
            assert (result["inserted"],result["drafts"]) == (2,2), result

            card = "622200010007677"+str(int(reverse))
            make_statement(card,["饮品"]*2,True)
            short.write_bytes(path.read_bytes())
            make_statement(card,["饮品"]*2,False)
            prepared = cli("import","prepare",*(paths[::-1] if reverse else paths))
            result = cli("import","run","--preparation-id",prepared["preparation_id"],"--account-id",account)["confirm"]
            assert (result["inserted"],result["drafts"]) == (2,0), result
            make_statement(card,["饮品"]*3,True)
            assert run_bank()["drafts"] == 1
        print("无编号账单同批正反顺序与多笔待处理候选隔离通过")
        print("无编号账单完整范围、疑似重复、候选和单独保留通过")
        print("无编号银行流水文件内重复次数、单项选择、原文件重传和卡号隔离通过")
    bank_occurrences()

    def bank_remittance():
        card = str(cli("account","create","--name","跨境账户","--currency","USD")["id"])
        path = Path(temp)/"remittance.csv"
        path.write_text("""卡号：6222123456781135
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
1,跨境汇款,美元,汇,20260103,-37,,境外,99000001/汇款收款人
""",encoding="utf-8")
        result = cli("import","run",str(path),"--account-id",card)["confirm"]
        assert (result["inserted"],result["drafts"]) == (1,0)
        tid = sql(f"SELECT id FROM cash_transactions WHERE account_id={int(card)}")
        fields = cli("cash","record",tid,"--json")["record"]["fields"]
        assert (fields["record_type"],fields["record_subtype"]) == ("transfer_out","cross_border_remittance")
        assert (fields["currency"],fields["amount"]) == ("USD","-37")
    bank_remittance()

    def bank_currencies():
        card = str(cli("account","create","--name","建行多币种")["id"])
        path = Path(temp)/"currency.csv"
        header = """卡号：6222123456781234
序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
"""
        rows = ["1,消费,美元,汇,20260103,-28,,茶馆,99000001/原币\n",
                "2,消费,人民币,钞,20260103,-28,,茶馆,99000001/原币\n"]
        path.write_text(header+"".join(rows),encoding="utf-8")
        invalid = rows[0].replace("美元","") + rows[0].replace("美元","不明")
        path.write_text(header+invalid,encoding="utf-8")
        empty = cli("import","preview",str(path))
        assert empty["total"] == 0
        skipped = cli("import","processing",empty["batch_id"])["items"]
        assert [(i["state"],i["issue"]) for i in skipped] == [("skipped","currency_unrecognized")]*2
        path.write_text(header+invalid+"".join(rows),encoding="utf-8")
        version = cli("ledger","version")["ledger_seq"]
        for action in ("preview","run"):
            out = subprocess.run(["target/debug/ft-cli","--server",base,"import",action,str(path),"--account-id",card],
                                 capture_output=True,text=True,timeout=15)
            assert out.returncode and json.loads(out.stdout)["missing_currencies"] == [
                dict(account_id=int(card),name="建行多币种",currencies=["USD"])],out.stdout
            assert cli("ledger","version")["ledger_seq"] == version
        session = import_call("batches",{})["batch_id"]
        import_call(f"batches/{session}/files?filename=currency.csv",path.read_bytes())
        source, = import_call("context",dict(session_id=session))["source_accounts"]
        assert sorted(source["currencies"]) == ["CNY","USD"]
        assert source["row_count"]==2
        cli("account","add-currency",card,"--currency","USD")
        preview = cli("import","preview",str(path),"--account-id",card)
        assert [(i["amount"],i["currency"]) for i in preview["items"]] == [("-28","USD"),("-28","CNY")]
        assert cli("import","review",preview["batch_id"])["items"]==preview["items"]
        processed = cli("import","processing",preview["batch_id"])["items"]
        assert [i["state"] for i in processed] == ["skipped","skipped","posted","posted"]
        result = cli("import","run",str(path),"--account-id",card)["confirm"]
        assert (result["inserted"],result["drafts"]) == (2,0)
        balances = cli("account","show",card,"--json")["balances"]
        assert [(b["currency"],b["balance"]) for b in balances] == [("CNY","-28.00"),("USD","-28.00")], balances
        path.write_text(header+"".join(reversed(rows)),encoding="utf-8")
        again = cli("import","preview",str(path),"--account-id",card)
        assert again["total"] == 0
        reasons = cli("import","processing",again["batch_id"])["items"]
        assert len(reasons)==2 and all(r["issue"]=="already_imported" for r in reasons),reasons
        print("建行逐行原币、账户缺币、余额与逆序重传通过")
    bank_currencies()

    def check_missing_bank_owner():
        chosen = str(cli("account", "create", "--name", "建行储蓄")["id"])
        body = """序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名
1,消费,人民币,钞,20260807,-21.23,51.12,咖啡店,6222123412340000/商户
"""
        files = [body, "对方账号：6222123412340000\n" + body, "卡号：6222123412349999\n" + body]

        def prepare():
            session = import_call("batches", {})["batch_id"]
            batch = session
            for i, data in enumerate(files):
                path = f"batches/{batch}/files?filename=bank{i}.csv&client_file_ref=file{i}"
                batch = import_call(path + ("&append=true" if i else ""), data.encode())["batch_id"]
            context = import_call("context", dict(session_id=session))
            source, = context["source_accounts"]
            assert context["can_preview"]
            return batch, session, context["session_revision"], target(source, chosen)

        def preview(session, revision, selection):
            return import_call("plans", dict(session_id=session, expected_session_revision=revision,
                                             previous_plan_id=None, account_selections=[selection]))

        ready = prepare()
        before = sql("SELECT ledger_seq FROM workspaces")
        assigned = import_call("batches/"+ready[0]+"/preview", dict(account_id=int(chosen)))
        drafts = [row for row in assigned["items"] if row["state"] == "draft"]
        assert assigned["total"] == 3 and len(drafts) == 2
        assert all(row["issue"] == "funding_unrecognized" and not row.get("components") and row.get("account_id") is None
                   for row in drafts)
        assert sql("SELECT ledger_seq FROM workspaces") == before
        current = import_call("context", dict(session_id=ready[1]))
        mixed = import_call("plans", dict(session_id=ready[1], expected_session_revision=current["session_revision"],
            previous_plan_id=assigned["batch_id"], account_selections=[target(current["source_accounts"][0],chosen)]))
        assert (mixed["posted_count"], mixed["draft_count"]) == (1, 2)
        drafts = online_page(mixed, confirmation_status="pending", limit=10)["items"]
        assert len(drafts) == 2
        for row in drafts:
            assert row["issue_codes"] == ["funding_unrecognized"]
            assert detail(mixed, row)["components"] == []
        saved = submit(mixed, "bank-owner")
        assert (saved["posted_count"], saved["draft_count"]) == (1, 2)
        assert submit(mixed, "bank-owner") == saved
        assert sql("SELECT count(*) FROM cash_transactions WHERE amount='-21.23' AND state='draft' AND account_id IS NULL") == "2"
        assert sql(f"SELECT count(*) FROM cash_transactions WHERE amount='-21.23' AND state='posted' AND account_id={chosen}") == "1"
        repeated = preview(*prepare()[1:])
        assert repeated["posted_count"] == repeated["draft_count"] == 0
        print("缺少本方账号的行保留草稿、其他行入账及重传通过")

    check_missing_bank_owner()

    cli("workspace", "create", "--name", "independent")
    workspace = sql("SELECT id FROM workspaces WHERE name='independent'")
    results(first,status=404)
    pending_batch(receipt,404)
    restore(404,receipt_id=receipt)
    restore(404,idempotency_key="mixed")
    members("cash-entry:perf-1", 404)
    sources("cash-entry:perf-1", 404)
    members(entry["projection_id"],404,True,"evidence")
    record(transaction, 404)

    # 与 Compose 单笔记账保持相同的账户头、请求和永久收据。
    def manual(data, key="mobile", status=200, selected=None, lookup=False, transfer=False):
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                   "x-ft-workspace-id": workspace, "Idempotency-Key": key,
                   "X-FT-Account-IDs": str(mobile_account if selected is None else selected)}
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        if lookup:
            headers.pop("Idempotency-Key")
            headers.pop("X-FT-Account-IDs")
            conn.request("GET", "/api/v1/cash-mutations/receipts/by-key?key=" + key, headers=headers)
        else:
            path = "cashflow/transfer" if transfer else "cash-records"
            conn.request("POST", "/api/v1/" + path + "/commands", json.dumps(data), headers)
        response = conn.getresponse()
        payload = response.read()
        conn.close()
        assert response.status == status, (response.status, payload[:180])
        return json.loads(payload)

    create_account("错误币种", ["CNY", "CNY"], status=400)
    mobile_account = create_account("工资卡", ["CNY", "USD"])
    assert catalog()["accounts"][0]["currencies"] == ["CNY", "USD"]
    food = write("cash-categories", {"name": "餐饮"})["id"]
    data = dict(account_name="工资卡", amount="-12345678901234567890.123456789012345678",
                currency="CNY", occurred_at="2026-11-19T12:00:00Z", record_type="consumption",
                category_id=food, counterparty="小店", counterparty_account="1234",
                counterparty_account_attrs=["tail"], note="早餐")
    initial = page(start_index=0)["projection_version"]
    positional = [data.get(k) for k in ("account_name","amount","currency","occurred_at","record_type",
                  "record_subtype","counterparty","counterparty_account","counterparty_account_attrs","note","category_id")]
    manual(data, key="bad\tkey", status=400)
    assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='bad\tkey'") == "0"
    manual(positional,key="positional",status=400)
    manual(dict(data,commands=[]),key="positional",status=400)
    assert page(start_index=0)["projection_version"] == initial
    assert sql("SELECT count(*) FROM cash_mutation_receipts WHERE idempotency_key='positional'") == "0"
    for index, (field, value) in enumerate([
            ("category_id", "missing"), ("counterparty_account_attrs", []),
            ("counterparty_account_attrs", ["支付宝"]), ("counterparty_account_attrs", ["full","tail"]),
            ("counterparty_account", ""), ("occurred_at", "0000-01-01T00:00:00Z"),
            ("occurred_at", "2026-01-01T23:59:60Z"), ("occurred_at", "2026-01-01T23:59:59.1234567Z"),
            ("record_subtype", "currency_exchange"), ("amount", "1"), ("amount", "-1e-19")]):
        rejected = manual({**data, field: value}, key="invalid-" + str(index), status=400)
        assert rejected["commit_state"] == "not_committed"
    def failed(item):
        assert item["status"] == "failed" and item["commit_outcome"] == {
            "has_business_writes": False, "has_new_failures": True, "reason_codes": ["account_changed"]}
        assert item["ledger_seq"] == str(initial)
    failed(manual(data, key="other-account", selected=account))
    failed(manual(dict(data, currency="JPY"), key="currency"))
    failed(manual(dict(data, account_name="旧名"), key="renamed"))
    if pg:
        with subprocess.Popen(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as lock:
            lock.stdin.write(f"""BEGIN;
UPDATE accounts SET active=false WHERE id={mobile_account};
SELECT 'locked';
SELECT pg_sleep(2);
COMMIT;
""")
            lock.stdin.close()
            assert lock.stdout.readline().strip() == "locked"
            rejection = manual(data, key="disabled")
            assert lock.wait(timeout=5) == 0
    else:
        sql(f"UPDATE accounts SET active=false WHERE id={mobile_account}")
        rejection = manual(data, key="disabled")
    failed(rejection)
    sql(f"UPDATE accounts SET active=true WHERE id={mobile_account}")
    assert manual(data, key="disabled") == manual(data, key="disabled", lookup=True) == rejection
    manual(dict(data, amount="-1"), key="disabled", status=409)
    manual(data, lookup=True, status=404)
    assert page(start_index=0)["projection_version"] == initial
    with ThreadPoolExecutor(4) as pool:
        receipts = list(pool.map(lambda _: manual(data), range(4)))
    receipt = receipts[0]
    assert receipt["committed"] and receipt["receipt_id"] and receipt["created_at"]
    assert receipt["operation_kind"] == "cash_create_manual" and receipt["ledger_seq"] == str(initial + 1)
    assert all(item == receipt for item in receipts) and manual(data, lookup=True) == receipt
    restore(404,receipt_id=receipt["receipt_id"])
    restore(404,idempotency_key="mobile")
    manual({**data, "note": "午餐"}, status=409)
    manual(data, selected=account, status=409)
    assert page(start_index=0)["total_count"] == 1
    created = record(receipt["retained_transaction_id"])
    assert created["fields"]["amount"] == data["amount"]
    for field in ["note", "category_id", "counterparty", "counterparty_account", "counterparty_account_attrs"]:
        assert field in created["entry"]["manual_fields"]
        assert created["entry"]["fields"][field] == data[field], (field, created["entry"]["fields"])
    partial = manual(dict(account_name="工资卡", amount="15", currency="USD", occurred_at=data["occurred_at"],
                          record_type="income", category_id=None, note=""), key="partial")
    for item in (partial, receipt):
        transaction_id = int(item["retained_transaction_id"])
        fields = record(str(transaction_id))["entry"]["manual_fields"]
        assert json.loads(sql(f"SELECT standalone_manual_fields FROM cash_entry_members WHERE transaction_id={transaction_id}")) == fields
        if item == partial:
            assert set(fields) == {"category_id", "note"}
    sql("UPDATE workspace_memberships SET role='viewer'")
    manual(data, key="denied", status=403)
    assert page(start_index=0)["projection_version"] == initial + 2

    sql("UPDATE workspace_memberships SET role='admin'")
    savings = create_account("储蓄", ["CNY", "USD"])
    def move(key, data, to=savings, status=200):
        return manual(data, key, status, f"{mobile_account},{to}", transfer=True)

    transfer = dict(from_account="工资卡", to_account="储蓄", from_currency="CNY", to_currency="CNY",
                    amount="12.345678901234567891", date="2026-11-18", time="11:12:13", note="备用")
    before = page(start_index=0, limit=10, filters={"hide_zero_amount": "false"})
    for index, patch in enumerate([dict(amount="0"), dict(amount="-2"), dict(to_amount="1"),
                                    dict(to_currency="USD"), dict(to_currency="USD", to_amount="0"),
                                    dict(date="0000-01-01"), dict(time="24:00:00")]):
        move(f"wrong-{index}", {**transfer, **patch}, status=400)
    move("same", dict(transfer, to_account="工资卡"), mobile_account, 400)
    move("mobile", transfer, status=409)
    declined = move("wrong-to", dict(transfer, to_account="前名"))
    assert declined["status"] == "failed" and declined == manual(None, "wrong-to", lookup=True)
    def transfer_counts():
        return [sql(f"SELECT count(*) FROM {table}") for table in
                ["cash_transactions", "cash_entries", "cash_entry_members", "cash_transaction_components",
                 "transaction_relations", "cash_mutation_receipts"]]
    prior = transfer_counts()
    sql("""CREATE FUNCTION abort_transfer() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'transfer failed'; END; $$;
           CREATE TRIGGER abort_transfer BEFORE INSERT ON transaction_relations
           FOR EACH ROW EXECUTE FUNCTION abort_transfer();""" if pg else
        """CREATE TRIGGER abort_transfer BEFORE INSERT ON transaction_relations
           BEGIN SELECT RAISE(ABORT,'transfer failed'); END;""")
    try:
        move("transfer", transfer, status=503)
        assert transfer_counts() == prior
        manual(None, "transfer", lookup=True, status=404)
    finally:
        sql("DROP TRIGGER abort_transfer ON transaction_relations; DROP FUNCTION abort_transfer();" if pg
            else "DROP TRIGGER abort_transfer;")
    assert page(start_index=0)["projection_version"] == before["projection_version"]
    with ThreadPoolExecutor(4) as pool:
        saved = list(pool.map(lambda _: move("transfer", transfer), range(4)))
    assert all(r == saved[0] for r in saved)
    assert saved[0]["operation_kind"] == "cash_create_transfer"
    assert saved[0] == manual(None, "transfer", lookup=True)
    assert int(saved[0]["ledger_seq"]) == before["projection_version"] + 1
    move("transfer", dict(transfer, amount="5"), status=409)
    exchange = dict(transfer, to_account="工资卡", to_currency="USD", amount="700", to_amount="100")
    move("exchange", exchange, mobile_account)
    after = page(start_index=0, limit=10, filters={"hide_zero_amount": "false"})
    assert after["total_count"] == before["total_count"] + 2
    assert after["monthly_summaries"][0]["currencies"] == before["monthly_summaries"][0]["currencies"]
    assert [int(n)-int(old) for n, old in zip(transfer_counts(), prior)] == [4, 2, 4, 4, 2, 2]
    rows = [r for r in after["items"] if r["composition"] == ["transfer_pair"]]
    assert len(rows) == 2
    for row in rows:
        assert row["economic_type"] == "internal_transfer"
        pair = row["transfer"]
        if pair["to_currency"] == "USD":
            assert pair["from_amount"] == "-700" and pair["to_amount"] == "100"
            assert pair["from_account"]["id"] == pair["to_account"]["id"]
        else:
            assert pair["from_amount"] == "-" + transfer["amount"] and pair["to_amount"] == transfer["amount"]
        assert len(members(row["projection_id"])["members"]) == 2
        current = record(row["transaction_id"])
        assert current["record_origin"] == "manual_transfer" and current["entry"]["supports_transfer_edit"]
        assert current["entry"]["fields"]["note"] == "备用"

    def account_call(data=None, key="loan", account_id=None, status=200, method="GET"):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json",
                   "x-ft-workspace-id": workspace}
        if key:
            headers["Idempotency-Key"] = key
        if account_id and method != "GET":
            conn.request(method, f"/api/v1/accounts/by-id/{account_id}", json.dumps(data), headers)
        elif account_id:
            conn.request("GET", f"/api/v1/accounts/by-id/{account_id}?view=cash", headers=headers)
        else:
            conn.request("POST", "/api/v1/accounts", json.dumps(data), headers)
        response = conn.getresponse()
        payload = response.read()
        conn.close()
        assert response.status == status, (response.status, payload[:120])
        return json.loads(payload)

    def check_transfer_kind():
        lend = account_call({"name":"借款","type":"lend","currencies":["CNY"]},key="personal-lend")["account_id"]
        credit = account_call({"name":"信用卡","type":"loan","currencies":["CNY","USD"]},key="credit-card")["account_id"]
        before = page(start_index=0,limit=20,filters={"hide_zero_amount":"false"})
        pairs = [
            (mobile_account,credit,"工资卡","信用卡","CNY","repayment","repayment","credit_repayment"),
            (credit,mobile_account,"信用卡","工资卡","CNY","repayment","repayment","credit_repayment"),
            (mobile_account,credit,"工资卡","信用卡","USD","fx_out","fx_in","currency_exchange"),
            (mobile_account,lend,"工资卡","借款","CNY","transfer_out","transfer_in","ordinary_transfer"),
            (mobile_account,savings,"工资卡","储蓄","CNY","transfer_out","transfer_in","ordinary_transfer"),
        ]
        for index,(a,b,source,dest,code,outgoing,incoming,subtype) in enumerate(pairs):
            key = f"transfer-kind-{index}"
            command = dict(transfer,from_account=source,to_account=dest,amount="23.4",to_currency=code)
            if code != "CNY":
                command["to_amount"] = "3.2"
            receipt = manual(command,key,selected=f"{a},{b}",transfer=True)
            assert receipt == manual(command,key,selected=f"{a},{b}",transfer=True)
            outgoing_id = receipt["retained_transaction_id"]
            incoming_id = sql(f"SELECT secondary_transaction_id FROM transaction_relations WHERE primary_transaction_id={outgoing_id}")
            for tid,kind,value in [(outgoing_id,outgoing,"-23.4"),(incoming_id,incoming,command.get("to_amount","23.4"))]:
                current = record(tid)
                assert current["fields"]["record_type"] == kind and current["fields"]["record_subtype"] == subtype
                assert current["fields"]["amount"] == value and current["fields"]["components"][0]["amount"] == value
            assert sql(f"SELECT rule_id FROM transaction_relations WHERE primary_transaction_id={outgoing_id}") == "manual.transfer.v1"
            report = page(start_index=0,limit=20,filters={"hide_zero_amount":"false"})
            row, = [item for item in report["items"] if item["transaction_id"] == outgoing_id]
            assert row["business_label"] == subtype and row["economic_type"] == "internal_transfer"
        def external_totals(result):
            return {m["month"]:m["currencies"] for m in result["monthly_summaries"] if m["currencies"]}
        assert external_totals(report) == external_totals(before)
        assert report["projection_version"] == before["projection_version"]+len(pairs)
        print("转账两端类型、还款、换汇优先级与原键重放通过")
    check_transfer_kind()
    def check_transfer_edit():
        result = move("pair-fixture",dict(transfer,amount="10",note="双端测试"))
        out = result["retained_transaction_id"]
        inc = sql(f"SELECT secondary_transaction_id FROM transaction_relations WHERE primary_transaction_id={out}")
        edge = f"workspace_id='{workspace}' AND primary_transaction_id={out}"
        def graph_state():
            return (record(out),record(inc),int(sql(f"SELECT row_revision FROM transaction_relations WHERE {edge}")),
                    int(sql(f"SELECT ledger_seq FROM workspaces WHERE id='{workspace}'")))
        def pair(source,left,right,**common):
            return dict(intent="edit_entry",transaction_id=source["transaction_id"],expected_revision=source["row_revision"],
                entry_id=source["entry"]["entry_id"],expected_entry_revision=source["entry"]["revision"],patch=common,
                member_patches=[dict(transaction_id=inc,patch=right),dict(transaction_id=out,patch=left)])
        before = graph_state()
        a,b,rev,seq = before
        assert a["entry"] == b["entry"]
        cmd = pair(b,dict(amount="-12.3"),dict(amount="12.300"),note="双端修改")
        plan = mutation("plans",cmd)
        item, = plan["items"]
        assert [ref["transaction_id"] for ref in item["member_refs"]] == [out,inc]
        assert item["statistics_eligible"] and item["display"]["note"] == "双端修改"
        assert item["display"]["amount"] == "0" and item["detail_available"]
        def details(plan,tid):
            return mutation("plans/"+plan["plan_id"]+"/items/"+tid)["members"]
        preview = details(plan,inc)
        assert len(preview) == 2
        for part,src,value in zip(preview,[a,b],["-12.3","12.3"]):
            assert part["transaction_id"] == src["transaction_id"] and part["row_revision"] == src["row_revision"]
            assert part["planned_action"] == "update_posted" and part["fields"]["amount"] == value
            assert part["fields"]["components"] == [dict(src["fields"]["components"][0],amount=value)]
        sql(f"UPDATE transaction_relations SET rule_id='' WHERE {edge}")
        public = record(out)["entry"]
        assert not public["supports_transfer_edit"] and "amount" not in public["editable_fields"]
        mutation("plans",cmd,status=409)
        assert mutation("plans",dict(cmd,member_patches=[]))["can_commit"]
        sql(f"UPDATE transaction_relations SET rule_id='manual.transfer.v1' WHERE {edge}")
        assert plan["summary"] == {"update_posted":2}
        legs = cmd["member_patches"]
        for wrong in [legs[:1],[legs[0],legs[0]], [dict(legs[0],transaction_id="12345678"),legs[1]],
                      [[inc,{}],legs[1]]]:
            mutation("plans",dict(cmd,member_patches=wrong),status=400)
        for left,right in [({"amount":"-7"},{}),({"amount":"1"},{"amount":"-1"}),({"amount":"0"},{"amount":"0"}),
                           ({"account_id":str(savings)},{}),({"note":"只改一端"},{}),({},{"currency":"JPY"}),
                           ({"record_type":"income"},{}),({},{"account_id":None})]:
            mutation("plans",pair(a,left,right),status=422)
        assert graph_state() == before
        sql(f"UPDATE transaction_relations SET row_revision=row_revision+1 WHERE {edge}")
        save(plan,"pair-stale",409)
        sql(f"UPDATE transaction_relations SET row_revision=row_revision-1 WHERE {edge}")
        sql(f"UPDATE cash_transactions SET row_revision=row_revision+1 WHERE id={out}")
        save(plan,"pair-stale",409)
        sql(f"UPDATE cash_transactions SET row_revision=row_revision-1 WHERE id={out}")
        sql("UPDATE workspace_memberships SET role='viewer'")
        assert not record(out)["entry"]["supports_transfer_edit"]
        save(plan,"pair-edit",403)
        sql("UPDATE workspace_memberships SET role='admin'")
        sql("""CREATE FUNCTION fail_pair() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN RAISE EXCEPTION 'test pair'; END; $$;
               CREATE TRIGGER fail_pair BEFORE UPDATE ON transaction_relations FOR EACH ROW EXECUTE FUNCTION fail_pair();""" if pg else
            """CREATE TRIGGER fail_pair BEFORE UPDATE ON transaction_relations BEGIN SELECT RAISE(ABORT,'test pair'); END;""")
        try:
            save(plan,"pair-edit",503)
        finally:
            sql("DROP TRIGGER fail_pair ON transaction_relations; DROP FUNCTION fail_pair();" if pg else "DROP TRIGGER fail_pair;")
        assert graph_state() == before
        transfer_sample = plan_sample(plan, cmd)
        receipt = save(plan,"pair-edit")
        capture_response("transfer-plan", key="pair-edit", receipt=receipt, **transfer_sample)
        assert receipt == save(plan,"pair-edit") == mutation("receipts/by-key?key=pair-edit")
        assert receipt["summary"] == {"updated_posted":2} and receipt["retained_transaction_id"] == inc
        assert sql("SELECT count(*) FROM cash_mutation_results WHERE receipt_id='"+receipt["receipt_id"]+"'") == "2"
        a1,b1,rev1,seq1 = graph_state()
        assert rev1 == rev+1 and seq1 == seq+1
        for src,dst,value in [(a,a1,"-12.3"),(b,b1,"12.3")]:
            assert dst["entry"]["revision"] == src["entry"]["revision"]+1
            assert dst["entry"]["fields"]["note"] == "双端修改" and dst["fields"]["note"] == "双端测试"
            assert dst["fields"]["components"] == [dict(src["fields"]["components"][0],amount=value)]
            assert dst["fields"]["amount"] == value and dst["row_revision"] == src["row_revision"]+1
        mutation("plans",cmd,status=409)
        currency = pair(a1,{},dict(currency="USD",amount="2",account_id=str(mobile_account)))
        fx = mutation("plans",currency)
        assert len(fx["items"][0]["display"]["accounts"]) == 1
        fx_sample = plan_sample(fx, currency)
        fx_receipt = save(fx,"pair-fx")
        assert fx_receipt["summary"] == {"updated_posted":2}
        capture_response("fx-plan", key="pair-fx", receipt=fx_receipt, **fx_sample)
        a2,b2,_,_ = graph_state()
        assert a2["fields"]["record_type"] == "fx_out" and b2["fields"]["record_type"] == "fx_in"
        incoming = mutation("plans",pair(a2,{},dict(amount="2.55",occurred_at="2026-12-11T11:22:33Z")))
        left,right = details(incoming,out)
        assert left["planned_action"] == "duplicate" and right["planned_action"] == "update_posted"
        assert right["fields"]["amount"] == "2.55" and right["fields"]["currency"] == "USD"
        assert right["fields"]["occurred_at"] == "2026-12-11T11:22:33+00:00"
        assert right["fields"]["account_id"] == str(mobile_account) and right["fields"]["record_type"] == "fx_in"
        credit = sql("SELECT id FROM accounts WHERE name='信用卡'")
        pay = pair(a2,{},dict(currency="CNY",account_id=credit,amount="12.3"))
        save(mutation("plans",pay),"pair-loan")
        a3,b3,_,_ = graph_state()
        assert a3["fields"]["record_type"] == b3["fields"]["record_type"] == "repayment"
        note = dict(pair(b3,{},{},note="还款备注"),member_patches=[])
        assert save(mutation("plans",note),"pair-note")["summary"] == {"updated_posted":1}
        a4,b4,_,_ = graph_state()
        assert a4["fields"] == a3["fields"] and b4["fields"] == b3["fields"]
        assert a4["entry"]["fields"]["note"] == b4["entry"]["fields"]["note"] == "还款备注"
        print("转账双端编辑、换汇、还款、依赖和回滚通过")
    check_transfer_edit()

    loan = dict(name="借入", type="loan", currencies=["USD","CNY"])
    previous = page(start_index=0)["projection_version"]
    with ThreadPoolExecutor(4) as pool:
        saved = list(pool.map(lambda _: account_call(loan), range(4)))
    original = saved[0]
    assert original["type"] == "loan" and original["currencies"] == loan["currencies"]
    assert all(item == original for item in saved)
    assert original["account_revision"] == 1 and original["committed"] and original["receipt_id"]
    new_id = original["account_id"]
    assert new_id.isdigit() and original["active"] and not original["deleted"]
    assert page(start_index=0)["projection_version"] == previous + 1
    proof = manual(None, key="loan", lookup=True)
    assert proof["account"] == original and proof["operation_kind"] == "account_create"
    assert proof["account_revision"] == 1 and proof["account_id"] == new_id
    assert proof["ledger_seq"] == str(previous + 1)
    account_call(dict(loan, type="cash"), status=409)
    conflict = account_call(loan, key="another", status=409)
    assert conflict["error"]["code"] == "account_name_unavailable" and conflict["commit_state"] == "not_committed"
    for invalid in [dict(loan, name=" "), dict(loan, currencies=["12"])]:
        failure = account_call(invalid, key="invalid-account", status=400)
        assert failure["error"]["code"] == "account_payload_invalid" and failure["commit_state"] == "not_committed"
    account_call(dict(loan, name="证券账户", type="investment"), key="wrong-type", status=400)
    account_call(loan, key="transfer", status=409)
    account_call(account_id=account, status=404)
    edit_account(new_id, {"name": "新名称"})
    fresh = account_call(account_id=new_id,key=None)
    assert fresh["name"] == "新名称" and fresh["account_revision"] == 2
    assert account_call(loan) == original and manual(None, key="loan", lookup=True) == proof
    direct = edit_account(new_id, {"name": "新名称2", "active": True})
    assert direct["account_revision"] == 3, direct
    version = page(start_index=0)["projection_version"]
    update = {"expected_revision": 3, "patch": {"active": False, "name": "停用", "currencies": ["CNY"]}}
    remove = {"expected_revision": 4}
    for op, body in [("DELETE", remove), ("PATCH", update)]:
        account_call(body, None, new_id, 400, op)
    assert account_call({"expected_revision": 3}, "active", new_id, 409, "DELETE")["error"]["code"] == "account_active"
    for patch in [{}, {"type": "lend"}, {"name": None}, {"currencies": ["CNY","CNY"]}]:
        account_call(dict(update, patch=patch), "bad-account", new_id, 400, "PATCH")
    with ThreadPoolExecutor(4) as pool:
        updates = list(pool.map(lambda _: account_call(update, "disable", new_id, method="PATCH"), range(4)))
    after = updates[0]
    assert all(row == after for row in updates)
    assert after["account_revision"] == 4 and not after["active"] and after["capabilities"]["can_delete"]
    assert after["name"] == "停用" and after["currencies"] == ["CNY"]
    stale = account_call(update, "stale", new_id, 409, "PATCH")
    assert stale["error"]["code"] == "account_changed" and stale["commit_state"] == "not_committed"
    account_call(update, "disable", account, 409, "PATCH")
    deleted = account_call(remove, "delete", new_id, method="DELETE")
    assert deleted["deleted"] and deleted["account_revision"] == 5
    capture_response("account-commands", responses=[
        dict(method="POST",key="loan",request=loan,body=original),
        dict(method="GET",body=fresh),
        dict(method="PATCH",key="disable",request=update,body=after),
        dict(method="DELETE",key="delete",request=remove,body=deleted),
    ])
    assert account_call(remove, "delete", new_id, method="DELETE") == deleted
    assert account_call(update, "disable", new_id, method="PATCH") == after
    assert manual(None, key="delete", lookup=True)["account"] == deleted
    account_call(account_id=new_id, status=404)
    assert page(start_index=0)["projection_version"] == version + 2
    new_id = account_call(loan, key="second-loan")["account_id"]
    assert new_id != original["account_id"]

    if pg:
        guarded = account_call(dict(loan, name="并发修改"), key="lock")["account_id"]
        with subprocess.Popen(["psql","-XAtq","-v","ON_ERROR_STOP=1",url], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True) as writer, ThreadPoolExecutor(1) as pool:
            writer.stdin.write(f"BEGIN; UPDATE accounts SET revision=revision+1,name='已修改' WHERE id={guarded}; SELECT 1;\n")
            writer.stdin.flush()
            assert writer.stdout.readline().strip() == "1"
            racing = pool.submit(account_call, {"patch":{"name":"不能覆盖"},"expected_revision":1},
                                 "conflicting", guarded, 409, "PATCH")
            try:
                for attempt in range(100):
                    if sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%accounts%'") != "0":
                        break
                    time.sleep(0.02)
                else:
                    raise AssertionError("account row was not locked")
            finally:
                writer.stdin.write("COMMIT;\n")
                writer.stdin.close()
            assert racing.result()["error"]["code"] == "account_changed"
        assert account_call(account_id=guarded)["name"] == "已修改"

    for table, fields, values in [
            ("statement_account_mappings","source_type,identity_kind,source_account_key,created_at,updated_at",
             "'sample','card','ref',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP"),
            ("account_aliases","alias_type,alias_value,created_at,updated_at","'card','alias',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP"),
            ("sync_cursors","source_type,cursor_value,updated_at","'sample','1',CURRENT_TIMESTAMP")]:
        ref = account_call(dict(loan, name=table), key=table)["account_id"]
        edit_account(ref, {"active": False})
        sql(f"INSERT INTO {table}(workspace_id,account_id,{fields}) VALUES ('{workspace}',{ref},{values})")
        before = page(start_index=0)["projection_version"]
        info = account_call(account_id=ref)
        assert not info["capabilities"]["can_delete"], table
        assert account_call({"expected_revision":2}, "remove-"+table, ref, 409, "DELETE")["error"]["code"] == "account_in_use"
        assert account_call(account_id=ref) == info
        assert sql(f"SELECT count(*) FROM {table} WHERE workspace_id='{workspace}' AND account_id={ref}") == "1"
        assert page(start_index=0)["projection_version"] == before

    def currencies(items, status=200):
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        conn.request("POST", "/api/v1/cash-import/accounts/currency-requirements", items if isinstance(items, str) else json.dumps({"items": items}),
                     {"Authorization": "Bearer " + token, "Content-Type": "application/json", "x-ft-workspace-id": workspace})
        res = conn.getresponse()
        payload = res.read()
        conn.close()
        assert res.status == status, (res.status, payload)
        return json.loads(payload)

    def check_empty_account_currencies():
        body = dict(name="待识别币种", type="cash", currencies=[])
        account_call(dict(body, currencies=None), key="null-currency", status=400)
        account_call(dict(name=body["name"], type="cash"), key="missing-currency", status=400)
        created = account_call(body, key="empty-currency-create")
        ref = created["account_id"]
        assert created["currencies"] == [] and created["account_revision"] == 1
        assert account_call(body, key="empty-currency-create") == created
        assert account_call(account_id=ref)["currencies"] == []
        payment = dict(account_name=body["name"], amount="-8", currency="HKD",
                       occurred_at="2026-11-19T12:00:00Z", record_type="consumption")
        blocked = manual(payment, key="empty-not-supported", selected=ref)
        assert blocked["status"] == "failed" and not blocked["commit_outcome"]["has_business_writes"]
        result = currencies([dict(account_id=ref, expected_revision=1,
                                  currencies=["HKD"], idempotency_key="empty-add-hkd")])
        assert result["results"][0]["account"]["currencies"] == ["HKD"]
        assert manual(payment, key="now-supported", selected=ref)["status"] == "success"
        assert account_call(body, key="empty-currency-create") == created
        assert account_call(account_id=ref)["currencies"] == ["HKD"]

    check_empty_account_currencies()

    savings_id = account_call(dict(loan, name="另一个账户"), key="multi")["account_id"]
    stale_id = account_call(dict(loan, name="过期账户"), key="stale-account")["account_id"]
    version = page(start_index=0)["projection_version"]
    item = dict(account_id=new_id, expected_revision=1, currencies=["CNY","jpy"], idempotency_key="append")
    second_array = ["tail", stale_id, 1, ["EUR"]]
    for bad in [json.dumps([[item]]), [item, second_array], [dict(item, name="更名")], [item, dict(item, idempotency_key="other")],
                [item, dict(item, account_id=stale_id)], [item, dict(item, account_id=stale_id, idempotency_key="tail", currencies=[])],
                [dict(item, account_id=str(i+1), idempotency_key=f"n{i}") for i in range(101)],
                '{"items":[],"items":['+json.dumps(item)+']}', " "*65537+json.dumps({"items":[item]})]:
        assert currencies(bad, 400)["error"]["code"] == "account_payload_invalid"
    assert page(start_index=0)["projection_version"] == version
    assert sql("SELECT COUNT(*) FROM cash_mutation_receipts WHERE idempotency_key IN ('append','tail')") == "0"
    batch = [item, dict(item, account_id=stale_id, expected_revision=99, idempotency_key="outdated", currencies=["EUR"]),
             dict(item, account_id=savings_id, idempotency_key="another-append", currencies=["EUR"])]
    result = currencies(batch)
    first, second, third = result["results"]
    assert third["account"]["currencies"] == ["USD","CNY","EUR"]
    assert third["account"]["receipt_id"] != first["account"]["receipt_id"]
    assert first["status"] == "updated" and first["account"]["currencies"] == ["USD","CNY","JPY"]
    assert first["account"]["name"] == loan["name"] and first["account"]["account_revision"] == 2
    assert second["status"] == "failed" and second["error"]["code"] == "account_changed"
    assert second["error"]["commit_state"] == "not_committed"
    assert currencies(batch) == result
    assert manual(None, key="append", lookup=True)["account"] == first["account"]
    assert currencies([dict(item, currencies=["EUR"])])["results"][0]["error"]["code"] == "mutation_idempotency_conflict"
    assert page(start_index=0)["projection_version"] == version + 2

    used = account_call(account_id=mobile_account)
    inactive = account_call(dict(expected_revision=used["account_revision"], patch={"active": False}),
                            "inactive", mobile_account, method="PATCH")
    assert not inactive["capabilities"]["can_delete"]
    denied = account_call(dict(expected_revision=inactive["account_revision"]), "remove-used", mobile_account, 409, "DELETE")
    assert denied["error"]["code"] == "account_in_use" and denied["commit_state"] == "not_committed"
    def deletion(ids, version, *, preview=False, confirm=True, status=200):
        body = dict(projection_ids=ids, projection_version=version)
        if not preview and confirm:
            body["confirmed"] = True
        conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
        path = "/api/v1/cash-projections" + ("/delete-impact" if preview else "")
        conn.request("POST" if preview else "DELETE", path, json.dumps(body),
                     {"Authorization":"Bearer "+token,"Content-Type":"application/json","x-ft-workspace-id":workspace})
        res = conn.getresponse()
        payload = res.read()
        conn.close()
        assert res.status == status, (path,res.status,payload[:180])
        return json.loads(payload)

    # 使用实际转账，保留另一组及其问题和剩余候选。
    groups = [r["projection_id"] for r in rows]
    assert len(groups) == 2
    chosen, kept = [g.removeprefix("cash-entry:") for g in groups]
    def roots(key):
        q = f"FROM cash_entry_members WHERE workspace_id='{workspace}' AND entry_id='{key}'"
        return [int(sql(f"SELECT {agg}(transaction_id) " + q)) for agg in ["min","max"]]
    a,b = roots(chosen)
    c,e = roots(kept)
    version = page(start_index=0)["projection_version"]
    target = groups[:1]
    impact = dict(projection_count=1,transaction_count=2,relation_group_count=1)
    preview = deletion(target,version,preview=True)
    assert preview == impact
    if pg:
        deny_during_read("cash_entries", lambda: deletion(target,version,preview=True,status=403))
    capture_response("deletion-impact", ids=target, version=version, body=preview)
    assert deletion(target,version,confirm=False,status=400)["error"]["code"] == "projection.confirmation_required"
    deletion([],version,status=400)
    for stale in (version-1,str(version),True):
        deletion(target,stale,status=409)
    deletion(target+["cash-entry:missing"],version,status=409)
    sql(f"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP WHERE workspace_id='{workspace}' AND id={b}")
    try:
        for preview_only in (True, False):
            rejected = deletion(target,version,preview=preview_only,status=409)
            assert rejected["error"]["code"] == "projection.version_conflict"
        assert sql(f"SELECT count(*) FROM cash_transactions WHERE id={a} AND deleted_at IS NULL") == "1"
    finally:
        sql(f"UPDATE cash_transactions SET deleted_at=NULL WHERE workspace_id='{workspace}' AND id={b}")
    assert page(start_index=0)["projection_version"] == version
    sql(f"""UPDATE cash_entry_members SET entry_id='{kept}' WHERE workspace_id='{workspace}' AND transaction_id={b}""")
    deletion(target,version,status=409)
    sql(f"""UPDATE cash_entry_members SET entry_id='{chosen}' WHERE workspace_id='{workspace}' AND transaction_id={b};
        INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,origin,pending_fields,created_at,updated_at)
        SELECT workspace_id,id,'delete-test','source_identity_ambiguous','{{}}','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
        FROM cash_transactions WHERE id IN ({a},{c});
        INSERT INTO cash_issue_candidates(workspace_id,issue_id,candidate_transaction_id,expected_row_revision)
        SELECT t.workspace_id,i.id,t.id,t.row_revision FROM cash_transactions t JOIN cash_transaction_issues i
        ON i.workspace_id=t.workspace_id WHERE t.id IN ({a},{b},{e}) AND i.transaction_id={c} AND i.issue_key='delete-test';
        INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,anchor_transaction_id,decision_group_id)
        VALUES ('{workspace}','payment_mirror',{a},{a},'delete-group'),('{workspace}','payment_mirror',{c},{c},'delete-group'),
               ('{workspace}','refund_offset',{c},{c},'keep-group');
        INSERT INTO cash_relation_candidates(workspace_id,relation_id,candidate_transaction_id,expected_row_revision,evidence,validity)
        SELECT t.workspace_id,r.id,t.id,t.row_revision,'{{}}','valid' FROM cash_transactions t JOIN transaction_relations r
        ON r.workspace_id=t.workspace_id WHERE t.id IN ({a},{b},{e}) AND r.decision_group_id='keep-group';
        INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,
            identity_kind,identity_key,identity_strength,strategy_version,coverage,created_at,updated_at)
        VALUES ('{workspace}',{a},'alipay','account','deletion','provider_id','one','provider','1','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);""")
    sql("""CREATE FUNCTION deny_delete() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'delete rollback'; END $$ LANGUAGE plpgsql;
        CREATE TRIGGER deny_delete BEFORE DELETE ON cash_entries FOR EACH ROW EXECUTE FUNCTION deny_delete();""" if pg else
        """CREATE TRIGGER deny_delete BEFORE DELETE ON cash_entries BEGIN SELECT RAISE(ABORT,'delete rollback'); END;""")
    try:
        deletion(target,version,status=503)
        assert sql(f"SELECT count(*) FROM cash_transactions WHERE id IN ({a},{b}) AND deleted_at IS NULL") == "2"
        assert sql(f"SELECT count(*) FROM cash_source_bindings WHERE transaction_id={a}") == "1"
        assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='delete-group'") == "2"
    finally:
        sql("DROP TRIGGER deny_delete ON cash_entries; DROP FUNCTION deny_delete();" if pg else "DROP TRIGGER deny_delete;")
    with ThreadPoolExecutor(2) as pool:
        def attempt(_):
            try:
                return deletion(target,version)
            except AssertionError as failure:
                if failure.args[0][1] != 409: raise
                return None
        results = list(pool.map(attempt,range(2)))
    assert results.count(None) == 1
    assert dict(impact,deleted=True,projection_version=version+1) in results
    capture_response("deletion-commit", ids=target, version=version, body=next(r for r in results if r))
    assert sql(f"SELECT count(*) FROM cash_transactions WHERE id IN ({a},{b}) AND deleted_at IS NOT NULL AND delete_reason='delete_all' AND deleted_by=(SELECT id FROM users WHERE email='page@example.invalid')") == "2"
    assert sql(f"SELECT count(*) FROM cash_transaction_components WHERE cash_transaction_id IN ({a},{b})") == "2"
    assert sql(f"SELECT count(*) FROM cash_source_bindings WHERE transaction_id={a}") == "0"
    assert sql("SELECT count(*) FROM transaction_relations WHERE decision_group_id='delete-group'") == "0"
    assert sql("SELECT row_revision FROM transaction_relations WHERE decision_group_id='keep-group'") == "2"
    assert sql("SELECT revision FROM cash_transaction_issues WHERE issue_key='delete-test'") == "2"
    for table in ("cash_issue_candidates","cash_relation_candidates"):
        assert sql(f"SELECT count(*) FROM {table} WHERE candidate_transaction_id IN ({a},{b})") == "0"
        assert sql(f"SELECT count(*) FROM {table} WHERE candidate_transaction_id={e}") == "1"
    assert sql(f"SELECT count(*) FROM cash_entry_members WHERE entry_id='{chosen}'") == "0"
    remaining = deletion(groups[1:],version+1,preview=True)
    assert remaining == impact
    capture_response("remaining-impact", ids=groups[1:], version=version+1, body=remaining)
    deletion(target,version+1,status=409)
    investment = write("accounts", {"name":"删除测试证券","account_type":"investment"})["id"]
    event_id = write("investment-events", {"account_id":investment,"record_type":"funding",
                     "record_subtype":"external","occurred_at":"2026-10-01T14:00:00Z","currency":"CNY",
                     "to_ticker":"CNY","to_amount":"100"})["id"]
    removed_component = int(sql(f"SELECT id FROM cash_transaction_components WHERE cash_transaction_id={a}"))
    assert write("investment-funding-relations", {"cash_transaction_component_id":removed_component,
                 "investment_event_id":event_id, "direction":"cash_to_investment"}, status=404)["error"]["code"] == "funding_component_not_found"
    print("批量删除、关联组、候选、逻辑删除和并发回滚通过")
    def verify_compose_commands():
        wallets = []
        for index,kind in enumerate(["cash","loan","lend"]*2):
            name = f"账户{index}"
            wallet = account_call(dict(name=name,type=kind,currencies=["CNY","USD"]),key=f"wallet-{index}")
            wallets.append((name,wallet["account_id"]))

        def cases(transfer):
            rows = []
            def send(body,ids,status=200):
                key = ("transfer-case-" if transfer else "ordinary-case-")+str(len(rows))
                result = manual(body,key,status,",".join(ids),transfer=transfer)
                if status==200:
                    assert result["status"]==("failed" if "旧名" in body.values() else "success"),result
                    assert result == manual(None,key,lookup=True)
                else:
                    assert result["commit_state"]=="not_committed"
                rows.append(dict(request=body,account_ids=ids,key=key,status=status,body=result))
            (first,a),(second,b) = wallets[:2]
            if transfer:
                move = dict(from_account=first,to_account=second,from_currency="CNY",to_currency="CNY",
                            amount="1.230000000000000001",date="2026-02-28",time="23:59:59",note="转账")
                for name,left in wallets:
                    for dest,right in wallets:
                        pair = dict(move,from_account=name,to_account=dest)
                        if left!=right:
                            send(pair,[left,right])
                        send(dict(pair,to_currency="USD",to_amount="0.171234567890123456"),[left,right])
                send(dict(move,from_account="旧名"),[a,b])
                send(dict(move,to_account=first),[a,a],400)
                for patch in (dict(amount="-1"),dict(amount="0"),dict(to_amount="2"),dict(to_currency="USD"),
                              dict(to_currency="USD",to_amount="0"),dict(to_currency="USD",to_amount="-1"),
                              dict(time="24:00:00"),dict(time="12:59:60"),dict(date="2026-02-29"),dict(date="2026-04-31")):
                    send(dict(move,**patch),[a,b],400)
            else:
                item = dict(amount="12345678901234567890.123456789012345678",currency="CNY",
                            occurred_at="2026-02-28T23:59:59Z",account_name=first,record_type="income")
                for name,wallet in wallets:
                    send(dict(item,account_name=name),[wallet])
                    send(dict(item,account_name=name,amount="-4.02",record_type="consumption",note="咖啡",
                              category_id=None,counterparty="咖啡店",counterparty_account="1234",counterparty_account_attrs=["tail"]),[wallet])
                send(dict(item,account_name="旧名"),[a])
                for patch in (dict(category_id="missing"),dict(record_subtype="currency_exchange"),dict(record_type="unknown"),
                              dict(amount="-1"),dict(occurred_at="0000-01-01T00:00:00Z"),dict(occurred_at="2026-01-01T23:59:60Z"),
                              dict(occurred_at="2026-01-01T23:59:59.1234567Z"),dict(counterparty_account="1234",counterparty_account_attrs=[]),
                              dict(counterparty_account="1",counterparty_account_attrs=["full","tail"]),
                              dict(counterparty_account="1",counterparty_account_attrs=["unknown"])):
                    send(dict(item,**patch),[a],400)
            capture_response("transfer-commands" if transfer else "ordinary-commands",responses=rows)

        cases(False)
        cases(True)

    if os.environ.get("FT_PAGE_FIXTURES"):
        verify_compose_commands()

    if os.environ.get("FT_CATEGORY_PERF_LOG"):
        insert_tree()
        sql(f"""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<10000)
            INSERT INTO cash_transactions(workspace_id,account_id,occurred_at,amount,currency,created_at,
                record_type,record_subtype,record_origin,record_id)
            SELECT '{workspace}',{savings_id},CURRENT_TIMESTAMP,'-1','CNY',CURRENT_TIMESTAMP,
                'consumption','not_applicable','manual','cost-' || i FROM n;
            INSERT INTO cash_entries(id,workspace_id,root_transaction_id,revision,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,identity_transaction_id)
            SELECT record_id,workspace_id,id,1,'','','','[]','[]',id FROM cash_transactions
                WHERE record_id LIKE 'cost-%';
            INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            SELECT workspace_id,id,record_id,'{{}}','[]' FROM cash_transactions WHERE record_id LIKE 'cost-%';""")

        def measure(call, samples, warm):
            before = rss_kib()
            offset = log.stat().st_size
            started = time.perf_counter()
            result = call()
            elapsed = (time.perf_counter()-started)*1000
            delta = max(0, rss_kib()-before)
            with log.open("rb") as stream:
                stream.seek(offset)
                count = sum(b"sqlx::query" in row and any(verb in row for verb in
                    [b"SELECT", b"INSERT", b"UPDATE", b"DELETE"]) for row in stream)
            if not warm:
                samples.append((elapsed, delta, count))
            return result

        def remove_leaf():
            conn = http.client.HTTPConnection(server.hostname, server.port, timeout=10)
            conn.request("DELETE", "/api/v1/"+leaf, json.dumps(confirmation(view)),
                         {"Authorization":"Bearer "+token,"Content-Type":"application/json","x-ft-workspace-id":workspace})
            res = conn.getresponse()
            result = json.loads(res.read())
            conn.close()
            assert res.status == 200 and result["cleared_transaction_count"] == 10000, result

        impacts, deletions = [], []
        for i in range(35):
            key = f"perf-{5*i+4}"
            leaf = "cash-categories/"+key
            sql(f"""UPDATE cash_entries SET category_id='{key}' WHERE id LIKE 'cost-%';
                UPDATE cash_transactions SET category_id='{key}' WHERE record_id LIKE 'cost-%';
                UPDATE cash_entry_members SET standalone_values='{{"category_id":"{key}"}}' WHERE entry_id LIKE 'cost-%';""")
            view = measure(lambda: catalog(path=leaf+"/deletion-impact"), impacts, i<5)
            assert view["direct_usage_count"] == 10000
            measure(remove_leaf, deletions, i<5)
        for label, samples, ms_limit, query_limit in [("impact",impacts,1500,5), ("delete",deletions,1000,12)]:
            times, memory, counts = zip(*samples)
            p95 = sorted(times)[28]
            print("pg" if pg else "sqlite",label,"10000, queries",max(counts),
                  "P95 ms",round(p95,2),"RSS delta KiB",max(memory))
            assert p95 <= ms_limit and max(memory) <= 131072 and 2 <= min(counts) <= max(counts) <= query_limit

        # 一万笔收支中每轮选择一百笔，每笔有两个成员。
        sql(f"""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<3500)
            INSERT INTO cash_transactions(workspace_id,account_id,occurred_at,amount,currency,created_at,
                record_type,record_subtype,record_origin,record_id)
            SELECT '{workspace}',{savings_id},CURRENT_TIMESTAMP,'-3','CNY',CURRENT_TIMESTAMP,
                'consumption','not_applicable','manual','second-' || i FROM n;
            INSERT INTO cash_entry_members(workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields)
            SELECT workspace_id,id,replace(record_id,'second-','cost-'),'{{"note":"保留"}}','[]'
                FROM cash_transactions WHERE record_id LIKE 'second-%';
            UPDATE workspaces SET ledger_seq=9007199254740993 WHERE id='{workspace}';""")
        targets = [f"cash-entry:cost-{n}" for n in range(1,101)]
        version = 9007199254740993
        batch_times = []
        for i in range(35):
            chosen = "perf-999" if i%2 == 0 else None
            result = measure(lambda: classify(targets,version,chosen),batch_times,i<5)
            version += 1
            assert result == dict(projection_version=version,projection_count=100,
                                  updated_transaction_count=200,category_id=chosen)
        assert sql("SELECT count(*) FROM cash_entries WHERE category_id='perf-999'") == "100"
        assert sql("SELECT count(*) FROM cash_entry_members WHERE standalone_values ->> 'category_id'='perf-999'") == "0"
        times, memory, counts = zip(*batch_times)
        print("pg" if pg else "sqlite", "classify 100, queries", max(counts),
              "P95 ms",round(sorted(times)[28],2),"RSS delta KiB",max(memory))
        assert sorted(times)[28] <= 500 and max(memory) <= 96*1024 and 2 <= min(counts) <= max(counts) <= 12

        delete_times = []
        for i in range(35):
            batch_ids = [f"cash-entry:cost-{100*i+n}" for n in range(1,101)]
            result = measure(lambda: deletion(batch_ids,version),delete_times,i<5)
            version += 1
            assert result == dict(projection_version=version,projection_count=100,
                                  transaction_count=200,relation_group_count=0,deleted=True)
        times, memory, counts = zip(*delete_times)
        print("pg" if pg else "sqlite", "delete 100, queries", max(counts),
              "P95 ms",round(sorted(times)[28],2),"RSS delta KiB",max(memory))
        assert sorted(times)[28] <= 1000 and max(memory) <= 96*1024 and 2 <= min(counts) <= max(counts) <= 120

    sql("UPDATE workspace_memberships SET role='viewer'")
    deletion(groups[1:],version,status=403)
    currencies(batch, 403)
    account_call(update, "disable", original["account_id"], 403, "PATCH")
    assert not account_call(account_id=new_id)["capabilities"]["can_update"]
    account_call(dict(loan, name="无权限"), key="viewer", status=403)

    def check_cash_dates():
        cli("workspace", "create", "--name", "时区")
        wallet = str(cli("account", "create", "--name", "现金")["id"])

        def add(instant):
            saved = cli("cash", "add", "--account", wallet, "--currency", "CNY", "--amount=-1",
                        "--occurred-at", instant, "--type", "consumption", "--subtype", "not_applicable", "--json")
            return saved["receipt"]["retained_transaction_id"]

        def check_day(zone, day, expected):
            args = ("--timezone", zone, "--date-from", day, "--date-to", day, "--json")
            listing = cli("cash", "list", "--start-index", "0", *args)["page"]
            assert listing["total_count"] == len(expected)
            assert {item["transaction_id"] for item in listing["items"]} == set(expected)
            months = cli("cash", "summary", *args)["months"]
            assert months == listing["monthly_summaries"]
            if expected:
                month, = months
                assert month["month"] == day[:7]
                assert month["currencies"][0]["expense"] == str(-len(expected))
            else:
                assert not months

        same = add("2026-08-31T17:00:00Z")
        check_day("UTC", "2026-08-31", [same])
        check_day("Asia/Shanghai", "2026-08-31", [])
        check_day("Asia/Shanghai", "2026-09-01", [same])

        add("2026-03-08T04:59:59.999999Z")
        spring = [add("2026-03-08T05:00:00Z"), add("2026-03-09T03:59:59.999999Z")]
        add("2026-03-09T04:00:00Z")
        check_day("America/New_York", "2026-03-08", spring)

        add("2026-11-01T03:59:59.999999Z")
        autumn = [add("2026-11-01T04:00:00Z"), add("2026-11-01T05:30:00Z"),
                  add("2026-11-01T06:30:00Z"), add("2026-11-02T04:59:59.999999Z")]
        add("2026-11-02T05:00:00Z")
        check_day("America/New_York", "2026-11-01", autumn)
        print("收支列表及汇总跨月、夏令时起止日通过")

    check_cash_dates()
