#!/usr/bin/env python3
"""弃用门禁：旧写集入口在窗口内可用、拒绝新增能力、用量可读、删除已登记。

用法：deprecated.py <base_url> <repo_root>
"""

import json
import os
import sys
import urllib.error
import urllib.request

BASE = sys.argv[1].rstrip("/")
ROOT = sys.argv[2]
FAILURES = []
CHECKS = 0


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


def check(name, actual, expected):
    global CHECKS
    CHECKS += 1
    if actual != expected:
        FAILURES.append("%s：期望 %r 实际 %r" % (name, expected, actual))


def post(path, payload, token, key):
    return call(
        "POST",
        path,
        json.dumps(payload).encode(),
        {"authorization": "Bearer " + token, "idempotency-key": key, "content-type": "application/json"},
    )


def main():
    email = "deprecated-%d@example.com" % os.getpid()
    status, payload = call(
        "POST",
        "/api/v1/auth/register",
        json.dumps({"email": email, "password": "password-123456"}).encode(),
        {"content-type": "application/json"},
    )
    assert status == 200, payload
    token = payload["token"]
    auth = {"authorization": "Bearer " + token}
    status, workspace = call("POST", "/api/v1/auth/workspaces", json.dumps({"name": "Dep"}).encode(),
                             dict(auth, **{"content-type": "application/json"}))
    assert status == 200, workspace
    call("POST", "/api/v1/auth/workspaces/%s/select" % workspace["id"], None, auth)
    status, account = call("POST", "/api/v1/accounts", json.dumps({"name": "零钱"}).encode(),
                           dict(auth, **{"content-type": "application/json"}))
    assert status == 200, account
    account_id = account["id"]
    status, version = call("GET", "/api/v1/ledger/version", None, auth)
    base_seq = str(version["ledger_seq"])
    rules = str(version.get("rules_version", 1))

    changes = {
        "transactions": [
            {
                "target": {"new": {"ref": "t1"}},
                "values": {
                    "account_id": str(account_id),
                    "state": "posted",
                    "record_origin": "import",
                    "cash_granularity": "atomic",
                    "source_type": "wechat",
                    "record_id": "deprecated-ws-1",
                    "occurred_at": "2023-06-20T08:00:00Z",
                    "amount": "-9.90",
                    "currency": "CNY",
                    "counterparty": "旧入口",
                    "note": "",
                    "record_type": "consumption",
                    "record_subtype": "not_applicable",
                },
                "components": [],
            }
        ]
    }
    body = {"base_ledger_seq": base_seq, "rules_version": rules, "changes": changes}

    # (a) 窗口内可完成一次真实写集提交并返回收据
    status, first = post("/api/v1/cash-import/write-set", body, token, "dep-1")
    check("(a) 提交状态", status, 200)
    check("(a) 结论", first.get("status") if isinstance(first, dict) else None, "succeeded")
    check("(a) 写入条数", first.get("inserted") if isinstance(first, dict) else None, 1)
    receipt_id = first.get("receipt_id") if isinstance(first, dict) else None
    check("(a) 有收据 id", bool(receipt_id), True)
    status, replay = post("/api/v1/cash-import/write-set", body, token, "dep-1")
    check("(a) 同键重放", replay.get("replayed") if isinstance(replay, dict) else None, True)
    check("(a) 重放收据一致", replay.get("receipt_id") if isinstance(replay, dict) else None, receipt_id)
    status, receipt = call("GET", "/api/v1/cash-mutations/receipts/%s" % receipt_id, None, auth)
    check("(a) 收据可读", status, 200)
    check("(a) 收据含摘要", len(str(receipt.get("request_digest", ""))) if isinstance(receipt, dict) else 0, 64)
    check("(a) 收据含结论", bool(receipt.get("result_summary")) if isinstance(receipt, dict) else False, True)
    status, listed = call("GET", "/api/v1/cash-records?limit=10", None, auth)
    transaction_id = listed["items"][0]["id"] if status == 200 and listed.get("items") else 1

    # (b) 拒绝新增能力：顶层字段、changes 集合、集合外非空
    status, unknown = post(
        "/api/v1/cash-import/write-set",
        {"base_ledger_seq": base_seq, "rules_version": rules, "changes": {"transactions": []}, "preview_token": "x"},
        token,
        "dep-unknown-top",
    )
    check("(b) 顶层新增字段", (status, unknown.get("error", {}).get("code")), (422, "write_set_field_unsupported"))
    status, unknown = post(
        "/api/v1/cash-import/write-set",
        {"base_ledger_seq": base_seq, "rules_version": rules, "changes": {"transactions": [], "annotations": []}},
        token,
        "dep-unknown-collection",
    )
    check("(b) changes 新增集合", (status, unknown.get("error", {}).get("code")), (422, "write_set_field_unsupported"))
    status, scope = post(
        "/api/v1/cash-import/write-set",
        {
            "base_ledger_seq": base_seq,
            "rules_version": rules,
            "changes": {"transactions": [], "issues": [{"code": "conflict"}]},
        },
        token,
        "dep-scope",
    )
    check("(b) 集合外非空", (status, scope.get("error", {}).get("code")), (422, "write_set_scope_unsupported"))


    # (e) 关系、账户映射、空页与软删：写集剩余集合可用
    status, version = call("GET", "/api/v1/ledger/version", None, auth)
    seq = str(version["ledger_seq"])
    pair = {
        "base_ledger_seq": seq,
        "rules_version": rules,
        "changes": {
            "transactions": [
                {
                    "target": {"new": {"ref": "o1"}},
                    "values": {
                        "account_id": str(account_id), "state": "posted", "record_origin": "import",
                        "cash_granularity": "atomic", "source_type": "wechat", "record_id": "dep-o1",
                        "occurred_at": "2023-06-21T08:00:00Z", "amount": "-100.00", "currency": "CNY",
                        "counterparty": "转账对象", "note": "", "record_type": "transfer_out",
                        "record_subtype": "ordinary_transfer",
                    },
                    "components": [{
                        "reference": {"new": {"ref": "c1"}}, "account_id": str(account_id),
                        "amount": "-100.00", "currency": "CNY", "ordinal": "0", "label": "",
                        "source_key": "", "metadata_json": {},
                    }],
                },
                {
                    "target": {"new": {"ref": "i1"}},
                    "values": {
                        "account_id": str(account_id), "state": "posted", "record_origin": "import",
                        "cash_granularity": "atomic", "source_type": "wechat", "record_id": "dep-i1",
                        "occurred_at": "2023-06-21T09:00:00Z", "amount": "100.00", "currency": "CNY",
                        "counterparty": "转账对象", "note": "", "record_type": "transfer_in",
                        "record_subtype": "ordinary_transfer",
                    },
                    "components": [{
                        "reference": {"new": {"ref": "c2"}}, "account_id": str(account_id),
                        "amount": "100.00", "currency": "CNY", "ordinal": "0", "label": "",
                        "source_key": "", "metadata_json": {},
                    }],
                },
            ],
            "relations": [{
                "target": {"new": {"ref": "r1"}},
                "kind": "transfer_pair",
                "primary_transaction": {"new": {"ref": "o1"}},
                "secondary_transaction": {"new": {"ref": "i1"}},
                "primary_component": {"new": {"ref": "c1"}},
                "secondary_component": {"new": {"ref": "c2"}},
                "anchor_transaction": {"new": {"ref": "o1"}},
                "anchor_component": {"new": {"ref": "c1"}},
                "primary_role": "outgoing",
                "secondary_role": "incoming",
                "state": "confirmed",
                "active": True,
                "decision_source": "manual",
                "evidence": {"pair": "dep"},
                "applied_amount": "100.00",
                "rule_id": "manual_pair",
                "decision_reason": "",
                "candidates": [],
            }],
            "relation_groups": [{
                "relations": [{"new": {"ref": "r1"}}],
                "common_fields": {"decision_reason": "手工配对"},
            }],
            "statement_account_mappings": [{
                "target": {"new": {"ref": "m1"}}, "source_type": "wechat", "identity_kind": "card_tail",
                "source_account_key": "1234", "account_id": str(account_id),
            }],
            "source_empty_pages": [{
                "workspace_id": workspace["id"], "source_type": "wechat", "parser_version": "v1",
                "document_key": "dep-doc", "page_number": 2, "coverage": {"rows": 0},
            }],
            "deleted_transactions": [{"target": {"existing": {"id": str(transaction_id)}}, "reason": "重复"}],
        },
    }
    status, result = post("/api/v1/cash-import/write-set", pair, token, "dep-relations")
    check("(e) 关系写集状态", status, 200)
    check("(e) 关系写入", result.get("relations") if isinstance(result, dict) else None, 1)
    check("(e) 映射写入", result.get("mappings") if isinstance(result, dict) else None, 1)
    check("(e) 空页写入", result.get("empty_pages") if isinstance(result, dict) else None, 1)
    check("(e) 软删写入", result.get("deleted") if isinstance(result, dict) else None, 1)
    status, pages = call("GET", "/api/v1/ledger/pages?section=transaction_relations&limit=10", None, auth)
    kinds = [item.get("kind") for item in pages.get("items", [])] if isinstance(pages, dict) else []
    check("(e) 关系可读", "transfer_pair" in kinds, True)
    status, replay = post("/api/v1/cash-import/write-set", pair, token, "dep-relations")
    check("(e) 同键重放", replay.get("replayed") if isinstance(replay, dict) else None, True)

    # (e2) 修订号不符与引用不可达
    status, fresh = call(
        "POST",
        "/api/v1/cash-records",
        json.dumps({
            "account_id": account_id, "amount": "-1.00", "currency": "CNY",
            "occurred_at": "2023-06-22T08:00:00Z", "record_type": "consumption",
        }).encode(),
        dict(auth, **{"idempotency-key": "dep-fresh", "content-type": "application/json"}),
    )
    check("(e2) 新记录可用", status, 200)
    fresh_id = fresh.get("transaction_id") if isinstance(fresh, dict) else None
    stale = {
        "base_ledger_seq": str(result.get("ledger_seq", 0)) if isinstance(result, dict) else "0",
        "rules_version": rules,
        "changes": {
            "transactions": [],
            "deleted_transactions": [{
                "target": {"existing": {"id": str(fresh_id)}, "expected_revision": "9"},
                "reason": "陈旧修订",
            }],
        },
    }
    status, version = call("GET", "/api/v1/ledger/version", None, auth)
    stale["base_ledger_seq"] = str(version["ledger_seq"])
    status, mismatch = post("/api/v1/cash-import/write-set", stale, token, "dep-stale")
    check("(e2) 修订号不符", (status, mismatch.get("error", {}).get("code") if isinstance(mismatch, dict) else None),
          (409, "write_set_revision_mismatch"))
    missing = {
        "base_ledger_seq": str(version["ledger_seq"]),
        "rules_version": rules,
        "changes": {"relations": [{
            "target": {"new": {"ref": "r9"}}, "kind": "transfer_pair",
            "primary_transaction": {"existing": {"id": "999999"}},
            "anchor_transaction": {"existing": {"id": "999999"}},
            "state": "draft", "active": True, "decision_source": "rule",
        }]},
    }
    status, missing_result = post("/api/v1/cash-import/write-set", missing, token, "dep-missing")
    check("(e2) 引用不可达", (status, missing_result.get("error", {}).get("code") if isinstance(missing_result, dict) else None),
          (410, "write_set_reference_missing"))

    # (c) 用量计数可读
    status, usage = call("GET", "/api/v1/diagnostics/deprecated-usage", None, auth)
    check("(c) 诊断端点", status, 200)
    items = usage.get("items", []) if isinstance(usage, dict) else []
    total = sum(item.get("count", 0) for item in items)
    check("(c) 计数覆盖全部调用", total >= 5, True)
    check("(c) 计数按窗口分组", all("window" in item and "caller" in item for item in items), True)

    # (d) 删除动作已登记
    tasks = open(os.path.join(ROOT, "openspec/changes/rust-server-migration/tasks.md"), encoding="utf-8").read()
    check("(d) 删除动作已登记", "删除旧写集入口" in tasks, True)

    print("断言 %d 条，失败 %d 条" % (CHECKS, len(FAILURES)))
    for message in FAILURES:
        print("  ! " + message)
    if items:
        print("用量：%s" % json.dumps(items, ensure_ascii=False))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
