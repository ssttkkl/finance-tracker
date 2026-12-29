#!/usr/bin/env python3
"""旧形状入口的实测：批次 1（读路径）、批次 2（写路径）、批次 3（解析与同步）。

用法：legacy.py <base_url>
"""

import http.client
import io
import json
import os
import sys
import urllib.error
import urllib.request
import urllib.parse
import zipfile

BASE = sys.argv[1].rstrip("/")
FAILURES = []
CHECKS = 0
TOKEN = None
WORKSPACE = None


def call(method, path, body=None, headers=None):
    request = urllib.request.Request(BASE + path, data=body, method=method)
    request.add_header("accept", "application/json")
    if TOKEN:
        request.add_header("authorization", "Bearer " + TOKEN)
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            raw = response.read()
            try:
                return response.status, json.loads(raw or b"null"), dict(response.headers)
            except json.JSONDecodeError:
                return response.status, raw.decode("utf-8", "replace"), dict(response.headers)
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            payload = json.loads(raw or b"null")
        except json.JSONDecodeError:
            payload = raw.decode("utf-8", "replace")
        return err.code, payload, dict(err.headers)


def json_call(method, path, payload=None, headers=None):
    body = None if payload is None else json.dumps(payload).encode()
    merged = dict(headers or {})
    if payload is not None:
        merged["content-type"] = "application/json"
    return call(method, path, body, merged)


def check(name, actual, expected):
    global CHECKS
    CHECKS += 1
    if actual != expected:
        FAILURES.append("%s：期望 %r 实际 %r" % (name, expected, actual))


def error_code(payload):
    return payload.get("error", {}).get("code") if isinstance(payload, dict) else None


def current_record(transaction_id):
    return json_call("POST", "/api/v1/cash-ledger/record", {"transaction_id":str(transaction_id)},
                     {"x-ft-workspace-id": WORKSPACE})


def account_command(key, payload, method="POST", path="/api/v1/accounts"):
    return json_call(method, path, payload, {"idempotency-key":key, "x-ft-workspace-id":WORKSPACE})


def duplicate_headers():
    url = urllib.parse.urlsplit(BASE)
    connect = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    version = call("GET", "/api/v1/ledger/version")[1]
    accounts = call("GET", "/api/v1/accounts")[1]
    for field, other, expected in (
        ("Authorization", "Bearer invalid", (401, "auth_token_missing")),
        ("Idempotency-Key", "other-operation", (400, "mutation_idempotency_key_required")),
        ("X-FT-Workspace-Id", "other-workspace", (403, "workspace_access_denied")),
    ):
        for same in (False, True):
            key = f"repeat-{field}-{same}"
            headers = {"Authorization":"Bearer " + TOKEN, "Idempotency-Key":key, "X-FT-Workspace-Id":WORKSPACE}
            body = json.dumps({"name":key, "type":"cash", "currencies":["CNY"]}).encode()
            conn = connect(url.hostname, url.port, timeout=15)
            try:
                conn.putrequest("POST", url.path + "/api/v1/accounts")
                conn.putheader("Content-Type","application/json")
                conn.putheader("Content-Length", str(len(body)))
                for name, value in headers.items():
                    conn.putheader(name,value)
                conn.putheader(field.lower(), headers[field] if same else other)
                conn.endheaders(body)
                response = conn.getresponse()
                raw = response.read()
                check("重复请求头 " + key, (response.status,error_code(json.loads(raw))),expected)
                check("不回显凭据 " + key, TOKEN.encode() in raw, False)
            finally:
                conn.close()
            check("重复请求头无收据 " + key, call("GET", "/api/v1/cash-mutations/receipts/by-key?key="+key)[0], 404)
    check("重复操作键不选择后者",call("GET","/api/v1/cash-mutations/receipts/by-key?key=other-operation")[0],404)
    check("重复请求头不创建账户",call("GET", "/api/v1/accounts")[1] == accounts,True)
    check("重复请求头不改变账本",call("GET", "/api/v1/ledger/version")[1] == version,True)


def repeated_cash_fields(account, target, transaction):
    version = call("GET", "/api/v1/ledger/version")[1]
    manual = '{"account_name":"零钱","currency":"CNY","occurred_at":"2023-07-02T08:00:00Z","record_type":"income",'
    transfer = '{"from_account":"零钱","to_account":"储蓄","from_currency":"CNY","to_currency":"CNY","date":"2023-07-02","time":"08:00",'
    cases = [
        ("POST", "cash-records/commands", manual + r'"amount":"1","am\u006funt":"5"}', 400, "invalid_record"),
        ("POST", "cash-records/commands", manual + '"amount":"5","amount":"5"}', 400, "invalid_record"),
        ("POST", "cash-records/commands", manual + '"amount":"5","commands":[]}', 400, "invalid_record"),
        ("POST", "cash-records/commands", manual + '"amount":1.25}', 400, "invalid_record"),
        ("POST", "cashflow/transfer/commands", transfer + '"amount":"10","amount":"15"}', 400, "invalid_record"),
        ("PATCH", f"cash-records/{transaction}/draft",
         '{"expected_revision":1,"patch":{"note":"a","note":"b"}}', 422, "record_input_invalid"),
        ("POST", "cash-mutations/plans",
         '{"intent":"save_draft","expected_revision":1,"transaction_id":"%d","patch":{"amount":"1","amount":"2"}}' % transaction,
         400, "plan_input_invalid"),
        ("POST", "cash-mutations/plans/unavailable/commit",
         '{"expected_plan_revision":1,"expected_plan_revision":2}', 400, "plan_input_invalid"),
        ("POST", "cash-mutations/resolve",
         '{"plan_id":"missing","idempotency_key":"first","idempotency_key":"second"}', 400, "plan_input_invalid"),
    ]
    for i, (method, path, data, expected, code) in enumerate(cases):
        key = f"ambiguous-cash-{i}"
        headers = {"content-type":"application/json", "idempotency-key":key, "x-ft-workspace-id":WORKSPACE}
        if path == "cash-records/commands":
            headers["x-ft-account-ids"] = str(account)
        elif path == "cashflow/transfer/commands":
            headers["x-ft-account-ids"] = f"{account},{target}"
        status, payload, _ = call(method, "/api/v1/"+path, data.encode(), headers)
        check("拒绝非法输入 " + path, (status, error_code(payload)), (expected, code))
        if code == "invalid_record":
            check("明确未提交 " + path, payload.get("commit_state"), "not_committed")
        check("非法输入无收据 " + path, call("GET", "/api/v1/cash-mutations/receipts/by-key?key="+key)[0], 404)
    check("重复字段不改变账本", call("GET", "/api/v1/ledger/version")[1] == version, True)


