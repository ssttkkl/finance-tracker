#!/usr/bin/env python3
"""真实切片门禁驱动：只用 ft-cli 打后端，不直接发 HTTP。

覆盖四类真实世界坑（每条都对应一次真实踩坑）：
1. 支付宝 CSV：GB18030 编码 + 6 行说明 + 末尾空列，备注取自「商品说明」；
2. 建行 XLS：BIFF8，日期 20260501，金额是两位小数的文本，日期无时分秒；
3. 微信 XLSX：3 份文件互为覆盖（同一交易单号必须去重），含「无秒」时间；
4. 时间：账单本地墙钟（Asia/Shanghai）必须转成 UTC 落库。

数据是脱敏真实切片：`交易对方`/`备注`/`金额`/`日期` 保持原值，所以关系配对
（同一对方 + 等额 + 反向 + 时间窗）按真实语义触发。

用法：run_real_slice.py <服务端根 URL> <工作目录> [fixture 目录]
退出码非 0 表示断言失败。
"""

from fixture_mappings import mapped_inputs
import json
import os
import subprocess
import sys
from collections import Counter, defaultdict
from datetime import datetime, timedelta
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
BIN = os.path.join(ROOT, "target", "debug")
FIXTURES = os.path.join(HERE, "fixtures-real")

BASE = sys.argv[1]
WORK = sys.argv[2]
if len(sys.argv) > 3:
    FIXTURES = sys.argv[3]

CLI = os.path.join(BIN, "ft-cli")
ENV = dict(os.environ)
ENV["FT_SERVER_URL"] = BASE
ENV["FT_CLI_STATE"] = os.path.join(WORK, "cli.json")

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
    """存库文本归一成 UTC ISO：契约要求 occurred_at 存 UTC，朴素文本即 UTC。"""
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


def identity(row):
    return (norm_time(row["occurred_at"]), canonical(row["amount"]),
            str(row.get("counterparty") or ""), str(row.get("note") or ""))


