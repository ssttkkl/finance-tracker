"""脱敏样本使用的账户选择和关联结果检查。"""
from collections import Counter
from decimal import Decimal
from datetime import datetime, timedelta


def check_columns(header, sensitive):
    names = ["".join(str(cell).split()) for cell in header]
    for name in sensitive:
        if names.count(name) > 1:
            raise ValueError("账单含重复的敏感列，停止生成样本")


def map_cell(value, replacements):
    """只替换单元格正文，保留两端空白和纯空白单元格。"""
    text = value.strip()
    if not text:
        return value
    return value.replace(text, replacements.get(text, text), 1)


def mapped_inputs(cli_json, path, account_id):
    prepared = cli_json("import", "prepare", path)
    args = ["--preparation-id", prepared["preparation_id"]]
    for group in prepared["sources"]:
        args.extend(["--map", f"{group['ref']}={account_id}"])
    return args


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


def matched_pairs(expected, relations, by_id):
    wanted = Counter((p["expected_kind"], p["counterparty"], p["amount"], p["negative_at"], p["positive_at"])
                     for p in expected)
    actual = Counter()
    for relation in relations:
        debit = by_id.get(relation.get("primary_transaction_id"))
        credit = by_id.get(relation.get("secondary_transaction_id"))
        if debit and credit:
            actual[(relation.get("kind"), str(debit.get("counterparty") or "").strip().lower(),
                    canonical(relation.get("applied_amount") or "0"),
                    norm_time(debit["occurred_at"]), norm_time(credit["occurred_at"]))] += 1
    return sum((wanted & actual).values())


def relation_issues(relations, by_id):
    """测试工作区未登记本人账号，转账仅允许生成短窗口建议。"""
    def instant(row):
        return datetime.fromisoformat(norm_time(row["occurred_at"]).replace("Z", "+00:00"))

    issues = []
    refunded = Counter()
    for relation in relations:
        primary = by_id.get(relation.get("primary_transaction_id"))
        secondary = by_id.get(relation.get("secondary_transaction_id"))
        if not primary or not secondary:
            issues.append("关系 %s 端点缺失" % relation.get("id"))
            continue
        if relation["kind"] == "transfer_pair":
            if primary["currency"] != secondary["currency"] or relation["state"] != "draft":
                issues.append("转账建议的币种或状态不符")
            if primary["record_type"] not in ("transfer_out","withdrawal_out","fx_out","repayment") or secondary["record_type"] not in ("transfer_in","withdrawal_in","fx_in","repayment"):
                issues.append("转账角色不符")
            gap = instant(secondary) - instant(primary)
            if not timedelta() <= gap <= timedelta(days=3):
                issues.append("转账超出短窗口")
        elif "transfer_reversal" in (primary["record_type"], secondary["record_type"]):
            if (relation["kind"] != "refund_offset" or relation["state"] != "confirmed"
                    or (relation["primary_role"], relation["secondary_role"]) != ("p2p_out", "p2p_in")
                    or secondary["record_type"] != "transfer_reversal"
                    or not (primary["record_type"] == "transfer_reversal" or
                            (primary["record_type"] == "transfer_out" and primary["record_subtype"] == "ordinary_transfer"))
                    or primary["currency"] != secondary["currency"] or primary["account_id"] != secondary["account_id"]
                    or not timedelta() < instant(secondary) - instant(primary) <= timedelta(days=60)):
                issues.append("原路退回的角色、状态、币种或时间不符")
        elif primary["counterparty"].strip().lower() != secondary["counterparty"].strip().lower():
            issues.append("关系 %s 对方不一致" % relation.get("id"))
        debit = Decimal(str(primary["amount"]))
        credit = Decimal(str(secondary["amount"]))
        if relation["kind"] == "refund_offset" and "transfer_reversal" not in (primary["record_type"], secondary["record_type"]):
            if (primary["account_id"] != secondary["account_id"] or primary["currency"] != secondary["currency"]
                    or not timedelta() <= instant(secondary) - instant(primary) <= timedelta(days=30)
                    or (relation["primary_role"], relation["secondary_role"]) != ("expense", "refund")
                    or not debit < 0 < credit or Decimal(str(relation["applied_amount"] or 0)) != credit):
                issues.append("退款端点或抵扣金额不符")
            if credit < -debit and relation["state"] != "draft":
                issues.append("部分退款未经确认即抵扣")
            refunded[relation["primary_transaction_id"]] += credit
            if refunded[relation["primary_transaction_id"]] > -debit:
                issues.append("同一消费退款合计超额")
        elif abs(debit) != abs(credit):
            issues.append("关系 %s 金额不等" % relation.get("id"))
        if (debit < 0) == (credit < 0):
            issues.append("关系 %s 符号未反向" % relation.get("id"))
    return issues
