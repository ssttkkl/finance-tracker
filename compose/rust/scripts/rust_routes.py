"""从 Rust 注册语句和生成的合同中读取 HTTP 入口。"""

import json
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[1]
RUST = ROOT / "crates/ft-server/src/main.rs"
ROUTE_LINE = re.compile(r'\.route\(\s*"([^"]+)"\s*,\s*(.+)$')
METHOD_CALL = re.compile(r'\b(get|post|put|patch|delete)\((\w+)\)')


def implemented():
    """一条 `.route(path, get(a).patch(b))` 里的每个方法都算一个入口。"""
    operations = {}
    for schema in ("identity.json", "cash-ledger.json", "investment.json"):
        with open(ROOT / "crates/ft-contracts" / schema, encoding="utf-8") as source:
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


def http_entries(routes):
    return [
        {"method": method, "path": path, "handler": handler}
        for (method, path), handler in sorted(routes.items(), key=lambda item: (item[0][1], item[0][0]))
    ]
