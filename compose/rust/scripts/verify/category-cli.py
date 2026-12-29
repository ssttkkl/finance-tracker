"""在独立测试服务用真实 ft 验证分类命令及 JSON 输出。"""
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.parse
import uuid

origin, = sys.argv[1:]
if not __debug__ or urllib.parse.urlsplit(origin).hostname != "127.0.0.1":
    raise RuntimeError("需要在本机独立测试服务启用断言")


def ft(*args, fail=False, server=origin):
    cmd = ["target/debug/ft-cli", "--server", server, *map(str,args)]
    result = subprocess.run(cmd, text=True, capture_output=True, timeout=15)
    assert bool(result.returncode) == fail, (args[:2], result.stderr[:180])
    value = json.loads(result.stdout)
    if fail:
        assert value["error"]["code"]
    return value


class TestServer(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def respond(self):
        self.server.calls.append(self.path)
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        status = self.server.status
        if status == 0:
            self.close_connection = True
            return
        self.send_response(status)
        if status == 307 and self.path != "/other":
            self.send_header("Location", "/other")
        self.end_headers()
        self.wfile.write(self.server.body)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = respond


def check_maintenance_responses(fake, server):
    def reject(args, payload, *, read=False, status=200):
        fake.status = status
        fake.body = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        fake.calls.clear()
        error = ft(*args, "--json", server=server, fail=True)["error"]
        assert len(fake.calls) == 1
        if read:
            assert error == {"code": "protocol_error"}
        else:
            assert error["code"] == "result_unknown" and error["commit_state"] == "unknown"

    preview = ("cash", "delete", "cash-entry:test", "--ledger-seq", 1)
    delete = (*preview, "--confirm")
    impact = dict(projection_count=1, transaction_count=2, relation_group_count=1)
    deleted = dict(impact, deleted=True, projection_version=2)
    for patch in (dict(deleted=False), dict(projection_version=1), dict(projection_version=3),
                  dict(commit_state="unknown"), dict(ok=False), dict(committed=False),
                  dict(error=dict(code="version_conflict"))):
        reject(delete, dict(deleted, **patch))
    for patch in (dict(projection_count=2), dict(transaction_count=0),
                  dict(relation_group_count=-1), dict(relation_group_count=2)):
        reject(preview, dict(impact, **patch), read=True)
        reject(delete, dict(deleted, **patch))
    reject(delete, {"error":{"code":"conflict"}, "committed":True}, status=409)
    reject(delete, b'{"error":{"code":"conflict"},"commit_state":"unknown","commit_state":"not_committed"}',
           status=409)
    reject(preview, impact, status=202, read=True)
    reject(delete, deleted, status=202)
    reject(delete, {"error":{"code":"conflict"}, "commit_state":"unknown"}, status=409)
    reject(delete, b"gateway error", status=409)
    reject(delete, b'{"deleted":false,"deleted":true,"projection_version":2,"projection_count":1,'
                   b'"transaction_count":2,"relation_group_count":1}')
    classify = ("cash", "categorize", "cash-entry:test", "--ledger-seq", 1, "--category", "foo")
    result = dict(projection_version=2, projection_count=1, updated_transaction_count=2, category_id="foo")
    for patch in (dict(category_id=None), dict(category_id="other"), dict(projection_count=2),
                  dict(updated_transaction_count=0), dict(projection_version=3)):
        reject(classify, dict(result, **patch))
    reject(classify, list(result.values()))
    reject(("category","impact","foo"), dict(category_id="other", revision=1, category_revision=1,
                                               direct_usage_count=2, child_count=0), read=True)
    remove = ("category","delete","foo","--revision",1,"--category-revision",1,"--usage",2,"--confirm")
    cleared = dict(deleted="foo", category_id="foo", cleared_transaction_count=2, revision=2)
    for patch in (dict(category_id="other"), dict(deleted="other"), dict(cleared_transaction_count=1),
                  dict(revision=1)):
        reject(remove, dict(cleared, **patch))
    item = dict(id="foo", name="餐饮", revision=2, depth=1, parent_id=None,
                description=None, path=["餐饮"], sort_order=1)
    reject(("category","edit","other","--name","餐饮","--revision",1), item)
    reject(("category","create","--name","早餐","--revision",1), item)
    reject(("category","reorder","foo","--direction","last","--revision",2), item)
    child = dict(item, id="child", parent_id="foo", name="早餐", depth=2, path=["餐饮", "早餐"])
    reject(("category","list"), dict(revision=2, count=1, items=[child]), read=True)
    reject(("category","list"), dict(revision=2, count=2, items=[item, dict(child, path=["食物","早餐"])]), read=True)
    reject(("category","list"), dict(revision=2, count=2, items=[item, item]), read=True)
    reject(("category","list"), dict(revision=3, count=1, items=[item]), read=True)
    reject(("category","list"), dict(revision=2, items=[item], count=2), read=True)
    reject(("category","list"), dict(revision=2, count=1, items=[["foo",None,"餐饮",None,["餐饮"],1,0,2]]), read=True)


def check_transport(tmp):
    original = os.environ["FT_CLI_STATE"]
    with HTTPServer(("127.0.0.1", 0), TestServer) as fake:
        fake.calls, fake.status, fake.body = [], 503, b"{}"
        server = f"http://127.0.0.1:{fake.server_port}"
        thread = Thread(target=fake.serve_forever, daemon=True)
        thread.start()
        try:
            listing = ("category","list","--json")
            create = ("category","create","--name","餐饮","--revision",0,"--json")
            for args in [listing, create]:
                assert ft(*args,server=server,fail=True)["error"]["code"] == "authentication_required"
            assert fake.calls == []
            path = Path(tmp)/"mock.json"
            os.environ["FT_CLI_STATE"] = str(path)
            path.write_text(json.dumps(dict(server=server, token="dummy", active_workspace_id="local")))
            check_maintenance_responses(fake, server)
            for fake.status in [0, 503, 200, 307]:
                fake.calls.clear()
                error = ft(*create,server=server,fail=True)["error"]
                assert error["code"] == "result_unknown" and error["commit_state"] == "unknown", error
                assert fake.calls == ["/api/v1/cash-categories"]
            fake.status = 200
            fake.body = b'{"items":[[1,"test","cash",true,["CNY"]]]}'
            assert ft("account","list","--json",server=server,fail=True)["error"]["code"] == "protocol_error"
            fake.body = b'{"id":"1","revision":1,"name":"test","path":["test"],"sort_order":1,"depth":1,"parent_id":null}'
            assert ft(*create,server=server,fail=True)["error"]["code"] == "result_unknown"
            fake.body = b'{"projection_version":2,"projection_count":1,"updated_transaction_count":1}'
            classify = ("cash","categorize","cash-entry:test","--ledger-seq",1,"--category","foo","--json")
            assert ft(*classify,server=server,fail=True)["error"]["code"] == "result_unknown"
            fake.body = b'{"error":{"code":"private message"},"commit_state":"private"}'
            for fake.status, code in [(401,"authentication_required"),(403,"workspace_forbidden"),(400,"request_failed")]:
                assert ft(*listing,server=server,fail=True) == {"error":{"code":code,"status":fake.status}}
            fake.status = 0
            assert ft(*listing,server=server,fail=True) == {"error":{"code":"network_unavailable"}}
            fake.status, fake.body = 200, b'{"revision":9007199254740993,"items":[],"count":0}'
            assert ft(*listing,server=server)["revision"] == "9007199254740993"
        finally:
            os.environ["FT_CLI_STATE"] = original
            fake.shutdown()
            thread.join()


with tempfile.TemporaryDirectory() as tmp:
    os.environ["FT_CLI_STATE"] = str(Path(tmp)/"session.json")
    ft("auth","register","--email",f"{uuid.uuid4()}@example.invalid","--password","password-123456")
    workspace = ft("workspace","create","--name","分类测试")["active_workspace_id"]
    assert ft("--json","category","list","--workspace",workspace) == {"revision":"0","items":[]}
    check_transport(tmp)
    assert "category" in ft("--json","category","--help")["help"]
    os.environ["FT_SERVER_URL"] = origin
    assert "category" in ft("category","--json")["help"]
    assert ft("category","list","--workspace","different","--json",fail=True) == {"error":{"code":"workspace_conflict","status":409}}
    assert ft("category","list","--bad","--json",fail=True) == {"error":{"code":"unknown_option"}}
    assert ft("category","create","--name","A","--name","B","--revision",0,"--json",fail=True) == {"error":{"code":"duplicate_option","parameter":"--name"}}
    root = ft("category","create","--name","餐饮","--description","日常","--revision",0,"--json")
    assert set(root) == {"id","parent_id","name","description","path","depth","sort_order","revision"}
    assert root["parent_id"] is None and root["revision"] == "1" and root["path"] == ["餐饮"]
    category = root["id"]
    child = ft("category","create","--name","早餐","--parent",category,"--revision",1,"--json")["id"]
    assert ft("category","impact",category,"--json")["child_count"] == 1
    stale = ft("category","edit",category,"--name","过期","--revision",1,"--json",fail=True)
    assert stale["error"]["code"] == "category.revision_conflict" and stale["error"]["status"] == 409
    renamed = ft("category","edit",category,"--revision",2,"--name","吃饭","--clear-description","--json")
    assert renamed["description"] is None
    assert ft("category","list","--json")["items"][1]["path"] == ["吃饭","早餐"]
    ft("category","edit",child,"--root","--parent",category,"--revision",3,"--json",fail=True)
    ft("category","edit",child,"--root","--revision",3,"--json")
    moved = ft("category","reorder",child,"--revision",4,"--direction","before_target","--target",category,"--json")
    assert moved["revision"] == "5" and ft("category","list","--json")["items"][0]["id"] == child
    account = ft("account","create","--name","零钱","--currency","CNY")["id"]
    def balances():
        return ft("account","show",account,"--json")["balances"]
    add = ("--currency","CNY","--occurred-at","2026-11-19T12:00:00Z","--type","consumption","--json")
    for alias in ("0"+str(account),"+"+str(account)):
        bad = ft("cash","add","--account",alias,"--amount=-1",*add,fail=True)
        assert bad["error"]["code"] == "account_not_available"
    for i in range(2):
        saved = ft("cash","add","--account",account,f"--amount=-{i+1}",*add)
        assert saved["receipt"]["status"] == "success"
    page = ft("ledger","pages","--section","cash_entries")
    ids = ["cash-entry:"+entry["id"] for entry in page["items"]]
    assert len(ids) == 2
    seq = page["ledger_seq"]
    action = ("cash","categorize",*ids,"--json")
    for extra in [(), ("--category",child,"--clear")]:
        assert ft(*action,"--ledger-seq",seq,*extra,fail=True) == {"error":{"code":"invalid_parameter","parameter":"--category"}}
    for invalid in [[], [ids[0],ids[0]], [ids[1],"  "]]:
        assert ft("cash","categorize",*invalid,"--json","--ledger-seq",seq,"--category",child,fail=True) == {"error":{"code":"invalid_selection"}}
    assert ft("ledger","pages","--section","cash_entries")["ledger_seq"] == seq
    assigned = ft(*action,"--ledger-seq",seq,"--category",child)
    assert assigned == dict(projection_version=str(seq+1),projection_count=2,updated_transaction_count=2,category_id=child)
    assert ft(*action,"--ledger-seq",seq+1,"--category",child) == assigned
    ft(*action,"--ledger-seq",seq,"--clear",fail=True)
    impact = ft("category","impact",child,"--json")
    assert set(impact) == {"category_id","revision","category_revision","direct_usage_count","child_count"}
    assert impact["direct_usage_count"] == 2 and isinstance(impact["category_revision"], str)
    deletion = ("category","delete",child,"--revision",impact["revision"],
                "--category-revision",impact["category_revision"],"--json")
    assert ft(*deletion,"--confirm",fail=True) == {"error":{"code":"invalid_parameter","parameter":"--usage"}}
    missing = ft(*deletion,"--usage",2,fail=True)
    assert missing == {"error":{"code":"missing_parameter","parameter":"--confirm"}}
    cleared = ft("cash","categorize",ids[0],"--ledger-seq",seq+1,"--clear","--json")
    assert cleared["category_id"] is None and cleared["projection_version"] == str(seq+2)
    ft(*deletion,"--usage",2,"--confirm",fail=True)
    assert ft("category","impact",child,"--json")["direct_usage_count"] == 1
    assert ft(*deletion,"--usage",1,"--confirm") == dict(category_id=child,cleared_transaction_count=1,revision="6")
    version = ft("ledger","pages","--section","cash_entries")["ledger_seq"]
    delete = ("cash","delete",*ids,"--ledger-seq",version,"--json")
    impact = dict(projection_count=2,transaction_count=2,relation_group_count=0)
    assert ft(*delete) == impact
    assert balances()[0]["balance"] == "-3.00"
    assert ft(*delete,"--confirm") == dict(impact,deleted=True,projection_version=str(version+1))
    assert ft(*delete,"--confirm",fail=True)["error"]["code"] == "projection.version_conflict"
    assert ft("ledger","pages","--section","cash_entries")["items"] == []
    for section in ["cash_transactions","cash_transaction_components"]:
        assert ft("ledger","pages","--section",section)["items"] == [], section
    assert balances() == []
    bill = Path(tmp)/"reimport.csv"
    bill.write_text("""微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-06-12 08:00:00,商户消费,店铺,咖啡,支出,¥28.00,零钱,已支付,AGAIN,M1,
""", encoding="utf-8")
    def import_one():
        ft("import","run",bill,"--account-id",account)
        page = ft("ledger","pages","--section","cash_entries")
        entry, = page["items"]
        return "cash-entry:"+entry["id"], page["ledger_seq"]
    original, version = import_one()
    ft("cash","delete",original,"--ledger-seq",version,"--confirm","--json")
    restored, latest = import_one()
    assert balances()[0]["balance"] == "-28.00"
    assert restored != original and latest == version + 2
    label = "餐饮\n早餐\x1b[2J"
    revision = ft("category","list","--json")["revision"]
    command = ["target/debug/ft-cli","category"]
    created = subprocess.check_output([*command,"create","--name",label,"--revision",revision],text=True)
    listed = subprocess.check_output([*command,"list"],text=True)
    assert any(item["name"] == label for item in ft("category","list","--json")["items"])
    for text in (created, listed):
        assert r"餐饮\n早餐\u{1b}[2J" in text and "\x1b" not in text
    print("分类与收支删除 CLI 命令及 JSON 输出通过")
