#!/usr/bin/env python3
"""ft-cli 端到端测试：只用 CLI 覆盖全部命令面与关键错误路径。

设计约束：
- 不直接发 HTTP（`/healthz` 只用于等server就绪），所有断言都经 `ft-cli`；
- 断言分两层：命令成功 + 结果语义（行数、金额、时间、幂等、错误码）；
- `--report FILE` 输出机器可读结果，供新旧 CLI 对照与 CI 归档。

用法：cli_e2e.py <服务端根 URL> <工作目录> [--report FILE]
退出码非 0 表示有断言失败。
"""

import json
import os
import subprocess
import sys
from decimal import Decimal
from urllib.parse import urlencode

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
BIN = os.path.join(ROOT, "target", "debug")
FIXTURES = os.path.join(ROOT, "scripts", "gate", "fixtures-real")

BASE = sys.argv[1]
WORK = sys.argv[2]
REPORT = None
if "--report" in sys.argv:
    REPORT = sys.argv[sys.argv.index("--report") + 1]

CLI = os.path.join(BIN, "ft-cli")
ENV = dict(os.environ)
ENV["FT_SERVER_URL"] = BASE
ENV["FT_CLI_STATE"] = os.path.join(WORK, "cli.json")

assertions = []


def record(name, ok, detail=""):
    assertions.append({"name": name, "ok": bool(ok), "detail": detail})
    return ok


def cli(*args, expect_ok=True):
    result = subprocess.run([CLI] + list(args), capture_output=True, text=True, env=ENV)
    if expect_ok and result.returncode != 0:
        raise SystemExit("ft-cli %s 失败: %s%s" % (" ".join(args), result.stdout[-300:], result.stderr[-300:]))
    return result


def expect_error(code, *args):
    result = cli("--json", *args, expect_ok=False)
    assert result.returncode != 0, args[:2]
    assert result.stdout.strip(), (args[:2], "JSON 错误为空")
    detail = json.loads(result.stdout)
    assert detail["error"]["code"] == code, (args[:2], detail["error"]["code"])
    return detail


def cli_json(*args, expect_ok=True):
    result = cli(*args, expect_ok=expect_ok)
    if not result.stdout.strip():
        return {"error": {"raw": (result.stdout + result.stderr)[-300:]}}
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError:
        return {"error": {"raw": result.stdout[-300:]}}


def error_code(payload, stderr=""):
    code = ((payload or {}).get("error") or {}).get("code")
    if code:
        return code
    # 失败时 CLI 把稳定错误码打到 stderr：`错误: <code> (HTTP nnn)`
    import re
    match = re.search(r"错误: ([a-z0-9_]+)", stderr or "")
    return match.group(1) if match else None


def cli_json_of(result):
    try:
        return json.loads(result.stdout) if result.stdout.strip() else {}
    except json.JSONDecodeError:
        return {}


def as_list(payload, key):
    if isinstance(payload, list):
        return payload
    if isinstance(payload, dict):
        value = payload.get(key)
        if isinstance(value, list):
            return value
    return []


