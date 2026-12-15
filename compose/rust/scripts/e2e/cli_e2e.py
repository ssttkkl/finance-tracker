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


def main():
    os.makedirs(WORK, exist_ok=True)

    # 1. 认证与工作区
    register = cli_json("auth", "register", "--email", "e2e@example.invalid", "--password", "E2ePass-1234")
    record("auth.register", register.get("user", {}).get("email") == "e2e@example.invalid", str(register)[:120])
    session = cli_json("auth", "session")
    record("auth.session", session.get("user", {}).get("email") == "e2e@example.invalid", "")
    created = cli_json("workspace", "create", "--name", "e2e")
    workspace_id = created.get("active_workspace_id")
    record("workspace.create", bool(workspace_id), str(created)[:120])
    listed = cli_json("workspace", "list")
    record("workspace.list", any(w.get("id") == workspace_id for w in as_list(listed, "workspaces")), str(listed)[:160])
    used = cli_json("workspace", "use", workspace_id)
    record("workspace.use", used.get("active_workspace_id") == workspace_id, str(used)[:120])

    # 2. 账户
    accounts = {}
    for name in ("支付宝", "微信", "建行"):
        payload = cli_json("account", "create", "--name", name)
        accounts[name] = payload.get("account_id") or payload.get("id")
        record("account.create[%s]" % name, bool(accounts[name]), str(payload)[:120])
    account_list = cli_json("account", "list")
    names = {a.get("name") for a in as_list(account_list, "items")}
    record("account.list", {"支付宝", "微信", "建行"} <= names, str(sorted(names)))

    # 3. 手工现金命令 + 幂等
    first = cli_json("cash", "record", "--account-id", str(accounts["支付宝"]), "--amount", "-12.30",
                     "--currency", "CNY", "--occurred-at", "2026-05-20T03:00:00Z",
                     "--type", "consumption", "--idempotency-key", "e2e-cash-1")
    record("cash.record", bool(first.get("receipt_id")), str(first)[:120])
    replay = cli_json("cash", "record", "--account-id", str(accounts["支付宝"]), "--amount", "-12.30",
                      "--currency", "CNY", "--occurred-at", "2026-05-20T03:00:00Z",
                      "--type", "consumption", "--idempotency-key", "e2e-cash-1")
    record("cash.record.replay", replay.get("replayed") is True and replay.get("receipt_id") == first.get("receipt_id"),
           str(replay)[:120])
    conflict = cli("cash", "record", "--account-id", str(accounts["支付宝"]), "--amount", "-99.00",
                   "--currency", "CNY", "--occurred-at", "2026-05-20T03:00:00Z",
                   "--type", "consumption", "--idempotency-key", "e2e-cash-1", expect_ok=False)
    record("cash.record.idempotency_conflict",
           error_code(cli_json_of(conflict), conflict.stderr) == "mutation_idempotency_conflict",
           conflict.stderr[-160:])
    # 不显式给幂等键时 CLI 自动生成，命令应成功并拿到收据
    auto_key = cli("cash", "record", "--account-id", str(accounts["支付宝"]), "--amount", "-1.00",
                   "--currency", "CNY", "--occurred-at", "2026-05-20T04:00:00Z",
                   "--type", "consumption", expect_ok=False)
    auto_payload = cli_json_of(auto_key)
    record("cash.record.auto_idempotency_key",
           auto_key.returncode == 0 and bool(auto_payload.get("receipt_id")),
           (auto_key.stderr or str(auto_payload))[-160:])

    # 4. 导入：三种真实格式走整条链
    imported = {}
    for filename, source in (("alipay-01.csv", "支付宝"), ("wechat-01.xlsx", "微信"), ("ccb-debit-01.xls", "建行")):
        payload = cli_json("import", "run", os.path.join(FIXTURES, filename),
                           "--account-id", str(accounts[source]), "--idempotency-key", "e2e-" + filename)
        confirm = payload.get("confirm") or payload
        imported[filename] = confirm.get("inserted")
        record("import.run[%s]" % filename, "error" not in json.dumps(payload)[:40], str(payload)[:160])
    record("import.run[alipay-01.csv].rows", imported.get("alipay-01.csv") == 75, str(imported))
    record("import.run[wechat-01.xlsx].rows", imported.get("wechat-01.xlsx") == 102, str(imported))
    record("import.run[ccb-debit-01.xls].rows", imported.get("ccb-debit-01.xls") == 11, str(imported))

    # 5. 导入的分步命令面（同一文件重复导入应全部去重）
    staged = cli_json("import", "run", os.path.join(FIXTURES, "wechat-02.xlsx"),
                      "--account-id", str(accounts["微信"]), "--idempotency-key", "e2e-step")
    batch_id = staged.get("batch_id")
    record("import.run.idempotent_across_files", (staged.get("confirm") or {}).get("inserted") in (0, None),
           str((staged.get("confirm") or {})))
    status = cli_json("import", "status", batch_id)
    record("import.status", status.get("batch_id") == batch_id, str(status)[:120])
    mapping = cli_json("import", "mapping", batch_id)
    record("import.mapping", "pending" in mapping or "account_id" in mapping, str(mapping)[:120])
    review = cli_json("import", "review", batch_id)
    record("import.review", "items" in review, str(review)[:120])

    replay = cli_json("import", "confirm", batch_id, "--idempotency-key", "e2e-step")
    record("import.confirm.replay", replay.get("replayed") and
           replay.get("receipt_id") == staged["confirm"]["receipt_id"])
    baseline = cli_json("ledger", "version")["ledger_seq"]
    preview = cli_json("import", "preview", os.path.join(FIXTURES, "wechat-02.xlsx"),
                       "--account-id", str(accounts["微信"]))
    record("import.preview", set(preview) == {"batch_id", "account_id", "total", "items", "next"}
           and preview["account_id"] == accounts["微信"] and bool(preview["items"]))
    page = cli_json("import", "review", preview["batch_id"], "--limit", "1")
    record("import.preview.page", page["batch_id"] == preview["batch_id"] and len(page["items"]) == 1)
    for arg in ["--ledger-seq", "--account-id"]:
        invalid = cli("import", "confirm", preview["batch_id"], arg, "1", expect_ok=False)
        record("import.confirm.reject." + arg, invalid.returncode != 0 and arg in invalid.stderr)
    record("import.preview.read-only", cli_json("ledger", "version")["ledger_seq"] == baseline)
    for action in ("preview", "run"):
        missing = cli("import", action, os.path.join(FIXTURES, "wechat-02.xlsx"), expect_ok=False)
        record("import." + action + ".requires-account",
               missing.returncode != 0 and "--account-id" in missing.stderr, missing.stderr[:160])
    record("import.unmapped.no-write", cli_json("ledger", "version")["ledger_seq"] == baseline)
    second = cli_json("import", "preview", os.path.join(FIXTURES, "wechat-02.xlsx"),
                      "--account-id", str(accounts["微信"]))
    confirmed = cli_json("import", "confirm", preview["batch_id"])
    record("import.confirm.by-id", confirmed["ledger_seq"] == baseline + 1)

    stale = cli("import", "confirm", second["batch_id"], expect_ok=False)
    record("import.confirm.stale", stale.returncode != 0 and
           "账本已发生变化，请重新预览后再导入" in stale.stderr and
           "ft import preview FILE --account-id ID" in stale.stderr, stale.stderr[:160])

    # 6. 账本读路径：版本 + 全部分区
    version = cli_json("ledger", "version")
    record("ledger.version", "ledger_seq" in version, str(version)[:120])
    sections = ["cash_transactions", "cash_entries", "cash_transaction_components", "cash_entry_members",
                "transaction_relations", "cash_relation_candidates", "cash_categories", "cash_source_bindings"]
    for section in sections:
        rows = dump(section, limit=5)
        record("ledger.pages[%s]" % section, rows is not None, "分区不可读")
    unknown = cli("ledger", "pages", "--section", "not_a_section", expect_ok=False)
    record("ledger.pages.unknown_section",
           error_code(cli_json_of(unknown), unknown.stderr) == "ledger_section_unknown", unknown.stderr[-160:])

    # 7. 投资 / 同步 / 助手
    events = {"events": [{"account_id": accounts["支付宝"], "record_type": "trade",
                          "occurred_at": "2026-05-21T02:00:00Z", "currency": "CNY",
                          "from_amount": "1", "to_amount": "10", "note": "e2e"}]}
    events_path = os.path.join(WORK, "invest.json")
    json.dump(events, open(events_path, "w"), ensure_ascii=False)
    investment = cli_json("investment", "import", events_path)
    record("investment.import", "error" not in json.dumps(investment)[:40], str(investment)[:160])
    events_list = cli_json("investment", "events")
    record("investment.events", len(as_list(events_list, "items")) >= 1, str(events_list)[:160])
    record("investment.portfolio", "error" not in json.dumps(cli_json("investment", "portfolio"))[:40], "")
    record("investment.refresh", "refreshed_at" in cli_json("investment", "refresh"), "")
    sync_path = os.path.join(WORK, "sync.json")
    json.dump({"operations": [{"kind": "account_refresh", "account_id": accounts["微信"]}]}, open(sync_path, "w"))
    record("sync.run", "error" not in json.dumps(cli_json("sync", "run", sync_path))[:40], "")
    # 未配置 FT_ASSISTANT_BASE_URL 时两个入口都返回 503 assistant_unavailable（与旧实现一致）
    policy = cli("assistant", "policy", expect_ok=False)
    record("assistant.policy.unconfigured",
           error_code(cli_json_of(policy), policy.stderr) == "assistant_unavailable", policy.stderr[-160:])
    unavailable = cli("assistant", "infer", expect_ok=False)
    record("assistant.infer.unconfigured",
           error_code(cli_json_of(unavailable), unavailable.stderr) == "assistant_unavailable",
           unavailable.stderr[-160:])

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
