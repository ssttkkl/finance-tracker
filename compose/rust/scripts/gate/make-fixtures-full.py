#!/usr/bin/env python3
"""把**全量**真实账单脱敏后装进门禁：身份字段改写，交易对方/备注/金额/日期保持可配对。

与 `make-fixtures-real.py`（仓库内既有匿名化切片）的区别：这里读的是本机真实导出
（默认 `~/.ft/bills/账单流水`），所以在写出前要做一次脱敏：

- 订单号 / 商户单号 / 账号 / 卡号 / 邮箱 / 手机号 → 稳定的 fixture 值（同一原值得到同一假值，
  跨文件一致，所以「同一笔交易在多份导出里仍是同一身份」这条语义不变）；
- 账单抬头里的账户主体名、卡号 → `账户主体` / `9900…`；
- `交易对方`、`商品/商品说明/摘要`、`金额`、`交易时间` **保持原值**（按用户要求：关系配对要按
  真实语义触发）。只有出现账户主体本名时替换成 `账户主体`。

来源里 4 份 PDF（工行/建行信用卡）不进门禁：Rust 侧未移植 PDF 抽取，导入会显式返回
`import_pdf_parser_unavailable`；工行/建行的表格账单（xls/xlsx）已经覆盖同样的列映射。

用法：python3 make-fixtures-full.py [输出目录] [真实账单目录]
"""

import csv
import glob
import hashlib
import importlib.util
import io
import json
import os
import re
import sys
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))

_SPEC = importlib.util.spec_from_file_location("mfr", os.path.join(HERE, "make-fixtures-real.py"))
mfr = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(mfr)

DEFAULT_SRC = os.path.expanduser("~/.ft/bills/账单流水")
# 旧系统（Kotlin 后端）对同一批文件的结果，取自本机 `~/.ft/finance-tracker.sqlite3`。
# 它不是导入语义的正确性依据（旧实现按 provider_id 去重、且不含建行表格），
# 而是「同一批账单两种实现各自落多少行」的对照基线。
LEGACY = {
    "note": "旧系统（Kotlin）结果，来自本机 finance-tracker.sqlite3 的 cash_source_bindings",
    "wechat": 3540,
    "alipay": 3394,
    "icbc_debit": 1254,
    "tabular_total": 6934,
}

EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+")
PHONE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
LONG_DIGITS = re.compile(r"(?<!\d)\d{8,}(?!\d)")

HOLDER_PLACEHOLDER = "账户主体"


def fake_digits(raw: str) -> str:
    """同长度假数字：保留长度，用摘要填充，避免出现真实卡号/账号。

    前缀统一用 `9900…`（与仓库既有 fixture 约定一致，身份体检按此前缀放行）。
    """
    digest = hashlib.sha256(("digits:" + raw).encode("utf-8")).hexdigest()
    digits = "".join(ch for ch in reversed(digest) if ch.isdigit())
    prefix = "99000000" if len(raw) >= 8 else "9900"
    body = digits[: max(0, len(raw) - len(prefix))]
    while len(body) < len(raw) - len(prefix):
        body += "0"
    return prefix + body


def pseudonym(raw: str) -> str:
    """人名 → 稳定假名（同一原名永远得到同一个 `测试对象NNNNNN`）。"""
    text = raw.strip()
    if not text:
        return text
    number = int(hashlib.sha256(("name:" + text).encode("utf-8")).hexdigest()[:12], 16) % 1_000_000
    return "测试对象%06d" % number


def fake_account(raw: str) -> str:
    """账号/邮箱/手机号一类的身份值 → 稳定假值。"""
    text = raw.strip()
    if not text:
        return text
    if "@" in text:
        return "user%s@example.invalid" % (hashlib.sha256(text.encode()).hexdigest()[:8])
    digits = re.sub(r"\D", "", text)
    if len(digits) >= 6:
        return fake_digits(digits)
    return "fixture-account-%s" % hashlib.sha256(text.encode()).hexdigest()[:8]


