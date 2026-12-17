"""在独立测试服务用真实 ft 验证分类命令及 JSON 输出。"""
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread
import http.client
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

    do_GET = do_POST = do_PUT = respond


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
            for fake.status in [0, 503, 200, 307]:
                fake.calls.clear()
                error = ft(*create,server=server,fail=True)["error"]
                assert error["code"] == "result_unknown" and error["commit_state"] == "unknown", error
                assert fake.calls == ["/api/v1/cash-categories"]
            fake.status = 200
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
            fake.status, fake.body = 200, b'{"revision":9007199254740993,"items":[]}'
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
    # 目前只有 HTTP 账户创建接口能指定币种。
    conn = http.client.HTTPConnection("127.0.0.1",urllib.parse.urlsplit(origin).port,timeout=10)
    token = json.loads(Path(os.environ["FT_CLI_STATE"]).read_text())["token"]
    conn.request("POST","/api/v1/accounts",json.dumps(dict(name="零钱",account_type="cash",currencies=["CNY"])),
                 {"Authorization":"Bearer "+token,"Content-Type":"application/json","x-ft-workspace-id":workspace})
    res = conn.getresponse()
    assert res.status == 200
    account = json.loads(res.read())["id"]
    conn.close()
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
    assert ft(*delete,"--confirm") == dict(impact,deleted=True,projection_version=str(version+1))
    assert ft(*delete,"--confirm",fail=True)["error"]["code"] == "projection.version_conflict"
    assert ft("ledger","pages","--section","cash_entries")["items"] == []
    for section in ["cash_transactions","cash_transaction_components"]:
        assert ft("ledger","pages","--section",section)["items"] == [], section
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
    assert restored != original and latest == version + 2
    print("分类与收支删除 CLI 命令及 JSON 输出通过")