def create_cash_account(name, key):
    data = {"name":name, "type":"cash", "currencies":["CNY"]}
    status, account, _ = account_command(key, data)
    assert status == 200 and account["committed"] and account["account_revision"] == 1, account
    assert account_command(key, data)[1] == account
    return int(account["account_id"])


def bootstrap():
    global TOKEN, WORKSPACE
    email = "legacy-%d@example.com" % os.getpid()
    status, payload, _ = json_call("POST", "/api/v1/auth/register", {"email": email, "password": "password-123456"})
    assert status == 200, payload
    TOKEN = payload["token"]
    status, workspace, _ = json_call("POST", "/api/v1/auth/workspaces", {"name": "Legacy"})
    assert status == 200, workspace
    WORKSPACE = workspace["id"]
    json_call("POST", "/api/v1/auth/workspaces/%s/select" % WORKSPACE)
    return create_cash_account("零钱", "currency-account")


def batch_one(account_id):
    # 账户
    status, payload, _ = call("GET", "/api/v1/accounts")
    check("accounts 列表", status, 200)
    check("accounts 条目", isinstance(payload.get("items"), list) and len(payload["items"]) >= 1, True)
    check("accounts 字段", sorted(payload["items"][0].keys()), sorted(["id", "name", "type", "active", "currencies", "revision", "created_at", "updated_at"]))
    status, payload, _ = call("GET", "/api/v1/accounts/by-id/%d" % account_id)
    check("account 单条", (status, payload.get("id")), (200, account_id))
    status, payload, _ = call("GET", "/api/v1/accounts/by-id/999999")
    check("account 不存在", (status, error_code(payload)), (404, "account_not_found"))

    # 流水
    status, record, _ = json_call(
        "POST",
        "/api/v1/cash-records/commands",
        {
            "account_name": "零钱",
            "amount": "-12.30",
            "currency": "CNY",
            "occurred_at": "2023-06-12T08:00:00Z",
            "record_type": "consumption",
            "note": "batch1",
        },
        {"idempotency-key": "legacy-b1-1", "x-ft-workspace-id": WORKSPACE, "x-ft-account-ids": str(account_id)},
    )
    check("记一笔", status, 200)
    transaction_id = int(record["retained_transaction_id"])
    globals()["transaction_id_global"] = transaction_id
    for path, expected in [
        ("cash-records", 405), ("cash-records/%d" % transaction_id, 501),
        ("queries/accounts", 501), ("queries/transactions", 501), ("cash-ledger/options", 501),
    ]:
        status, payload, _ = call("GET", "/api/v1/" + path)
        check("已移除旧查询 " + path, status, expected)
    scope = {"x-ft-workspace-id": WORKSPACE}
    status, payload, _ = json_call("POST", "/api/v1/cash-ledger/page",
                                   {"timezone":"Asia/Shanghai", "filters":{}, "limit":20}, scope)
    check("流水列表", status, 200)
    check("选项币种", payload["filter_options"]["currencies"], ["CNY"])
    check("流水条目", [item["transaction_id"] for item in payload["items"]], [str(transaction_id)])
    status, payload, _ = json_call("POST", "/api/v1/cash-ledger/page",
                                   {"timezone":"Asia/Shanghai", "filters":{"account_id":"bad"}, "limit":20}, scope)
    check("无效账户不能扩大查询范围", (status, "items" in payload), (400, False))
    status, payload, _ = current_record(transaction_id)
    check("流水单条", (status, payload.get("transaction_id")), (200, str(transaction_id)))
    check("流水含分录与组成项", (bool(payload["entry"]["entry_id"]), len(payload["fields"]["components"])), (True, 1))
    check("流水金额规范化", payload["fields"]["amount"], "-12.3")
    status, payload, _ = call("GET", "/api/v1/cash-records/%d/association-targets" % transaction_id)
    check("手动流水不能添加关联", (status, error_code(payload)), (422, "relation_endpoint_incompatible"))
    status, payload, _ = current_record(999999)
    check("流水不存在", (status, error_code(payload)), (404, "record_not_found"))

    # 分类
    status, payload, _ = json_call("POST", "/api/v1/cash-categories", {"name": "餐饮", "expected_revision": 0})
    check("建分类", status, 200)
    category_id = payload["id"]
    status, payload, _ = call("GET", "/api/v1/cash-categories")
    check("分类列表", (status, any(item["id"] == category_id for item in payload["items"])), (200, True))
    status, payload, _ = call("GET", "/api/v1/cash-categories/%s/deletion-impact" % category_id)
    check("删除影响", (status, payload.get("deletable")), (200, True))
    status, payload, _ = call("GET", "/api/v1/cash-categories/nope/deletion-impact")
    check("删除影响不存在", (status, error_code(payload)), (404, "category_not_found"))

    # 选项与账本分页
    status, payload, _ = call("GET", "/api/v1/cash-ledger/catalog", headers=scope)
    check("账本目录", status, 200)
    check("账户目录", [item["id"] for item in payload["accounts"]], [account_id])
    check("分类目录", [item["id"] for item in payload["categories"]["items"]], [category_id])
    status, payload, _ = call("GET", "/api/v1/ledger/snapshot")
    check("整份快照已删除", status, 501)
    for section in ("accounts", "cash_transactions"):
        path = "/api/v1/ledger/pages?section=" + section
        status, page, _ = call("GET", path + "&ledger_seq=3")
        check(section + " 按账本版本读取", (status, page["ledger_seq"], len(page["items"])), (200, 3, 1))
        status, error, _ = call("GET", path + "&ledger_seq=2")
        check(section + " 拒绝旧版本", (status, error_code(error)), (409, "ledger_version_mismatch"))

    # 投资与融资
    status, payload, _ = call("GET", "/api/v1/investment-events")
    check("投资事件列表", (status, payload.get("items")), (200, []))
    status, payload, _ = call("GET", "/api/v1/investment-portfolio")
    check("组合视图", (status, payload.get("items")), (200, []))
    status, payload, headers = call("GET", "/api/v1/investment-portfolio/stream")
    check("组合流", status, 200)
    check("组合流内容类型", headers.get("content-type", "").startswith("text/event-stream"), True)
    status, payload, _ = call("GET", "/api/v1/funding-relations/pending")
    check("待确认融资关系", (status, payload.get("items")), (200, []))

    # 收据
    receipt_id = record["receipt_id"]
    status, payload, _ = call("GET", "/api/v1/cash-mutations/receipts/%s" % receipt_id)
    check("收据按 id", (status, payload.get("receipt_id")), (200, receipt_id))
    root = "/api/v1/cash-mutations/receipts/" + receipt_id
    for page in ("rows", "relations"):
        status, payload, _ = call("GET", root + "/" + page + "?limit=1")
        check("收据分页 " + page, (status, "next_after" in payload, "projection_version" in payload), (200, True, True))
    for suffix in ("row?limit=0", "relation", "account", "file", "unknown", "row/1/extra", "rows/extra"):
        status, payload, _ = call("GET", root + "/" + suffix)
        check("无通配收据明细 " + suffix, (status, error_code(payload), "items" in payload), (501, "not_migrated", False))
    status, payload, _ = call("GET", "/api/v1/cash-mutations/receipts/by-key?key=legacy-b1-1")
    check("收据按 key（查询参数）", (status, payload.get("receipt_id")), (200, receipt_id))
    status, payload, _ = call("GET", "/api/v1/cash-mutations/receipts/by-key/legacy-b1-1")
    check("路径不再接受操作键", (status, error_code(payload)), (501, "not_migrated"))
    for query in ("", "key=", "key=missing&key=legacy-b1-1", "idempotency_key=legacy-b1-1",
                  "key=legacy-b1-1&other=1", "key=%20legacy-b1-1", "key=a%00b",
                  "key=a%09b", "key=" + "a" * 256):
        status, _, _ = call("GET", "/api/v1/cash-mutations/receipts/by-key?" + query)
        check("拒绝无效收据查询 " + query[:32], status, 400)
    status, payload, _ = call("GET", "/api/v1/cash-mutations/receipts/by-key?key=missing")
    check("收据按 key 不存在", (status, error_code(payload)), (404, "receipt_not_found"))

    headers = {"x-ft-workspace-id": WORKSPACE}
    status, payload, _ = call("GET", "/api/v1/cash-mutations/plans/missing-plan", headers=headers)
    check("无效计划", (status, error_code(payload)), (409, "plan_changed"))
    status, payload, _ = call("GET", "/api/v1/cash-mutations/edit-contexts/%d/plan" % transaction_id, headers=headers)
    check("流水编号不能代替编辑上下文", (status, error_code(payload)), (410, "plan_expired"))

    # 工作区与成员
    for path in ("workspace", "workspaces"):
        check("工作区重复读取已移除 " + path, call("GET", "/api/v1/auth/" + path)[0], 405)
    status, payload, _ = call("GET", "/api/v1/auth/members")
    check("当前工作区", (status, payload["workspace"]["id"]), (200, WORKSPACE))
    check("成员列表", (status, len(payload["members"])), (200, 1))
    status, payload, _ = json_call("POST", "/api/v1/auth/workspaces/%s/invitations" % WORKSPACE, {"role": "editor", "ttl_seconds": 600})
    check("建邀请", status, 200)
    token = payload["token"]
    status, payload, _ = call("GET", "/api/v1/auth/invitations/%s" % token)
    check("邀请预览", (status, payload.get("role")), (200, "editor"))
    status, payload, _ = call("GET", "/api/v1/auth/invitations/missing")
    check("邀请不存在", (status, error_code(payload)), (404, "invitation_not_found"))

    # OpenAPI
    status, payload, _ = call("GET", "/openapi.json")
    check("openapi 状态", status, 200)
    check("openapi 含账户路径", "/api/v1/accounts" in payload.get("paths", {}), True)
    check("openapi 方法", sorted(payload["paths"]["/api/v1/accounts"].keys()), ["get", "post"])
    check("工作区管理方法", sorted(payload["paths"]["/api/v1/auth/workspace"]), ["delete", "put"])
    check("工作区创建方法", sorted(payload["paths"]["/api/v1/auth/workspaces"]), ["post"])
    prefix = "/api/v1/cash-mutations/receipts/{receipt_id}/"
    check("收据明细只列分页路径", sorted(p.removeprefix(prefix) for p in payload["paths"] if p.startswith(prefix)), ["relations", "rows"])


