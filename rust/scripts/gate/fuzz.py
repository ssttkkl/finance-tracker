#!/usr/bin/env python3
"""差分模糊执行：把随机 fixture 送进服务端，字段级比对独立 oracle 的期望值。

用法：fuzz.py <base_url> <cases.json> [fixture_dir]
退出码 1 表示存在字段级差异。
"""

import json
import os
import sys
import urllib.error
import urllib.request

BASE = sys.argv[1].rstrip("/")
CASES = sys.argv[2]
FIXTURES = sys.argv[3] if len(sys.argv) > 3 else os.path.dirname(os.path.abspath(CASES))

TOKEN = None


def call(method, path, body=None, headers=None):
    url = BASE + path
    request = urllib.request.Request(url, data=body, method=method)
    request.add_header("accept", "application/json")
    if TOKEN:
        request.add_header("authorization", "Bearer " + TOKEN)
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            payload = json.loads(raw) if raw else None
        except json.JSONDecodeError:
            payload = raw.decode("utf-8", "replace")
        return err.code, payload


def bootstrap():
    global TOKEN
    stamp = "fuzz-%d" % os.getpid()
    status, payload = call(
        "POST",
        "/api/v1/auth/register",
        json.dumps({"email": stamp + "@example.com", "password": "password-123456"}).encode(),
        {"content-type": "application/json"},
    )
    if status != 200:
        raise SystemExit("注册失败 %s %s" % (status, payload))
    TOKEN = payload["token"]
    status, workspace = call(
        "POST", "/api/v1/auth/workspaces", json.dumps({"name": "Fuzz"}).encode(), {"content-type": "application/json"}
    )
    if status != 200:
        raise SystemExit("建工作区失败 %s %s" % (status, workspace))
    workspace_id = workspace["id"]
    status, selected = call("POST", "/api/v1/auth/workspaces/%s/select" % workspace_id)
    if status != 200:
        raise SystemExit("选工作区失败 %s %s" % (status, selected))
    status, account = call(
        "POST", "/api/v1/accounts", json.dumps({"name":"fuzz-account","type":"cash","currencies":["CNY"]}).encode(),
        {"content-type":"application/json","x-ft-workspace-id":workspace_id,"idempotency-key":"fuzz-create"}
    )
    if status != 200:
        raise SystemExit("建账户失败 %s %s" % (status, account))
    return workspace_id


def compare(case, items):
    diffs = []
    expected = case["rows"]
    if len(items) != len(expected):
        diffs.append(("rows", "len", str(len(expected)), str(len(items))))
    for index, (want, got) in enumerate(zip(expected, items)):
        for field in ("occurred_at", "amount", "counterparty", "category", "identity"):
            have = got.get(field)
            if have != want[field]:
                diffs.append(("row %d" % index, field, repr(want[field]), repr(have)))
    return diffs


def main():
    workspace = bootstrap()
    document = json.load(open(CASES, encoding="utf-8"))
    cases = document["cases"]
    failures = []
    checks = 0
    for case in cases:
        status, payload = call("POST", "/api/v1/cash-import/batches")
        if status not in (200, 201):
            failures.append((case["name"], [("batch", "status", "200", str(status))]))
            continue
        batch_id = payload["batch_id"]
        with open(os.path.join(FIXTURES, case["file"]), "rb") as handle:
            body = handle.read()
        status, payload = call(
            "POST",
            "/api/v1/cash-import/batches/%s/files?filename=%s" % (batch_id, case["file"]),
            body,
            {"content-type": "application/octet-stream"},
        )
        if status != 200:
            failures.append((case["name"], [("upload", "status", "200", "%s %s" % (status, payload))]))
            continue
        checks += 1
        if payload.get("source_type") != case["source"]:
            failures.append((case["name"], [("upload", "source_type", case["source"], str(payload.get("source_type")))]))
            continue
        status, mapping = call("GET", "/api/v1/cash-import/batches/%s/mapping?workspace_id=%s" % (batch_id, workspace))
        if status != 200:
            failures.append((case["name"], [("mapping", "status", "200", str(status))]))
            continue
        diffs = compare(case, mapping.get("items") or [])
        checks += len(case["rows"]) * 5
        if diffs:
            failures.append((case["name"], diffs))

    print("fixture 数 %d，字段断言 %d 条" % (len(cases), checks))
    if failures:
        print("失败 %d 个 fixture" % len(failures))
        for name, diffs in failures:
            print("  %s" % name)
            for where, field, want, got in diffs[:12]:
                print("    %-8s %-13s 期望 %s 实际 %s" % (where, field, want, got))
        return 1
    print("失败 0 个 fixture：双实现对规范化结果与身份完全一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())
