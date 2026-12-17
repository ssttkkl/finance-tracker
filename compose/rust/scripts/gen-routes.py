#!/usr/bin/env python3
"""生成路由清单：旧后端的冻结声明 + Rust 服务端的实际路由，产出未移植入口表。

旧 Kotlin 后端已删除，声明基线冻结在 `scripts/declared-routes.json`（删除前的 HEAD 快照）。

用法：
  gen-routes.py           写入 `crates/ft-server/src/route_inventory.rs` 与 `budgets.json` 的 `routes`
  gen-routes.py --check   只比对生成结果与磁盘文件，不一致退出 1
"""

import json
import os
import pathlib
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, ".."))
REPO = os.path.abspath(os.path.join(ROOT, "..", ".."))
DECLARED = pathlib.Path(ROOT, "scripts", "declared-routes.json")
RUST = pathlib.Path(ROOT, "crates", "ft-server", "src", "main.rs")
TARGET = pathlib.Path(ROOT, "crates", "ft-server", "src", "route_inventory.rs")
BUDGETS = pathlib.Path(REPO, "compose", "client-operations", "perf", "budgets.json")

ROUTE_LINE = re.compile(r'\.route\(\s*"([^"]+)"\s*,\s*(.+)$')
METHOD_CALL = re.compile(r'\b(get|post|put|patch|delete)\((\w+)\)')


def declared():
    document = json.loads(DECLARED.read_text(encoding="utf-8"))
    return {(row["method"].upper(), row["path"]): row.get("source", "") for row in document["entries"]}


def implemented():
    """一条 `.route(path, get(a).patch(b))` 里的每个方法都算一个入口。"""
    operations = {}
    for schema in ("identity.json", "cash-ledger.json", "investment.json"):
        with open(os.path.join(ROOT, "crates/ft-contracts", schema), encoding="utf-8") as source:
            operations.update(json.load(source)["operations"])
    found = {(op[0], op[1]): name for name, op in operations.items()}
    for line in RUST.read_text(encoding="utf-8").splitlines():
        match = ROUTE_LINE.search(line)
        if not match:
            continue
        path, handlers = match.group(1), match.group(2)
        for method, handler in METHOD_CALL.findall(handlers):
            found[(method.upper(), path)] = handler
    return found


def shape(path: str) -> str:
    """路径骨架：把 `{x}`、`{*x}`、`$path` 这类变量段统一成 `{}`，只为比对用。"""
    parts = []
    for segment in path.split("/"):
        if segment.startswith("{") or segment.startswith("$"):
            parts.append("{}")
        else:
            parts.append(segment)
    return "/".join(parts)


def render(implemented_rows, missing_rows, total):
    lines = [
        "//! 路由清单：由 `compose/rust/scripts/gen-routes.py` 生成，勿手改。",
        "//!",
        "//! `IMPLEMENTED` 与 `main.rs` 里的 `.route()` 一一对应；`NOT_MIGRATED` 是旧 Kotlin 后端声明过、",
        "//! 本实现尚未移植的入口，统一由兜底 handler 返回 501 `not_migrated`，不做静默 404。",
        "",
        "/// 旧后端声明的入口总数（含 `/openapi.json`）。",
        "pub const DECLARED_TOTAL: usize = %d;" % total,
        "",
        "pub const IMPLEMENTED: &[(&str, &str)] = &[",
    ]
    lines += ['    ("%s", "%s"),' % (method, path) for method, path in implemented_rows]
    lines += ["];", "", "pub const NOT_MIGRATED: &[(&str, &str)] = &["]
    lines += ['    ("%s", "%s"),' % (method, path) for method, path in missing_rows]
    lines += ["];", ""]
    return "\n".join(lines)


def main():
    check = "--check" in sys.argv
    declared_rows = declared()
    implemented_rows = implemented()
    implemented_shapes = {(method, shape(path)) for method, path in implemented_rows}
    declared_shapes = {(method, shape(path)) for method, path in declared_rows}
    missing = sorted((method, path) for (method, path) in declared_rows if (method, shape(path)) not in implemented_shapes)
    extra = sorted((method, path) for (method, path) in implemented_rows if (method, shape(path)) not in declared_shapes)
    text = render(sorted(implemented_rows), missing, len(declared_rows))

    if check:
        current = TARGET.read_text(encoding="utf-8") if TARGET.exists() else ""
        print(
            "旧入口 %d，已实现 %d，未移植 %d，新增未声明 %d"
            % (len(declared_rows), len(implemented_rows), len(missing), len(extra))
        )
        if current != text:
            print("  ! route_inventory.rs 与源码不一致，重跑 gen-routes.py")
            return 1
        for method, path in extra[:10]:
            print("  新增未在旧实现声明 %s %s" % (method, path))
        return 0

    TARGET.write_text(text, encoding="utf-8")
    budgets = json.loads(BUDGETS.read_text(encoding="utf-8"))
    budgets["routes"] = {
        "note": "Rust 服务端路由清单：implemented 来自 main.rs 和生成合同，not_migrated 来自旧 Kotlin 后端声明。",
        "declaredTotal": len(declared_rows),
        "implemented": [
            {"method": method, "path": path, "handler": handler}
            for (method, path), handler in sorted(implemented_rows.items(), key=lambda item: (item[0][1], item[0][0]))
        ],
        "notMigrated": [{"method": method, "path": path} for method, path in missing],
        "extra": [{"method": method, "path": path} for method, path in extra],
    }
    BUDGETS.write_text(json.dumps(budgets, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(
        "写入 %s：已实现 %d，未移植 %d（旧入口共 %d）"
        % (TARGET.name, len(implemented_rows), len(missing), len(declared_rows))
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
