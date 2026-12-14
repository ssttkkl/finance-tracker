#!/usr/bin/env python3
"""语料重放：按 `cases.json` 依次打请求，断言语义不变量。

语料只固定「语义」——字段集合、空值、游标、错误分类、幂等重放——不固定字节，
因为字节级等价已由 D10 降级为语义 oracle（见 design.md §5.1）。

用法：run.py <base_url> <cases.json> [corpus_dir]
"""

import json
import os
import sys
import urllib.error
import urllib.request

BASE = sys.argv[1].rstrip("/")
CASES = sys.argv[2]
CORPUS_DIR = sys.argv[3] if len(sys.argv) > 3 else os.path.dirname(os.path.abspath(CASES))

VARS = {}
FAILURES = []
CHECKS = 0


def substitute(value):
    if isinstance(value, str):
        for name, replacement in VARS.items():
            value = value.replace("${%s}" % name, str(replacement))
        return value
    if isinstance(value, list):
        return [substitute(item) for item in value]
    if isinstance(value, dict):
        return {key: substitute(item) for key, item in value.items()}
    return value


def dig(payload, path):
    current = payload
    for part in path.split("."):
        if isinstance(current, dict):
            if part not in current:
                return ("missing", None)
            current = current[part]
        elif isinstance(current, list):
            try:
                current = current[int(part)]
            except (ValueError, IndexError):
                return ("missing", None)
        else:
            return ("missing", None)
    return ("ok", current)


def request(case):
    method = case.get("method", "GET")
    path = substitute(case["path"])
    url = BASE + path
    headers = {"accept": "application/json"}
    auth = case.get("auth")
    if auth == "primary":
        headers["authorization"] = "Bearer " + VARS["primary_token"]
    elif auth == "secondary":
        headers["authorization"] = "Bearer " + VARS["secondary_token"]
    for name, value in case.get("headers", {}).items():
        headers[name] = substitute(value)

    body = None
    if "body_file" in case:
        with open(os.path.join(CORPUS_DIR, case["body_file"]), "rb") as handle:
            body = handle.read()
        headers.setdefault(
            "content-type",
            "application/json" if case["body_file"].endswith(".json") else "application/octet-stream",
        )
    elif "body_text" in case:
        body = json.dumps(json.loads(substitute(case["body_text"]))).encode()
        headers["content-type"] = "application/json"
    elif "body" in case:
        body = json.dumps(substitute(case["body"])).encode()
        headers["content-type"] = "application/json"

    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req) as response:
            status = response.status
            text = response.read().decode()
    except urllib.error.HTTPError as error:
        status = error.code
        text = error.read().decode()
    except urllib.error.URLError as error:
        return None, {"error": {"code": "transport_failed: %s" % error}}
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        payload = {"raw": text}
    return status, payload


def check(name, condition, detail):
    global CHECKS
    CHECKS += 1
    if not condition:
        FAILURES.append("%s: %s" % (name, detail))


def run_case(case):
    name = case["name"]
    status, payload = request(case)
    if status is None:
        check(name, False, "传输失败 %s" % payload)
        return
    expect = substitute(case.get("expect", {}))
    if "status" in expect:
        check(name, status == expect["status"], "状态 %s != %s" % (status, expect["status"]))
    if "error_code" in expect:
        kind, value = dig(payload, "error.code")
        check(name, value == expect["error_code"], "错误码 %s != %s" % (value, expect["error_code"]))
    for path in expect.get("present", []):
        kind, value = dig(payload, path)
        check(name, kind == "ok", "缺字段 %s" % path)
    for path in expect.get("absent", []):
        kind, value = dig(payload, path)
        check(name, kind == "missing", "不该出现字段 %s" % path)
    for path in expect.get("null", []):
        kind, value = dig(payload, path)
        check(name, kind == "ok" and value is None, "%s 应为 null，实际 %r" % (path, value))
    for path in expect.get("not_null", []):
        kind, value = dig(payload, path)
        check(name, kind == "ok" and value is not None, "%s 不应为 null" % path)
    for path, wanted in expect.get("equals", {}).items():
        kind, value = dig(payload, path)
        check(name, value == wanted, "%s = %r != %r" % (path, value, wanted))
    if "min_items" in expect:
        items_path = expect.get("items_path", "items")
        if items_path in ("", "$"):
            size = len(payload) if isinstance(payload, list) else -1
        else:
            kind, value = dig(payload, items_path)
            size = len(value) if isinstance(value, list) else -1
        check(name, size >= expect["min_items"], "条数 %s < %s" % (size, expect["min_items"]))
    if expect.get("next_cursor"):
        kind, value = dig(payload, "next")
        check(name, kind == "ok" and isinstance(value, str) and value, "缺少 next 游标")
    for var, path in case.get("capture", {}).items():
        kind, value = dig(payload, path)
        if kind != "ok":
            check(name, False, "capture 失败 %s" % path)
        else:
            VARS[var] = value
    failed = any(failure.startswith(name + ":") for failure in FAILURES)
    print(("FAIL %-46s %s" % (name, status)) if failed else ("PASS %-46s %s" % (name, status)))
    if failed and case.get("debug"):
        print("     " + json.dumps(payload, ensure_ascii=False)[:400])


def main():
    with open(CASES, encoding="utf-8") as handle:
        corpus = json.load(handle)
    for case in corpus["bootstrap"]:
        run_case(case)
    for case in corpus["cases"]:
        run_case(case)
    print("-" * 60)
    print("断言 %d 条，失败 %d 条" % (CHECKS, len(FAILURES)))
    for failure in FAILURES:
        print("  ! " + failure)
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
