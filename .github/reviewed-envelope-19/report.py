"""Publish full-process measurements separately from phase probes."""
import json
import sys
from pathlib import Path

evidence = Path(sys.argv[1])
out = Path(sys.argv[2])
out.mkdir(exist_ok=True)
details = json.loads((evidence / "large-details.json").read_text())
result = {"environment": details["environment"], "complete": details["checks"]["completed"],
          "failure": details["checks"].get("failure"), "wholeProcess": {}, "phaseDiagnostics": {}}
for arm in details.get("armBudget", []):
    name = arm["arm"]
    measured = next(row for row in details["measurements"] if row["id"] == "large.confirm." + name)
    if not arm["probe"]:
        result["wholeProcess"][name] = dict(arm, wallMs=measured["ms"], absolutePeakRssBytes=measured["rssBytes"])
        continue
    phases = [json.loads(line) for line in (evidence / (name + ".phases.jsonl")).read_text().splitlines()]
    labels = [phase["phase"] for phase in phases]
    posted = labels.index("submit_complete")
    entered = labels.index("submit_start")
    committed = labels.index("status_committed")
    receipt = labels.index("receipt_get")
    details_get = labels.index("details_get")
    archive = labels.index("archive_parent_seal_start")
    output = labels.index("output_complete")
    assert posted < committed < receipt < details_get < archive < output
    assert [row["bytes"] for row in phases if row["phase"] == "submit_complete"] == [202]
    windows = {
        "prepareConfirmation": phases[:entered + 1],
        "through202": phases[entered + 1:posted + 1],
        "after202UntilCommitted": phases[posted + 1:committed + 1],
        "receiptAndCheckpoint": phases[committed + 1:details_get + 1],
        "fetchDetailsAndBuildArchive": phases[details_get + 1:archive + 1],
        "saveArchiveAndOutput": phases[archive + 1:],
    }
    result["phaseDiagnostics"][name] = dict(
        arm, windowPeaksBytes={label: max(row["peakBytes"] for row in rows) for label, rows in windows.items()},
        peakWindowEnds=max(phases, key=lambda row: row["peakBytes"])["phase"],
        receiptJournalBytes=next(row["bytes"] for row in phases if row["phase"] == "receipt_journal_sqlite_bound"),
        pendingParentBytes=next(row["bytes"] for row in phases if row["phase"] == "parent_sqlite_bound"),
    )
    (out / (name + ".phases.jsonl")).write_text("".join(json.dumps(row) + "\n" for row in phases))
(out / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(result, indent=2))