def main():
    oracle = json.load(open(os.path.join(FIXTURES, "expected.json"), encoding="utf-8"))

    cli("auth", "register", "--email", "slice@example.invalid", "--password", "SlicePass-1234")
    cli("workspace", "create", "--name", "真实切片")
    accounts = {}
    for source, label in (("alipay", "支付宝"), ("wechat", "微信"), ("ccb_debit", "建行储蓄卡"),
                          ("icbc_credit", "工行信用卡"), ("icbc_debit", "工行借记卡")):
        created = cli_json("account", "create", "--name", label)
        accounts[source] = created.get("account_id") or created["id"]

    imported = {}
    for document in oracle["documents"]:
        path = os.path.join(FIXTURES, document["file"])
        if document.get("pdf_unsupported"):
            # 这 4 份 PDF 是匿名化副本：Rust 侧已实现 PDF 抽取，但语料里的 PDF 字段已被改写、
            # 与 xlsx 孪生文件重叠，重复导入只会污染「按来源行数」的断言。PDF 抽取由
            # `scripts/gate/full-bills-gate.sh` 用 5 份真实工行 PDF（含 AES/RC4 密码）覆盖。
            continue
        if document["source"] == "icbc_debit" and os.path.basename(path) in ("icbc-debit-01.xlsx", "icbc-debit-02.xlsx") and os.path.samefile(FIXTURES, os.path.join(HERE, "fixtures-real")):
            # 历史脱敏表只保留交易区。先验证拒绝，再补合成文件头验证原流水。
            import openpyxl
            rejected = cli("import", "prepare", path, expect_ok=False)
            check("缺少工行文件卡号", rejected.returncode != 0 and "import_source_account_invalid" in rejected.stderr)
            book = openpyxl.load_workbook(path)
            book.active.insert_rows(1)
            book.active["A1"], book.active["B1"] = "卡号", "622202******0000"
            path = os.path.join(WORK, os.path.basename(path))
            book.save(path)
            book.close()
        payload = cli_json("import", "run", *mapped_inputs(cli_json, path, accounts[document["source"]]),
                           "--idempotency-key", "slice-" + document["file"])
        check("%s 导入无错误" % document["file"], "error" not in json.dumps(payload)[:60],
              json.dumps(payload, ensure_ascii=False)[:200])
        confirm = payload.get("confirm") or payload
        imported[document["file"]] = confirm.get("inserted")

    rows = dump("cash_transactions")
    relations = dump("transaction_relations")

    by_id = {row["id"]: row for row in rows}
    per_source = defaultdict(list)
    for row in rows:
        for source, account_id in accounts.items():
            if row.get("account_id") == account_id:
                per_source[source].append(row)

    for source, stored_rows in per_source.items():
        expected = set()
        for document in oracle["documents"]:
            if document["source"] != source or not document.get("rows"):
                continue
            for entry in document["entries"]:
                expected.add((entry["occurred_at"], canonical(entry["amount"]),
                              entry["counterparty"], entry["note"]))
        expected_notes = sum(1 for key in expected if key[3])
        stored = Counter(identity(row) for row in stored_rows)
        check("%s 行数等于去重后 oracle" % source, len(stored_rows) == len(expected),
              "stored=%d oracle=%d" % (len(stored_rows), len(expected)))
        missing = [key for key in expected if key not in stored]
        extra = [key for key in stored if key not in expected]
        check("%s 事实集合无缺失（含对方与备注）" % source, not missing, "示例 %s" % (missing[:3],))
        check("%s 事实集合无多余" % source, not extra, "示例 %s" % (extra[:3],))
        stored_notes = sum(1 for row in stored_rows if str(row.get("note") or ""))
        check("%s 备注非空行数与 oracle 一致" % source, stored_notes == expected_notes,
              "stored=%d oracle=%d" % (stored_notes, expected_notes))

    local = set()
    for document in oracle["documents"]:
        for entry in document.get("entries", []):
            utc = datetime.strptime(entry["occurred_at"], "%Y-%m-%dT%H:%M:%SZ")
            local.add((utc + timedelta(hours=8)).strftime("%Y-%m-%dT%H:%M:%SZ"))
    stored_times = {norm_time(row["occurred_at"]) for row in rows}
    check("occurred_at 已转 UTC（不残留本地墙钟）", not (stored_times & local),
          "残留 %d 条" % len(stored_times & local))

    allowed = {"transfer_pair", "refund_offset"}
    issues = []
    for relation in relations:
        primary = by_id.get(relation.get("primary_transaction_id"))
        secondary = by_id.get(relation.get("secondary_transaction_id"))
        if not primary or not secondary:
            issues.append("关系 %s 端点缺失" % relation.get("id"))
            continue
        if str(primary.get("counterparty") or "").lower() != str(secondary.get("counterparty") or "").lower():
            issues.append("关系 %s 对方不一致" % relation.get("id"))
        if abs(Decimal(str(primary["amount"]))) != abs(Decimal(str(secondary["amount"]))):
            issues.append("关系 %s 金额不等" % relation.get("id"))
        if (Decimal(str(primary["amount"])) < 0) == (Decimal(str(secondary["amount"])) < 0):
            issues.append("关系 %s 符号未反向" % relation.get("id"))
    check("关系端点满足同对方/等额/反向", not issues, "；".join(issues[:3]))
    check("关系种类在登记集合内", {relation.get("kind") for relation in relations} <= allowed,
          str(sorted({relation.get("kind") for relation in relations})))

    expected_pairs = oracle.get("relation_pairs", [])
    matched = 0
    for pair in expected_pairs:
        for relation in relations:
            primary = by_id.get(relation.get("primary_transaction_id"))
            secondary = by_id.get(relation.get("secondary_transaction_id"))
            if not primary or not secondary:
                continue
            if relation.get("kind") != pair["expected_kind"]:
                continue
            times = {norm_time(primary["occurred_at"]), norm_time(secondary["occurred_at"])}
            if times == {pair["negative_at"], pair["positive_at"]} and \
                    canonical(relation.get("applied_amount") or "0") == pair["amount"]:
                matched += 1
                break
    check("关系配对命中 oracle", matched == len(expected_pairs),
          "命中 %d / %d 组（关系共 %d 条）" % (matched, len(expected_pairs), len(relations)))
    # oracle 已按服务端语义逐步模拟，条数必须相等：多出来的关系就是模拟漏掉的规则
    check("关系条数与 oracle 一致", len(relations) == len(expected_pairs),
          "关系 %d 条，oracle 期望 %d 组" % (len(relations), len(expected_pairs)))

    expected_counts = {"alipay": 75, "wechat": 102, "ccb_debit": 11, "icbc_credit": 171, "icbc_debit": 18}
    stored_counts = {source: len(rows) for source, rows in per_source.items()}
    check("各来源行数符合 oracle（全量 377 笔）",
          stored_counts == expected_counts,
          "stored=%s expected=%s" % (stored_counts, expected_counts))
    print("导入：" + ", ".join("%s=%s" % (name, count) for name, count in imported.items()))
    print("来源行数：" + ", ".join("%s=%s" % (k, v) for k, v in sorted(stored_counts.items())))
    print("流水 %d 行，关系 %d 条，配对命中 %d / %d 组" % (len(rows), len(relations), matched, len(expected_pairs)))
    print("断言 %d 条，失败 %d 条" % (checks, len(failures)))
    for item in failures[:20]:
        print("  失败：" + item)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