def canonical(text):
    value = Decimal(str(text))
    out = format(value.normalize(), "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out


def dump(section, limit=200):
    rows, cursor = [], None
    for _ in range(400):
        args = ["ledger", "pages", "--section", section, "--limit", str(limit)]
        if cursor:
            args += ["--cursor", cursor]
        page = cli_json(*args)
        if "items" not in page:
            return None
        rows.extend(page["items"])
        cursor = page.get("next")
        if not cursor:
            break
    return rows


def check_concurrent_login(other_login=True):
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from pathlib import Path
    from threading import Thread, Event

    started, finish = Event(), Event()

    class Deferred(BaseHTTPRequestHandler):
        def do_POST(self):
            started.set()
            finish.wait(10)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'{"ok":false}')

        def log_message(self, *_):
            pass

    path = Path(WORK) / "race.json"
    env = dict(ENV, FT_CLI_STATE=str(path))
    with HTTPServer(("127.0.0.1", 0), Deferred) as server:
        base = f"http://127.0.0.1:{server.server_port}"
        original = json.dumps(dict(server=base, token="first", active_workspace_id=None))
        path.write_text(original)
        Thread(target=server.handle_request, daemon=True).start()
        slow = subprocess.Popen([CLI, "--server", base, "--json", "auth", "logout"],
                                env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            assert started.wait(5)
            if other_login:
                subprocess.run([CLI, "auth", "register", "--email", "race@example.invalid",
                                "--password-stdin"], env=env, input=b"Test-race-1234",
                               stdout=subprocess.DEVNULL, timeout=5, check=True)
            else:
                path.write_text(json.dumps(dict(server=base, token="first", active_workspace_id="other")))
            new = path.read_text()
        finally:
            finish.set()
            out, _ = slow.communicate(timeout=5)
        assert slow.returncode != 0
        if other_login:
            assert new == path.read_text() and json.loads(out)["error"]["code"] == "session_changed"
        else:
            assert not json.loads(path.read_text()).get("token")
            assert json.loads(out)["error"]["code"] == "protocol_error"
    path.write_text(original)
    for code in ("network_unavailable", "authentication_required"):
        result = subprocess.run([CLI, "--server", base, "--json", "auth", "logout"],
                                env=env, capture_output=True)
        assert result.returncode and json.loads(result.stdout)["error"]["code"] == code
        assert not json.loads(path.read_text()).get("token")


def check_identity():
    check_concurrent_login()
    check_concurrent_login(False)
    from pathlib import Path
    import stat
    def invoke(name, *args, password=None, ok=True):
        path = Path(WORK) / (name + ".json")
        env = dict(ENV, FT_CLI_STATE=str(path))
        result = subprocess.run([CLI, "--json", *args], input=password, text=True, capture_output=True, env=env)
        assert (result.returncode == 0) == ok, (args[:2], result.returncode)
        data = json.loads(result.stdout)
        if name != "anonymous" and path.exists():
            assert stat.S_IMODE(path.stat().st_mode) == 0o600
            token = json.loads(path.read_text()).get("token")
            if token:
                assert token not in result.stdout + result.stderr
        if not ok:
            assert data["error"]["code"]
        return data

    email = "owner@example.invalid"
    secret = "  Test-login-1234 "
    for value in ("", "x" * 8193):
        invoke("owner", "auth", "register", "--email", email, "--password-stdin", password=value, ok=False)
    invoke("owner", "auth", "register", "--email", email, "--password-stdin", "--password", secret, ok=False)
    created = invoke("owner", "auth", "register", "--email", email, "--password-stdin", password=secret + "\r\n")
    assert created == {"user": {"email": email}, "active_workspace_id": None, "workspaces": []}
    handle = (Path(WORK) / "owner.json").open()
    with handle:
        invoke("owner", "auth", "logout")
        assert json.load(handle)["token"]
    invoke("owner", "auth", "login", "--email", email, "--password-stdin", password=secret)
    owner = lambda *args, **opts: invoke("owner", "workspace", *args, **opts)
    guest = lambda *args, **opts: invoke("guest", "workspace", *args, **opts)
    first = owner("create", "--name", "First")
    wid = first["active_workspace_id"]
    assert first == owner("list") == invoke("owner", "auth", "status")
    assert owner("current")["id"] == wid
    owner("rename", "--name", "Wrong", "--workspace", "other", ok=False)
    assert owner("rename", "--name", "Family", "--workspace", wid)["workspaces"][0]["name"] == "Family"
    invitation = owner("invite", "create", "--role", "viewer")
    assert set(invitation) == {"token", "role", "expires_in_days"}
    token = invitation["token"]
    preview = invoke("anonymous", "workspace", "invite", "preview", token)
    assert preview["workspace"]["name"] == "Family" and preview["role"] == "viewer"
    invoke("guest", "auth", "register", "--email", "guest@example.invalid",
                 "--password", "Test-guest-1234")
    assert guest("invite", "accept", token)["active_workspace_id"] == wid
    assert guest("current")["role"] == "viewer"
    denied = guest("rename", "--name", "blocked", ok=False)
    assert denied["error"]["code"] != "result_unknown"
    listing = owner("member", "list")
    assert set(listing) == {"workspace", "members"} and len(listing["members"]) == 2
    assert listing["workspace"] == {"id": wid, "name": "Family"}
    assert all(set(m) == {"user_id", "email", "role", "is_self"} for m in listing["members"])
    uid = next(m["user_id"] for m in listing["members"] if m["email"] == "guest@example.invalid")
    updated = owner("member", "set-role", uid, "--role", "editor", "--workspace", wid)
    assert any(m["user_id"] == uid and m["role"] == "editor" for m in updated["members"])
    unknown_workspace_write("disconnect", "member", "set-role", uid, "--role", "viewer", session="owner")
    assert guest("current")["role"] == "viewer"
    unknown_workspace_write("disconnect", "member", "remove", uid, session="owner")
    assert len(owner("member", "list")["members"]) == 1
    invite = owner("invite", "create", "--role", "editor")
    unknown_workspace_write("disconnect", "invite", "accept", invite["token"], session="guest")
    assert guest("list")["active_workspace_id"] == wid
    assert guest("current")["role"] == "editor"
    assert owner("member", "remove", uid) == {"ok": True}
    owner("delete", "--confirm-name", "Wrong", ok=False)
    assert not owner("delete", "--confirm-name", "Family")["workspaces"]
    record("auth.stdin-atomic-workspace", True)


def interrupted_write(args, mode, other_batch=None, *, other_account=None, session=None):
    import http.client
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from pathlib import Path
    from threading import Thread
    from urllib.parse import urlsplit

    server = urlsplit(BASE)
    calls = []
    class Disconnect(BaseHTTPRequestHandler):
        def log_message(self,*args):
            pass

        def forward(self):
            key = self.headers.get("Idempotency-Key")
            payload = self.rfile.read(int(self.headers.get("Content-Length",0)))
            currency = self.path == "/api/v1/cash-import/accounts/currency-requirements"
            if currency:
                key = json.loads(payload)["items"][0]["idempotency_key"]
            calls.append((self.command, self.path, key))
            lookup = self.path.startswith("/api/v1/cash-mutations/receipts/")
            account = self.command == "POST" and (self.path == "/api/v1/accounts" or currency)
            submit = account or self.path.endswith(("/confirm", "/commit", "/commands"))
            if mode == "queued_missing_source" and self.path.endswith("/preview-jobs"):
                assert json.loads(payload)["job_id"] == self.server.preview["batch_id"]
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(self.server.preview).encode())
                return
            if submit and mode in ("other_selection", "other_upload", "other_preview", "wrong_account",
                                    "private_details", "private_currency"):
                self.send_error(503)
                return
            if lookup and mode in ("missing", "unproved_missing", "other_selection"):
                self.send_error(404)
                return
            conn = http.client.HTTPConnection(server.hostname,server.port,timeout=10)
            headers = dict(self.headers)
            if self.path.endswith("/preview") and mode == "other_selection":
                # 服务端预览、映射与状态保持一致，但与用户明确选择的账户不同。
                request = json.loads(payload)
                if request["account_id"] is not None:
                    request["account_id"] = other_account
                else:
                    request["mappings"][-1][1] = other_account
                payload = json.dumps(request).encode()
                headers = {name: value for name, value in headers.items() if name.lower() != "content-length"}
            conn.request(self.command, self.path, payload, headers)
            response = conn.getresponse()
            data = response.read()
            conn.close()
            if mode == "account_rejected":
                self.send_response(response.status)
                self.end_headers()
                self.wfile.write(data)
                return
            assert response.status == 200
            if currency and mode in ("account_false","account_nested","account_wrong_id"):
                body = json.loads(data)
                if mode == "account_false":
                    body["committed"] = False
                elif mode == "account_nested":
                    body["results"][0]["committed"] = False
                else:
                    body["results"][0]["receipt_id"] = "d6572431-27ba-4a67-9e26-a8ed7907b277"
                data = json.dumps(body).encode()
            if account and mode == "account_short":
                data = b'{"committed":true}'
            if mode in ("wrong_account_receipt","wrong_account_kind","wrong_account_data"):
                if account:
                    self.close_connection = True
                    return
                if lookup:
                    body = json.loads(data)
                    if mode == "wrong_account_receipt":
                        body["receipt_id"] = "d6572431-27ba-4a67-9e26-a8ed7907b277"
                    elif mode == "wrong_account_kind":
                        body["operation_kind"] = "account_delete"
                    else:
                        body["account"]["currencies"] = ["JPY"]
                    data = json.dumps(body).encode()
            if self.command != "GET" and self.path.startswith("/api/v1/auth/"):
                if mode == "disconnect":
                    self.close_connection = True
                    return
                if mode == "repeated_state":
                    self.send_response(409)
                    self.end_headers()
                    self.wfile.write(b'{"error":{"code":"conflict"},"commit_state":"unknown","commit_state":"not_committed"}')
                    return
                if mode == "ambiguous_conflict":
                    self.send_response(409)
                    self.end_headers()
                    self.wfile.write(b'{"error":{"code":"workspace_conflict"},"commit_state":"unknown"}')
                    return
                if mode == "broken_rejection":
                    self.send_error(409)
                    return
                if mode == "gateway_failure":
                    self.send_error(502)
                    return
                body = json.loads(data)
                if mode == "wrong_name":
                    body["name"] = "错误名称"
                    for w in body["workspaces"]:
                        if w["id"] == body["id"]:
                            w["name"] = body["name"]
                elif mode == "conflicting":
                    body["commit_state"] = "unknown"
                data = json.dumps(body).encode()
            if submit and mode in ("disconnect", "missing", "wrong_batch"):
                self.close_connection = True
                return
            status = 200
            if self.path.endswith("/preview") and mode == "queued_missing_source":
                status = 202
                self.server.preview = json.loads(data)
                del self.server.preview["mappings"]["s2"]
                data = json.dumps({"job_id": self.server.preview["batch_id"]}).encode()
            elif self.path.endswith("/preview") and mode == "invalid_preview":
                data = json.dumps(dict(json.loads(data), batch_id="bad-reference")).encode()
            elif "/files?" in self.path and mode == "other_upload":
                data = json.dumps(dict(json.loads(data), batch_id=other_batch)).encode()
            elif self.path.endswith("/preview") and mode == "other_preview":
                data = json.dumps(dict(json.loads(data), batch_id=other_batch)).encode()
            elif self.path.endswith("/preview") and mode == "wrong_account":
                data = json.dumps(dict(json.loads(data), account_id=999999)).encode()
            elif self.path.endswith("/preview") and mode in ("private_details", "private_currency"):
                status = 422
                details = dict(preparation_id=self.path.split("/")[-2], path="private-debug")
                if mode == "private_details":
                    code = "import_account_required"
                    details.update(missing_sources=[dict(ref="s1",name="卡",count=1,raw="private-debug")],
                                   unresolved_rows=[dict(file=1,line=2,code="funding_unrecognized",password="private-debug")])
                else:
                    code = "import_account_currency_required"
                    details.update(missing_currencies=[dict(account_id=1,name="卡",currencies=["USD"],raw="private-debug")])
                data = json.dumps(dict(error=dict(code=code,details=details))).encode()
            elif self.path.endswith("/mapping?summary_only=true") and mode == "wrong_mapping":
                assert "items" not in json.loads(data)
                data = json.dumps(dict(json.loads(data), batch_id="another")).encode()
            elif self.path.endswith("/preview") and mode == "queue_full":
                status = 429
                data = b'{"error":{"code":"import_preview_queue_full","message":"private-debug"}}'
            elif submit and mode in ("unproved", "unproved_missing"):
                status = 409
                data = b'{"error":{"code":"proxy_error"}}'
            elif (submit or lookup) and mode == "bad_outcome":
                outcome = dict(has_business_writes=True,has_new_failures=False,reason_codes=["account_changed"])
                data = json.dumps(dict(json.loads(data),commit_outcome=outcome)).encode()
            elif (submit or lookup) and mode == "both_conflicting":
                data = json.dumps(dict(json.loads(data),commit_state="unknown")).encode()
            elif submit and mode == "timeout":
                status = 408
                data = b'{"error":{"code":"gateway_timeout"}}'
            elif submit and mode == "rejected_unknown":
                status = 409
                data = b'{"commit_state":"not_committed","error":{"code":"result_unknown"}}'
            elif submit and mode=="unknown":
                status = 409
                data = b'{"error":{"code":"result_unknown"},"commit_state":"unknown"}'
            elif (submit and mode == "array") or ((submit or lookup) and mode == "array_lookup"):
                receipt = json.loads(data)
                data = json.dumps([receipt[k] for k in
                    ("receipt_id","batch_id","inserted","updated","drafts","ledger_seq")]).encode()
            elif submit and mode == "wrapped_receipt":
                receipt = json.loads(data)
                rid = receipt.pop("receipt_id")
                data = json.dumps(dict(receipt_id=rid,replayed=True,
                                       result_summary=dict(receipt, entries=receipt["inserted"]))).encode()
            elif submit and mode == "nested_unknown":
                status = 409
                data = b'{"error":{"code":"proxy_error","details":{"commit_state":"unknown"}}}'
            elif submit and mode in ("blank", "conflicting", "excess_drafts"):
                body = json.loads(data)
                if mode == "blank":
                    body["receipt_id"] = "  "
                elif mode == "conflicting":
                    body["commit_state"] = "unknown"
                else:
                    body["drafts"] = body["inserted"] + 1
                data = json.dumps(body).encode()
            elif submit and mode == "malformed":
                data = b"bad gateway"
            elif lookup and mode == "wrong_batch":
                body = json.loads(data)
                body["batch_id"] = "other"
                data = json.dumps(body).encode()
            elif (submit and mode == "incomplete") or mode == "both_incomplete":
                body = json.loads(data)
                body.pop("retained_transaction_id" if "retained_transaction_id" in body else "receipt_id")
                data = json.dumps(body).encode()
            self.send_response(status)
            self.end_headers()
            self.wfile.write(data)

        do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = forward

    with HTTPServer(("127.0.0.1",0),Disconnect) as proxy:
        url = f"http://127.0.0.1:{proxy.server_port}"
        state = Path(WORK) / "interrupted-edit.json"
        source = Path(WORK) / (session + ".json") if session else Path(ENV["FT_CLI_STATE"])
        state.write_text(json.dumps(dict(json.loads(source.read_text()),server=url)))
        before = state.read_bytes()
        thread = Thread(target=proxy.serve_forever)
        thread.start()
        try:
            result = subprocess.run([CLI, "--json", *args],
                capture_output=True,text=True,timeout=12,env=dict(ENV,FT_CLI_STATE=str(state),FT_SERVER_URL=url))
        finally:
            proxy.shutdown()
            thread.join()
        if args[0] == "workspace":
            assert state.read_bytes() == before
    return calls, result


def unknown_workspace_write(mode, *args, session=None):
    calls, result = interrupted_write(["workspace", *args], mode, session=session)
    assert len(calls) == 1 and result.returncode != 0
    assert json.loads(result.stdout) == {"error":{"code":"result_unknown","commit_state":"unknown"}}
    assert "ft workspace list" in result.stderr


def check_workspace_writes(original_id):
    for mode in ("ambiguous_conflict", "broken_rejection", "repeated_state"):
        unknown_workspace_write(mode, "use", original_id)
    for mode in ("disconnect", "wrong_name", "conflicting"):
        name = "断线测试" + mode
        unknown_workspace_write(mode, "create", "--name", name)
        expect_error("workspace_access_denied", "account", "create", "--name", "旧选择")
        session = cli_json("workspace", "list")
        created = session["active_workspace_id"]
        assert [w["id"] for w in session["workspaces"] if w["name"] == name] == [created]
        assert not as_list(cli_json("account", "list"), "accounts")
        if mode == "disconnect":
            unknown_workspace_write("gateway_failure", "invite", "create", "--role", "viewer")
            unknown_workspace_write("disconnect", "use", original_id)
            assert cli_json("workspace", "list")["active_workspace_id"] == original_id
            cli_json("workspace", "use", created)
        unknown_workspace_write("disconnect", "rename", "--name", "改名后")
        assert cli_json("workspace", "current")["name"] == "改名后"
        unknown_workspace_write("disconnect", "delete", "--confirm-name", "改名后")
        session = cli_json("workspace", "list")
        assert session["active_workspace_id"] == original_id
        assert all(w["id"] != created for w in session["workspaces"])
        record("workspace.response." + mode, True)


