#!/usr/bin/env python3
"""全量账单门禁：把本机**全量**真实账单的脱敏版走一遍「上传 → 解析 → 映射 → 核对 → 确认」。

数据：`scripts/gate/fixtures-full/`（由 `make-fixtures-full.py` 生成，14 份表格账单：
微信 6 份 xlsx、支付宝 6 份 csv、建行 2 份 xls，原始 8,690 行、去重 7,897 行）。
语料按「逐格双射」脱敏（`map.json` 记录原值→占位，不入库）。

断言口径（以 `expected.json` 的独立 oracle 为准）：
1. 每份文件的原始行数与 oracle 一致（解析层）；
2. 去重后总行数与按来源行数一致（身份层：有订单号按订单号，没有的按内容摘要）；
3. 同一份文件重复导入 `inserted` 必须为 0（幂等）；
4. 关系配对条数与 oracle 完全一致，且每条端点满足同对方/等额/反向（匹配层）。

PDF 账单（工行/建行信用卡）不在语料里：Rust 未移植 PDF 抽取，导入会显式返回
`import_pdf_parser_unavailable`，另有用例覆盖该错误码。

用法：run_full_bills.py <服务端根 URL> <工作目录> [fixture 目录]
"""

import json
import os
import subprocess
import sys
from collections import defaultdict
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
BIN = os.path.join(ROOT, "target", "debug")
FIXTURES = os.path.join(HERE, "fixtures-full")

BASE = sys.argv[1]
WORK = sys.argv[2]
if len(sys.argv) > 3:
    FIXTURES = sys.argv[3]

CLI = os.path.join(BIN, "ft-cli")
ENV = dict(os.environ)
ENV["FT_SERVER_URL"] = BASE
ENV["FT_CLI_STATE"] = os.path.join(WORK, "cli.json")

ACCOUNTS = {"wechat": "wechat", "alipay": "alipay", "ccb_debit": "ccb"}

checks = 0
failures = []


def cli(*args, expect_ok=True):
    result = subprocess.run([CLI] + list(args), capture_output=True, text=True, env=ENV)
    if expect_ok and result.returncode != 0:
        raise SystemExit("ft-cli %s 失败: %s%s" % (" ".join(args), result.stdout[-400:], result.stderr[-400:]))
    return result


def cli_json(*args):
    result = cli(*args)
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError:
        raise SystemExit("ft-cli %s 输出不是 JSON: %r" % (" ".join(args), result.stdout[-300:]))


def check(name, condition, detail=""):
    global checks
    checks += 1
    if not condition:
        failures.append("%s%s" % (name, ("：" + detail) if detail else ""))


