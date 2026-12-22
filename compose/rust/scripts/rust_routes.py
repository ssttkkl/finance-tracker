"""从 Rust 注册语句和生成的合同中读取 HTTP 入口。"""

import json
import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[1]
RUST = ROOT / "crates/ft-server/src/main.rs"
HANDLER = r"\w+(?:::\w+)*"
CALL = rf"\w+\(\s*{HANDLER}\s*\)"
ROUTE = re.compile(rf'\.route\(\s*"([^"]+)"\s*,\s*({CALL}(?:\s*\.{CALL})*)')
METHOD_CALL = re.compile(rf"\b(get|post|put|patch|delete)\(\s*({HANDLER})\s*\)")


def implemented():
    """一条 `.route(path, get(a).patch(b))` 里的每个方法都算一个入口。"""
    operations = {}
    for schema in ("identity.json", "cash-ledger.json", "investment.json"):
        with open(ROOT / "crates/ft-contracts" / schema, encoding="utf-8") as source:
            operations.update(json.load(source)["operations"])
    found = {(op[0], op[1]): name for name, op in operations.items()}
    for path, handlers in ROUTE.findall(RUST.read_text(encoding="utf-8")):
        for method, handler in METHOD_CALL.findall(handlers):
            found[(method.upper(), path)] = handler
    return found


def http_entries(routes):
    return [
        {"method": method, "path": path, "handler": handler}
        for (method, path), handler in sorted(routes.items(), key=lambda item: (item[0][1], item[0][0]))
    ]