def batch_two(account_id):
    # 账户：改名、删除（有流水时拒绝）
    spare_id = create_cash_account("备用", "spare")
    before = call("GET", "/api/v1/ledger/version")[1]
    for kind, amount, currency, expected in [
        ("consumption", "-5", "CNY", "cash_record_type_invalid"),
        ("transfer_out", "-5", "CNY", "cash_record_type_invalid"),
        ("investment_out", "-5", "USD", "cash_currency_invalid"),
        ("investment_out", "-5", "123", "cash_currency_invalid"),
        ("investment_out", "5", "CNY", "invalid_amount"),
        ("investment_in", "-5", "CNY", "invalid_amount"),
        ("investment_in", "0", "CNY", "invalid_amount"),
    ]:
        key = f"invalid-{kind}-{amount}-{currency}"
        data = {"account_id":spare_id, "amount":amount, "currency":currency,
                "occurred_at":"2023-07-01T08:00:00Z", "record_type":kind}
        status, payload, _ = json_call("POST", "/api/v1/cash-records", data, {"idempotency-key":key})
        check("拒绝直接写入 " + key, (status, error_code(payload)), (400, expected))
        check("无收据 " + key, call("GET", "/api/v1/cash-mutations/receipts/by-key?key="+key)[0], 404)
    check("拒绝写入不改变账本版本", call("GET", "/api/v1/ledger/version")[1], before)
    path = f"/api/v1/accounts/by-id/{spare_id}"
    status, payload, _ = account_command("rename", {"expected_revision":1,"patch":{"name":"备用-改"}}, "PATCH", path)
    check("账户改名", (status, payload.get("name")), (200, "备用-改"))
    status, payload, _ = account_command("active", {"expected_revision":2}, "DELETE", path)
    check("启用账户拒删", (status, error_code(payload)), (409, "account_active"))
    status, payload, _ = account_command("close", {"expected_revision":2,"patch":{"active":False}}, "PATCH", path)
    check("停用账户", (status, payload.get("active")), (200, False))
    version = call("GET", "/api/v1/ledger/version")[1]
    for method, route, data in [
        ("PATCH", f"/api/v1/accounts/{spare_id}", {"name":"错误改名"}),
        ("PATCH", path, {"name":"错误改名"}),
        ("DELETE", path, None),
        ("POST", "/api/v1/accounts", {"name":"绕过"}),
        ("POST", "/api/v1/accounts", {"account_type":"cash","name":"绕过2"}),
    ]:
        status, _, _ = json_call(method, route, data)
        check("拒绝无版本账户写入 " + method + route, status in (400, 404), True)
    for method, route, data in [("POST", "/api/v1/accounts", ["钱包", "cash", ["CNY"]]),
                                ("DELETE", path, [3])]:
        key = "positional-" + method
        status, payload, _ = account_command(key, data, method, route)
        check("账户拒绝位置数组 " + method, (status, error_code(payload)), (400, "account_payload_invalid"))
        check("拒绝后无收据 " + method, call("GET", "/api/v1/cash-mutations/receipts/by-key?key="+key)[0], 404)
    before = call("GET", path + "?view=cash")[1]
    duplicate_headers()
    ambiguous = [
        ("POST", "/api/v1/accounts", '{"name":"duplicate","type":"cash","currencies":[],"currencies":["CNY"]}'),
        ("PATCH", path, '{"expected_revision":1,"expected_revision":3,"patch":{"name":"last"}}'),
        ("PATCH", path, '{"expected_revision":3,"patch":{"name":null,"name":"last"}}'),
        ("PATCH", path, '{"expected_revision":3,"patch":{},"patch":{"active":true}}'),
        ("DELETE", path, '{"expected_revision":1,"expected_revision":3}'),
    ]
    for index, (method, route, body) in enumerate(ambiguous):
        key = f"duplicate-field-{index}"
        status, payload, _ = call(method, route, body.encode(), {
            "content-type":"application/json", "idempotency-key":key, "x-ft-workspace-id":WORKSPACE,
        })
        check("重复字段 " + key, (status, error_code(payload), payload.get("commit_state")),
              (400, "account_payload_invalid", "not_committed"))
        check("拒绝后无收据 " + key, call("GET", "/api/v1/cash-mutations/receipts/by-key?key="+key)[0], 404)
    check("拒绝后账户不变", call("GET", path + "?view=cash")[1] == before, True)
    check("拒绝后版本不变", call("GET", "/api/v1/ledger/version")[1], version)
    status, payload, _ = account_command("remove", {"expected_revision":3}, "DELETE", path)
    check("账户删除", (status, payload.get("deleted")), (200, True))
    status, payload, _ = account_command("in-use", {"expected_revision":1}, "DELETE", "/api/v1/accounts/by-id/1")
    check("在用账户拒删", (status, error_code(payload)), (409, "account_in_use"))

    # 分类：排序与删除
    status, payload, _ = json_call("POST", "/api/v1/cash-categories", {"name": "交通", "expected_revision": 1})
    check("准备分类", status, 200)
    category_id = payload["id"]
    status, payload, _ = json_call("POST", "/api/v1/cash-categories/%s/reorder" % category_id, {"sort_order": 7, "expected_revision": 2})
    check("分类排序", (status, payload.get("sort_order")), (200, 7))
    status, payload, _ = call("DELETE", "/api/v1/cash-categories/%s" % category_id)
    check("分类删除", (status, payload.get("deleted")), (200, category_id))

    # 正式流水写入保护
    status, record, _ = json_call(
        "POST",
        "/api/v1/cash-records/commands",
        {"account_name": "零钱", "amount": "-5.00", "currency": "CNY", "occurred_at": "2023-07-01T08:00:00Z", "record_type": "consumption"},
        {"idempotency-key": "legacy-b2-draft", "x-ft-workspace-id": WORKSPACE, "x-ft-account-ids": str(account_id)},
    )
    check("准备正式流水", status, 200)
    draft_id = int(record["retained_transaction_id"])
    headers = {"idempotency-key":"legacy-b2-patch","x-ft-workspace-id":WORKSPACE}
    status, payload, _ = json_call("PATCH", "/api/v1/cash-records/%d/draft" % draft_id,
        {"expected_revision":1,"patch":{"note":"草稿"}}, headers)
    check("正式流水不能直接改成草稿", (status,error_code(payload)), (409,"draft_required"))
    status, payload, _ = json_call("POST", "/api/v1/cash-records/commands",
        {"commands":[{"type":"patch","transaction_id":draft_id,"state":"draft"}]}, dict(headers, **{"idempotency-key":"legacy-array"}))
    check("拒绝临时命令数组", (status,error_code(payload)), (400,"invalid_record"))
    status, payload, _ = current_record(draft_id)
    check("正式流水保持不变", (status,payload.get("state")), (200,"posted"))
    target_id = create_cash_account("储蓄", "savings")
    repeated_cash_fields(account_id, target_id, draft_id)
    transfer = {"from_account_id": 1, "to_account_id": target_id, "amount": "100.00",
                "currency": "CNY", "occurred_at": "2023-07-02T08:00:00Z"}
    status, before, _ = call("GET", "/api/v1/ledger/version")
    check("读取写入前版本", status, 200)
    status, _, _ = call("DELETE", "/api/v1/cash-records/%d" % draft_id,
                        headers={"idempotency-key": "removed-delete"})
    check("单条删除已下线", status, 501)
    status, payload, _ = current_record(draft_id)
    check("原流水仍有效", (status, payload.get("state")), (200, "posted"))
    cases = [
        ("cashflow/transfer", transfer, 501),
        ("cashflow/transfer/commands", {"commands": [transfer]}, 400),
        ("cashflow/transfer/commands", ["零钱", "储蓄", "10", "CNY", "CNY", "2023-07-02",
                                       "08:00:00", None, "备注"], 400),
        ("cashflow/transfer/commands", transfer, 400),
        ("cash-mutations/plans", {"kind": "cash", "items": [{"action": "create"}]}, 400),
        ("cash-mutations/plans/invalid/commit", {}, 400),
        ("cash-mutations/resolve", {"idempotency_key": "legacy-b2-draft"}, 400),
        ("operations/sync", {"operations": [{"type": "investment_import", "events": []},
                                           dict(transfer, type="transfer")]}, 400),
    ]
    for index, (path, body, expected) in enumerate(cases):
        key = "removed-%d" % index
        headers = {"idempotency-key": key, "x-ft-workspace-id": WORKSPACE}
        if path == "cashflow/transfer/commands":
            headers["x-ft-account-ids"] = "1,%s" % target_id
        status, payload, _ = json_call("POST", "/api/v1/" + path, body, headers)
        check("拒绝旧写入 " + path, status, expected)
        if path == "operations/sync":
            check("先拒绝转账再处理投资", error_code(payload), "invalid_sync_operation")
        status, _, _ = call("GET", "/api/v1/cash-mutations/receipts/by-key?key=" + key)
        check("未生成收据 " + path, status, 404)
    status, after, _ = call("GET", "/api/v1/ledger/version")
    check("拒绝写入后账本版本不变", (status, after["ledger_seq"]), (200, before["ledger_seq"]))

    # 别名与投影
    status, payload, _ = json_call("POST", "/api/v1/relations/aliases", {"account_id": 1, "alias_type": "counterparty", "alias_value": "星巴克"})
    check("账户别名新建", (status, payload.get("created")), (200, True))
    status, payload, _ = json_call("POST", "/api/v1/relations/aliases", {"account_id": 1, "alias_type": "counterparty", "alias_value": "星巴克"})
    check("账户别名幂等", (status, payload.get("created")), (200, False))
    status, payload, _ = json_call("PUT", "/api/v1/cash-projections/%d/category" % transaction_id_global, {"category_id": None})
    check("拒绝无版本的数字流水分类请求", (status, error_code(payload)), (400, "payload_invalid"))
    status, payload, _ = json_call("PUT", "/api/v1/cash-projections/categories", {"assignments": [{"projection_id": transaction_id_global, "category_id": None}]})
    check("拒绝无版本的逐行分类请求", (status, error_code(payload)), (400, "payload_invalid"))

    # 成员与工作区
    status, session, _ = call("GET", "/api/v1/auth/session")
    own_id = session["user"]["id"]
    status, payload, _ = json_call("PUT", "/api/v1/auth/members/%s" % own_id, {"role": "admin"})
    check("成员角色", (status, payload.get("role")), (200, "admin"))
    status, payload, _ = call("DELETE", "/api/v1/auth/members/%s" % own_id)
    check("移除自己拒绝", (status, error_code(payload)), (409, "workspace_self_removal"))
    status, payload, _ = json_call("POST", "/api/v1/auth/invitations", {"role": "viewer", "ttl_seconds": 600})
    check("旧路径邀请", (status, payload.get("role")), (200, "viewer"))
    status, payload, _ = json_call("PUT", "/api/v1/auth/workspace", {"name": "Legacy-改"})
    check("工作区改名", (status, payload.get("name")), (200, "Legacy-改"))
    status, payload, _ = call("GET", "/api/v1/auth/members")
    check("工作区改名生效", (status, payload["workspace"]["name"]), (200, "Legacy-改"))
    status, payload, _ = json_call("DELETE", "/api/v1/auth/workspace", {"name":"Legacy"})
    check("旧名称不能删除", (status, error_code(payload)), (409, "workspace_name_mismatch"))
    status, payload, _ = json_call("DELETE", "/api/v1/auth/workspace", {"name":"Legacy-改"})
    check("工作区删除", (status, payload.get("deleted")), (200, WORKSPACE))
    status, payload, _ = call("GET", "/api/v1/auth/session")
    check("删除后不可见", (status, payload.get("active_workspace_id"), payload["workspaces"]), (200, None, []))
    status, payload, _ = call("GET", "/api/v1/auth/members")
    check("删除后不可读取成员", (status, error_code(payload)), (409, "workspace_not_selected"))


