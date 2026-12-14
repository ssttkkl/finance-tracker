#!/usr/bin/env python3
"""审计的负例自检：证明 `audit-corpus.py` 真的会失败，而不是永远打印「0 命中」。

做法：造三份 3 行的迷你微信语料——
- 脏版：商业门店 `便利店（小营北路15号院店)`、区县+门店 `茶百道(望京首开广场店)`、
  裸人称 `转账备注:张三`；
- 干净版：同样的行，但全部换成占位；
- 医疗正例：`中日友好医院-退款`、`北京国大药房连锁有限公司劲松连锁店`——医疗整类保留原名，
  审计必须放行（用户定稿：医院不脱敏）。

断言：脏版必须失败并点名 3 个违规值；干净版必须通过；医疗正例必须通过。
自检本身失败（脏版通过或干净版失败）时退出码 1——这样「0 命中」是被证伪过的结论。

用法：audit-selftest.py [工作目录]
"""

import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
AUDIT = os.path.join(HERE, "audit-corpus.py")
WORK = sys.argv[1] if len(sys.argv) > 1 else "/tmp/ft-audit-selftest"

HEADER = ["交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式",
          "当前状态", "交易单号", "商户单号", "备注"]

DIRTY = [
    # 门店 + 号院（括号内门牌）
    ["2026-01-02 09:00:00", "商户消费", "测试对象000002", "便利店（小营北路15号院店)", "支出", "9.90",
     "零钱", "支付成功", "fixture-order-00000000000000d1", "fixture-order-00000000000000e1", "/"],
    # 区县 + 门店
    ["2026-01-03 10:00:00", "商户消费", "测试对象000003", "茶百道(望京首开广场店)", "支出", "18.00",
     "零钱", "支付成功", "fixture-order-00000000000000d2", "fixture-order-00000000000000e2", "/"],
    # 裸人称：转账备注里带名字
    ["2026-01-04 11:00:00", "转账", "转账备注:张三", "转账备注:张三", "支出", "100.00",
     "零钱", "已转账", "fixture-order-00000000000000d3", "fixture-order-00000000000000e3", "/"],
]

CLEAN = [
    ["2026-01-02 09:00:00", "商户消费", "测试对象000002", "样例商户1", "支出", "9.90",
     "零钱", "支付成功", "fixture-order-00000000000000d1", "fixture-order-00000000000000e1", "/"],
    ["2026-01-03 10:00:00", "商户消费", "测试对象000003", "样例商户2", "支出", "18.00",
     "零钱", "支付成功", "fixture-order-00000000000000d2", "fixture-order-00000000000000e2", "/"],
    ["2026-01-04 11:00:00", "转账", "测试对象000001", "测试说明000001 转账", "支出", "100.00",
     "零钱", "已转账", "fixture-order-00000000000000d3", "fixture-order-00000000000000e3", "/"],
]

# 医疗整类保留原名：这两行必须被审计放行。
MEDICAL_ALLOWED = [
    ["2026-01-05 09:00:00", "中日友好医院-退款", "中日友好医院", "挂号-退款", "支出", "50.00",
     "零钱", "已全额退款", "fixture-order-00000000000000d4", "fixture-order-00000000000000e4", "/"],
    ["2026-01-06 10:00:00", "商户消费", "北京国大药房连锁有限公司劲松连锁店", "药品", "支出", "32.00",
     "零钱", "支付成功", "fixture-order-00000000000000d5", "fixture-order-00000000000000e5", "/"],
]

EXPECTED = ("便利店（小营北路15号院店)", "茶百道(望京首开广场店)", "转账备注:张三")


def write_corpus(directory, rows):
    import openpyxl
    os.makedirs(directory, exist_ok=True)
    book = openpyxl.Workbook()
    sheet = book.active
    sheet.append(["微信支付账单明细"])
    sheet.append(HEADER)
    for row in rows:
        sheet.append(row)
    book.save(os.path.join(directory, "wechat-selftest.xlsx"))


def run_audit(directory):
    result = subprocess.run([sys.executable, AUDIT, directory], capture_output=True, text=True)
    return result.returncode, result.stdout + result.stderr


def main():
    dirty = os.path.join(WORK, "dirty")
    clean = os.path.join(WORK, "clean")
    medical = os.path.join(WORK, "medical")
    write_corpus(dirty, DIRTY)
    write_corpus(clean, CLEAN)
    write_corpus(medical, MEDICAL_ALLOWED)

    failures = []
    code, output = run_audit(dirty)
    if code == 0:
        failures.append("脏版语料竟然通过审计：%s" % output.strip()[:200])
    missing = [value for value in EXPECTED if value not in output]
    if missing:
        failures.append("脏版审计没有点名这些值：%s" % missing)

    code, output = run_audit(clean)
    if code != 0:
        failures.append("干净版语料没有通过审计：%s" % output.strip()[:300])

    code, output = run_audit(medical)
    if code != 0:
        failures.append("医疗正例被误杀（医院整类应保留原名）：%s" % output.strip()[:300])

    if failures:
        print("审计负例自检失败：%d 处" % len(failures))
        for item in failures:
            print("  " + item)
        return 1
    print("审计负例自检通过：脏版 3 处违规全部被点名，干净版通过，医疗正例放行")
    return 0


if __name__ == "__main__":
    sys.exit(main())
