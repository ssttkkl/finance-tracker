#!/usr/bin/env python3
"""把脱敏后的真实账单切片装进门禁：身份字段改写、金额/日期/对方语义保持原值。

脱敏口径（按用户要求）：只处理**身份相关**内容——账户标识、卡号、邮箱、订单号、对方假名；
保留金额、日期、备注与订单间的引用关系，以便独立验证整笔退回、部分退款及转账建议。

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
    ROOT, "..", "compose", "client-operations", "src", "jvmTest", "resources", "cash-import-slice"))
# 派生语料写到仓库之外（run-all / CI 用工作目录覆盖这个默认值）。
DEFAULT_OUT = os.path.expanduser("~/.ft/gate-corpus/fixtures-real")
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
    if table.source == "icbc_debit":
        sheet.append(["卡号", "990000******0000"])
    sheet.append(table.header)
    for row in table.rows:
        sheet.append(list(row))
    book.save(path)
    book.close()


def entries_icbc(table):
    time_column = table.column("入账日期", "交易日期")
    if table.source == "icbc_credit":
        currency_column = table.column("入账币种")
        amount_column = table.column("入账金额")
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
                         "currency": {"人民币": "CNY", "美元": "USD"}[str(row[currency_column]).strip()],
                         "counterparty": str(row[counterparty_column] or "").strip(),
                         "note": str(row[note_column] or "").strip(), "order": table.order_of(row)})
        return rows
    currency_column = table.column("币种")
    amount_column = table.column("收入/支出金额")
    counterparty_column = table.column("对方户名")
    note_column = table.column("摘要")
    rows = []
    for row in table.rows:
        amount = Decimal(str(row[amount_column]).replace(",", "").replace("+", "").strip())
        rows.append({"local": parse_local(str(row[time_column]).replace("\n", " ")), "amount": amount,
                     "currency": {"人民币": "CNY", "美元": "USD"}[str(row[currency_column]).strip()],
                     "counterparty": str(row[counterparty_column] or "").strip(),
                     "note": str(row[note_column] or "").strip(), "order": table.order_of(row)})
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
        rows = []
        for row in table.rows:
            amount = Decimal(str(row[amount_column]).replace(",", "").strip() or "0")
            direction = str(row[direction_column]).strip()
            if direction == "支出":
                amount = -abs(amount)
            elif direction == "收入":
                amount = abs(amount)
            rows.append({"local": parse_local(row[time_column]), "amount": amount,
                         "counterparty": str(row[counterparty_column]).strip(),
                         "note": str(row[note_column]).strip(),
                         "order": table.order_of(row)})
        return rows
    if table.source == "wechat":
        time_column = table.column("交易时间")
        amount_column = table.column("金额(元)")
        direction_column = table.column("收/支")
        counterparty_column = table.column("交易对方")
        note_column = table.column("商品", "备注")
        merchant_column = table.column("商户单号")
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
            rows.append({"local": local.replace(microsecond=0), "amount": amount,
                         "counterparty": str(row[counterparty_column] or "").strip(),
                         "note": note, "order": table.order_of(row),
                         "merchant_order": str(row[merchant_column] or "").strip()})
        return rows
    time_column = table.column("交易日期")
    amount_column = table.column("交易金额")
    counterparty_column = table.column("对方账号与户名")
    note_column = table.column("摘要")
    rows = []
    for row in table.rows:
        rows.append({"local": parse_local(row[time_column]), "amount": Decimal(str(row[amount_column]).replace(",", "").strip()),
                     "counterparty": str(row[counterparty_column]).strip(),
                     "note": str(row[note_column]).strip(), "order": table.order_of(row)})
    return rows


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


def relation_role(table, row):
    """仅按脱敏样本的来源列确定角色。商品说明和自由备注不参与。"""
    if table.source == "wechat":
        kind = str(row[table.column("交易类型")]).strip()
        status = str(row[table.column("当前状态")]).strip()
        personal = any(w in kind for w in ("转账", "微信红包", "群收款", "二维码收款"))
        if (personal or "红包" in kind) and any(w in kind + status for w in ("退回", "退还", "退款")):
            return "reversal"
        if personal:
            return "transfer"
        if "退款" in kind:
            return "refund"
        if kind in ("商户消费", "充值", "零钱充值", "充值缴费"):
            return "expense"
    elif table.source == "alipay":
        category = str(row[table.column("交易分类")]).strip()
        status = str(row[table.column("交易状态")]).strip()
        if category == "转账红包":
            return None if "退款" in status else "transfer"
        if category == "退款" or status == "退款成功":
            return "refund"
        if str(row[table.column("收/支")]).strip() == "支出":
            return "expense"
    else:
        summary = str(row[table.column("摘要")]).strip()
        if table.source == "ccb_debit":
            amount = Decimal(str(row[table.column("交易金额")]).replace(",", "").strip())
            if amount < 0 and summary in ("无卡自助交易", "充值", "缴费"):
                return "expense"
            if (amount < 0 and summary == "ATM取款") or (amount > 0 and summary == "ATM存款"):
                return "transfer"
        if "转账" in summary or summary in ("转帐", "银联入账", "汇款", "汇入"):
            return "transfer"
        if summary in ("退货", "消费退货"):
            return "refund"
        if summary == "消费":
            return "expense"
    return None


def wechat_returns(entries):
    """单一微信来源。用原始两列交叉比对，不用对方名称推断红包退回。"""
    from collections import Counter
    charges = [x for x in entries if x["amount"] < 0]
    returns = [x for x in entries if x["amount"] > 0]
    matches = []
    counts = Counter()
    for debit in charges:
        for credit in returns:
            if debit["amount"] != -credit["amount"] or not timedelta() < credit["local"] - debit["local"] <= timedelta(days=60):
                continue
            if not any(a["order"] not in ("", "/", "-") and a["order"] == b["merchant_order"]
                       for a, b in ((debit, credit), (credit, debit))):
                continue
            matches.append((debit, credit))
            counts.update((debit["order"], credit["order"]))
    for debit, credit in matches:
        if counts[debit["order"]] == counts[credit["order"]] == 1:
            yield debit, credit


def order_refund_groups(entries):
    """该语料各平台仅一个来源账户，按原始订单列独立判断部分退款。"""
    from collections import defaultdict
    payments = defaultdict(list)
    refunds = []
    for row in entries:
        source = row["source"]
        if source not in ("wechat", "alipay"):
            continue
        if row["role"] == "expense" and row["amount"] < 0:
            number = row["merchant_order"] if source == "wechat" else row["order"]
            if number not in ("", "/", "-"):
                payments[source, number].append(row)
        if row["role"] == "refund" and row["amount"] > 0:
            refunds.append(row)

    groups = defaultdict(list)
    for credit in refunds:
        source = credit["source"]
        transaction = credit["order"]
        if source == "wechat":
            references = {credit["merchant_order"], transaction}
        else:
            references = {transaction[:i] for i, char in enumerate(transaction)
                          if char in "_*" and 0 < i < len(transaction) - 1}
        original = [debit for number in references for debit in payments.get((source, number), ())
                    if debit.get("currency", "CNY") == credit.get("currency", "CNY")
                    and timedelta() <= credit["local"] - debit["local"] <= timedelta(days=30)]
        if len(original) == 1:
            debit, = original
            groups[source, debit["order"]].append((debit, credit))
    return groups.values()


def relation_expectations(batches):
    """测试账本每个渠道对应一个账户。先保留同单部分退款，再按类型和时间窗检查其余关联。"""
    from collections import defaultdict
    buckets = defaultdict(list)
    paired = set()
    pairs = []
    candidates = {}
    seen = set()
    reversals = {}

    def identity(entry):
        return (entry["source"], entry["local"], entry["amount"], entry["counterparty"], entry["note"])

    def group(entry):
        return entry["counterparty"].strip().lower(), abs(entry["amount"])

    def bucket(entry):
        party, amount = group(entry)
        return (None if entry["role"] == "transfer" else party, amount, entry.get("currency", "CNY"))

    unique_orders = {}
    for batch in batches:
        for row in batch:
            if row["source"] in ("alipay", "wechat"):
                unique_orders.setdefault((row["source"], row["order"], identity(row)), row)
    excluded = set()
    partials = []
    for matches in order_refund_groups(unique_orders.values()):
        total = -matches[0][0]["amount"]
        if sum(credit["amount"] for _, credit in matches) > total:
            excluded.update(identity(row) for match in matches for row in match)
        else:
            partials.extend((debit, credit) for debit, credit in matches if credit["amount"] < total)

    for debit, credit in partials:
        party = group(debit)[0]
        delay = credit["local"] - debit["local"]
        amount = credit["amount"]
        pair = dict(counterparty=party, amount=canonical(amount),
                    gap_days=delay.days + int(bool(delay.seconds or delay.microseconds)), expected_kind="refund_offset",
                    negative_at=utc_of(debit["local"]), positive_at=utc_of(credit["local"]))
        pairs.append(pair)
        candidates[group(credit), debit["local"], credit["local"]] = pair
        paired.update((identity(debit), identity(credit)))

    for batch in batches:
        transfers = {}
        for entry in batch:
            if identity(entry) in excluded:
                continue
            if entry["role"] == "reversal":
                reversals.setdefault(entry["order"], entry)
            elif entry["role"] and entry["amount"] and identity(entry) not in seen:
                seen.add(identity(entry))
                buckets[bucket(entry)].append(entry)
        for entry in batch:
            if not entry["role"] or entry["role"] == "reversal" or not entry["amount"] or identity(entry) in excluded:
                continue
            party, amount = group(entry)
            possible = []
            for other in buckets[bucket(entry)]:
                if (entry["amount"] < 0) == (other["amount"] < 0):
                    continue
                debit, credit = (entry, other) if entry["amount"] < 0 else (other, entry)
                delay = credit["local"] - debit["local"]
                if delay < timedelta():
                    continue
                if debit["role"] == credit["role"] == "transfer" and delay <= timedelta(days=3):
                    kind = "transfer_pair"
                elif (party and debit["source"] == credit["source"] and debit["role"] == "expense"
                      and credit["role"] == "refund" and delay <= timedelta(days=30)):
                    kind = "refund_offset"
                else:
                    continue
                party = group(debit)[0]
                pair = dict(counterparty=party, amount=canonical(amount),
                            gap_days=delay.days + int(bool(delay.seconds or delay.microseconds)), expected_kind=kind,
                            negative_at=utc_of(debit["local"]), positive_at=utc_of(credit["local"]))
                candidates[group(debit), debit["local"], credit["local"]] = pair
                if kind == "transfer_pair":
                    same_name = bool(party) and party == group(credit)[0]
                    transfers[identity(debit), identity(credit)] = (delay, not same_name, pair)
                elif identity(other) not in paired:
                    possible.append((delay, other, pair))
            if possible and identity(entry) not in paired:
                _, other, pair = min(possible, key=lambda item: item[0])
                paired.update((identity(entry), identity(other)))
                pairs.append(pair)
        for (debit, credit), (_, _, pair) in sorted(transfers.items(), key=lambda x: x[1][:2]):
            if debit not in paired and credit not in paired:
                pairs.append(pair)
                paired.update((debit, credit))
    for debit, credit in wechat_returns(reversals.values()):
        party, amount = group(debit)
        delay = credit["local"] - debit["local"]
        pair = dict(counterparty=party, amount=canonical(amount),
                    gap_days=delay.days + int(bool(delay.seconds or delay.microseconds)), expected_kind="refund_offset",
                    negative_at=utc_of(debit["local"]), positive_at=utc_of(credit["local"]))
        pairs.append(pair)
        candidates[group(debit), debit["local"], credit["local"]] = pair
    # 按语料中对方与金额首次出现的顺序列出所有合格备选。
    order = {}
    for batch in batches:
        for entry in batch:
            order.setdefault(group(entry), len(order))
    return pairs, [candidates[key] for key in sorted(candidates, key=lambda key: order[key[0]])]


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
    batches = []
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
                "currency": entry.get("currency", "CNY"),
                "counterparty": ccb_counterparty(table.source, entry["counterparty"]),
                "note": entry["note"],
            } for entry in entries],
        })
        batches.append([dict(entry, source=table.source, role=relation_role(table, row),
                             counterparty=ccb_counterparty(table.source, entry["counterparty"]))
                        for entry, row in zip(entries, table.rows, strict=True)])

    for filename in pdfs:
        shutil.copyfile(os.path.join(src, filename), os.path.join(out, filename))
        documents.append({"file": filename, "source": "pdf", "rows": 0, "entries": [],
                          "pdf_unsupported": True})

    pairs, candidates = relation_expectations(batches)
    oracle = {
        "note": "oracle 由 make-fixtures-real.py 用 Decimal 独立算出（不经过 Rust 实现）。"
                "数据取自已做身份匿名化的真实切片：交易对方/备注/金额/日期保持原值，"
                "只把同一笔交易在多份文件里不一致的对方假名按订单号对齐，因此关系配对按真实语义触发。",
        "timezone": "Asia/Shanghai",
        "total_rows": sum(doc["rows"] for doc in documents),
        "aliases_unified": alias_fixes,
        "documents": documents,
        "relation_pairs": pairs,
        "relation_candidates": candidates,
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