def fake_order(raw: str) -> str:
    text = raw.strip()
    if not text:
        return text
    return "fixture-order-%s" % hashlib.sha256(text.encode()).hexdigest()[:16]


def scrub_free_text(text: str, holder_names) -> str:
    """自由文本里的身份片段：邮箱、手机号、长数字串、账户主体本名。"""
    if text is None:
        return text
    value = str(text)
    for name in holder_names:
        if name and name in value:
            value = value.replace(name, HOLDER_PLACEHOLDER)
    value = EMAIL.sub(lambda m: fake_account(m.group(0)), value)
    value = PHONE.sub(lambda m: fake_digits(m.group(0)), value)
    value = LONG_DIGITS.sub(lambda m: fake_digits(m.group(0)), value)
    return value


def holder_names_of(preamble_rows) -> set:
    """从抬头里取账户主体名（`客户名称:` / `姓名：`）。"""
    names = set()
    for row in preamble_rows:
        cells = row if isinstance(row, (list, tuple)) else [row]
        for cell in cells:
            text = str(cell or "")
            match = re.search(r"(?:客户名称|姓名|户名)\s*[:：]\s*([^\s,，;；]+)", text)
            if match and len(match.group(1)) >= 2:
                names.add(match.group(1))
    return names


def rewrite_preamble_value(text: str, holder_names) -> str:
    """抬头整行替换：卡号/账号/名称/昵称/微信号都换成 fixture 值。"""
    if text is None:
        return None
    value = str(text)
    if not value.strip():
        return value
    value = re.sub(r"(卡号/账号|账号|卡号)\s*[:：]\s*[0-9*]+",
                   lambda m: "%s:%s" % (m.group(1), fake_digits(re.sub(r"\D", "", m.group(0)) or "0")), value)
    value = re.sub(r"(客户名称|姓名|户名)\s*[:：]\s*[^\s,，;；]+",
                   lambda m: "%s:%s" % (m.group(1), HOLDER_PLACEHOLDER), value)
    value = re.sub(r"(微信昵称|昵称|微信号)\s*[:：]\s*[^\s,，;；]+",
                   lambda m: "%s:fixture-user" % m.group(1), value)
    value = re.sub(r"(支付宝账号|账号)\s*[:：]\s*[^\s]+",
                   lambda m: "%s:%s" % (m.group(1), fake_account(m.group(0).split(":")[-1].strip())), value)
    value = re.sub(r"(姓名)\s*[:：]\s*[^\s]+", lambda m: "%s:%s" % (m.group(1), HOLDER_PLACEHOLDER), value)
    return scrub_free_text(value, holder_names) if not value.strip() == "" else value


IDENTITY_COLUMNS = {
    "alipay": {"交易订单号": fake_order, "商家订单号": fake_order, "对方账号": fake_account},
    "wechat": {"交易单号": fake_order, "商户单号": fake_order, "支付方式": fake_account},
    "ccb_debit": {},
}


def scrub_account_and_name(raw: str) -> str:
    """建行「对方账号与户名」：`账号/户名` 两段分开处理，户名换稳定假名。"""
    text = str(raw)
    if "/" in text:
        account, name = text.split("/", 1)
        return "%s/%s" % (fake_digits(re.sub(r"\D", "", account) or "0"), pseudonym(name))
    digits = re.sub(r"\D", "", text)
    return fake_digits(digits) if len(digits) >= 6 else pseudonym(text)


def scrub_payment_method(raw: str) -> str:
    """支付方式：保留银行/渠道名，卡尾号换成 0000。"""
    return re.sub(r"\d{3,}", "0000", str(raw))