def check_changed_selection(case, action, arguments, other_account):
    calls, result = interrupted_write(["import", action, *arguments], "other_selection",
                                      other_account=other_account)
    confirmed = any(path.endswith("/confirm") for _, path, _ in calls)
    code = json.loads(result.stdout).get("error", {}).get("code")
    record("import.changed-selection." + case, result.returncode != 0 and
           code == "import_preview_invalid" and not confirmed, f"code={code}, confirmed={confirmed}")


def check_account_recovery():
    def write(args, mode):
        seq = int(cli_json("ledger","version")["ledger_seq"])
        calls, result = interrupted_write(["account", *args],mode)
        assert int(cli_json("ledger","version")["ledger_seq"]) == seq + 1
        first = 1 if args[0] == "add-currency" else 0
        key = calls[first][2]
        assert key and calls[first][0] == "POST"
        assert calls[first+1:] == [("GET","/api/v1/cash-mutations/receipts/by-key?key="+key,None)], (mode,calls)
        value = json.loads(result.stdout)
        if mode in ("disconnect","account_short","account_false","account_nested","account_wrong_id"):
            assert result.returncode == 0 and "error" not in value, mode
            return value
        assert result.returncode and value == {"error":dict(code="result_unknown",commit_state="unknown",operation_id=key)}

    modes = ("account_short","disconnect","wrong_account_kind","wrong_account_data","wrong_account_receipt","missing")
    for n,mode in enumerate(modes):
        name = "收据测试"+str(n)
        created = write(["create","--name",name],mode)
        if created:
            account = str(created["id"])
            assert created == dict(id=int(account),name=name,type="cash",active=True)
    calls, denied = interrupted_write(["account","create","--name",name],"account_rejected")
    assert len(calls)==1 and denied.returncode and json.loads(denied.stdout)["error"]["code"]=="account_name_unavailable"
    record("account.create.recovery",True)
    codes = ["CNY"]
    append_modes = modes + ("account_false","account_nested","account_wrong_id")
    for mode, code in zip(append_modes, ("USD","HKD","CAD","AUD","SGD","EUR","NZD","GBP","CHF")):
        updated = write(["add-currency",account,"--currency",code],mode)
        codes.append(code)
        if updated:
            assert updated["account_id"]==account and updated["currencies"]==codes and updated["committed"]
            assert updated["account_revision"]==len(codes) and updated["receipt_id"]
    current = cli_json("account","show",account,"--json")["account"]
    assert current["currencies"] == codes and int(current["account_revision"]) == len(codes)
    record("account.currency.recovery",True)


def interrupted_commit(plan, mode):
    calls, result = interrupted_write(["cash", "commit", plan["plan_id"], "--review", plan["plan_revision"]], mode)
    key = calls[0][2]
    assert key and calls == [("POST","/api/v1/cash-mutations/plans/"+plan["plan_id"]+"/commit",key),
                            ("GET","/api/v1/cash-mutations/receipts/by-key?key="+key,None)]
    output = json.loads(result.stdout)
    if mode in ('missing','both_incomplete','both_conflicting','unproved_missing'):
        assert result.returncode and output["error"]==dict(code="result_unknown",operation_id=key,commit_state="unknown")
    else:
        assert result.returncode==0 and output["operation_id"]==key
        assert output["receipt"]["plan_id"]==plan["plan_id"]


CREATION_FIELDS = {"receipt_id","operation_kind","committed","created_at","ledger_seq",
                   "retained_transaction_id","status","commit_outcome","plan_id","summary"}


def check_edit(workspace):
    from pathlib import Path
    account = str(cli_json("account","create","--name","买菜")["id"])
    saved = cli_json("cash","add","--account",account,"--amount=-16.70","--currency","CNY",
                     "--occurred-at","2026-11-26T04:01:00Z","--type","consumption","--json")
    assert set(saved["receipt"]) == CREATION_FIELDS
    tid = saved["receipt"]["retained_transaction_id"]
    before = cli_json("cash","record",tid,"--json")["record"]
    source = Path(WORK)/"edit.json"
    args = ["cash","edit","--input",str(source),"--json","--workspace",workspace]
    command = dict(intent="edit_entry",transaction_id=tid,expected_revision=int(before["row_revision"]),
                   patch=dict(note="青菜"))
    source.write_text(json.dumps(command))
    assert cli_json(*args,expect_ok=False)["error"]["code"] == "import_input_invalid"
    source.write_text(json.dumps(dict(command,entry_id=before["entry"]["entry_id"],
                                     expected_entry_revision=int(before["entry"]["revision"]))))
    plan = cli_json(*args)
    assert plan["can_commit"] and plan["items"][0]["display"]["note"] == "青菜"
    assert set(plan) == {"plan_id","edit_context_id","plan_revision","expires_at","summary","item_counts",
                         "can_commit","items","pages","invalidated_choices","additional_effects"}
    assert plan["items"][0]["member_refs"] == [dict(transaction_id=tid,row_ref=None)]
    assert plan == cli_json("cash","plan",plan["plan_id"],"--json")
    assert cli_json("cash","record",tid,"--json")["record"] == before
    commit = ["cash","commit",plan["plan_id"],"--workspace",workspace,"--json","--review"]
    assert cli_json(*commit,"2",expect_ok=False)["error"]["code"] == "plan_changed"
    assert plan["plan_revision"] == "1"
    result = cli_json(*commit,"1")
    assert set(result)=={"operation_id","receipt"} and result["receipt"]["plan_id"]==plan["plan_id"]
    assert set(result["receipt"]) == {"receipt_id","operation_kind","committed","created_at","ledger_seq",
                                      "retained_transaction_id","status","plan_id","summary","projection_version",
                                      "pending_item_count","needs_attention_count"}
    assert result["receipt"]["projection_version"] == result["receipt"]["ledger_seq"]
    assert result["receipt"]["operation_kind"]=="mutation" and result["receipt"]["committed"]
    current = cli_json("cash","record",tid,"--json")["record"]
    assert current["entry"]["fields"]["note"] == "青菜"
    for mode in ["disconnect","missing","incomplete","both_incomplete","unknown",
                 "nested_unknown","conflicting","both_conflicting","timeout","unproved","unproved_missing"]:
        note = "修改-" + mode
        current = cli_json("cash","record",tid,"--json")["record"]
        source.write_text(json.dumps(dict(command,intent="edit_record",expected_revision=int(current["row_revision"]),
                                          patch=dict(note=note))))
        updated = cli_json(*args)
        assert updated["items"][0]["display"]["note"]==note
        interrupted_commit(updated, mode)
        assert cli_json("cash","record",tid,"--json")["record"]["entry"]["fields"]["note"]==note
    duplicate = json.dumps(dict(command,intent="edit_record",patch={})).replace('"patch": {}','"patch":{"amount":"12","amount":"15"}')
    source.write_text(duplicate)
    assert cli_json(*args,expect_ok=False)["error"]["code"]=="invalid_parameter"
    for invalid in ["{}",'{"intent":"edit_entry","intent":"save_draft"}','{"commands":[]}']:
        source.write_text(invalid)
        assert cli("cash","edit","--input",str(source),"--json",expect_ok=False).returncode
    record("cash.edit-plan-commit",True)


def check_transfer(workspace):
    source, target = [str(cli_json("account","create","--name",name,"--currency","USD",
                                  "--currency","CNY")["id"]) for name in ["现金甲","现金乙"]]
    def balances(account):
        rows = cli_json("account","show",account,"--json")["balances"]
        return [(r["currency"],r["balance"]) for r in rows]
    assert balances(source) == balances(target) == []
    assert cli_json("account","show",source,"--workspace","wrong","--json",
                    expect_ok=False)["error"]["code"] == "workspace_conflict"
    common = ["cash","transfer","--from-account",source,"--to-account",target,
              "--from-currency","CNY","--amount","5.80","--date","2026-11-26",
              "--note","转账","--workspace",workspace,"--json"]
    cross = common + ["--to-currency"," usd ","--time","04:00:00"]
    before = cli_json("ledger","version")
    same = common + ["--to-currency"," cny ","--time","04:00"]
    for invalid in [cross, same+["--to-amount","5.80"],same+["--to-amount","4.80"]]:
        assert cli_json(*invalid,expect_ok=False)["error"]["code"] == "invalid_amount"
        assert cli_json("ledger","version") == before
        assert balances(source) == balances(target) == []
    for args in [same,
                 cross + ["--to-amount","0.800000000000000001"]]:
        result = cli_json(*args)
        assert set(result) == {"operation_id","receipt"} and result["operation_id"]
        assert set(result["receipt"]) == CREATION_FIELDS
        assert result["receipt"]["operation_kind"] == "cash_create_transfer"
        assert result["receipt"]["committed"] and result["receipt"]["status"] == "success"
    assert balances(source) == [("CNY","-11.60")]
    assert balances(target) == [("CNY","5.80"),("USD","0.800000000000000001")]
    for action, args, mode in [
        ("cash_create_transfer", same, "conflicting"),
        ("cash_create_manual", ["cash", "add", "--account", source, "--amount=-1", "--currency", "CNY",
             "--occurred-at", "2026-11-26T04:01:00Z", "--type", "consumption"], "rejected_unknown"),
        ("cash_create_transfer", same, "both_conflicting"),
        ("cash_create_transfer", same, "bad_outcome"),
        ("cash_create_transfer", same, "unproved")
    ]:
        calls, completed = interrupted_write(args, mode)
        submitted = [call for call in calls if call[0] == "POST"]
        assert len(submitted) == 1
        key = submitted[0][2]
        assert key and calls[-2:] == [submitted[0],("GET","/api/v1/cash-mutations/receipts/by-key?key="+key,None)]
        output = json.loads(completed.stdout)
        if mode in ("both_conflicting", "bad_outcome"):
            assert completed.returncode and output["error"] == dict(code="result_unknown",operation_id=key,commit_state="unknown")
        else:
            assert completed.returncode == 0 and output["operation_id"] == key
            assert output["receipt"]["operation_kind"] == action
    assert balances(source) == [("CNY","-35.80")]
    assert balances(target) == [("CNY","29.00"),("USD","0.800000000000000001")]
    record("cash.transfer-exact", True)


