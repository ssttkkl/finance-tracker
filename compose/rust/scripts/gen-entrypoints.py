#!/usr/bin/env python3
"""从源码生成 Rust 入口清单，替代 Kotlin ABI 清单（D13）。

用法：gen-entrypoints.py [--check]
  （无参数）写入 `compose/client-operations/perf/budgets.json` 的 `entrypoints`，
            旧 Kotlin ABI 清单移到 `entrypointsKotlin` 留痕
  `--check` 只比对，不一致则退出码 1
"""

import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, ".."))
BUDGETS = os.path.abspath(os.path.join(ROOT, "..", "client-operations", "perf", "budgets.json"))
SERVER = os.path.join(ROOT, "crates", "ft-server", "src", "main.rs")
CLI = os.path.join(ROOT, "crates", "ft-cli", "src", "main.rs")

ROUTE = re.compile(r'\.route\(\s*"([^"]+)"\s*,\s*(get|post|put|patch|delete)\((\w+)\)')
ENUM = re.compile(r"enum (\w+)\s*\{(.*?)\n\}", re.S)
VARIANT = re.compile(r"^\s{4}([A-Z]\w*)", re.M)


def http_entries():
    text = open(SERVER, encoding="utf-8").read()
    operations = {}
    for schema in ("identity.json", "cash-ledger.json", "investment.json"):
        with open(os.path.join(ROOT, "crates/ft-contracts", schema), encoding="utf-8") as source:
            operations.update(json.load(source)["operations"])
    seen = {(op[0], op[1]): name for name, op in operations.items()}
    for path, method, handler in ROUTE.findall(text):
        seen[(method.upper(), path)] = handler
    return [
        {"kind": "http", "method": method, "path": path, "handler": handler}
        for (method, path), handler in sorted(seen.items(), key=lambda item: (item[0][1], item[0][0]))
    ]


def cli_name(variant):
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "-", variant).lower()


def cli_entries():
    text = open(CLI, encoding="utf-8").read()
    groups = {}
    modules = re.findall(r"^mod (\w+);", text, re.M)
    sources = [text]
    for module in modules:
        with open(os.path.join(os.path.dirname(CLI), module + ".rs"), encoding="utf-8") as source:
            sources.append(source.read())
    for name, body in ENUM.findall("\n".join(sources)):
        groups[name] = [cli_name(variant) for variant in VARIANT.findall(body)]
    root = groups.get("Command", [])
    # 一级命令名到子命令 enum 的映射：Cli 里是 `Auth(AuthCommand)` 这种
    pairs = re.findall(r"^\s{4}(\w+)\((\w+Command)\)", text, re.M)
    mapping = {cli_name(variant): enum for variant, enum in pairs}
    entries = []
    for name in root:
        # 带工作区选项的命令组可把子命令放在同名模块的 XxxCommand 中。
        enum = mapping.get(name, name.capitalize() + "Command")
        if enum not in groups:
            entries.append({"kind": "cli", "command": "ft " + name})
            continue
        for sub in groups.get(enum, []):
            nested = groups.get(mapping.get(sub, "")) if name == "workspace" else None
            if nested:
                for action in nested:
                    entries.append({"kind": "cli", "command": f"ft {name} {sub} {action}"})
            else:
                entries.append({"kind": "cli", "command": f"ft {name} {sub}"})
    return sorted(entries, key=lambda item: item["command"])


def main():
    check = "--check" in sys.argv
    generated = http_entries() + cli_entries()
    budgets = json.load(open(BUDGETS, encoding="utf-8"))

    if check:
        current = budgets.get("entrypoints", [])
        key = lambda item: json.dumps(item, sort_keys=True, ensure_ascii=False)
        known = {key(item) for item in current}
        wanted = {key(item) for item in generated}
        missing = sorted(wanted - known)
        stale = sorted(known - wanted)
        print("清单 %d 条，源码 %d 条；缺登记 %d，多余 %d" % (len(current), len(generated), len(missing), len(stale)))
        for item in missing[:20]:
            print("  未登记 " + item)
        for item in stale[:20]:
            print("  已消失 " + item)
        return 1 if missing or stale else 0

    if "entrypointsKotlin" not in budgets:
        budgets["entrypointsKotlin"] = {
            "note": "Kotlin/JS 客户端 ABI 清单，随 Kotlin 模块删除而退役；保留作迁移留痕。",
            "entrypoints": budgets.get("entrypoints", []),
        }
    budgets["entrypoints"] = generated
    with open(BUDGETS, "w", encoding="utf-8") as handle:
        json.dump(budgets, handle, ensure_ascii=False, indent=1)
        handle.write("\n")
    http = sum(1 for item in generated if item["kind"] == "http")
    print("写入 %d 条入口（HTTP %d / CLI %d）→ %s" % (len(generated), http, len(generated) - http, BUDGETS))
    return 0


if __name__ == "__main__":
    sys.exit(main())
