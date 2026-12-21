"""脱敏样本使用的账户选择和关联结果检查。"""
from collections import Counter
from decimal import Decimal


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