def desensitize(table, holder_names):
    """就地改写身份列与抬头；返回 (改写列数, 抬头的（原文, 新值) 记录)。"""
    rewrites = []
    mapping = IDENTITY_COLUMNS.get(table.source, {})
    header = ["".join(str(cell).split()) for cell in table.header]
    for name, convert in mapping.items():
        if name not in header:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = convert(str(row[index]))
    # 交易对方里的电话、邮箱、长数字（商户名里常带手机号）也要抹掉，其余文字保持原值。
    for name in ("交易对方", "对方户名"):
        if name not in header or name in mapping:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = scrub_free_text(str(row[index]), holder_names)
    for name, convert in (("对方账号与户名", scrub_account_and_name),
                          ("支付方式", scrub_payment_method),
                          ("收付款方式", scrub_payment_method)):
        if name not in header or name in mapping:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = convert(str(row[index]))
    preamble = []
    for row in table.preamble:
        # 支付宝抬头的每行是单个字符串，微信/建行是整行单元格列表：保持原形状。
        if isinstance(row, str):
            rewritten = rewrite_preamble_value(row, holder_names)
            if rewritten != row:
                rewrites.append({"from": row, "to": rewritten})
            preamble.append(rewritten)
            continue
        cells = list(row)
        rewritten = [rewrite_preamble_value(cell, holder_names) for cell in cells]
        if cells != rewritten:
            rewrites.append({"from": [str(c) for c in cells], "to": rewritten})
        preamble.append(rewritten)
    table.preamble = preamble
    return rewrites


def identity_findings(label, cells):
    """身份体检：真实邮箱/手机号/未被改写的长数字串。`@@` 这类昵称符号不算邮箱。"""
    out = []
    for cell in cells:
        text = str(cell or "")
        for match in EMAIL.findall(text):
            if "example.invalid" not in match:
                out.append("%s 邮箱未脱敏: %s" % (label, match))
        if PHONE.search(text):
            out.append("%s 疑似手机号: %s" % (label, text))
        for match in LONG_DIGITS.findall(text):
            if not match.startswith("9900"):
                out.append("%s 疑似真实卡号/账号: %s" % (label, match))
    return out


def raw_field(table, row, *names) -> str:
    """按列名取单元格原文；该来源没有这一列时返回空串。"""
    for name in names:
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            return str(row[index] or "").strip()
    return ""


def skip_unpaid(table, row) -> bool:
    """与 ft-import 的 `skip_unpaid_row` 同一判据：关闭/失败且没有收付款方式的流水不记账。"""
    status = raw_field(table, row, "交易状态", "当前状态")
    method = raw_field(table, row, "收/付款方式", "支付方式")
    direction = raw_field(table, row, "收/支")
    if method:
        return False
    if status in ("交易关闭", "已关闭") and direction != "支出":
        return True
    return status == "还款失败" and direction == "不计收支"


def provider_id_of(table, row) -> str:
    for name in ("交易单号", "交易订单号"):
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            return str(row[index] or "").strip()
    return ""


def identity_key(source, entry):
    if entry["provider_id"]:
        return (source, "provider", entry["provider_id"])
    # 没有订单号的来源（建行 xls）只能按内容去重，余额必须参与：同一秒同额的两行只靠它区分。
    return (source, "content", entry["occurred_at"], entry["amount"], entry["counterparty"],
            entry["note"], entry.get("balance", ""))


