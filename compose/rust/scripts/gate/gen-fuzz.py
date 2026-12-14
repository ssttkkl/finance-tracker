#!/usr/bin/env python3
"""差分模糊：随机生成账单 fixture，并给出独立实现的期望值。

期望值这一侧只按设计规则算（表头定位、列对位、金额规范化、收支符号、身份摘要），
不 import 任何 Rust 代码，因此它是真正独立的 oracle：Rust 侧与它对不上就是缺陷。

用法：gen-fuzz.py <输出目录> [--cases N] [--seed S]
产物：<输出目录>/case-XXXX.{csv,xlsx} + <输出目录>/cases.json
"""

import argparse
import hashlib
import json
import os
import random
from datetime import datetime, timedelta
from decimal import Decimal

try:
    from openpyxl import Workbook
except ImportError:  # xlsx 变体会被跳过
    Workbook = None

HEADERS = {
    "wechat": ["交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号", "备注"],
    "wechat_no_note": ["交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号", "商户单号"],
    "alipay": ["交易时间", "交易分类", "交易对方", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号", "备注"],
    "alipay_no_note": ["交易时间", "交易分类", "交易对方", "商品说明", "收/支", "金额", "收/付款方式", "交易状态", "交易订单号", "商家订单号"],
}

SOURCE_OF = {
    "wechat": "wechat",
    "wechat_no_note": "wechat",
    "alipay": "alipay",
    "alipay_no_note": "alipay",
}

TIME_COLUMN = {"wechat": "交易时间", "wechat_no_note": "交易时间", "alipay": "交易时间", "alipay_no_note": "交易时间"}
AMOUNT_COLUMN = {"wechat": "金额(元)", "wechat_no_note": "金额(元)", "alipay": "金额", "alipay_no_note": "金额"}
ID_COLUMNS = {"交易单号", "商户单号", "交易订单号", "商家订单号", "支付方式", "当前状态", "交易状态", "收/付款方式"}

NOTE_VARIANTS = ["", "咖啡", "午饭, 加饮料", '打包"两份"', "跨行\n转账", "报销 2023 年 7 月"]
COUNTERPARTY_VARIANTS = ["星巴克", "张三", "某某科技有限公司", "便利店 24h", "退款-京东"]
DIRECTIONS = ["支出", "收入", "不计收支", ""]


def canonical(amount):
    if amount == 0:
        return "0"
    return format(amount.normalize(), "f")


def amount_text(style, value, pivot):
    """按变体样式渲染金额单元格文本，并返回 (单元格文本, 规范化后的金额 Decimal)。"""
    if style == "plain":
        return format(value, "f"), value
    if style == "currency":
        return "¥" + format(value, "f"), value
    if style == "comma":
        return "{:,}".format(value), value
    if style == "suffix_yuan":
        return format(value, "f") + "元", value
    if style == "precision":
        return format(value, ".2f"), value
    if style == "negative":
        if value == pivot:
            return "-" + format(value, "f"), -value
        return "-" + format(value, "f"), -value
    raise AssertionError(style)


def apply_direction(amount, direction):
    if amount < 0:
        return amount
    expense = any(word in direction for word in ("支出", "转出", "付款", "借"))
    income = any(word in direction for word in ("收入", "转入", "收款", "贷"))
    if expense and not income and amount != 0:
        return -amount
    return amount


def identity(source, occurred_at, amount, counterparty, note):
    hasher = hashlib.sha256()
    for part in (source, occurred_at, amount, counterparty, note):
        hasher.update(part.encode())
        hasher.update(b"\x00")
    return "provider-v1:" + hasher.hexdigest()


def make_case(index, rng, out_dir):
    source_header = rng.choice(list(HEADERS))
    header = HEADERS[source_header]
    source = SOURCE_OF[source_header]
    use_xlsx = Workbook is not None and rng.random() < 0.4
    date_cells = use_xlsx and rng.random() < 0.5
    time_style = rng.choice(["iso", "slash", "compact"])

    # 表头前的说明行只对微信生成：解析器靠「交易时间/商品说明」定位表头行，
    # 支付宝导出没有这两个词，首行就是表头。
    header_rows = []
    if source == "wechat" and rng.random() < 0.5:
        header_rows.append(["微信支付账单明细"])
    if source == "wechat" and rng.random() < 0.3:
        header_rows.append(["导出时间：2024-06-11 10:00:00"])
        header_rows.append([])
    header_rows.append(header)

    pivot = rng.randrange(1, 900)
    rows = []          # 写入表格的单元格文本/日期
    expected = []      # oracle 期望行
    count = rng.randrange(2, 7)
    base = datetime(2023, 1, 1) + timedelta(seconds=rng.randrange(0, 300 * 86400))
    for step in range(count):
        stamp = base + timedelta(minutes=rng.randrange(1, 6000) * step, seconds=rng.randrange(0, 59))
        value = Decimal(pivot + step) / Decimal(rng.choice([1, 10, 100]))
        style = rng.choice(["plain", "currency", "comma", "suffix_yuan", "precision", "negative"])
        raw, signed = amount_text(style, value, Decimal(pivot))
        direction = rng.choice(DIRECTIONS)
        counterparty = rng.choice(COUNTERPARTY_VARIANTS)
        note = rng.choice(NOTE_VARIANTS)
        has_category = "交易分类" in header
        category = rng.choice(["餐饮美食", "交通出行"]) if has_category and rng.random() > 0.7 else ""

        if date_cells:
            time_cell = stamp
            occurred_at = stamp.strftime("%Y-%m-%d %H:%M:%S")
        else:
            occurred_at = {
                "iso": stamp.strftime("%Y-%m-%d %H:%M:%S"),
                "slash": "%d/%d/%d %d:%02d" % (stamp.year, stamp.month, stamp.day, stamp.hour, stamp.minute),
                "compact": stamp.strftime("%Y%m%d%H%M%S"),
            }[time_style]
            time_cell = occurred_at

        cells = {
            TIME_COLUMN[source_header]: time_cell,
            AMOUNT_COLUMN[source_header]: raw,
            "交易对方": counterparty,
            "收/支": direction,
            "备注": note,
            "商品": note,
            "商品说明": note,
            "交易分类": category,
        }
        if source == "alipay":
            cells["类型"] = rng.choice(["即时到账", "转账"])
        else:
            cells["交易类型"] = rng.choice(["商户消费", "转账", "退款"])
        row = []
        for name in header:
            if name in ID_COLUMNS:
                row.append("%s-%d" % (name, step))
            else:
                row.append(cells.get(name, ""))
        rows.append(row)

        amount = canonical(apply_direction(signed, direction))
        item = {
            "occurred_at": occurred_at,
            "amount": amount,
            "counterparty": counterparty,
            "note": note,
            "category": category or None,
        }
        item["identity"] = identity(source, occurred_at, amount, counterparty, note)
        expected.append(item)

    name = "case-%04d" % index
    suffix = "xlsx" if use_xlsx else "csv"
    path = os.path.join(out_dir, "%s.%s" % (name, suffix))
    if use_xlsx:
        workbook = Workbook()
        sheet = workbook.active
        for row in header_rows:
            sheet.append(list(row))
        for row in rows:
            sheet.append(row)
        workbook.save(path)
    else:
        import csv

        with open(path, "w", newline="", encoding="utf-8") as handle:
            writer = csv.writer(handle)
            for row in header_rows:
                writer.writerow(row)
            for row in rows:
                writer.writerow(row)

    return {
        "name": name,
        "file": os.path.basename(path),
        "format": suffix,
        "source": source,
        "header": source_header,
        "rows": expected,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out")
    parser.add_argument("--cases", type=int, default=24)
    parser.add_argument("--seed", type=int, default=20231210)
    args = parser.parse_args()

    rng = random.Random(args.seed)
    os.makedirs(args.out, exist_ok=True)
    cases = [make_case(index, rng, args.out) for index in range(args.cases)]
    with open(os.path.join(args.out, "cases.json"), "w", encoding="utf-8") as handle:
        json.dump({"seed": args.seed, "cases": cases}, handle, ensure_ascii=False, indent=1)
    print("生成 %d 个 fixture → %s" % (len(cases), args.out))


if __name__ == "__main__":
    main()
