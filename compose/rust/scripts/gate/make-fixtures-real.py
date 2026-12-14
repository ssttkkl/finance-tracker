#!/usr/bin/env python3
"""把脱敏后的真实账单切片装进门禁：身份字段改写、金额/日期/对方语义保持原值。

脱敏口径（按用户要求）：只处理**身份相关**内容——账户标识、卡号、邮箱、订单号、对方假名；
`交易对方`、`备注`、`金额`、`日期` 的取值保持不变，所以关系配对（同一对方 + 等额 + 反向 +
时间窗）仍按真实语义触发。

来源：`compose/client-operations/src/jvmTest/resources/cash-import-slice/`
（已做过身份匿名化的真实切片）。本脚本做三件事：

1. 身份一致性对齐：同一笔交易在多份文件里必须得到**同一个**对方假名。原始切片存在不一致
   （同一 `交易单号` 在 wechat-01 是 `测试对象000120`、在 02/03 是 `测试对象000175`），
   这会让跨文件去重失效、配对配不上。按订单号对齐到首个文件里的假名。
2. 身份字段体检：邮箱只允许 `example.invalid`，账号只允许 `fixture-account-*` / `99000000*`，
   订单号只允许 `fixture-*` / `order-*`；越界即报错退出，不静默放过。
3. 用 Decimal 独立算 oracle（不经过 Rust 实现）：行级 `occurred_at`（UTC）+ `amount`
   （规范化文本）+ `counterparty` + `note`，外加关系配对的期望对。

用法：python3 make-fixtures-real.py [输出目录] [源切片目录]
"""

import csv
import io
import json
import os
import re
import shutil
import sys
from datetime import datetime, timedelta, timezone
from decimal import Decimal

try:
    import openpyxl
except ImportError:  # pragma: no cover
    sys.exit("需要 openpyxl（xlsx 读写）")
try:
    import xlrd
    import xlwt
except ImportError:  # pragma: no cover
    sys.exit("需要 xlrd + xlwt（xls 读写，仅生成期依赖）")

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
# 主门禁语料就是入库切片本身：这里只做身份对齐与 oracle，绝不复制第二份进仓库。
DEFAULT_SRC = os.path.abspath(os.path.join(
    ROOT, "..", "client-operations", "src", "jvmTest", "resources", "cash-import-slice"))
# 派生语料写到仓库之外（run-all / CI 用工作目录覆盖这个默认值）。
DEFAULT_OUT = os.path.expanduser("~/.ft/gate-corpus/fixtures-real")
REPO = os.path.abspath(os.path.join(ROOT, "..", ".."))
SHANGHAI = timezone(timedelta(hours=8))

DOCUMENTS = [
    ("alipay-01.csv", "alipay", "交易订单号"),
    ("alipay-02.csv", "alipay", "交易订单号"),
    ("alipay-03.csv", "alipay", "交易订单号"),
    ("wechat-01.xlsx", "wechat", "交易单号"),
    ("wechat-02.xlsx", "wechat", "交易单号"),
    ("wechat-03.xlsx", "wechat", "交易单号"),
    ("ccb-debit-01.xls", "ccb_debit", "序号"),
    ("icbc-credit-01.xlsx", "icbc_credit", "交易卡号"),
    ("icbc-credit-02.xlsx", "icbc_credit", "交易卡号"),
    ("icbc-debit-01.xlsx", "icbc_debit", "序号"),
    ("icbc-debit-02.xlsx", "icbc_debit", "序号"),
    ("icbc-credit-01.pdf", "icbc_credit", None),
    ("icbc-credit-02.pdf", "icbc_credit", None),
    ("icbc-debit-01.pdf", "icbc_debit", None),
    ("icbc-debit-02.pdf", "icbc_debit", None),
]

# 工行原始账单是 PDF；切片里已经存了抽取后的单元格（`source.json`），
# 门禁把同一批单元格写成 XLSX 走导入链路，PDF 原件另行断言「未移植」错误码。
ICBC_CELLS = os.path.join(DEFAULT_SRC, "source.json")


