"""从独立空库读取合成账单的入账结果，按相同的列和顺序生成摘要。"""
import hashlib
import json
from pathlib import Path


def facts_digest(db, dump=None):
    facts = {
        "transactions": db.query(
            "SELECT coalesce(source_type,''), record_id, " + db.when("occurred_at") +
            ", amount, currency, counterparty, record_type, coalesce(account_id,0) "
            "FROM cash_transactions WHERE deleted_at IS NULL ORDER BY occurred_at, record_id"),
        "entries": db.query(
            "SELECT root_transaction_id, coalesce(category_id,''), note, counterparty, revision "
            "FROM cash_entries ORDER BY root_transaction_id, note"),
        "components": db.query(
            "SELECT cash_transaction_id, amount, currency, ordinal "
            "FROM cash_transaction_components ORDER BY cash_transaction_id, ordinal"),
        "relations": db.query(
            "SELECT kind, primary_transaction_id, secondary_transaction_id, applied_amount, state "
            "FROM transaction_relations ORDER BY kind, primary_transaction_id, secondary_transaction_id"),
        "receipts": db.query(
            "SELECT operation_kind, count(*) FROM cash_mutation_receipts GROUP BY operation_kind ORDER BY 1"),
    }
    if dump:
        Path(dump).write_text(json.dumps(facts, ensure_ascii=False, indent=1), encoding="utf-8")
    canonical = json.dumps(facts, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
    counts = {k: len(v) for k, v in facts.items() if k != "receipts"}
    counts["imports"] = int(dict(facts["receipts"]).get("import_confirm", 0))
    return hashlib.sha256(canonical.encode()).hexdigest(), counts