def main():
    os.makedirs(WORK, exist_ok=True)

    check_identity()
    for args in [("ledger", "version"), ("ledger", "pages", "--section", "accounts"),
                 ("account", "create", "--name", "测试"), ("account", "add-currency", "1", "--currency", "USD"),
                 ("assistant", "policy")]:
        assert expect_error("authentication_required", *args) == {"error": {"code": "authentication_required"}}
    record("json.authentication_required", True)
    # 1. 认证与工作区
    register = cli_json("auth", "register", "--email", "e2e@example.invalid", "--password", "E2ePass-1234")
    record("auth.register", register.get("user", {}).get("email") == "e2e@example.invalid", str(register)[:120])
    session = cli_json("auth", "session")
    record("auth.session", session.get("user", {}).get("email") == "e2e@example.invalid", "")
    expect_error("workspace_not_selected", "ledger", "version")
    original = ENV["FT_CLI_STATE"]
    with open(original, encoding="utf-8") as source:
        unselected = source.read()
    created = cli_json("workspace", "create", "--name", "e2e")
    ENV["FT_CLI_STATE"] = os.path.join(WORK, "unselected.json")
    with open(ENV["FT_CLI_STATE"], "w", encoding="utf-8") as target:
        target.write(unselected)
    empty = cli("account", "create", "--name", "未选择", expect_ok=False)
    record("workspace.unselected", empty.returncode != 0 and "workspace_not_selected" in empty.stderr)
    ENV["FT_CLI_STATE"] = original
    record("workspace.unselected.no-write", not as_list(cli_json("account", "list"), "accounts"))
    workspace_id = created.get("active_workspace_id")
    record("workspace.create", bool(workspace_id), str(created)[:120])
    # 尚未发生业务写入时，全跳过批次可在初始版本确认及重放。
    skipped_file = os.path.join(WORK, "only-skipped.csv")
    with open(skipped_file, "w", encoding="utf-8") as source:
        source.write("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号\n"
                     "2025-01-01 12:00:00,转账,商户,样例,,7,零钱,支付成功,skip-only,m0\n")
    initial = cli_json("import", "run", skipped_file, "--idempotency-key", "empty-workspace")
    retried = cli_json("import", "confirm", initial["batch_id"], "--idempotency-key", "empty-workspace")
    record("import.zero-version", initial["confirm"] == retried and retried["ledger_seq"] == 0
           and retried["inserted"] == retried["updated"] == 0)
    from pathlib import Path
    damaged = Path(WORK) / "damaged.json"
    for content in ('{}', '{"token":"private"}', '{"token":"private"', '[null,"private",null]',
                    '{"token":"private","token":"other"}',
                    json.dumps(dict(server=BASE, token=None, active_workspace_id=workspace_id)),
                    json.dumps(dict(server=BASE, token="private")),
                    json.dumps(dict(server=None, token="private", active_workspace_id=None))):
        damaged.write_text(content)
        result = subprocess.run([CLI, "--json", "auth", "login", "--email", "e2e@example.invalid",
                                 "--password-stdin"], env=dict(ENV, FT_CLI_STATE=str(damaged)),
                                input="E2ePass-1234", text=True, capture_output=True, timeout=8)
        assert result.returncode and json.loads(result.stdout) == {"error":{"code":"state_read_failed"}}
        assert damaged.read_text() == content and "private" not in result.stdout + result.stderr
    record("auth.state.damaged", True)
    check_workspace_writes(workspace_id)
    listed = cli_json("workspace", "list")
    record("workspace.list", any(w.get("id") == workspace_id for w in as_list(listed, "workspaces")), str(listed)[:160])
    # 两个进程共享原令牌，其中一个切换工作区后，另一个不能误写。
    original = ENV["FT_CLI_STATE"]
    with open(original, encoding="utf-8") as source:
        snapshot = source.read()
    cli_json("workspace", "create", "--name", "other")
    ENV["FT_CLI_STATE"] = os.path.join(WORK, "invalid-workspace.json")
    for bad in ("", "   ", " leading-space", "broken\nheader"):
        with open(ENV["FT_CLI_STATE"], "w", encoding="utf-8") as target:
            json.dump(dict(json.loads(snapshot), active_workspace_id=bad), target)
        assert expect_error("workspace_id_invalid", "ledger", "version") == {"error": {"code": "workspace_id_invalid"}}
        expect_error("workspace_id_invalid", "workspace", "rename", "--name", "错误选择")
    record("workspace.invalid_local_id", True)
    ENV["FT_CLI_STATE"] = os.path.join(WORK, "previous.json")
    with open(ENV["FT_CLI_STATE"], "w", encoding="utf-8") as target:
        target.write(snapshot)
    for args in [("account", "create", "--name", "旧工作区"), ("ledger", "version"),
                 ("ledger", "pages", "--section", "accounts")]:
        assert expect_error("workspace_access_denied", *args) == {"error": {"code": "workspace_access_denied"}}
    record("workspace.stale", True)
    ENV["FT_CLI_STATE"] = original
    record("workspace.no-wrong-write", not as_list(cli_json("account", "list"), "accounts"))
    for n in range(2):
        cli_json("account", "create", "--name", f"工作账户{n}")
    args = ("ledger", "pages", "--section", "accounts")
    full = cli_json(*args, "--limit", "2", "--json")
    assert len(full["items"]) == 2 and full["next"]
    tail = cli_json(*args, "--cursor", full["next"], "--limit", "2", "--json")
    assert tail["items"] == [] and tail["next"] is None
    expect_error("ledger_cursor_invalid", "ledger", "pages", "--section", "cash_transactions", "--cursor", full["next"])
    cli_json("account", "create", "--name", "工作账户2")
    expect_error("ledger_version_mismatch", *args, "--ledger-seq", str(full["ledger_seq"]))
    expect_error("ledger_cursor_invalid", *args, "--cursor", full["next"])
    record("ledger.pages.boundaries", True)
    foreign_page = cli_json("ledger", "pages", "--section", "accounts", "--limit", "1")
    used = cli_json("workspace", "use", workspace_id)
    record("workspace.use", used.get("active_workspace_id") == workspace_id, str(used)[:120])

    # 2. 账户
    accounts = {}
    for name in ("支付宝", "微信", "建行"):
        payload = cli_json("account", "create", "--name", name)
        accounts[name] = payload["id"]
        record("account.create[%s]" % name, bool(accounts[name]), str(payload)[:120])
    assert foreign_page["ledger_seq"] == cli_json("ledger", "version")["ledger_seq"]
    wrong_cursor = cli("ledger", "pages", "--section", "accounts", "--cursor", foreign_page["next"], expect_ok=False)
    record("ledger.pages.foreign_cursor", wrong_cursor.returncode != 0 and "ledger_cursor_invalid" in wrong_cursor.stderr)
    account_list = cli_json("account", "list", "--workspace", workspace_id, "--json")
    assert set(account_list) == {"accounts"}
    assert all(isinstance(a["id"], str) for a in account_list["accounts"])
    names = {a["name"] for a in account_list["accounts"]}
    record("account.list", {"支付宝", "微信", "建行"} <= names, str(sorted(names)))

    check_account_recovery()
    foreign = cli_json("account","create","--name","外币卡","--currency","USD","--currency","HKD")["id"]
    sample = os.path.join(WORK,"currency.csv")
    with open(sample,"w",encoding="utf-8") as out:
        out.write("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号\n"
                  "2026-05-21 10:00:00,商户消费,店,餐费,支出,18,零钱,已支付,currency-1,m1\n")
    before = cli_json("ledger","version")["ledger_seq"]
    for action in ("run", "preview"):
        error = expect_error("missing_parameter", "import", action)
        assert "FILE" in error["error"]["parameter"] and "--preparation-id" in error["error"]["parameter"]
    expect_error("import_file_read_failed", "import", "prepare", os.path.join(WORK, "absent.csv"))
    unsupported = os.path.join(WORK, "unsupported.csv")
    with open(unsupported, "w", encoding="utf-8") as out:
        out.write("交易时间,金额,交易订单号,交易单号\n")
    expect_error("import_channel_unrecognized", "import", "prepare", sample, unsupported)
    assert cli_json("ledger", "version")["ledger_seq"] == before
    for action in ("review", "processing", "status", "confirm"):
        expect_error("invalid_parameter", "import", action, "bad-reference")
    for mode, code in [("invalid_preview", "import_preview_invalid"), ("queue_full", "import_preview_queue_full"),
                       ("wrong_mapping", "import_preview_invalid")]:
        calls, failed = interrupted_write(["import", "run", sample, "--account-id", str(accounts["微信"])], mode)
        assert failed.returncode and calls[-1][1].endswith("/mapping?summary_only=true" if mode == "wrong_mapping" else "/preview")
        assert not any(path.endswith("/confirm") for _, path, _ in calls)
        detail = json.loads(failed.stdout)["error"]
        assert detail["code"] == code and "private-debug" not in failed.stdout + failed.stderr
        if mode == "queue_full":
            assert "稍后" in detail["next_action"]
    record("import.reject-before-confirm", True)
    check_changed_selection("single", "run", [sample, "--account-id", str(accounts["微信"])], accounts["支付宝"])
    check_changed_selection("single-map", "preview", [sample, "--map", f"s1={accounts['微信']}"], accounts["支付宝"])
    for action in ("preview","run"):
        failed = cli("import",action,sample,"--account-id",str(foreign),expect_ok=False)
        details = cli_json_of(failed)
        assert failed.returncode and details["missing_currencies"] == [
            dict(account_id=foreign,name="外币卡",currencies=["CNY"])], details
        assert "--currency" in failed.stderr
        machine = expect_error("import_account_currency_required", "import", action, sample, "--account-id", str(foreign))
        assert machine["missing_currencies"] == details["missing_currencies"]
        assert machine["preparation_id"] and "--currency" in machine["error"]["next_action"]
        assert cli_json("ledger","version")["ledger_seq"] == before
    other = cli_json("import","prepare",sample)
    calls, failed = interrupted_write(["import","run",sample,"--account-id",str(accounts["微信"])],
                                      "other_upload",other["preparation_id"])
    assert "/files?" in calls[-1][1] and failed.returncode
    assert json.loads(failed.stdout)["error"]["code"] == "protocol_error"
    initial = cli_json("import", "preview", sample, "--map", f"s1={accounts['微信']}")
    record("import.single-source-map", initial["account_id"] == accounts["微信"] and "mappings" not in initial)
    check_changed_selection("reselect", "preview",
                            ["--batch-id", initial["batch_id"], "--account-id", str(accounts["支付宝"])],
                            accounts["微信"])
    prior = cli_json("import","preview",sample,"--account-id",str(accounts["微信"]))
    for mode, code in [("other_preview","import_preview_invalid"), ("wrong_account","import_preview_invalid"),
                       ("private_details","import_account_required"), ("private_currency","import_account_currency_required")]:
        calls, failed = interrupted_write(["import","run",sample,"--account-id",str(accounts["微信"])],mode,prior["batch_id"])
        assert not any(path.endswith("/confirm") for _,path,_ in calls), mode
        assert failed.returncode and json.loads(failed.stdout)["error"]["code"] == code
        assert "private-debug" not in failed.stdout + failed.stderr, mode
    assert "staged_key" not in cli_json("import","status",prior["batch_id"])
    assert cli_json("ledger","version")["ledger_seq"] == before
    record("import.original-input", True)
    for action in ("prepare", "review", "processing", "status", "confirm"):
        expected = "FILES" if action == "prepare" else "BATCH_ID"
        assert expect_error("missing_parameter", "import", action)["error"]["parameter"] == expected
    rejected = cli("import","preview","--batch-id",prior["batch_id"],"--account-id",str(foreign),expect_ok=False)
    assert rejected.returncode and "--batch-id" in rejected.stderr
    assert cli_json_of(rejected)["batch_id"] == prior["batch_id"]
    assert cli_json("import","review",prior["batch_id"])["items"] == prior["items"]
    for _ in range(2):
        added = cli_json("account","add-currency",str(foreign),"--currency","CNY")
        assert added["currencies"] == ["USD","HKD","CNY"],added
    retry = cli_json("import","preview","--preparation-id",details["preparation_id"],"--account-id",str(foreign))
    changed = cli_json("import","preview","--batch-id",prior["batch_id"],"--account-id",str(foreign))
    record("account.currency.retry",retry["total"]==1 and changed["account_id"]==foreign)

    # 普通记账须有配置币种的账户，不能用临时写法绕过校验。
    before = cli_json("ledger","version")["ledger_seq"]
    for command, option, expected in [("add","--account","account_changed"),("record","--account-id","unknown_option")]:
        failed = cli("cash",command,option,str(accounts["支付宝"]),"--amount","-12.30","--currency","USD",
                     "--occurred-at","2026-05-20T03:00:00Z","--type","consumption","--json",expect_ok=False)
        assert failed.returncode and cli_json_of(failed)["error"]["code"] == expected
    record("cash.invalid_account_no_write",cli_json("ledger","version")["ledger_seq"]==before)

    # 多文件准备只上传一次。未选组保留草稿，确认前可复用原预览补选。
    paths = []
    for n, methods in enumerate([["余额", "余额&花呗"], ["花呗", "余额(30元)&花呗(70元)"]]):
        path = os.path.join(WORK, f"mixed-{n}.csv")
        paths.append(path)
        with open(path, "w", encoding="utf-8") as file:
            file.write("支付宝账号：test@example.invalid\n交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n")
            for i, method in enumerate(methods):
                file.write(f"2025-01-0{n+1} 12:00:0{i},购物,商户,混合{n}{i},支出,100,{method},交易成功,mixed{n}{i},,\n")
    # 第二个文件中只有一行缺少合法平台交易号，不能靠商家订单号继续导入。
    invalid_file = os.path.join(WORK,"invalid-order.csv")
    with open(paths[1],encoding="utf-8") as source, open(invalid_file,"w",encoding="utf-8") as invalid:
        invalid.write(source.read().replace(",mixed11,,",",--,merchant-secret,"))
    version = cli_json("ledger","version")["ledger_seq"]
    prepared = cli_json("import","prepare",invalid_file)
    record("import.invalid-order.prepare",len(prepared["sources"]) == 1 and prepared["sources"][0]["count"] == 1)
    preview = cli_json("import","preview","--preparation-id",prepared["preparation_id"],"--account-id",str(accounts["建行"]))
    processing = cli_json("import","processing",preview["batch_id"])
    record("import.source-records", [i["line"] for i in preview["items"]] == [3]
           and [i["line"] for i in processing["items"]] == [3, 4])
    record("import.invalid-order.preview",preview["total"] == 1 and
           [i["issue"] for i in processing["items"] if i["state"] == "skipped"] == ["provider_id_invalid"]
           and "merchant-secret" not in str(processing))
    payments = os.path.join(WORK, "payment-amounts.csv")
    with open(payments, "w", encoding="utf-8") as file:
        file.write("交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号\n")
        for index, method in enumerate(("余额(2元)", "花呗¥2,0", "未知钱包(18元)&余额(2元)", "余额")):
            file.write(f'2026-03-01 12:00:0{index},购物,付款,支出,20,"{method}",交易成功,payment{index}\n')
        file.write('2026-03-01 12:00:04,购物,超出范围,支出,1e20,余额,交易成功,payment4\n')
    preview = cli_json("import", "preview", payments, "--account-id", str(accounts["支付宝"]))
    draft, paid = preview["items"]
    record("import.partial-payment", paid["state"] == "posted" and draft["state"] == "draft"
           and draft["issue"] == "import_account_required" and draft["components"] == [
               dict(source_ref=None, account_id=None, amount="-18"),
               dict(source_ref="s1", account_id=accounts["支付宝"], amount="-2")])
    processing = cli_json("import", "processing", preview["batch_id"])
    record("import.invalid-payments", [(row["line"],row["issue"]) for row in processing["items"]
                                        if row["state"] == "skipped"] ==
           [(2,"payment_amount_mismatch"),(3,"payment_amount_invalid"),(6,"amount_invalid")])
    for stamp in ("20230229", "20230229150201", "20240229120060", "00000101000000", "00010101000000"):
        with open(paths[0], encoding="utf-8") as source, open(invalid_file, "w", encoding="utf-8") as invalid:
            invalid.write(source.read().replace("2025-01-01 12:00:01", stamp).replace("余额&花呗", "余额").replace("mixed0", "badtime"))
        preview = cli_json("import","preview",invalid_file,"--account-id",str(accounts["支付宝"]))
        items = cli_json("import","processing",preview["batch_id"])["items"]
        record("import.invalid-time." + stamp, preview["total"] == 1 and
               [i["issue"] for i in items if i["state"] == "skipped"] == ["import_row_time_invalid"])
    invalid_wechat = os.path.join(WORK,"invalid-wechat.csv")
    with open(invalid_wechat,"w",encoding="utf-8") as invalid:
        invalid.write("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易订单号,商户单号,备注\n"
                      "2025-01-02 12:00:00,商户消费,商户,商品,支出,28,零钱,支付成功,other-channel-id,merchant-secret,\n")
    result = cli("import","prepare",invalid_wechat,expect_ok=False)
    record("import.invalid-order.channel",result.returncode != 0 and
           error_code(cli_json_of(result),result.stderr)=="import_channel_unrecognized")
    with open(invalid_wechat, "w", encoding="utf-8") as invalid:
        invalid.write("交易时间,交易类型,商品,收/支,金额(元),支付方式,商户单号\n")
    expect_error("import_parse_failed", "import", "prepare", invalid_wechat)
    record("import.invalid-order.no-write",cli_json("ledger","version")["ledger_seq"]==version)
    # 重叠账期的订单只进入预计流水一次，跨页也不能重复。
    overlap = cli_json("import", "prepare", paths[0], paths[0], paths[1])
    duplicate = cli_json("import", "preview", "--preparation-id", overlap["preparation_id"],
                         "--map", f"s1={accounts['支付宝']}", "--map", f"s2={accounts['建行']}")
    tail = cli_json("import", "review", duplicate["batch_id"], "--after", "2", "--limit", "2")
    record("preview.overlap", duplicate["total"] == 4 and tail["next"] is None
           and tail["items"] == duplicate["items"][2:])
    conflict_file = os.path.join(WORK, "conflict.csv")
    with open(paths[0], encoding="utf-8") as original, open(conflict_file, "w", encoding="utf-8") as altered:
        altered.write(original.read().replace(",100,", ",101,", 1))
    conflict = cli_json("import", "prepare", paths[0], conflict_file)
    safe = cli_json("import", "preview", "--preparation-id", conflict["preparation_id"],
                    "--map", f"s1={accounts['支付宝']}", "--map", f"s2={accounts['建行']}")
    record("preview.conflict", safe["total"] == 1 and safe["items"][0]["state"] == "draft")
    details = cli_json("import", "processing", safe["batch_id"])
    record("processing.conflict", [item["state"] for item in details["items"]] ==
           ["skipped", "draft", "skipped", "batch_duplicate"])
    partial = cli_json("import", "processing", duplicate["batch_id"], "--after", "2", "--limit", "2")
    record("processing.page", partial["next"] == 4 and partial["total"] == 6
           and all(i["file"] == 2 and i["state"] == "batch_duplicate" for i in partial["items"]))
    # 确认前重新打开预览也应看到同一份来源原文。
    versions = []
    with open(paths[0], encoding="utf-8") as original:
        lines = original.readlines()[:3]
    for index in range(3):
        filename = os.path.join(WORK, f"version-{index}.csv")
        with open(filename, "w", encoding="utf-8") as output:
            output.write("".join(lines).replace("商户", f"商户{index}").replace("mixed00", "same-order"))
        versions.append(filename)
    for case, times, selected in [("newest-first", [3, 1, 2], 0), ("newest-middle", [1, 3, 2], 1),
                                  ("tie", [2, 2, 2], 2), ("partial-tie", [3, 3, 1], 2)]:
        for path, stamp in zip(versions, times):
            os.utime(path, (1700000000, 1700000000 + stamp))
        prepared = cli_json("import", "prepare", *versions)
        preview = cli_json("import", "preview", "--preparation-id", prepared["preparation_id"],
                           "--account-id", str(accounts["支付宝"]))
        review = cli_json("import", "review", preview["batch_id"])
        details = cli_json("import", "processing", preview["batch_id"])
        record("preview.version." + case, preview["total"] == 1 and preview["items"] == review["items"]
               and preview["items"][0]["counterparty"] == f"商户{selected}"
               and [r["state"] for r in details["items"]] ==
               ["posted" if i == selected else "batch_duplicate" for i in range(3)])
    with open(versions[0], encoding="utf-8") as source:
        repeated = source.readlines()[-1]
    with open(versions[0], "a", encoding="utf-8") as output:
        output.write(repeated)
    os.utime(versions[0], (1700000000, 1700000004))
    group = cli_json("import", "prepare", versions[0], versions[1])
    chosen = cli_json("import", "preview", "--preparation-id", group["preparation_id"],
                      "--account-id", str(accounts["支付宝"]))
    record("preview.version.repeated-in-file", chosen["total"] == 1 and
           chosen["items"][0]["counterparty"] == "商户0")
    os.utime(versions[0], (1700000000, 1700000003))
    version_before = cli_json("ledger", "version")["ledger_seq"]
    queued = cli_json("import", "prepare", *paths)
    swapped = cli_json("import", "prepare", *paths)
    plan = cli_json("import", "prepare", *paths)
    record("prepare.groups", [(g["ref"], g["count"]) for g in plan["sources"]] == [("s1", 3), ("s2", 3)])
    stale_partial = cli_json("import", "preview", paths[0], "--map", f"s1={accounts['支付宝']}")
    for path in paths:
        os.rename(path, path + ".moved")
    args = ["--preparation-id", plan["preparation_id"]]
    first_map = ["--map", "s1=" + str(accounts["支付宝"])]
    both = first_map + ["--map", "s2=" + str(accounts["建行"])]
    record("edit.reject-preparation", cli("import", "preview", "--batch-id", plan["preparation_id"], *both,
                                           expect_ok=False).returncode != 0)
    for kind, bad in [("whole", ["--account-id", "1"]), ("duplicate", both + first_map),
                      ("unknown", both + ["--map", "s9=3"]), ("mixed", both + ["--account-id", "1"])]:
        result = cli("import", "preview", *args, *bad, expect_ok=False)
        record("map.reject." + kind, result.returncode != 0)
    calls, missing = interrupted_write(
        ["import", "preview", "--preparation-id", queued["preparation_id"], *both], "queued_missing_source")
    record("import.queued-missing-source", calls[-1][1].endswith("/preview-jobs") and
           missing.returncode != 0 and json.loads(missing.stdout)["error"]["code"] == "import_preview_invalid")
    check_changed_selection("multi", "run", ["--preparation-id", swapped["preparation_id"], *both], accounts["微信"])
    partial = cli_json("import", "preview", *args, *first_map)
    record("map.partial", partial.get("mappings") == {"s1": accounts["支付宝"]}
           and [row["state"] for row in partial["items"]] == ["posted", "draft", "draft", "draft"]
           and partial["items"][2]["account_id"] is None
           and partial["items"][3]["components"][1]["account_id"] is None
           and all(r["issue"] == "import_account_required" and not r["relations"] for r in partial["items"][1:]))
    page = cli_json("import", "preview", "--batch-id", partial["batch_id"], *both[2:])
    record("map.preview", page["mappings"] == {"s1": accounts["支付宝"], "s2": accounts["建行"]}
           and page["items"][0]["source_ref"] == "s1" and page["items"][2]["account_id"] == accounts["建行"])
    record("map.draft", page["items"][1]["state"] == "draft" and page["items"][3]["state"] == "posted")
    record("map.zero-write", cli_json("ledger", "version")["ledger_seq"] == version_before)
    previous = page["batch_id"]
    for action in ("preview", "run"):
        wrong = cli("import", action, "--preparation-id", previous, *both, expect_ok=False)
        record("edit.reject-batch." + action, wrong.returncode != 0)
    record("edit.zero-write", cli_json("ledger", "version")["ledger_seq"] == version_before)
    invalid = cli("import", "preview", "--batch-id", previous, "--map", "s2=999999", expect_ok=False)
    record("edit.invalid", invalid.returncode != 0 and cli_json("import", "review", previous)["items"] == page["items"])
    edited = cli_json("import", "preview", "--batch-id", previous, "--map", f"s2={accounts['微信']}")
    record("edit.partial", edited["mappings"] == {"s1": accounts["支付宝"], "s2": accounts["微信"]}
           and edited["batch_id"] != previous)
    record("edit.expired", cli("import", "confirm", previous, expect_ok=False).returncode != 0)
    page = cli_json("import", "preview", "--batch-id", edited["batch_id"], "--map", f"s2={accounts['建行']}")
    receipt = cli_json("import", "confirm", page["batch_id"], "--idempotency-key", "mixed-1")
    record("map.confirm", receipt["inserted"] == 4 and receipt["drafts"] == 1)
    for name, balance in [("支付宝", "-130.00"), ("建行", "-170.00")]:
        details = cli_json("account","show",str(accounts[name]),"--workspace",workspace_id,"--json")
        assert set(details) == {"account","balances"}
        assert details["account"]["account_id"] == str(accounts[name])
        assert isinstance(details["account"]["account_revision"], str)
        assert details["balances"] == [dict(name=name,type="cash",currency="CNY",active=True,balance=balance)],details
    record("account.split-no-draft",True)
    parents = {row["state"]: row["id"] for row in dump("cash_transactions")
               if row.get("account_id") is None}
    parts = sorted(dump("cash_transaction_components"), key=lambda row: row["ordinal"])
    for state, amounts in [("draft", [None, None]), ("posted", ["-30", "-70"])]:
        stored = [(row["account_id"], row["amount"]) for row in parts if row["cash_transaction_id"] == parents[state]]
        record("map.components." + state, stored == list(zip([accounts["支付宝"], accounts["建行"]], amounts)), str(stored))
    record("edit.committed", cli("import", "preview", "--batch-id", page["batch_id"], *both, expect_ok=False).returncode != 0)
    again = cli_json("import", "confirm", page["batch_id"], "--idempotency-key", "mixed-1")
    record("map.replay", again == receipt)
    # 别的批次已为 s2 创建可靠建议，改选 s1 不能顺带替换原先的空选择。
    unchanged = cli_json("import", "preview", "--batch-id", stale_partial["batch_id"],
                         "--map", f"s1={accounts['微信']}")
    record("map.preserve-unselected", unchanged.get("mappings") == {"s1": accounts["微信"]})
    original_plan = page
    # 以同一工作区和时区读取第一页、下一页和整组月度汇总。
    scope = ["--workspace",workspace_id,"--account",str(accounts["支付宝"]),"--state","posted","--timezone","Asia/Shanghai","--json"]
    listing = cli_json("cash","list","--limit","1",*scope)
    page = listing["page"]
    item, = page["items"]
    assert set(listing) == {"workspace_id","ledger_seq","page"} and listing["workspace_id"] == workspace_id
    assert listing["ledger_seq"] == page["projection_version"] == item["projection_version"]
    assert isinstance(listing["ledger_seq"],str)
    assert "snapshot" not in page and "component_accounts" not in item
    more = cli_json("cash","list","--cursor",page["next_cursor"],*scope)["page"]
    assert len(more["items"]) == 1 and more["items"][0]["projection_id"] != item["projection_id"]
    total = cli_json("cash","summary",*scope)
    assert total == dict(workspace_id=workspace_id,ledger_seq=listing["ledger_seq"],filters=page["filters"],
                         months=page["monthly_summaries"],pending_item_count=page["pending_item_count"])
    assert total["months"] and total["filters"]["timezone"] == "Asia/Shanghai"
    assert cli_json("cash","summary","--keyword","没有这个商户",*scope)["months"] == []
    by_position = cli_json("cash","list","--start-index","1","--ledger-seq",listing["ledger_seq"],*scope)["page"]
    assert by_position["items"] == more["items"] and by_position["monthly_summaries"] == [] and by_position["month_positions"] == []
    assert by_position["total_count"] == 2 and by_position["items_before"] == 1
    for params, code in [(["--ledger-seq","1"],"invalid_cursor"),(["--workspace","other"],"workspace_conflict"),
                         (["--ledger-seq","0","--start-index","0"],"read_snapshot_changed"),
                         (["--ledger-seq","0","--start-index","0","--category","removed"],"read_snapshot_changed")]:
        bad = cli("cash","list","--json",*params,expect_ok=False)
        assert bad.returncode != 0 and cli_json_of(bad)["error"]["code"] == code
    assert any(row["account"] and row["account"]["id"] == str(accounts["支付宝"]) for row in [item]+more["items"])
    page = original_plan
    record("cash.online_pages_and_summary",True)

    for path in paths:
        os.rename(path + ".moved", path)
    next_plan = cli_json("import", "prepare", *paths)
    record("map.suggestions", [g["suggested_account_id"] for g in next_plan["sources"]] ==
           [accounts["支付宝"], accounts["建行"]])
    repeated = cli_json("import", "run", "--preparation-id", next_plan["preparation_id"])
    record("map.repeat", repeated["confirm"]["inserted"] == 0 and repeated["review_total"] == 0
           and repeated["upload"]["row_count"] == 4 and "staged_key" not in repeated["upload"])
    outcomes = cli_json("import", "processing", repeated["batch_id"])
    record("processing.repeat", [i["state"] for i in outcomes["items"]] == ["duplicate"] * 4)
    original = cli_json("import", "prepare", *paths)
    changed = cli_json("import", "preview", "--preparation-id", original["preparation_id"],
                       "--map", f"s2={accounts['微信']}")
    conflicts = cli_json("import", "processing", changed["batch_id"])
    record("processing.changed", [i["state"] for i in conflicts["items"]] == ["duplicate", "skipped", "skipped", "skipped"])
    reviewed = cli_json("import", "review", repeated["batch_id"])
    record("review.existing", reviewed["total"] == 0 and reviewed["items"] == [] and reviewed["next"] is None)
    record("review.frozen", cli_json("import", "review", page["batch_id"])["items"] == page["items"])

    def mapped_inputs(name, account):
        prepared = cli_json("import", "prepare", os.path.join(FIXTURES, name))
        args = ["--preparation-id", prepared["preparation_id"]]
        for group in prepared["sources"]:
            args.extend(["--map", f"{group['ref']}={account}"])
        return args

    # 4. 导入：三种真实格式走整条链
    imported = {}
    for filename, source in (("alipay-01.csv", "支付宝"), ("wechat-01.xlsx", "微信"), ("ccb-debit-01.xls", "建行")):
        payload = cli_json("import", "run", *mapped_inputs(filename, accounts[source]), "--idempotency-key", "e2e-" + filename)
        confirm = payload.get("confirm") or payload
        imported[filename] = confirm.get("inserted")
        record("import.run[%s]" % filename, "error" not in json.dumps(payload)[:40], str(payload)[:160])
    record("import.run[alipay-01.csv].rows", imported.get("alipay-01.csv") == 75, str(imported))
    record("import.run[wechat-01.xlsx].rows", imported.get("wechat-01.xlsx") == 102, str(imported))
    record("import.run[ccb-debit-01.xls].rows", imported.get("ccb-debit-01.xls") == 11, str(imported))

    for mode in ("disconnect", "incomplete", "wrong_batch", "missing", "unknown", "malformed",
                 "blank", "conflicting", "excess_drafts", "nested_unknown", "array", "wrapped_receipt", "array_lookup"):
        args = mapped_inputs("wechat-02.xlsx", accounts["微信"])
        options = ["--idempotency-key", "import +/?&="] if mode == "disconnect" else []
        calls, result = interrupted_write(["import", "run", *args, *options], mode)
        posted = [call for call in calls if call[1].endswith("/confirm")]
        assert len(posted) == 1 and posted[0][2], calls
        batch = posted[0][1].split("/")[-2]
        assert calls[-1] == ("GET", "/api/v1/cash-mutations/receipts/by-key?" + urlencode({"key": posted[0][2]}), None)
        payload = json.loads(result.stdout)
        replay = cli_json("import", "confirm", batch, *options)
        assert set(replay) == {"receipt_id","batch_id","inserted","updated","drafts","ledger_seq"} and replay["batch_id"] == batch
        if mode in ("wrong_batch", "missing", "array_lookup"):
            assert result.returncode != 0
            assert payload["error"] == dict(code="result_unknown", batch_id=batch, operation_id=posted[0][2],
                                            commit_state="unknown")
        else:
            assert result.returncode == 0 and payload["confirm"]["batch_id"] == batch
            assert payload["confirm"] == replay
            assert payload["confirm"]["inserted"] == 0
        record("import.recover." + mode, True)

    # 5. 导入的分步命令面（同一文件重复导入应全部去重）
    staged = cli_json("import", "run", *mapped_inputs("wechat-02.xlsx", accounts["微信"]), "--idempotency-key", "e2e-step")
    batch_id = staged.get("batch_id")
    record("import.run.idempotent_across_files", (staged.get("confirm") or {}).get("inserted") in (0, None),
           str((staged.get("confirm") or {})))
    status = cli_json("import", "status", batch_id)
    record("import.status", status.get("batch_id") == batch_id, str(status)[:120])
    processed = cli_json("import", "processing", batch_id)
    record("processing.existing", processed["total"] > 0 and all(i["state"] in ("duplicate", "skipped", "batch_duplicate") for i in processed["items"]))
    record("mapping.removed", cli("import", "mapping", batch_id, expect_ok=False).returncode != 0)
    review = cli_json("import", "review", batch_id)
    record("import.review", "items" in review, str(review)[:120])

    replay = cli_json("import", "confirm", batch_id, "--idempotency-key", "e2e-step")
    record("import.confirm.replay", replay == staged["confirm"])
    baseline = cli_json("ledger", "version")["ledger_seq"]
    preview = cli_json("import", "preview", os.path.join(ROOT, "scripts", "corpus", "wechat.csv"),
                       "--account-id", str(accounts["微信"]))
    record("import.preview", set(preview) == {"batch_id", "account_id", "total", "items", "next"}
           and preview["account_id"] == accounts["微信"] and bool(preview["items"]))
    page = cli_json("import", "review", preview["batch_id"], "--limit", "1")
    record("import.preview.page", page["batch_id"] == preview["batch_id"] and len(page["items"]) == 1)
    for arg in ["--ledger-seq", "--account-id"]:
        invalid = cli("import", "confirm", preview["batch_id"], arg, "1", expect_ok=False)
        record("import.confirm.reject." + arg, invalid.returncode != 0 and arg in invalid.stderr)
    record("import.preview.read-only", cli_json("ledger", "version")["ledger_seq"] == baseline)
    unassigned = cli_json("import", "preview", os.path.join(ROOT, "scripts", "corpus", "wechat.csv"))
    record("import.unmapped.preview", unassigned["total"] == 2 and "account_id" not in unassigned
           and all(row["state"] == "draft" and row["account_id"] is None
                   and row["issue"] == "import_account_required" for row in unassigned["items"]))
    record("import.unmapped.no-write", cli_json("ledger", "version")["ledger_seq"] == baseline)
    second = cli_json("import", "preview", *mapped_inputs("wechat-02.xlsx", accounts["微信"]))
    confirmed = cli_json("import", "confirm", preview["batch_id"])
    record("import.confirm.by-id", confirmed["ledger_seq"] == baseline + 1)

    stale = cli("import", "confirm", second["batch_id"], expect_ok=False)
    failure = expect_error("ledger_version_mismatch", "import", "confirm", second["batch_id"])
    assert "ft import prepare" in failure["error"]["next_action"]
    record("import.confirm.stale", stale.returncode != 0 and
           "账本已发生变化，请重新预览后再导入" in stale.stderr and
           "ft import prepare FILE" in stale.stderr and "--map" in stale.stderr, stale.stderr[:160])

    # 6. 账本读路径：版本 + 全部分区
    version = cli_json("ledger", "version")
    record("ledger.version", "ledger_seq" in version, str(version)[:120])
    sections = ["cash_transactions", "cash_entries", "cash_transaction_components", "cash_entry_members",
                "transaction_relations", "cash_relation_candidates", "cash_categories", "cash_source_bindings"]
    for section in sections:
        rows = dump(section, limit=5)
        record("ledger.pages[%s]" % section, rows is not None, "分区不可读")
        if section in ("cash_transaction_components", "cash_entry_members"):
            key = "id" if section == "cash_transaction_components" else "transaction_id"
            expected = sorted(row[key] for row in dump(section, limit=1000))
            record("ledger.order." + section, len(expected) > 10 and [row[key] for row in rows] == expected)
    unknown = cli("ledger", "pages", "--section", "not_a_section", expect_ok=False)
    record("ledger.pages.unknown_section",
           error_code(cli_json_of(unknown), unknown.stderr) == "ledger_section_unknown", unknown.stderr[-160:])

    repayment_file = os.path.join(WORK, "repayment.csv")
    with open(repayment_file, "w", encoding="utf-8") as bill:
        bill.write("交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n"
                   "2025-05-07 12:30:00,信用借还,测试银行,组合还款,不计收支,100.10,余额(30元)&花呗(70.10元),还款成功,rpa,,\n"
                   "2025-05-07 12:30:10,信用借还,测试银行,失败,不计收支,33,,还款失败,rpb,,\n")
    repayment = cli_json("import", "preview", repayment_file, *both)
    item, = repayment["items"]
    record("repayment.preview", item["amount"] == "-100.1" and item["state"] == "posted" and
           [(part["account_id"], part["amount"]) for part in item["components"]] ==
           [(accounts["支付宝"], "-30"), (accounts["建行"], "-70.1")])
    receipt = cli_json("import", "confirm", repayment["batch_id"])
    payment, = [r for r in dump("cash_transactions") if r.get("note") == "组合还款"]
    record("repayment.confirm", receipt["inserted"] == 1 and canonical(payment["amount"]) == "-100.1" and
           payment["record_type"] == "repayment" and payment["record_subtype"] == "credit_repayment")

    parts = sorted((r["ordinal"], r["account_id"], canonical(r["amount"]))
                   for r in dump("cash_transaction_components") if r["cash_transaction_id"] == payment["id"])
    record("repayment.components", parts == [(0, accounts["支付宝"], "-30"), (1, accounts["建行"], "-70.1")])

    for total, expected in [("100.10", "draft"), ("0", "posted")]:
        with open(repayment_file, "w", encoding="utf-8") as bill:
            bill.write("交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n"
                       f"2025-05-07 12:31:00,信用借还,测试银行,还款,不计收支,{total},余额(0元)&花呗({total}元),还款成功,zero-{total},,\n")
        preview, = cli_json("import", "preview", repayment_file, *both)["items"]
        record("repayment.zero-part." + total, preview["state"] == expected and
               preview["components"][0]["amount"] == (None if expected == "draft" else "0"))

    # 文件内两笔付款之间同额返还。两笔付款只有序号不同，交易后余额相同。
    debit_file = os.path.join(WORK, "debit.csv")
    debit = ("序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名\n"
             "1,货款,人民币,钞,20250509,-20,80,店铺,本地测试\n"
             "2,汇入,人民币,钞,20250509,20,100,公司,本地汇入\n"
             "3,货款,人民币,钞,20250509,-20,80,店铺,本地测试\n")
    with open(debit_file, "w", encoding="utf-8") as bill:
        bill.write("建设银行交易明细\n" + debit)
    bank_account = str(accounts["建行"])
    missing = cli_json("import", "preview", debit_file)
    record("bank.missing-owner", [row["line"] for row in missing["items"]] == [3, 4, 5]
           and all(row["issue"] == "funding_unrecognized" and row["state"] == "draft"
                   and row["components"] == [] for row in missing["items"]))
    saved = cli_json("import", "confirm", missing["batch_id"])
    record("bank.missing-owner.receipt", saved["drafts"] == saved["inserted"] == 3)
    with open(debit_file, "w", encoding="utf-8") as bill:
        bill.write("卡号：6222020012345689\n" + debit)
    prepared = cli_json("import", "prepare", debit_file, debit_file)
    pair = cli_json("import", "preview", "--preparation-id", prepared["preparation_id"],
                    "--map", "s1="+bank_account)
    record("bank.occurrences", [r["amount"] for r in pair["items"]] == ["-20","20","-20"] and
           len({r["identity"] for r in pair["items"]}) == 3)
    actions = cli_json("import", "processing", pair["batch_id"])
    # “货款”未说明资金用途，仅凭负号无法确定消费类型。
    record("bank.reupload", [r["state"] for r in actions["items"]] ==
           ["draft", "posted", "draft"] + ["batch_duplicate"]*3 and
           all(actions["items"][i]["issue"] == "incomplete_record" for i in (0, 2)))
    confirmed = cli_json("import", "confirm", pair["batch_id"])
    record("bank.insert", confirmed["inserted"] == 3 and
           len([r for r in dump("cash_transactions") if r["note"] == "货款" and r["account_id"] == int(bank_account)]) == 2)
    renamed = os.path.join(WORK, "renamed.csv")
    os.rename(debit_file, renamed)
    replay = cli_json("import", "run", renamed, "--account-id", bank_account)
    record("bank.replay", replay["confirm"]["inserted"] == 0
           and replay["confirm"]["ledger_seq"] == confirmed["ledger_seq"])

    # 普通转账缺方向不参与分组和去重，即使同订单正常行稍后出现。
    wx = os.path.join(WORK, "missing-direction.csv")
    header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号\n"
    broken = '2023-01-31 18:47:09,转账,张三,"午饭, 加饮料",,7.4,银行卡,转账成功,wx-no-direction,m0\n'
    with open(wx, "w", encoding="utf-8") as output:
        output.write(header + broken)
    empty = cli_json("import", "preview", wx)
    assert empty["total"] == 0
    ignored = cli_json("import", "processing", empty["batch_id"])["items"]
    record("processing.direction.only", len(ignored) == 1 and ignored[0]["state"] == "skipped"
           and ignored[0]["issue"] == "direction_unrecognized" and ignored[0]["amount"] == "7.4")
    only = cli_json("import", "run", wx)
    record("processing.skip.preserves-preview", only["confirm"]["ledger_seq"] == replay["confirm"]["ledger_seq"]
           and cli_json("import", "confirm", empty["batch_id"])["ledger_seq"] == only["confirm"]["ledger_seq"])
    assert "staged_key" not in only["upload"]
    record("processing.direction.pending", only["mapping"]["pending"]["category"] == 0
           and only["confirm"]["inserted"] == 0, str(only))
    with open(wx, "a", encoding="utf-8") as output:
        output.write("2023-02-01 12:00:00,转账,张三,餐费,收入,18,零钱,转账成功,wx-no-direction,m1\n")
        output.write("2023-02-01 13:00:00,零钱提现,银行,提现,/,6,建设银行储蓄卡(5678),提现已到账,wx-withdraw,m2\n")
    group = cli_json("import", "prepare", wx)
    assert [g["count"] for g in group["sources"]] == [2], group
    preview = cli_json("import", "preview", "--preparation-id", group["preparation_id"],
                       "--account-id", str(accounts["微信"]))
    assert [i["amount"] for i in preview["items"]] == ["18","-6"], preview
    items = cli_json("import","processing",preview["batch_id"])["items"]
    record("processing.direction.mixed", [i["state"] for i in items] == ["skipped","posted","posted"]
           and items[0]["issue"] == "direction_unrecognized")
    saved = cli_json("import","confirm",preview["batch_id"],"--idempotency-key","wx-direction")
    record("processing.direction.confirm",saved["inserted"] == 2,saved)
    withdrawals = [r for r in dump("cash_transactions") if r.get("note") == "提现"
                   and r.get("amount") == "-6"]
    record("wechat.withdrawal.wallet",len(withdrawals)==1 and
           withdrawals[0]["account_id"] == accounts["微信"] and
           withdrawals[0]["record_type"] == "withdrawal_out" and
           withdrawals[0]["record_subtype"] == "withdraw_to_bank")
    mixed = cli_json("import", "run", wx, "--account-id", str(accounts["微信"]))
    record("processing.direction.mixed.pending", mixed["mapping"]["pending"]["category"] == 2, str(mixed))

    with open(wx, "w", encoding="utf-8") as output:
        output.write(header + "2025-01-02 12:00:00,商户消费,商户,午餐,支出,7,零钱,支付成功,wx-new-unmapped,m1\n")
    unassigned = cli_json("import", "run", wx)
    record("import.unmapped.run", unassigned["confirm"]["inserted"] == unassigned["confirm"]["drafts"] == 1
           and unassigned["mapping"]["pending"]["rows"] == 1)
    stored, = [row for row in dump("cash_transactions") if row.get("note") == "午餐" and
               row.get("state") == "draft" and row.get("amount") == "-7"]
    assert stored.get("account_id") is None
    assert cli_json("import", "run", wx)["confirm"]["inserted"] == 0

    with open(wx, "a", encoding="utf-8") as output:
        output.write("2025-01-02 14:00:00,商户消费,商户,午后,支出,5,建设银行(1234),支付成功,wx-unset-card,m2\n")
        output.write("2025-01-02 15:00:00,商户消费,商户,下午茶,支出,7,零钱,支付成功,wx-paid,m3\n")
    mixed = cli_json("import", "run", wx, "--map", f"s1={accounts['微信']}")
    record("import.mixed.persist", mixed["confirm"]["drafts"] == 1 and mixed["confirm"]["inserted"] == 2
           and mixed["mapping"]["pending"]["rows"] == 1)
    with open(wx, "w", encoding="utf-8") as output:
        output.write(header)
    expect_error("import_no_rows", "import", "preview", wx)

    selected = cli_json("import", "prepare", *versions)
    preview = cli_json("import", "preview", "--preparation-id", selected["preparation_id"],
                       "--account-id", str(accounts["支付宝"]))
    saved = cli_json("import", "confirm", preview["batch_id"])
    posted = [r["counterparty"] for r in dump("cash_transactions") if r.get("note") == "混合00"
              and r["counterparty"] in ("商户0", "商户1", "商户2")]
    record("preview.version.saved", saved["inserted"] == 1 and posted == ["商户2"])
    # 可靠订单再次导入只刷新该笔来源信息，不能重记金额。
    amended = os.path.join(WORK, "amended.csv")
    with open(versions[2], encoding="utf-8") as source, open(amended, "w", encoding="utf-8") as out:
        out.write(source.read().replace("商户2", "咖啡店").replace("混合00", "咖啡两杯"))
    def amendment_preview():
        return cli_json("import", "preview", amended, "--account-id", str(accounts["支付宝"]))
    update = amendment_preview()
    assert update["total"] == 1, "source change reported as duplicate"
    assert update["items"][0]["changes"] == {
        "counterparty": {"before":"商户2","after":"咖啡店"},
        "note": {"before":"混合00","after":"咖啡两杯"}}
    old = [r for r in dump("cash_transactions") if r["counterparty"] == "商户2"]
    assert len(old) == 1
    batch = update["batch_id"]
    saved = cli_json("import", "confirm", batch)
    replay = cli_json("import", "confirm", batch)
    after = [r for r in dump("cash_transactions") if r.get("counterparty") == "咖啡店" and r.get("note") == "咖啡两杯"]
    record("update.replayed", saved == replay and saved["updated"] == 1 and saved["inserted"] == 0)
    record("update.identity", len(after) == 1 and after[0]["id"] == old[0]["id"] and amendment_preview()["total"] == 0)
    check_edit(workspace_id)
    check_transfer(workspace_id)
    # 7. 投资 / 同步 / 助手
    broker = cli_json("account", "create", "--name", "证券账户", "--type", "security")
    events = {"events": [{"account_id": broker.get("account_id") or broker["id"], "record_type": "trade",
                          "from_ticker": "CNY", "to_ticker": "ABC",
                          "occurred_at": "2026-05-21T02:00:00Z", "currency": "CNY",
                          "from_amount": "1", "to_amount": "10", "note": "e2e"}]}
    events_path = os.path.join(WORK, "invest.json")
    json.dump(events, open(events_path, "w"), ensure_ascii=False)
    args = ["investment", "import", events_path, "--idempotency-key", "cli-investment"]
    investment = cli_json(*args)
    record("investment.import", investment["result_summary"]["inserted"] == 1
           and investment["replayed"] is False, str(investment)[:160])
    again = cli_json(*args)
    record("investment.retry", again == dict(investment, replayed=True), str(again)[:160])
    events["events"].append(dict(events["events"][0], to_amount="-1"))
    with open(events_path, "w") as target:
        json.dump(events, target)
    invalid = cli("investment", "import", events_path, expect_ok=False)
    record("investment.invalid", error_code(cli_json_of(invalid), invalid.stderr) == "payload_invalid",
           invalid.stderr[-160:])
    events_list = cli_json("investment", "events")
    record("investment.events", len(as_list(events_list, "items")) >= 1, str(events_list)[:160])
    record("investment.portfolio", "error" not in json.dumps(cli_json("investment", "portfolio"))[:40], "")
    record("investment.refresh", "refreshed_at" in cli_json("investment", "refresh"), "")
    removed = cli("sync", "run", "--help", expect_ok=False)
    record("sync.removed", removed.returncode != 0 and "unrecognized subcommand" in removed.stderr)
    # CLI 只能查询助手策略。
    policy = cli("assistant", "policy", expect_ok=False)
    record("assistant.policy.unconfigured",
           error_code(cli_json_of(policy), policy.stderr) == "assistant_unavailable", policy.stderr[-160:])
    removed = cli("assistant", "infer", expect_ok=False)
    record("assistant.infer.removed", removed.returncode == 2 and "infer" in removed.stderr,
           removed.stderr[-160:])

    # 8. 登出后必须 401
    cli("auth", "logout")
    unauthorized = cli("ledger", "version", expect_ok=False)
    record("auth.logout.rejects_token", unauthorized.returncode != 0, unauthorized.stderr[-120:])

    failed = [item for item in assertions if not item["ok"]]
    report = {
        "base": BASE,
        "assertions": assertions,
        "total": len(assertions),
        "failed": len(failed),
        "imports": imported,
    }
    if REPORT:
        json.dump(report, open(REPORT, "w"), ensure_ascii=False, indent=2)
    print("导入：%s" % json.dumps(imported, ensure_ascii=False))
    print("断言 %d 条，失败 %d 条" % (len(assertions), len(failed)))
    for item in failed:
        print("  失败：%s %s" % (item["name"], item["detail"][:160]))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