def main():
    out = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else os.path.join(HERE, "fixtures-full")
    src = os.path.abspath(os.path.expanduser(sys.argv[2])) if len(sys.argv) > 2 else DEFAULT_SRC
    if not os.path.isdir(src):
        sys.exit("缺少真实账单目录: %s" % src)
    os.makedirs(out, exist_ok=True)

    plans = []
    for path in sorted(glob.glob(os.path.join(src, "*"))):
        name = os.path.basename(path)
        extension = os.path.splitext(name)[1].lower()
        if extension in (".csv",):
            plans.append((path, "alipay"))
        elif extension == ".xlsx":
            plans.append((path, "wechat"))
        elif extension == ".xls":
            plans.append((path, "ccb_debit"))
        elif extension == ".pdf":
            continue
    if not plans:
        sys.exit("目录里没有可导入的表格账单: %s" % src)

    tables = []
    for path, source in plans:
        extension = os.path.splitext(path)[1].lower()
        table = mfr.READERS[extension](path)
        table.source = source
        tables.append(table)

    all_preamble_cells = []
    for table in tables:
        all_preamble_cells.extend(table.preamble)
    holder_names = holder_names_of(all_preamble_cells)

    rewrites = []
    findings = []
    documents = []
    imported_keys = set()
    raw_entries = []
    per_source = {}
    inserted_by_file = {}
    for table in tables:
        rewrites.extend(desensitize(table, holder_names))
        target = os.path.join(out, table.filename)
        mfr.WRITERS[os.path.splitext(table.filename)[1].lower()](table, target)
        rows_by_order = {}
        for row in table.rows:
            rows_by_order.setdefault(table.order_of(row), row)
        entries = []
        fresh = 0
        for entry in mfr.entries_of(table):
            raw = rows_by_order.get(entry["order"], [])
            if skip_unpaid(table, raw):
                continue
            entry["provider_id"] = provider_id_of(table, rows_by_order.get(entry["order"], []))
            entry["balance"] = raw_field(table, rows_by_order.get(entry["order"], []), "账户余额", "余额")
            entries.append(entry)
            raw_entries.append(entry)
            # 只体检身份字段（对方）与抬头：`商品/摘要` 里出现的长数字是商户单号等业务串，
            # 按用户口径「备注保持原值」不做改写，也不参与越界判定。
            findings.extend(identity_findings(table.filename, [entry["counterparty"]]))
            key = identity_key(table.source, {
                "provider_id": entry["provider_id"],
                "occurred_at": mfr.utc_of(entry["local"]),
                "amount": mfr.canonical(entry["amount"]),
                "counterparty": entry["counterparty"],
                "note": entry["note"],
                "balance": entry["balance"],
            })
            if key not in imported_keys:
                fresh += 1
            imported_keys.add(key)
        per_source[table.source] = per_source.get(table.source, 0) + len(entries)
        inserted_by_file[table.filename] = fresh
        documents.append({
            "file": table.filename,
            "source": table.source,
            "rows": len(entries),
            "inserted": inserted_by_file[table.filename],
            "entries": [{
                "occurred_at": mfr.utc_of(entry["local"]),
                "amount": mfr.canonical(entry["amount"]),
                "currency": "CNY",
                "counterparty": entry["counterparty"],
                "note": entry["note"],
                "provider_id": entry["provider_id"],
            } for entry in entries],
        })

    unique_by_source = {}
    for source, _kind, *_rest in imported_keys:
        unique_by_source[source] = unique_by_source.get(source, 0) + 1

    oracle = {
        "note": "oracle 由 make-fixtures-full.py 用 Decimal 独立算出（不经过 Rust 实现）。"
                "数据是本机全量真实账单的脱敏版：交易对方/商品说明/金额/日期保持原值，"
                "订单号、账号、卡号、邮箱、抬头主体名换成稳定 fixture 值。",
        "timezone": "Asia/Shanghai",
        "total_rows": sum(doc["rows"] for doc in documents),
        "unique_rows": len(imported_keys),
        "unique_by_source": unique_by_source,
        "raw_rows_by_source": per_source,
        "documents": documents,
        "relation_pairs": mfr.relation_pairs_greedy(documents),
        "relation_candidates": mfr.relation_pairs(raw_entries),
        "legacy": LEGACY,
        "preamble_rewrites": rewrites,
    }
    with open(os.path.join(out, "expected.json"), "w", encoding="utf-8") as handle:
        json.dump(oracle, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print("wrote %s：%d 份文件 / 原始 %d 行 / 去重后 %d 行 / %d 组配对期望" % (
        out, len(documents), oracle["total_rows"], oracle["unique_rows"], len(oracle["relation_pairs"])))
    print("按来源：%s" % json.dumps(unique_by_source, ensure_ascii=False, sort_keys=True))
    print("旧系统对照：%s" % json.dumps(LEGACY, ensure_ascii=False, sort_keys=True))

    if findings:
        print("身份字段越界 %d 处：" % len(findings))
        for item in findings[:10]:
            print("  " + item)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
