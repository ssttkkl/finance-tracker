#!/usr/bin/env python3
"""把 Rust CLI 实测写回 `budgets.json`：新场景进 `rustCli`，旧 Kotlin `cli.*` 场景留痕并退役。

用法：recalibrate.py <budgets.json> <sqlite report.json> <postgres report.json>

重标定公式：延迟 = max(20ms, ceil((p95 × 1.5 + 15ms) / 5) × 5)；RSS = max(24MB, ceil(p95Rss × 1.5 / 4MB) × 4MB)。
p95 × 1.5 是回归余量，+15ms 是给 CI 机器冷启动差异的地板。取两个后端里较大的一端，避免把 SQLite 的乐观值当上限。
"""

import json
import math
import os
import subprocess
import sys

BUDGETS, SQLITE_REPORT, PG_REPORT = sys.argv[1], sys.argv[2], sys.argv[3]

# 旧 Kotlin CLI 场景 → 本轮 Rust 场景 id
RETIRED = {
    "cli.help": "cli.help",
    "cli.cash-list": "cli.ledger-pages",
    "cli.cash-summary": None,
    "cli.import-items": "cli.import-review",
    "cli.import-item": None,
    "cli.import-processing": "cli.import-processing-page",
}


def load(path):
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


def calibrate(rows):
    """rows: {id: {p95Ms, p95RssBytes}}（两端取大）。"""
    out = {}
    for name, row in rows.items():
        latency = max(20, int(math.ceil((row["p95Ms"] * 1.5 + 15) / 5.0)) * 5)
        rss = max(24 * 1048576, int(math.ceil(row["p95RssBytes"] * 1.5 / 4194304.0)) * 4194304)
        out[name] = {"budgetMs": latency, "maxRssBytes": rss}
    return out


def main():
    budgets = load(BUDGETS)
    sqlite = load(SQLITE_REPORT)
    postgres = load(PG_REPORT)

    merged = {}
    for report, backend in ((sqlite, "sqlite"), (postgres, "postgresql")):
        for row in report["rows"]:
            slot = merged.setdefault(
                row["id"],
                {
                    "argv": None,
                    "replaces": row.get("replaces", []),
                    "measured": {},
                },
            )
            slot["measured"][backend] = {
                "p50Ms": row["p50Ms"],
                "p95Ms": row["p95Ms"],
                "p95RssBytes": row["p95RssBytes"],
            }

    scenarios = load(os.path.join(os.path.dirname(os.path.abspath(__file__)), "cli-scenarios.json"))["scenarios"]
    for scenario in scenarios:
        if scenario["id"] in merged:
            merged[scenario["id"]]["argv"] = scenario["argv"]

    ceiling = {}
    for name, slot in merged.items():
        ceiling[name] = {
            "p95Ms": max(part["p95Ms"] for part in slot["measured"].values()),
            "p95RssBytes": max(part["p95RssBytes"] for part in slot["measured"].values()),
        }
    calibrated = calibrate(ceiling)

    rows = []
    for name in sorted(merged):
        slot = merged[name]
        rows.append(
            {
                "id": name,
                "argv": slot["argv"],
                "replaces": slot["replaces"],
                "budgetMs": calibrated[name]["budgetMs"],
                "maxRssBytes": calibrated[name]["maxRssBytes"],
                "measured": slot["measured"],
            }
        )

    budgets["rustCli"] = {
        "calibratedAt": subprocess.run(["date", "-u", "+%Y-%m-%dT%H:%M:%SZ"], capture_output=True, text=True).stdout.strip(),
        "host": "Apple M4 / 10 核 / 16GB, macOS 26.3",
        "method": "冷进程，5 warmup + 30 sample，取 p95；RSS 为 /usr/bin/time 高水位",
        "formula": "budgetMs = max(20, ceil((p95×1.5+15)/5)×5)；maxRssBytes = max(24MB, ceil(p95Rss×1.5/4MB)×4MB)，取两后端较大者",
        "scenarios": rows,
    }

    # 旧 Kotlin CLI 场景退役留痕
    legacy = load("/tmp/ft-pr/48242494411/cli-summary.json") if os.path.exists("/tmp/ft-pr/48242494411/cli-summary.json") else {"rows": []}
    legacy_by_id = {row["id"]: row for row in legacy["rows"]}
    legacy_alias = {
        "cli.help": "help",
        "cli.cash-list": "cash.list",
        "cli.cash-summary": "cash.summary",
        "cli.import-items": "import.items",
        "cli.import-item": "import.item",
        "cli.import-processing": "import.processing",
    }
    for scenario in budgets["scenarios"]:
        if not str(scenario.get("id", "")).startswith("cli."):
            continue
        alias = legacy_alias.get(scenario["id"])
        previous = legacy_by_id.get(alias)
        scenario["client"] = "kotlin"
        scenario["status"] = "retired"
        scenario["replacedBy"] = RETIRED.get(scenario["id"])
        if previous:
            scenario["history"] = [
                {
                    "source": "installed-cli 门禁 PR run 48242494411（Kotlin/JS CLI，Linux 冷进程 p95）",
                    "budgetMs": previous["budgetMs"],
                    "maxRssBytes": previous["maxRssBytes"],
                    "p95Ms": round(previous["ms"], 2),
                    "rssBytes": previous["rssBytes"],
                }
            ]

    scenario_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cli-scenarios.json")
    document = load(scenario_file)
    for entry in document["scenarios"]:
        entry["budgetMs"] = calibrated[entry["id"]]["budgetMs"]
        entry["maxRssBytes"] = calibrated[entry["id"]]["maxRssBytes"]
    with open(scenario_file, "w", encoding="utf-8") as handle:
        json.dump(document, handle, ensure_ascii=False, indent=1)
        handle.write("\n")

    with open(BUDGETS, "w", encoding="utf-8") as handle:
        json.dump(budgets, handle, ensure_ascii=False, indent=1)
        handle.write("\n")
    print("已写入 %s：rustCli 场景 %d 个，退役 cli.* 场景 %d 个" % (
        BUDGETS, len(rows), sum(1 for s in budgets["scenarios"] if str(s.get("id", "")).startswith("cli."))))


if __name__ == "__main__":
    main()
