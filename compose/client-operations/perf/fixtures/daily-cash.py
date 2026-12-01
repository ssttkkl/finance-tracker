"""Generate three same-month synthetic inputs for the daily installed CLI."""

import argparse
import json
from pathlib import Path
import runpy
import subprocess
import sys


def main(output, backend_install, ambiguous):
    generators = runpy.run_path(str(Path(__file__).with_name("large-cash.py")))
    statement = generators["statement"]
    bank_row = generators["bank_row"]
    alipay_row = generators["alipay_row"]
    wechat_row = generators["wechat_row"]
    # The two platform/bank overlaps use the same mapped account, merchant,
    # date, and amount. Indices 0–4 in the bank writer are intentionally USD.
    bank_rows = [bank_row(index) for index in [5, 6, *range(1000, 1098)]]
    alipay_rows = [alipay_row(index) for index in range(450)]
    if ambiguous:
        a = alipay_row(7)
        # Preserve independent provider identities and equal matching evidence.
        a["交易订单号"] = "2026999999000000000000007"
        a["商家订单号"] = "synt-alipay-ambiguous-7"
        alipay_rows[-1] = a
        bank_rows[-1] = bank_row(7)
    documents = [
        statement("alipay", "alipay", "csv", "daily-alipay@example.test",
                  alipay_rows),
        statement("wechat", "wechat", "xlsx", "daily-wechat",
                  [wechat_row(index) for index in range(450, 900)]),
        statement("ccb", "ccb_debit", "xls", "900000000000001234", bank_rows),
    ]
    output.mkdir(parents=True, exist_ok=False)
    source_path = output / "source.json"
    source_path.write_text(json.dumps({
        "privacy": "fully synthetic",
        "period": {"start": "2026-02-01", "end": "2026-02-28"},
        "documents": documents,
    }, ensure_ascii=False), encoding="utf-8")
    subprocess.run([
        sys.executable, str(generators["ROOT"] / "scripts/generate_cash_import_fixtures.py"),
        "--source", str(source_path), "--output", str(output),
        "--backend-install", str(backend_install),
    ], check=True)
    generators["normalize_workbook_metadata"](output / "wechat.xlsx")
    manifest_path = output / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    for entry in manifest["files"]:
        entry["sha256"] = generators["sha256"](output / entry["file"])
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--backend-install", required=True, type=Path)
    parser.add_argument("--ambiguous", action="store_true")
    args = parser.parse_args()
    main(args.output.resolve(), args.backend_install.resolve(), args.ambiguous)
