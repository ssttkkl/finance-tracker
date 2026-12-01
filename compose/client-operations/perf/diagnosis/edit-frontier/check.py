from collections import Counter
from pathlib import Path
import json
import sys

root = Path(sys.argv[1])
def lines(name):
    return [json.loads(line) for line in (root / name).read_text().splitlines()]

order = ["import.batches", "import.prepare", "import.add-file", "import.replace-file", "import.remove-file"]
identity = json.loads((root / "identity.json").read_text())
trace = lines("phase-scalars.jsonl")
report = []
for info in identity["arms"]:
    arm = info["arm"]
    samples = lines(arm + "-samples.jsonl")
    observations = [row for row in trace if row["arm"] == arm]
    assert len({row["pid"] for row in observations}) == 1
    assert len(samples) == 175 and [row["id"] for row in samples] == [name for name in order for _ in range(35)]
    assert all(row["asserted"] and row.get("warmup", False) == (i % 35 < 5) for i,row in enumerate(samples))
    assert sum(row["phase"] == "assertions_and_cancel_done" for row in observations) == 175
    events = Counter(row["phase"] for row in observations)
    if arm.startswith("warm"):
        assert events["ledger_cache_decoded"] == events["ledger_publish_end"] == 0, events
    else:
        assert events["ledger_publish_end"] == 1, events
    metrics = {}
    for name in order:
        batch = [row for row in samples if row["id"] == name][5:]
        checkpoints = [row for row in observations if row["scenario"] == name]
        metrics[name] = {
            "firstStart": batch[0]["baselineRssBytes"],
            "peak": max(row["rssBytes"] for row in batch),
            "p95": sorted(row["ms"] for row in batch)[28],
            "gcCount": sum(row["phase"] == "natural_gc" for row in checkpoints),
            "rssByCheckpoint": {
                str(i+1): {row["phase"]: row["rss"] for row in checkpoints if row["iteration"] == i and row["phase"] != "natural_gc"}
                for i in (0, 4, 5, 34)
            },
        }
    report.append({**info, "stages": events, "metrics": metrics})
print(json.dumps({"authority": identity["authority"], "offlineAudits": identity["audits"], "arms": report}, indent=2))
