#!/usr/bin/env python3
"""把库里的事实导成规范文本并算摘要：同一输入必须得到同一摘要。

用法：facts_digest.py <数据库URL> <workspace_id> <sqlite|postgres>
输出：JSON {digest, counts, facts_sha256}
"""

import hashlib
import os
import json
import subprocess
import sys

URL, WORKSPACE, DIALECT = sys.argv[1], sys.argv[2], sys.argv[3]


def query(sql, database):
    if DIALECT == "sqlite":
        result = subprocess.run(["sqlite3", database, sql], capture_output=True, text=True, check=True)
    else:
        result = subprocess.run(
            ["docker", "exec", "ft-verify-pg", "psql", "-XqAt", "-U", "perf", "-d", "ledger", "-c", sql],
            capture_output=True,
            text=True,
            check=True,
        )
    return [line for line in result.stdout.splitlines() if line]


database = URL.split("sqlite://", 1)[1] if DIALECT == "sqlite" else None

# 时间统一成 UTC ISO 文本：SQLite 存的是 `YYYY-MM-DD HH:MM:SS`，PG 会带回偏移。
if DIALECT == "sqlite":
    def when(column):
        return "strftime('%%Y-%%m-%%dT%%H:%%M:%%SZ', %s)" % column
else:
    def when(column):
        return "to_char(%s AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')" % column

facts = query(
    "SELECT coalesce(source_type,''), record_id, " + when("occurred_at") + ", amount, currency, counterparty, record_type, "
    "coalesce(account_id,0) FROM cash_transactions WHERE workspace_id = '%s' AND deleted_at IS NULL "
    "ORDER BY occurred_at, record_id" % WORKSPACE,
    database,
)
entries = query(
    "SELECT root_transaction_id, coalesce(category_id,''), note, counterparty, revision FROM cash_entries "
    "WHERE workspace_id = '%s' ORDER BY root_transaction_id, note" % WORKSPACE,
    database,
)
components = query(
    "SELECT cash_transaction_id, coalesce(amount,''), coalesce(currency,''), ordinal FROM cash_transaction_components "
    "WHERE workspace_id = '%s' ORDER BY cash_transaction_id, ordinal" % WORKSPACE,
    database,
)
relations = query(
    "SELECT kind, primary_transaction_id, secondary_transaction_id, coalesce(applied_amount,''), state "
    "FROM transaction_relations WHERE workspace_id = '%s' ORDER BY kind, primary_transaction_id" % WORKSPACE,
    database,
)
digest_rows = query(
    "SELECT request_digest, operation_kind FROM cash_mutation_receipts WHERE workspace_id = '%s' ORDER BY created_at, id"
    % WORKSPACE,
    database,
)

# 规范文本：字段顺序固定，行顺序固定 → 键顺序不依赖数据库返回顺序。
if os.environ.get("FACTS_DUMP"):
    with open(os.environ["FACTS_DUMP"], "w", encoding="utf-8") as handle:
        handle.write(json.dumps({"transactions": facts, "entries": entries, "components": components, "relations": relations}, ensure_ascii=False, indent=1))

canonical = json.dumps(
    {
        "transactions": facts,
        "entries": entries,
        "components": components,
        "relations": relations,
        # 收据里的 request_digest 含随机 batch_id，属于幂等制品而非事实，不参与确定性摘要。
        "receipt_count": len(digest_rows),
    },
    ensure_ascii=False,
    separators=(",", ":"),
    sort_keys=True,
)
print(
    json.dumps(
        {
            "digest": hashlib.sha256(canonical.encode()).hexdigest(),
            "counts": {
                "transactions": len(facts),
                "entries": len(entries),
                "components": len(components),
                "relations": len(relations),
                "receipts": len(digest_rows),
            },
        },
        ensure_ascii=False,
    )
)