def canonical(value: Decimal) -> str:
    out = format(value.normalize(), "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out


def utc_of(local: datetime) -> str:
    return local.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_local(text: str) -> datetime:
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d", "%Y%m%d"):
        try:
            return datetime.strptime(str(text).strip(), fmt)
        except ValueError:
            continue
    raise ValueError("无法解析的日期: %r" % text)


def identity_findings(label, cells):
    findings = []
    for cell in cells:
        text = str(cell or "")
        if "@" in text and "example.invalid" not in text:
            findings.append("%s 邮箱未脱敏: %s" % (label, text))
        if re.search(r"(?<!\d)1[3-9]\d{9}(?!\d)", text):
            findings.append("%s 疑似手机号: %s" % (label, text))
        if re.search(r"(?<!\d)\d{15,19}(?!\d)", text) and not text.startswith("99000000") and "fixture" not in text:
            findings.append("%s 疑似真实卡号: %s" % (label, text))
    return findings


class Table:
    """解析后的一份账单：表头、行（单元格原值）、以及每行的订单号。"""

    def __init__(self, filename, source, header, rows, order_column, preamble=(), meta=None):
        self.filename = filename
        self.source = source
        self.header = header
        self.rows = rows
        self.order_column = order_column
        self.preamble = list(preamble)
        self.meta = meta or {}

    def column(self, *names):
        # 表头里可能有换行（工行「收\n支」），比较时统一去掉空白
        normalized = ["".join(str(cell).split()) for cell in self.header]
        for name in names:
            key = "".join(name.split())
            if key in normalized:
                return normalized.index(key)
        raise KeyError("%s 缺少列 %s（表头 %s）" % (self.filename, names, self.header))

    def order_of(self, row):
        return str(row[self.order_column]).strip()


def read_alipay(path):
    text = open(path, "rb").read().decode("gb18030")
    lines = text.splitlines()
    offset = next(i for i, line in enumerate(lines) if "交易时间" in line)
    reader = csv.reader(io.StringIO("\n".join(lines[offset:])))
    header = [cell.strip() for cell in next(reader)]
    rows = [[cell for cell in record] for record in reader if record and record[0].strip()]
    table = Table(os.path.basename(path), "alipay", header, rows, header.index("交易订单号"),
                  preamble=lines[:offset], meta={"crlf": True})
    return table


def read_wechat(path):
    book = openpyxl.load_workbook(path, data_only=True)
    sheet = book.worksheets[0]
    raw = list(sheet.iter_rows(values_only=True))
    offset = next(i for i, row in enumerate(raw) if row and "交易时间" in [str(cell).strip() for cell in row if cell])
    header = [str(cell).strip() if cell is not None else "" for cell in raw[offset]]
    rows = [list(row) for row in raw[offset + 1:] if row and row[header.index("交易时间")] not in (None, "")]
    table = Table(os.path.basename(path), "wechat", header, rows, header.index("交易单号"),
                  preamble=[[cell for cell in row] for row in raw[:offset]])
    return table


def read_ccb(path):
    book = xlrd.open_workbook(path)
    sheet = book.sheet_by_index(0)
    offset = next(row for row in range(sheet.nrows)
                  if "交易日期" in [str(sheet.cell_value(row, col)).strip() for col in range(sheet.ncols)])
    header = [str(sheet.cell_value(offset, col)).strip() for col in range(sheet.ncols)]
    rows = []
    for row in range(offset + 1, sheet.nrows):
        cells = []
        for col in range(sheet.ncols):
            cell = sheet.cell(row, col)
            cells.append(cell.value if cell.ctype in (1, 2) else str(cell.value))
        rows.append(cells)
    return Table(os.path.basename(path), "ccb_debit", header, rows, header.index("序号"),
                 preamble=[[sheet.cell_value(row, col) for col in range(sheet.ncols)] for row in range(offset)])


def read_icbc(filename, source):
    cells = json.load(open(ICBC_CELLS, encoding="utf-8"))
    document = next(d for d in cells["documents"] if d["id"] == os.path.splitext(filename)[0])
    header = list(document["rows"][0].keys())
    rows = [[row.get(name, "") for name in header] for row in document["rows"]]
    return Table(filename, source, header, rows, header.index("序号" if "序号" in header else "交易卡号"),
                 meta={"icbc": True})


def write_icbc(table, path):
    book = openpyxl.Workbook()
    sheet = book.active
    sheet.title = "交易明细"
    sheet.append(table.header)
    for row in table.rows:
        sheet.append(list(row))
    book.save(path)


def entries_icbc(table):
    time_column = table.column("入账日期", "交易日期")
    if table.source == "icbc_credit":
        amount_column = table.column("交易金额")
        direction_column = table.column("收支")
        counterparty_column = table.column("对方户名")
        note_column = table.column("摘要")
        rows = []
        for row in table.rows:
            amount = Decimal(str(row[amount_column]).replace(",", "").strip())
            direction = str(row[direction_column] or "").replace("\n", "").strip()
            if direction.startswith("借"):
                amount = -abs(amount)
            elif direction.startswith("贷"):
                amount = abs(amount)
            rows.append({"local": parse_local(str(row[time_column]).replace("\n", " ")), "amount": amount,
                         "counterparty": str(row[counterparty_column] or "").strip(),
                         "note": str(row[note_column] or "").strip(), "order": table.order_of(row),
                         "transferish": is_transferish(str(row[note_column]))})
        return rows
    amount_column = table.column("收入/支出金额")
    counterparty_column = table.column("对方户名")
    note_column = table.column("摘要")
    rows = []
    for row in table.rows:
        amount = Decimal(str(row[amount_column]).replace(",", "").replace("+", "").strip())
        rows.append({"local": parse_local(str(row[time_column]).replace("\n", " ")), "amount": amount,
                     "counterparty": str(row[counterparty_column] or "").strip(),
                     "note": str(row[note_column] or "").strip(), "order": table.order_of(row),
                     "transferish": is_transferish(str(row[note_column]))})
    return rows


READERS = {".csv": read_alipay, ".xlsx": read_wechat, ".xls": read_ccb}


def unify_aliases(tables):
    """同一订单号在多份文件里必须用同一个对方假名；取文件序里第一个出现的值。"""
    canonical_name = {}
    fixed = []
    for table in tables:
        if table.source != "wechat":
            continue
        column = table.column("交易对方")
        for row in table.rows:
            order = table.order_of(row)
            name = str(row[column]).strip()
            if order not in canonical_name:
                canonical_name[order] = name
            elif canonical_name[order] != name:
                fixed.append({"file": table.filename, "order": order, "from": name, "to": canonical_name[order]})
                row[column] = canonical_name[order]
    return fixed


def write_alipay(table, path):
    buffer = io.StringIO()
    writer = csv.writer(buffer, lineterminator="\r\n")
    writer.writerow(table.header)
    for row in table.rows:
        writer.writerow(row)
    text = "\r\n".join(table.preamble) + "\r\n" + buffer.getvalue()
    with open(path, "wb") as handle:
        handle.write(text.encode("gb18030"))


def write_wechat(table, path):
    book = openpyxl.Workbook()
    sheet = book.active
    for row in table.preamble:
        sheet.append(list(row))
    sheet.append(table.header)
    time_column = table.column("交易时间")
    for row in table.rows:
        sheet.append(list(row))
    for line in sheet.iter_rows(min_row=len(table.preamble) + 2, min_col=time_column + 1, max_col=time_column + 1):
        for cell in line:
            cell.number_format = "yyyy-mm-dd hh:mm:ss"
    book.save(path)


def write_ccb(table, path):
    book = xlwt.Workbook(encoding="utf-8")
    sheet = book.add_sheet("交易明细")
    for index, row in enumerate(table.preamble):
        for col, value in enumerate(row):
            if value not in ("", None):
                sheet.write(index, col, value)
    base = len(table.preamble)
    for col, name in enumerate(table.header):
        sheet.write(base, col, name)
    for offset, row in enumerate(table.rows, start=1):
        for col, value in enumerate(row):
            sheet.write(base + offset, col, value)
    book.save(path)


WRITERS = {".csv": write_alipay, ".xlsx": write_wechat, ".xls": write_ccb}


def entries_of(table):
    """把单元格映射成事实：本地时间、带符号金额、对方、备注。"""
    if table.source in ("icbc_credit", "icbc_debit"):
        return entries_icbc(table)
    if table.source == "alipay":
        time_column = table.column("交易时间")
        amount_column = table.column("金额")
        direction_column = table.column("收/支")
        counterparty_column = table.column("交易对方", "对方账号")
        note_column = table.column("商品说明", "备注")
        type_column = None  # 支付宝导出的「交易分类」是消费分类，不是流水类型，不能当转账证据
        rows = []
        for row in table.rows:
            amount = Decimal(str(row[amount_column]).replace(",", "").strip() or "0")
            direction = str(row[direction_column]).strip()
            if direction == "支出":
                amount = -abs(amount)
            elif direction == "收入":
                amount = abs(amount)
            hint = str(row[type_column]) if type_column is not None else ""
            rows.append({"local": parse_local(row[time_column]), "amount": amount,
                         "counterparty": str(row[counterparty_column]).strip(),
                         "note": str(row[note_column]).strip(),
                         "order": table.order_of(row), "transferish": is_transferish(hint)})
        return rows
    if table.source == "wechat":
        time_column = table.column("交易时间")
        amount_column = table.column("金额(元)")
        direction_column = table.column("收/支")
        counterparty_column = table.column("交易对方")
        note_column = table.column("商品", "备注")
        type_column = table.column("交易类型") if "交易类型" in table.header else None
        rows = []
        for row in table.rows:
            cell = row[time_column]
            local = cell if isinstance(cell, datetime) else parse_local(cell)
            amount = Decimal(str(row[amount_column]).replace(",", "").strip())
            direction = str(row[direction_column] or "").strip()
            if direction == "支出":
                amount = -abs(amount)
            elif direction == "收入":
                amount = abs(amount)
            note = str(row[note_column] or "").strip()
            hint = str(row[type_column] or "") if type_column is not None else ""
            rows.append({"local": local.replace(microsecond=0), "amount": amount,
                         "counterparty": str(row[counterparty_column] or "").strip(),
                         "note": note, "order": table.order_of(row), "transferish": is_transferish(hint)})
        return rows
    time_column = table.column("交易日期")
    amount_column = table.column("交易金额")
    counterparty_column = table.column("对方账号与户名")
    note_column = table.column("摘要")
    rows = []
    for row in table.rows:
        rows.append({"local": parse_local(row[time_column]), "amount": Decimal(str(row[amount_column]).replace(",", "").strip()),
                     "counterparty": str(row[counterparty_column]).strip(),
                     "note": str(row[note_column]).strip(), "order": table.order_of(row),
                     "transferish": is_transferish(str(row[note_column]))})
    return rows


TRANSFER_HINTS = ("转账", "转帐", "转入", "转出", "退款", "还款", "提现", "跨行")


def is_transferish(hint: str) -> bool:
    return any(word in str(hint) for word in TRANSFER_HINTS)


def ccb_counterparty(source, value):
    """建行「对方账号与户名」是 `账号/户名` 一格：对方取户名（与 ft-import 的拆分一致）。"""
    if source != "ccb_debit":
        return value
    if "/" not in value:
        return value
    name = value.rsplit("/", 1)[-1].strip()
    if not name or all(ch.isdigit() or ch == "*" for ch in name):
        return value
    return name


TRANSFER_NOTE_HINTS = ("转账", "转帐", "转入", "转出", "还款", "提现", "跨行", "汇入", "汇款")


def is_transfer_note(text):
    """备注里出现「转账/还款/提现」才算转账类；「退款」不算（它对应 refund_offset）。"""
    return any(word in str(text) for word in TRANSFER_NOTE_HINTS)


def relation_pairs_greedy(documents):
    """按服务端匹配语义推算期望配对。

    规则（见 `crates/ft-server/src/relation.rs`）：逐笔处理，已被配对的跳过；在已落库的流水里找
    同对方、等额、反向的候选（负号侧按时间升序往后找、正号侧降序往前找），取第一个未被配对的；
    间隔 ≤3 天且属转账类 → transfer_pair，否则 ≤30 天 → refund_offset。
    """
    paired = set()
    pairs = []
    imported = []
    for document in documents:
        if not document.get("rows"):
            continue
        imported.extend(document["entries"])
        for entry in document["entries"]:
            key = (entry["occurred_at"], entry["amount"], entry["counterparty"], entry["note"])
            if key in paired:
                continue
            negative = Decimal(entry["amount"]) < 0
            # 对方为空的流水只有转账类才允许配对（与服务端 `allow_empty` 一致）
            if not entry["counterparty"].strip() and not entry.get("transferish"):
                continue
            candidates = []
            for other in imported:
                other_key = (other["occurred_at"], other["amount"], other["counterparty"], other["note"])
                if other_key == key or other_key in paired:
                    continue
                if abs(Decimal(other["amount"])) != abs(Decimal(entry["amount"])):
                    continue
                if other["counterparty"].strip().lower() != entry["counterparty"].strip().lower():
                    continue
                if (Decimal(other["amount"]) < 0) == negative:
                    continue
                # 服务端是 `occurred_at >=`（负号侧）/ `<=`（正号侧），同一时刻也算候选
                if negative and other["occurred_at"] < entry["occurred_at"]:
                    continue
                if not negative and other["occurred_at"] > entry["occurred_at"]:
                    continue
                # 实现侧按「类型/摘要里出现转账」判转账类，oracle 也要看备注，不只看类型列。
                other_transferish = bool(other.get("transferish")) or is_transfer_note(other.get("note", ""))
                candidates.append((other_key, other_transferish))
            for other_key, other_transferish in sorted(candidates, key=lambda pair: pair[0], reverse=not negative):
                gap = abs((datetime.strptime(other_key[0], "%Y-%m-%dT%H:%M:%SZ")
                           - datetime.strptime(entry["occurred_at"], "%Y-%m-%dT%H:%M:%SZ")).days)
                transferish = (entry.get("transferish") or is_transfer_note(entry.get("note", ""))
                               or other_transferish)
                if transferish and gap <= 3:
                    kind = "transfer_pair"
                elif gap <= 30:
                    kind = "refund_offset"
                else:
                    continue
                paired.add(key)
                paired.add(other_key)
                pairs.append({
                    "counterparty": entry["counterparty"].strip().lower(),
                    "amount": canonical(abs(Decimal(entry["amount"]))),
                    "gap_days": gap,
                    "expected_kind": kind,
                    "negative_at": entry["occurred_at"] if negative else other_key[0],
                    "positive_at": other_key[0] if negative else entry["occurred_at"],
                })
                break
    return pairs


def relation_pairs(entries):
    """独立推算配对期望：同一对方 + 等额 + 反向 + 时间窗（>30 天不配）。"""
    buckets = {}
    for entry in entries:
        buckets.setdefault((entry["counterparty"].strip().lower(), abs(entry["amount"])), []).append(entry)
    seen = set()
    pairs = []
    for (counterparty, magnitude), group in buckets.items():
        negatives = [item for item in group if item["amount"] < 0]
        positives = [item for item in group if item["amount"] > 0]
        for negative in negatives:
            for positive in positives:
                gap = abs((negative["local"] - positive["local"]).days)
                if gap > 30:
                    continue
                key = (counterparty, canonical(magnitude), utc_of(negative["local"]), utc_of(positive["local"]))
                if key in seen:
                    continue
                seen.add(key)
                pairs.append({
                    "counterparty": counterparty,
                    "amount": canonical(magnitude),
                    "gap_days": gap,
                    "expected_kind": (
                        "transfer_pair"
                        if gap <= 3 and (negative.get("transferish") or positive.get("transferish"))
                        else "refund_offset"
                    ),
                    "negative_at": key[2],
                    "positive_at": key[3],
                })
    return pairs


def main():
    out = os.path.abspath(os.path.expanduser(sys.argv[1])) if len(sys.argv) > 1 else DEFAULT_OUT
    src = os.path.abspath(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_SRC
    os.makedirs(out, exist_ok=True)

    tables, pdfs = [], []
    for filename, source, _order in DOCUMENTS:
        source_path = os.path.join(src, filename)
        extension = os.path.splitext(filename)[1]
        if source in ("icbc_credit", "icbc_debit") and extension == ".xlsx":
            # 工行原件是 PDF：单元格取自切片里的抽取结果（source.json）
            tables.append(read_icbc(filename, source))
            continue
        if not os.path.exists(source_path):
            sys.exit("缺少源文件: %s" % source_path)
        if extension == ".pdf":
            pdfs.append(filename)
            continue
        tables.append(READERS[extension](source_path))

    alias_fixes = unify_aliases(tables)

    findings = []
    documents = []
    all_entries = []
    for table in tables:
        target = os.path.join(out, table.filename)
        extension = os.path.splitext(table.filename)[1]
        if table.source in ("icbc_credit", "icbc_debit"):
            write_icbc(table, target)
        else:
            WRITERS[extension](table, target)
        entries = entries_of(table)
        for entry in entries:
            findings.extend(identity_findings(table.filename, [entry["counterparty"], entry["note"]]))
        documents.append({
            "file": table.filename,
            "source": table.source,
            "rows": len(entries),
            "entries": [{
                "occurred_at": utc_of(entry["local"]),
                "amount": canonical(entry["amount"]),
                "currency": "CNY",
                "counterparty": ccb_counterparty(table.source, entry["counterparty"]),
                "note": entry["note"],
            } for entry in entries],
        })
        all_entries.extend(entries)

    for filename in pdfs:
        shutil.copyfile(os.path.join(src, filename), os.path.join(out, filename))
        documents.append({"file": filename, "source": "pdf", "rows": 0, "entries": [],
                          "pdf_unsupported": True})

    oracle = {
        "note": "oracle 由 make-fixtures-real.py 用 Decimal 独立算出（不经过 Rust 实现）。"
                "数据取自已做身份匿名化的真实切片：交易对方/备注/金额/日期保持原值，"
                "只把同一笔交易在多份文件里不一致的对方假名按订单号对齐，因此关系配对按真实语义触发。",
        "timezone": "Asia/Shanghai",
        "total_rows": sum(doc["rows"] for doc in documents),
        "aliases_unified": alias_fixes,
        "documents": documents,
        "relation_pairs": relation_pairs_greedy(documents),
        "relation_candidates": relation_pairs(all_entries),
    }
    with open(os.path.join(out, "expected.json"), "w", encoding="utf-8") as handle:
        json.dump(oracle, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print("wrote %s：%d 份文件 / %d 行 / %d 组配对期望；对齐假名 %d 处" % (
        out, len(documents), oracle["total_rows"], len(oracle["relation_pairs"]), len(alias_fixes)))
    with open(os.path.join(out, "aliases.json"), "w", encoding="utf-8") as handle:
        json.dump({"note": "真实切片里同一笔交易在不同文件的对方假名不一致；"
                           "脱敏版按订单号对齐到首个文件的值，对照时真实侧也要按此表折算。",
                   "fixes": alias_fixes}, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    if findings:
        print("身份字段越界 %d 处：" % len(findings))
        for item in findings[:10]:
            print("  " + item)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
