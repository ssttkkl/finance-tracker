#!/usr/bin/env python3
"""幂等与故障门禁：重复提交、响应丢失、事务中断、TTL 过期、并发修订冲突。

服务端需以 `FT_IMPORT_STAGING_TTL_SECONDS=1` 启动（批次会很快过期）。

用法：fault.py <base_url>
"""

from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
import json
import socket
import urllib.parse
import os
import sys
import time
import urllib.error
import urllib.request

BASE = sys.argv[1].rstrip("/")
FAILURES = []
CHECKS = 0

WECHAT = (
    "微信支付账单明细\n"
    "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
    "2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,128.37,零钱,已支付,F1,M1,故障演练\n"
    "2023-06-13 09:00:00,转账,张三,转账,收入,100.00,零钱,已收钱,F2,M2,\n"
)


def call(method, path, body=None, headers=None):
    request = urllib.request.Request(BASE + path, data=body, method=method)
    request.add_header("accept", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            return err.code, json.loads(raw or b"null")
        except json.JSONDecodeError:
            return err.code, raw.decode("utf-8", "replace")


def code(payload):
    return payload.get("error", {}).get("code") if isinstance(payload, dict) else None


def check(name, actual, expected):
    global CHECKS
    CHECKS += 1
    if actual != expected:
        FAILURES.append("%s：期望 %r 实际 %r" % (name, expected, actual))


def main():
    oversized = b" " * (2 * 1024 * 1024) + b"{}"
    for action in ("login", "register"):
        path = "/api/v1/auth/" + action
        status, payload = call("POST", path, oversized, {"content-type": "application/json"})
        check(action + " 限制 JSON 大小", (status, code(payload)), (413, "payload_too_large"))
        for field in ("email", "password"):
            for value in (None, 123456789012, True, [], {}):
                body = {"email":"types@example.invalid","password":"password-123456"}
                body[field] = value
                status, payload = call("POST", path, json.dumps(body).encode(), {"content-type":"application/json"})
                check(action + " 拒绝非字符串 " + field, (status, code(payload)), (400, "invalid_credentials"))
        status, payload = call("POST", path, b'{}', {"content-type":"application/json"})
        check(action + " 缺省邮箱按空串验证", (status, code(payload)), (400, "auth_invalid_email"))
    email = "fault-%d@example.com" % os.getpid()
    status, payload = call(
        "POST", "/api/v1/auth/register",
        json.dumps({"email": email, "password": "password-123456"}).encode(),
        {"content-type": "application/json"},
    )
    assert status == 200, payload
    token = payload["token"]
    auth = {"authorization": "Bearer " + token}
    json_auth = dict(auth, **{"content-type": "application/json"})
    for action, address in [("login", email), ("register", "array@example.invalid")]:
        status, error = call("POST", "/api/v1/auth/" + action,
                             json.dumps([address, "password-123456"]).encode(), {"content-type": "application/json"})
        check(action + " 拒绝位置数组", (status, code(error), "token" in error), (400, "invalid_credentials", False))
    status, error = call("POST", "/api/v1/auth/workspaces", oversized, json_auth)
    check("创建工作区限制请求大小", (status, code(error)), (413, "payload_too_large"))
    status, error = call("POST", "/api/v1/auth/workspaces", b'["Positional"]', json_auth)
    check("创建工作区拒绝位置数组", (status, code(error)), (400, "payload_invalid"))
    check("无效请求不切换工作区", call("GET", "/api/v1/auth/session", None, auth)[1]["active_workspace_id"], None)
    status, workspace = call("POST", "/api/v1/auth/workspaces", json.dumps({"name": "Fault"}).encode(), json_auth)
    assert status == 200, workspace
    check("创建返回当前会话", workspace.get("active_workspace_id"), workspace["id"])
    check("创建后服务端已切换", call("GET", "/api/v1/auth/session", None, auth)[1].get("active_workspace_id"), workspace["id"])
    _, selected = call("POST", "/api/v1/auth/workspaces/%s/select" % workspace["id"], None, auth)
    check("切换返回用户", selected.get("user"), payload["user"])
    check("切换返回工作区", len(selected.get("workspaces", [])), 1)
    for method, suffix in [("POST", ""), ("PATCH", "/missing"), ("POST", "/missing/reorder")]:
        path = "/api/v1/cash-categories" + suffix
        status, error = call(method, path, oversized, json_auth)
        check(method + " " + path + " 限制 JSON 大小", (status, code(error)), (413, "payload_too_large"))

    def create_account(name, key):
        headers = dict(json_auth, **{"x-ft-workspace-id": workspace["id"], "idempotency-key": key})
        data = {"type":"cash", "name":name, "currencies":["CNY"]}
        status, account = call("POST", "/api/v1/accounts", json.dumps(data).encode(), headers)
        assert status == 200 and account["committed"], account
        return int(account["account_id"])

    account_id = create_account("零钱", "fault-wallet")

    def new_batch():
        status, batch = call("POST", "/api/v1/cash-import/batches", None, auth)
        assert status == 200, batch
        return batch["batch_id"]

    meta = dict(session_id=new_batch(), expected_session_revision=1, client_file_ref="large", extension="csv")
    content = WECHAT.encode() + b"\n" * (2 * 1024 * 1024)
    multipart = (b'--ftBoundary\r\nContent-Disposition: form-data; name="metadata"\r\n\r\n' + json.dumps(meta).encode()
                 + b'\r\n--ftBoundary\r\nContent-Disposition: form-data; name="file"; filename="statement.csv"\r\n'
                   b'Content-Type: text/csv\r\n\r\n' + content + b'\r\n--ftBoundary--\r\n')
    status, result = call("POST", "/api/v1/cash-import/files", multipart, dict(auth, **{
        "x-ft-workspace-id": str(workspace["id"]), "content-type": "multipart/form-data; boundary=ftBoundary"}))
    check("大于 2 MiB 的账单按文件上限读取", (status, code(result)), (200, None))

    def upload(batch_id):
        return call(
            "POST",
            "/api/v1/cash-import/batches/%s/files?filename=wechat.csv" % batch_id,
            WECHAT.encode(),
            dict(auth, **{"content-type": "application/octet-stream"}),
        )

    def preview(batch_id, selected=account_id, reselect=False):
        return call("POST", "/api/v1/cash-import/batches/%s/preview" % batch_id,
                    json.dumps({"account_id": selected, "reselect": reselect}).encode(), json_auth)

    def confirm(batch_id, key):
        return call("POST", "/api/v1/cash-import/batches/%s/confirm" % batch_id, b"{}",
                    dict(json_auth, **{"idempotency-key": key}))

    # 1. 批次过期后拒绝上传
    stale = new_batch()
    time.sleep(2.5)
    status, payload = upload(stale)
    check("过期批次上传", (status, code(payload)), (410, "import_batch_expired"))
    status, payload = call("GET", "/api/v1/cash-import/batches/%s" % stale, None, auth)
    check("过期批次状态", payload.get("status") if isinstance(payload, dict) else None, "expired")

    # 2. 上传后暂存过期 → 确认被拒
    expiring = new_batch()
    status, _ = upload(expiring)
    check("暂存前上传成功", status, 200)
    time.sleep(2.5)
    status, payload = call(
        "POST",
        "/api/v1/cash-import/batches/%s/confirm" % expiring,
        b"{}",
        dict(auth, **{"idempotency-key": "fault-expired", "content-type": "application/json"}),
    )
    check("暂存过期确认", (status, code(payload)), (410, "import_batch_expired"))

    # 3. 原批次不允许确认另一份文件或账户。
    original = new_batch()
    assert upload(original)[0] == 200
    status, _ = call("POST", f"/api/v1/cash-import/batches/{original}/files?filename=x.csv&append=yes",
                     WECHAT.encode(), auth)
    check("无效追加参数", status, 400)
    status, replacement = upload(original)
    check("替换准备文件更新 ID", (status, replacement.get("batch_id") != original), (200, True))
    check("旧准备不能预览", preview(original)[0], 409)

    batch = new_batch()
    path = f"/api/v1/cash-import/batches/{batch}/files?filename=x.csv"
    scope = "&workspace_id=" + workspace["id"]
    for query, expected in [("&workspace_id=other", 403), (scope + scope, 400), (scope, 200)]:
        status, _ = call("POST", path + query, WECHAT.encode(), auth)
        check("批次上传工作区 " + str(expected), status, expected)

    # 不允许冲突的参数把一次追加变成替换，或使已经发布的预览失效。
    for params in ("filename=x.csv&append=true&append=false", "filename=x.pdf&filename=x.csv",
                   "filename=x.csv&client_file_ref=a&client_file_ref=b", "filename=x.csv&apend=true", "append=true"):
        batch = new_batch()
        assert upload(batch)[0] == 200
        status, plan = preview(batch)
        assert status == 200
        path = "/api/v1/cash-import/batches/" + plan["batch_id"]
        status, error = call("POST", path + "/files?" + params,
                             WECHAT.replace("128.37", "55.00").encode(), auth)
        check("拒绝错误的上传参数 " + params, (status, code(error)), (400, "import_files_invalid"))
        status, kept = call("GET", path + "/review", None, auth)
        check("参数错误保留原预览 " + params, (status, kept.get("items") == plan["items"]), (200, True))

    fresh = new_batch()
    assert upload(fresh)[0] == 200
    status, payload = preview(fresh, -1)
    check("不可用账户", (status, code(payload)), (422, "import_account_unavailable"))
    status, old = preview(fresh)
    assert status == 200, old
    check("原金额", old["items"][0]["amount"], "-128.37")
    status, updated = call("POST", "/api/v1/cash-import/batches/%s/files?filename=other.csv" % old["batch_id"],
                           WECHAT.replace("128.37", "55.00").encode(),
                           dict(auth, **{"content-type": "application/octet-stream"}))
    assert status == 200, updated
    status, current = preview(updated["batch_id"])
    assert status == 200, current
    check("新金额", current["items"][0]["amount"], "-55")
    check("更换文件生成新 ID", old["batch_id"] != current["batch_id"], True)
    status, payload = confirm(old["batch_id"], "old-file")
    check("旧预览失效", (status, code(payload)), (409, "plan_changed"))
    other_id = create_account("现金", "fault-cash")
    status, selected = preview(current["batch_id"], other_id, reselect=True)
    assert status == 200, selected
    check("使用明确选择的账户", selected["account_id"], other_id)
    status, payload = confirm(current["batch_id"], "old-account")
    check("换账户后旧预览失效", (status, code(payload)), (409, "plan_changed"))

    concurrent = new_batch()
    assert upload(concurrent)[0] == 200
    status, prepared = preview(concurrent)
    assert status == 200, prepared
    with ThreadPoolExecutor(max_workers=4) as pool:
        replacements = list(pool.map(upload, [prepared["batch_id"]] * 4))
    check("并发替换只发布一次", sorted(status for status, _ in replacements), [200, 409, 409, 409])
    check("旧 ID 被替换后返回冲突", [code(body) for status, body in replacements if status != 200],
          ["plan_changed"] * 3)

    # 4. 响应丢失后的重放：同键同摘要重放，同键异摘要冲突
    command_headers = dict(json_auth, **{"x-ft-workspace-id": workspace["id"], "x-ft-account-ids": str(account_id),
                                         "idempotency-key": "fault-rec-1"})
    record = {"account_name": "零钱", "amount": "-9.90", "currency": "CNY",
              "occurred_at": "2023-06-20T08:00:00Z", "record_type": "consumption"}
    status, first = call("POST", "/api/v1/cash-records/commands", json.dumps(record).encode(), command_headers)
    check("首次提交", status, 200)
    status, payload = confirm(selected["batch_id"], "old-ledger")
    check("预览后账本变化", (status, code(payload)), (409, "ledger_version_mismatch"))
    _, version = call("GET", "/api/v1/ledger/version", None, auth)
    check("过期确认不推进版本", version["ledger_seq"], int(first["ledger_seq"]))
    status, replay = call("POST", "/api/v1/cash-records/commands", json.dumps(record).encode(), command_headers)
    check("同键同摘要重放", (status, replay), (200, first))
    check("重放收据一致", replay.get("receipt_id"), first.get("receipt_id"))
    changed = dict(record, amount="-19.90")
    status, payload = call("POST", "/api/v1/cash-records/commands", json.dumps(changed).encode(), command_headers)
    check("同键异摘要", (status, code(payload)), (409, "mutation_idempotency_conflict"))

    # 5. 旧接口不能提交计算结果或读取收据。
    status, version = call("GET", "/api/v1/ledger/version", None, auth)
    for method, path in (
        ("POST", "cash-import/write-set"),
        ("GET", "cash-import/write-set/status"),
        ("GET", "cash-import/write-set/receipt"),
        ("GET", "diagnostics/deprecated-usage"),
    ):
        status, payload = call(method, "/api/v1/" + path, b"{}" if method == "POST" else None,
                               dict(auth, **{"idempotency-key": "retired-route", "content-type": "application/json"}))
        check(path, (status, code(payload)), (501, "not_migrated"))
    status, after = call("GET", "/api/v1/ledger/version", None, auth)
    check("旧接口未推进账本版本", after["ledger_seq"], version["ledger_seq"])

    batch = new_batch()
    with ThreadPoolExecutor(max_workers=3) as pool:
        uploads = list(pool.map(upload, [batch] * 3))
    successes = [body["batch_id"] for status, body in uploads if status == 200]
    check("同一 ID 最多首次上传和一次替换", batch in successes and len(successes) <= 2, True)
    check("并发上传只拒绝失效请求", all(status == 200 or (status == 409 and code(body) == "plan_changed")
                                  for status, body in uploads), True)
    batch = next((key for key in successes if key != batch), batch)
    _, current = call("GET", "/api/v1/cash-import/batches/" + batch, None, auth)
    check("批次当前文件可读取", current["staged_rows"], 2)
    status, page = preview(batch)
    assert status == 200, page
    baseline = version["ledger_seq"]
    confirm_path = "/api/v1/cash-import/batches/%s/confirm" % page["batch_id"]
    confirm_headers = dict(json_auth, **{"idempotency-key": "fault-concurrent"})
    status, error = call("POST", confirm_path, oversized, confirm_headers)
    check("确认导入限制请求大小", (status, code(error)), (413, "payload_too_large"))
    for invalid in (b"[]", b'{"account_id":1}', b'{"ledger_seq":0}'):
        status, error = call("POST", confirm_path, invalid, confirm_headers)
        check("确认只接受空对象 " + invalid.decode(), (status, code(error)), (400, "import_confirm_invalid"))
    _, after = call("GET", "/api/v1/ledger/version", None, auth)
    check("无效确认不入账", after["ledger_seq"], baseline)
    barrier = Barrier(6)

    def submit(_):
        barrier.wait(timeout=5)
        return confirm(page["batch_id"], "fault-concurrent")

    with ThreadPoolExecutor(max_workers=6) as pool:
        results = list(pool.map(submit, range(6)))
    check("同键并发确认", [status for status, _ in results], [200] * 6)
    receipts = {result.get("receipt_id") for _, result in results}
    check("只返回同一张收据", len(receipts) == 1 and None not in receipts, True)
    original = results[0][1]
    check("并发确认仅返回业务字段", sorted(original),
          ["batch_id", "drafts", "inserted", "ledger_seq", "receipt_id", "updated"])
    check("每次确认返回完整原收据", all(body == original for _, body in results), True)
    for path in ("by-key?key=fault-concurrent", original["receipt_id"]):
        status, saved = call("GET", "/api/v1/cash-mutations/receipts/" + path, None, auth)
        check("按键或编号查回相同导入收据", (status, saved == original), (200, True))
    _, version = call("GET", "/api/v1/ledger/version", None, auth)
    check("并发确认只推进一次版本", version["ledger_seq"], baseline + 1)

    # 组合支付不能把整笔退款关联到第一张卡。分别覆盖先导入支出和先导入退款。
    header = ("支付宝账号：test@example.invalid\n"
              "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n")
    for n, rows in enumerate([
        ["01,购物,甲店,商品,支出,100,余额(30元)&花呗(70元),交易成功,A1",
         "02,退款,乙店,退款,收入,100,余额,交易成功,B2",
         "01,购物,丙店,商品,支出,100,余额&花呗,交易成功,C1"],
        ["02,退款,甲店,退款,收入,100,余额,交易成功,A2",
         "01,购物,乙店,商品,支出,100,余额(30元)&花呗(70元),交易成功,B1"],
    ]):
        batch = new_batch()
        body = header + "".join(f"2025-02-{row[:2]} 10:00:00{row[2:]},,\n" for row in rows)
        status, result = call("POST", f"/api/v1/cash-import/batches/{batch}/files?filename=pay.csv",
                              body.encode(), auth)
        assert status == 200, result
        status, page = call("POST", f"/api/v1/cash-import/batches/{batch}/preview",
                            json.dumps({"mappings": [["s1", account_id], ["s2", other_id]]}).encode(), json_auth)
        assert status == 200, page
        status, result = confirm(page["batch_id"], f"split-{n}")
        check("组合支付和退款独立保存", (status, result.get("inserted")), (200, len(rows)))
    _, relations = call("GET", "/api/v1/ledger/pages?section=transaction_relations", None, auth)
    check("组合支付没有错误关联", relations["items"], [])
    def ledger(path, query):
        status, response = call("POST", "/api/v1/cash-ledger/" + path, json.dumps(query).encode(),
                                {**json_auth, "x-ft-workspace-id": workspace["id"]})
        assert status == 200, (path, status, code(response))
        return response

    for account in [account_id, other_id]:
        page = ledger("page", {"filters":{"account_id":str(account)}, "timezone":"Asia/Shanghai", "limit":50})
        aggregates = [row for row in page["items"] if len(row["component_accounts"]) == 2]
        check("按组成账户筛选组合支付", sorted(r["counterparty"] for r in aggregates), sorted(["甲店","乙店","丙店"]))
        for item in aggregates:
            detail = ledger("record", {"transaction_id":item["transaction_id"]})
            parts = detail["fields"]["components"]
            check("组成项账户", [c["account_id"] for c in parts], [str(account_id), str(other_id)])
            check("组成项金额", [c["amount"] for c in parts],
                  [None, None] if item["state"] == "draft" else ["-30", "-70"])

    # 成员权限以当前工作区为准，旧登录凭据不能保留之前的写权限。
    member_email = "member-%d@example.invalid" % os.getpid()
    status, member = call("POST", "/api/v1/auth/register",
                          json.dumps({"email": member_email, "password": "password-123456"}).encode(), json_auth)
    assert status == 200
    guest = {"authorization": "Bearer " + member["token"], "content-type": "application/json"}
    wid = workspace["id"]
    base = "/api/v1/auth/workspaces/" + wid
    version_path = "/api/v1/ledger/version"
    check("未选择工作区不能通过查询指定账本", call("GET", version_path + "?workspace_id=" + wid, None, guest)[0], 409)
    def grant(role):
        status, result = call("POST", base + "/members", json.dumps({"email":member_email, "role":role}).encode(), json_auth)
        assert status == 200, result
        return result["user_id"]
    uid = grant("editor")
    assert call("POST", base + "/select", None, guest)[0] == 200
    bound = dict(guest, **{"X-FT-Workspace-ID":wid})
    check("编辑者可准备导入", call("POST", "/api/v1/cash-import/batches", None, bound)[0], 200)
    check("编辑者不能改工作区名", call("PUT", "/api/v1/auth/workspace", b'{"name":"blocked"}', bound)[0], 403)
    check("拒绝其他工作区请求头", call("GET", version_path, None, dict(guest, **{"X-FT-Workspace-ID":"other"}))[0], 403)
    check("请求头与查询范围冲突", call("GET", "/api/v1/accounts?workspace_id=other", None, bound)[0], 403)
    _, other = call("POST", "/api/v1/auth/workspaces", b'{"name":"Other"}', json_auth)
    other_base = "/api/v1/auth/workspaces/" + other["id"]
    assert call("POST", base + "/select", None, auth)[0] == 200
    check("不能跨工作区签发邀请", call("POST", other_base + "/invitations", b'{"role":"editor"}', json_auth)[0], 403)
    check("成员路径与查询不符", call("DELETE", base + "/members/" + uid + "?workspace_id=other", None, auth)[0], 403)
    check("成员路径与头不符", call("POST", base + "/members", b'{}', dict(json_auth, **{"X-FT-Workspace-ID":"other"}))[0], 403)

    def delayed_rename(headers, change):
        # 服务端开始读取请求体时，首轮授权已经完成。
        url = urllib.parse.urlsplit(BASE)
        body = b'{"name":"changed"}'
        with socket.create_connection((url.hostname, url.port), timeout=5) as conn:
            request = ("PUT /api/v1/auth/workspace HTTP/1.1\r\nHost: localhost\r\n"
                       "Content-Type: application/json\r\nExpect: 100-continue\r\n"
                       "Authorization: %s\r\nX-FT-Workspace-ID: %s\r\nContent-Length: %d\r\n\r\n"
                       % (headers["authorization"], wid, len(body)))
            conn.sendall(request.encode())
            with conn.makefile("rb") as stream:
                assert stream.readline().split()[1] == b"100"
                while stream.readline().strip():
                    pass
                change()
                conn.sendall(body)
                return int(stream.readline().split()[1])
    check("提交前切换工作区", delayed_rename(auth, lambda: call("POST", other_base + "/select", None, auth)), 403)
    assert call("POST", base + "/select", None, auth)[0] == 200
    grant("admin")
    check("提交前管理员降权", delayed_rename(guest, lambda: grant("viewer")), 403)
    check("拒绝后名称不变", call("GET", "/api/v1/auth/members", None, auth)[1]["workspace"]["name"], "Fault")
    for kind in ("xls", "pdf"):
        check("查看者不能解析 " + kind, call("POST", "/api/v1/cash-import/" + kind + "/parse", b"invalid", bound)[0], 403)
    check("只读成员可以看账本", call("GET", version_path, None, bound)[0], 200)
    _, before = call("GET", version_path, None, auth)
    for path, body in [("/api/v1/accounts", b'{"name":"blocked"}'), ("/api/v1/cash-import/batches", None)]:
        status, error = call("POST", path, body, bound)
        check("只读成员不能写入 " + path, (status, code(error)), (403, "workspace_role_insufficient"))
    check("拒绝写入后账本不变", call("GET", version_path, None, auth)[1], before)
    assert call("DELETE", base + "/members/" + uid, None, auth)[0] == 200
    check("移除成员后旧会话不能读账本", call("GET", version_path, None, bound)[0], 403)
    status, current = call("GET", "/api/v1/auth/session", None, guest)
    check("移除成员后仍可列工作区", (status, current.get("active_workspace_id"), current["workspaces"]), (200, None, []))

    for path in ("/api/v1/auth/invitations", base + "/invitations"):
        for bad in ({}, {"role":None}, {"role":4}, {"role":"viewer","ttl_seconds":"600"}):
            status, response = call("POST", path, json.dumps(bad).encode(), json_auth)
            check("邀请必须明确权限和有效期类型 " + path, (status, "token" in response), (422, False))
    status, rival = call("POST", "/api/v1/auth/register", b'{"email":"rival@example.invalid","password":"password-123456"}', json_auth)
    assert status == 200
    competitor = {"authorization":"Bearer " + rival["token"]}
    _, race = call("POST", "/api/v1/auth/invitations", b'{"role":"viewer"}', json_auth)
    race_path = "/api/v1/auth/invitations/" + race["token"] + "/accept"
    race_gate = Barrier(2)
    def race_accept(headers):
        race_gate.wait()
        return call("POST", race_path, None, headers)[0]
    with ThreadPoolExecutor(2) as pool:
        outcomes = list(pool.map(race_accept, [guest, competitor]))
    check("两个账号只能有一个加入", sorted(outcomes), [200,409])
    (_, winner), (_, loser) = sorted(zip(outcomes, [(member, guest), (rival, competitor)]), key=lambda pair:pair[0])
    check("未加入的账号不能读账本", call("GET", version_path, None, loser[1])[0] in (403,409), True)
    check("未加入的账号没有成员关系", call("GET", "/api/v1/auth/session", None, loser[1])[1]["workspaces"], [])
    assert call("DELETE", base + "/members/" + winner[0]["user"]["id"], None, auth)[0] == 200
    status, invite = call("POST", "/api/v1/auth/invitations", b'{"role":"viewer"}', json_auth)
    assert status == 200
    check("默认邀请期限", invite.get("expires_in_days"), 7)
    path = "/api/v1/auth/invitations/" + invite["token"]
    status, preview = call("GET", path)
    check("登录前查看邀请", (status, preview.get("workspace"), preview.get("valid")), (200, {"name":"Fault"}, True))
    gate = Barrier(6)
    def accept(_):
        gate.wait()
        return call("POST", path + "/accept", None, guest)
    with ThreadPoolExecutor(6) as pool:
        results = list(pool.map(accept, range(6)))
    check("邀请只接受一次", sorted(s for s,_ in results), [200] + [409] * 5)
    accepted = next(obj for status, obj in results if status == 200)
    check("接受返回活动工作区和用户", (accepted.get("active_workspace_id"), accepted.get("user")), (wid, member["user"]))
    check("已使用邀请不再展示", call("GET", path)[0], 409)
    _, listed = call("GET", "/api/v1/auth/members", None, auth)
    check("成员列表标记本人", sum(m.get("is_self", False) for m in listed.get("members", [])), 1)
    status, changed = call("PUT", "/api/v1/auth/members/" + uid, b'{"role":"editor"}', json_auth)
    check("角色修改返回成员列表", (status, len(changed.get("members", [])), changed.get("workspace", {}).get("id")), (200, 2, wid))
    _, existing = call("POST", "/api/v1/auth/invitations", b'{"role":"viewer"}', json_auth)
    status, joined = call("POST", "/api/v1/auth/invitations/" + existing["token"] + "/accept", None, guest)
    check("接受邀请保留原角色", [w["role"] for w in joined.get("workspaces", []) if w["id"] == wid], ["editor"])
    _, newcomer = call("POST", "/api/v1/auth/workspaces", b'{"name":"Third"}', guest)
    check("同日工作区按加入先后排序", [w["id"] for w in newcomer["workspaces"]], [wid,newcomer["id"]])
    assert call("POST", base + "/select", None, guest)[0] == 200
    status, deleted = call("DELETE", "/api/v1/auth/workspace", b'{"name":"Fault"}', json_auth)
    check("删除后选择剩余工作区", (status, deleted.get("active_workspace_id")), (200, other["id"]))
    check("原成员不再有活动工作区", call("GET", version_path, None, bound)[0], 409)
    check("发起人会话已切换", call("GET", "/api/v1/auth/session", None, auth)[1].get("active_workspace_id"), other["id"])

    _, session = call("GET", "/api/v1/auth/session", None, auth)
    owner = session["user"]
    for method, path, body in [
        ("PUT", "/api/v1/auth/members/" + owner["id"], {"role":"viewer"}),
        ("POST", other_base + "/members", {"email":owner["email"], "role":"editor"}),
    ]:
        status, error = call(method, path, json.dumps(body).encode(), json_auth)
        check("保留最后一个管理员 " + method, (status, code(error)), (409, "last_admin"))
    print("断言 %d 条，失败 %d 条" % (CHECKS, len(FAILURES)))
    for message in FAILURES:
        print("  ! " + message)
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