# ---- 批次 3：解析入口、投资导入、同步与融资扫描 ----

WECHAT_HEADER = [
    "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)",
    "支付方式", "当前状态", "交易单号", "商户单号", "备注",
]


def _column(index):
    name = ""
    index += 1
    while index:
        index, remainder = divmod(index - 1, 26)
        name = chr(65 + remainder) + name
    return name


def _row(number, cells):
    joined = "".join(
        '<c r="%s%d" t="inlineStr"><is><t>%s</t></is></c>' % (_column(index), number, text)
        for index, text in cells.items()
    )
    return '<row r="%d">%s</row>' % (number, joined)


def wechat_xlsx():
    """最小微信 xlsx（inlineStr，无 styles），表头与真实导出一致。"""
    sheet = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>'
        + _row(10, {0: "微信支付账单明细"})
        + _row(11, dict(enumerate(WECHAT_HEADER)))
        + _row(12, {
            0: "2023-06-12 08:00:00", 1: "商户消费", 2: "星巴克", 3: "咖啡",
            4: "支出", 5: "¥28.00", 6: "零钱", 7: "已支付", 8: "W1", 9: "M1",
        })
        + _row(13, {
            0: "2023-06-12 08:01:00", 1: "转账", 2: "跳过商户", 3: "午餐",
            4: "", 5: "¥7.40", 6: "零钱", 7: "转账成功", 8: "W2", 9: "M2",
        })
        + "</sheetData></worksheet>"
    )
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("[Content_Types].xml",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
            '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
            '<Default Extension="xml" ContentType="application/xml"/>'
            '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
            '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
            "</Types>")
        archive.writestr("_rels/.rels",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
            "</Relationships>")
        archive.writestr("xl/workbook.xml",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
            'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
            '<sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>')
        archive.writestr("xl/_rels/workbook.xml.rels",
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>'
            "</Relationships>")
        archive.writestr("xl/worksheets/sheet1.xml", sheet)
    return buffer.getvalue()