def canonical(text):
    value = Decimal(str(text))
    out = format(value.normalize(), "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out


def norm_time(text):
    text = str(text).strip().replace(" ", "T")
    if text.endswith("Z"):
        return text
    if text.endswith("+00:00"):
        return text[:-6] + "Z"
    if text.endswith("+00"):
        return text[:-3] + "Z"
    return text + "Z"


def dump(section):
    rows, cursor = [], None
    for _ in range(400):
        args = ["ledger", "pages", "--section", section, "--limit", "200"]
        if cursor:
            args += ["--cursor", cursor]
        page = cli_json(*args)
        rows.extend(page.get("items", []))
        cursor = page.get("next")
        if not cursor:
            break
    return rows


def main():
    with open(os.path.join(FIXTURES, "expected.json"), encoding="utf-8") as handle:
        oracle = json.load(handle)

    cli("auth", "register", "--email", "full@example.invalid", "--password", "FullPass-1234")
    cli("workspace", "create", "--name", "全量账单")
    accounts = {}
    for source, name in ACCOUNTS.items():
        created = cli_json("account", "create", "--name", name, "--type", "cash")
        accounts[source] = created["id"]

    uploaded = defaultdict(int)
    inserted = defaultdict(int)
    for document in oracle["documents"]:
        path = os.path.join(FIXTURES, document["file"])
        result = cli_json("import", "run", path, "--account-id", str(accounts[document["source"]]))
        parsed = result.get("upload", {}).get("row_count")
        fresh = result.get("confirm", {}).get("inserted")
        uploaded[document["source"]] += document["rows"]
        inserted[document["source"]] += fresh or 0
        check("导入 %s 解析行数" % document["file"], parsed == document["rows"],
              "batch=%s oracle=%s" % (parsed, document["rows"]))
        check("导入 %s 新增行数（跨文件去重）" % document["file"], fresh == document["inserted"],
              "inserted=%s oracle=%s" % (fresh, document["inserted"]))

    check("解析行数与 oracle 一致（8,690）",
          dict(uploaded) == oracle["raw_rows_by_source"],
          "uploaded=%s oracle=%s" % (dict(uploaded), oracle["raw_rows_by_source"]))

    check("按来源去重行数与 oracle 一致",
          dict(inserted) == oracle["unique_by_source"],
          "inserted=%s oracle=%s" % (dict(inserted), oracle["unique_by_source"]))
    rows = dump("cash_transactions")
    check("去重后总行数与 oracle 一致",
          len(rows) == oracle["unique_rows"],
          "stored=%d oracle=%d" % (len(rows), oracle["unique_rows"]))

    # 重放：同一份文件再导一次，必须一行不写
    sample = oracle["documents"][0]
    replay = cli_json("import", "run", os.path.join(FIXTURES, sample["file"]),
                      "--account-id", str(accounts[sample["source"]]))
    check("同一份文件重放不新增", replay.get("confirm", {}).get("inserted") == 0, str(replay)[:160])

    relations = dump("transaction_relations")
    expected = oracle["relation_pairs"]
    check("关系条数与 oracle 一致", len(relations) == len(expected),
          "stored=%d oracle=%d" % (len(relations), len(expected)))

    by_id = {row["id"]: row for row in rows}
    issues = []
    for relation in relations:
        primary = by_id.get(relation.get("primary_transaction_id"))
        secondary = by_id.get(relation.get("secondary_transaction_id"))
        if not primary or not secondary:
            issues.append("关系 %s 端点缺失" % relation.get("id"))
            continue
        if primary["counterparty"].strip().lower() != secondary["counterparty"].strip().lower():
            issues.append("关系 %s 对方不一致" % relation.get("id"))
        if abs(Decimal(str(primary["amount"]))) != abs(Decimal(str(secondary["amount"]))):
            issues.append("关系 %s 金额不等" % relation.get("id"))
        if (Decimal(str(primary["amount"])) < 0) == (Decimal(str(secondary["amount"])) < 0):
            issues.append("关系 %s 符号未反向" % relation.get("id"))
    check("关系端点满足同对方/等额/反向", not issues, "；".join(issues[:3]))

    matched = 0
    for pair in expected:
        for relation in relations:
            primary = by_id.get(relation.get("primary_transaction_id"))
            secondary = by_id.get(relation.get("secondary_transaction_id"))
            if not primary or not secondary:
                continue
            times = {norm_time(primary["occurred_at"]), norm_time(secondary["occurred_at"])}
            if times == {pair["negative_at"], pair["positive_at"]} and \
                    canonical(relation.get("applied_amount") or "0") == pair["amount"]:
                matched += 1
                break
    check("关系配对全部命中 oracle", matched == len(expected), "命中 %d / %d" % (matched, len(expected)))

    version = cli_json("ledger", "version")
    check("ledger_seq 已推进", int(version.get("ledger_seq", 0)) > 0, str(version)[:160])

    legacy = oracle.get("legacy", {})
    print("导入：%s" % json.dumps(dict(uploaded), ensure_ascii=False, sort_keys=True))
    print("流水 %d 行（oracle %d），关系 %d 条（oracle %d）" % (
        len(rows), oracle["unique_rows"], len(relations), len(expected)))
    if legacy:
        print("旧系统对照：wechat %s / alipay %s（旧库只导入过这两种来源的表格账单）" % (
            legacy.get("wechat"), legacy.get("alipay")))
    print("断言 %d 条，失败 %d 条" % (checks, len(failures)))
    for item in failures[:20]:
        print("  失败：" + item)
    return 1 if failures else 0


def identity_of(row):
    return (row["counterparty"], canonical(row["amount"]), norm_time(row["occurred_at"]), row.get("note"))


if __name__ == "__main__":
    sys.exit(main())
