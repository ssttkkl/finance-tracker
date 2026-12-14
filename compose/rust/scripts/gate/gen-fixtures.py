#!/usr/bin/env python3
"""生成确定性的账单 fixture：同 seed 必得同内容。

用法：gen-fixtures.py <输出目录> <文件数> <总行数> [seed]
总行数按文件数均分，余数落在最后几支文件上。
"""

import os
import sys

OUT = sys.argv[1]
FILES = int(sys.argv[2])
ROWS = int(sys.argv[3])  # 总行数
SEED = int(sys.argv[4]) if len(sys.argv) > 4 else 20231209

COUNTERPARTIES = ["星巴克", "美团", "滴滴", "京东", "张三", "李四", "房东", "物业"]


def generator(seed):
    state = seed

    def next_int(modulo):
        nonlocal state
        state = (state * 6364136223846793005 + 1442695040888963407) & ((1 << 64) - 1)
        return (state >> 33) % modulo

    return next_int


def main():
    os.makedirs(OUT, exist_ok=True)
    next_int = generator(SEED)
    base = ROWS // FILES
    extra = ROWS % FILES
    per_file = [base + (1 if index >= FILES - extra else 0) for index in range(FILES)]
    total = 0
    for file_index in range(FILES):
        lines = ["微信支付账单明细",
                 "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注"]
        for row in range(per_file[file_index]):
            total += 1
            month = 1 + next_int(12)
            day = 1 + next_int(28)
            hour = next_int(24)
            minute = next_int(60)
            income = next_int(11) == 0
            cents = 100 + next_int(9900)
            amount = "%d.%02d" % (cents // 100, cents % 100)
            counterparty = COUNTERPARTIES[next_int(len(COUNTERPARTIES))]
            kind = "退款" if income else "商户消费"
            direction = "收入" if income else "支出"
            lines.append(
                "2023-%02d-%02d %02d:%02d:00,%s,%s,商品,%s,%s,零钱,已支付,F%04d-%05d,M%04d-%05d,"
                % (month, day, hour, minute, kind, counterparty, direction, amount,
                   file_index, row, file_index, row)
            )
        path = os.path.join(OUT, "wechat-%02d-%04d.csv" % (file_index, per_file[file_index]))
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("\n".join(lines) + "\n")
    print(total)


if __name__ == "__main__":
    main()