WECHAT_CSV = (
    "微信支付账单明细\n"
    "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n"
    "2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,28.00,零钱,已支付,W1,M1,\n"
    "2023-06-14 09:00:00,退款,星巴克,退款,收入,28.00,零钱,已退款,W2,M2,\n"
).encode()


def batch_three(account_id):
    # 批次与暂存
    status, payload, _ = json_call("POST", "/api/v1/cash-import/batches")
    check("建批次", (status, payload.get("status"), payload.get("row_count")), (200, "created", 0))
    batch_id = payload["batch_id"]
    status, payload, _ = call("POST", "/api/v1/cash-import/batches/%s/files?filename=w.csv" % batch_id, WECHAT_CSV)
    check("上传暂存", (status, payload.get("status"), payload.get("row_count"), payload.get("source_type")),
          (200, "uploaded", 2, "wechat"))
    status, payload, _ = call("GET", "/api/v1/cash-import/batches/%s" % batch_id)
    check("读回批次", (status, payload.get("row_count"), payload.get("source_type"), payload.get("staged_rows")),
          (200, 2, "wechat", 2))
    check("批次有有效期", payload.get("expires_at") is not None, True)
    status, payload, _ = json_call("POST", "/api/v1/cash-import/batches/%s/confirm" % batch_id, {},
                                   {"idempotency-key": "import\tkey"})
    check("导入确认拒绝含制表符的操作键", (status, error_code(payload)),
          (400, "mutation_idempotency_key_required"))

    path = "/api/v1/cash-import/accounts/currency-requirements"
    scope = {"x-ft-workspace-id": WORKSPACE}
    for url, data in [(path, {"batch_id": batch_id}), (path + "?batch_id=" + batch_id, {})]:
        status, payload, _ = json_call("POST", url, data, scope)
        check("补币种不提供批次读取", (status, error_code(payload)), (400, "account_payload_invalid"))

    # 通过正式上传和预览检查解析结果。
    sheet = wechat_xlsx()
    broken = b"%PDF-1.4 stub"
    version = call("GET", "/api/v1/ledger/version")[1]
    status, parsed, _ = call("POST", "/api/v1/cash-import/xls/parse?kind=xlsx", sheet)
    check("独立解析只返回有效行", (status, parsed.get("row_count"), len(parsed["rows"])), (200, 1, 1))
    check("跳过原因和原始行号", parsed["warnings"], ["direction_unrecognized:13"])
    check("异常行内容不对外返回", "跳过商户" in json.dumps(parsed, ensure_ascii=False), False)
    status, error, _ = call("POST", "/api/v1/cash-import/xls/parse?kind=docx", sheet)
    check("xls 类型拒绝", (status, error_code(error)), (400, "import_file_type_unsupported"))
    status, error, _ = call("POST", "/api/v1/cash-import/pdf/parse", broken)
    check("损坏的独立 PDF", (status, error_code(error)), (422, "import_pdf_unreadable"))
    check("独立解析不推进账本", call("GET", "/api/v1/ledger/version")[1], version)

    status, batch, _ = json_call("POST", "/api/v1/cash-import/batches")
    check("创建表格批次", status, 200)
    base = "/api/v1/cash-import/batches/" + batch["batch_id"]
    upload = base + "/files?filename=statement."
    status, payload, _ = call("POST", upload + "docx", sheet)
    check("不支持的扩展名", (status, error_code(payload)), (400, "import_file_type_unsupported"))
    status, payload, _ = call("POST", upload + "pdf", broken)
    check("损坏的 PDF", (status, error_code(payload)), (422, "import_pdf_unreadable"))
    status, payload, _ = call("POST", upload + "xlsx", sheet)
    check("xlsx 解析来源", (status, payload.get("source_type"), payload.get("row_count")), (200, "wechat", 2))
    status, preview, _ = json_call("POST", base + "/preview", {"account_id": account_id})
    check("xlsx 预览", (status, preview.get("total")), (200, 1))
    row = preview["items"][0]
    fields = ["occurred_at", "amount", "currency", "counterparty", "note"]
    check("独立文档和预览一致", [parsed["rows"][0][k] for k in fields], [row[k] for k in fields])
    check("预览使用原工作表行号", row["line"], 12)
    status, detail, _ = call("GET", "/api/v1/cash-import/batches/" + preview["batch_id"] + "/processing")
    check("处理明细使用原工作表行号", (status, [item["line"] for item in detail["items"]]), (200, [12, 13]))
    check("xlsx 列对位", row.get("counterparty"), "星巴克")
    check("xlsx 金额规范化", (row.get("amount"), row.get("currency")), ("-28", "CNY"))
    check("xlsx 发生时间", row.get("occurred_at"), "2023-06-12 08:00:00")

    # 投资导入与组合
    status, session, _ = call("GET", "/api/v1/auth/session")
    check("会话可用", status, 200)
    status, accounts, _ = call("GET", "/api/v1/accounts")
    broker = accounts["items"][0]["id"]
    event = {
        "account_id": broker, "record_type": "funding", "record_subtype": "external",
        "private_data": {"token": "internal-event-marker"},
        "occurred_at": "2023-06-12T08:00:00Z", "currency": "CNY", "from_amount": "-1000.00", "note": "入金",
    }
    status, payload, _ = json_call("POST", "/api/v1/investment-import", {"events": [event]},
                                   {"idempotency-key": "legacy-inv-import"})
    check("投资导入", (status, payload.get("result_summary", {}).get("inserted"), payload.get("replayed")), (200, 1, False))
    event_id = payload["result_summary"]["event_ids"][0]
    status, payload, _ = json_call("POST", "/api/v1/investment-import", {"events": [event]},
                                   {"idempotency-key": "legacy-inv-import"})
    check("投资导入重放", (status, payload.get("replayed")), (200, True))
    status, payload, _ = json_call("POST", "/api/v1/investment-import", {"events": [{"record_type": "funding"}]},
                                   {"idempotency-key": "legacy-inv-import"})
    check("投资导入同键异摘要", status, 409)
    status, payload, _ = json_call("POST", "/api/v1/investment-portfolio/refresh")
    check("组合刷新", (status, payload.get("count", 0) >= 1, payload.get("refreshed_at") is not None), (200, True, True))

    # 融资关系：现金 investment_out + 同额事件 → 扫描 → 决策 → 证据
    status, payload, _ = json_call("POST", "/api/v1/cash-records", {
        "account_id": broker, "amount": "-1000.00", "currency": "CNY",
        "occurred_at": "2023-06-12T08:00:00Z", "record_type": "investment_out",
    }, {"idempotency-key": "legacy-funding-cash"})
    check("投资现金记录", status, 200)
    status, payload, _ = json_call("POST", "/api/v1/funding-relations/scan", {},
                                   {"idempotency-key": "legacy-funding-scan"})
    check("融资扫描", (status, payload.get("result_summary", {}).get("created")), (200, 1))
    relations = payload["result_summary"]["relations"]
    relation_id = relations[0]["cash_transaction_component_id"]
    status, payload, _ = call("GET", "/api/v1/funding-relations/pending")
    check("待确认融资关系", (status, payload.get("count")), (200, 1))
    pending_id = payload["items"][0]["id"]
    path = "/api/v1/evidence/investment-events/ledger:%d" % event_id
    status, evidence, _ = call("GET", path)
    check("投资证据排除内部载荷", (status, "payload" in evidence["event"], "internal-event-marker" in str(evidence)),
          (200, False, False))
    check("投资证据不回退到导入请求", evidence.get("source_snapshot", "missing"), None)
    check("待确认关系不在投资证据中", evidence.get("relations"), [])
    global TOKEN
    original = TOKEN
    status, other, _ = json_call("POST", "/api/v1/auth/register",
                                 {"email": "other-%d@example.com" % os.getpid(), "password": "password-123456"})
    assert status == 200
    TOKEN = other["token"]
    try:
        status, scope, _ = json_call("POST", "/api/v1/auth/workspaces", {"name": "另一账本"})
        assert status == 200
        assert json_call("POST", "/api/v1/auth/workspaces/%s/select" % scope["id"])[0] == 200
        check("其他账本无法读取投资证据", call("GET", path)[0], 404)
    finally:
        TOKEN = original
    status, payload, _ = json_call("POST", "/api/v1/funding-relations/%d/" % pending_id, {"decision": "accept"})
    check("融资关系决策（尾斜杠）", (status, payload.get("status")), (200, "accepted"))
    status, payload, _ = call("GET", "/api/v1/evidence/investment-events/ledger:%d" % event_id)
    check("投资证据", (status, payload.get("event", {}).get("from_asset", {}).get("amount")), (200, "-1000.000000000000000000"))
    check("证据含关系", payload.get("relations", [{}])[0].get("status"), "accepted")

    # 运营同步：逐条应用 + 未知类型跳过 + 重放
    sync_body = {"operations": [
        {"type": "investment_import", "events": [{
            "account_id": broker, "record_type": "funding", "occurred_at": "2023-07-01T00:00:00Z",
            "currency": "CNY", "from_amount": "-500.00",
        }]},
        {"type": "unknown_op"},
    ]}
    status, payload, _ = json_call("POST", "/api/v1/operations/sync", sync_body,
                                   {"idempotency-key": "legacy-ops-sync"})
    summary = payload.get("result_summary", {})
    check("运营同步应用条数", (status, summary.get("applied")), (200, 2))
    check("运营同步未知类型跳过", summary.get("results", [{}])[1].get("skipped"), "unknown_op")
    check("运营同步推进版本", summary.get("ledger_seq", 0) > 0, True)
    status, payload, _ = json_call("POST", "/api/v1/operations/sync", sync_body,
                                   {"idempotency-key": "legacy-ops-sync"})
    check("运营同步重放", (status, payload.get("replayed")), (200, True))
    del relation_id


def currency_command():
    account = create_cash_account("补币种", "currency-target")
    command = {"account_id": str(account), "expected_revision": 1,
               "currencies": ["USD"], "idempotency_key": "currency-append"}
    path = "/api/v1/cash-import/accounts/currency-requirements"
    scope = {"x-ft-workspace-id": WORKSPACE}
    version = call("GET", "/api/v1/ledger/version")[1]
    positional = ["currency-append", str(account), 1, ["USD"]]
    for url, body in [(path + "?batch_id=missing", {"items": [command]}),
                      (path, {"batch_id": "missing", "items": [command]}),
                      (path, [[command]]), (path, {"items": [positional]})]:
        status, payload, _ = json_call("POST", url, body, scope)
        check("拒绝不符合合同的补币种请求", (status, error_code(payload)), (400, "account_payload_invalid"))
    status, payload, _ = call("GET", "/api/v1/accounts/by-id/%d" % account)
    check("拒绝后不推进账本", call("GET", "/api/v1/ledger/version")[1], version)
    check("拒绝后无补币种收据", call("GET", "/api/v1/cash-mutations/receipts/by-key?key=currency-append")[0], 404)
    check("拒绝后不修改账户", (status, payload["currencies"], payload["revision"]), (200, ["CNY"], 1))
    body = {"items": [command]}
    status, _, _ = json_call("POST", path + "?workspace_id=other", body, scope)
    check("补币种拒绝不同工作区", status, 403)
    scoped = path + "?workspace_id=" + WORKSPACE
    status, _, _ = json_call("POST", scoped + "&workspace_id=" + WORKSPACE, body, scope)
    check("补币种拒绝重复工作区", status, 400)
    status, _, _ = json_call("POST", scoped + "&batch_id=missing", body, scope)
    check("工作区参数不掩盖批次参数", status, 400)
    status, _, _ = json_call("POST", scoped, body)
    check("补币种仍需工作区请求头", status, 403)
    status, payload, _ = json_call("POST", scoped, body, scope)
    check("补币种允许相同工作区", status, 200)
    updated = payload["results"][0]
    check("补币种返回成功收据", (updated["status"], bool(updated["account"]["receipt_id"])), ("updated", True))
    check("原键重放返回同一收据", json_call("POST", path, body, scope)[1], payload)


def main():
    global transaction_id_global
    account_id = bootstrap()
    batch_one(account_id)
    batch_three(account_id)
    currency_command()
    batch_two(account_id)
    print("断言 %d 条，失败 %d 条" % (CHECKS, len(FAILURES)))
    for message in FAILURES:
        print("  ! " + message)
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
