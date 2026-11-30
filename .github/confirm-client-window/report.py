"""Export only per-process resource measurements and synthetic assertion counts."""
import json
import sys
from pathlib import Path

private_dir = Path(sys.argv[1])
published_dir = Path(sys.argv[2])
published_dir.mkdir(exist_ok=True)
details = json.loads((private_dir / "large-details.json").read_text())
assert details["checks"]["completed"]
result = {"environment": details["environment"], "synthetic": details["armBudget"]}
for arm in ("reference", "journal"):
    phases = [json.loads(line) for line in (private_dir / (arm + ".phases.jsonl")).read_text().splitlines()]
    assert all(set(row) == {"phase", "timeMs", "peakBytes", "rss", "heapUsed", "heapTotal", "external",
                            "arrayBuffers", "bytes"} and row["peakBytes"] > 0 for row in phases)
    progress = [row["phase"] for row in phases]
    for required in ("host_module_entry", "reviewed_sqlite_read", "split_request_decoded",
                     "parent_sqlite_bound", "checkpoint_complete", "status_committed",
                     "receipt_get", "details_get", "archive_parent_seal_start", "archive_index_sqlite_bound", "store_close_commit", "output_complete"):
        assert required in progress, (arm, required)
    assert [row["bytes"] for row in phases if row["phase"] == "submit_complete"] == [202]
    posted = next(i for i, row in enumerate(phases) if row["phase"] == "submit_complete")
    committed = progress.index("status_committed")
    receipt = progress.index("receipt_get")
    detail = progress.index("details_get")
    archive = progress.index("archive_parent_seal_start")
    assert posted < committed < receipt < detail < archive
    if arm == "journal":
        assert "receipt_journal_sqlite_bound" in progress
    else:
        assert "receipt_journal_sqlite_bound" not in progress
    selected = next(row for row in details["measurements"] if row["id"] == "large.confirm." + arm)
    windows = {
        "prepare_confirmation": phases[:progress.index("submit_start") + 1],
        "send_to_202": phases[progress.index("submit_start") + 1:posted + 1],
        "wait_until_committed": phases[posted + 1:committed + 1],
        "receive_receipt_and_checkpoint": phases[committed + 1:detail + 1],
        "receive_details_and_build_archive": phases[detail + 1:archive + 1],
        "save_archive_and_output": phases[archive + 1:],
    }
    result[arm] = {
        "durationMs": selected["ms"],
        "gnuProcessPeakBytes": selected["rssBytes"],
        "windowPeaksBytes": {phase: max(row["peakBytes"] for row in rows) for phase, rows in windows.items()},
        "maxWindowEnd": max(phases, key=lambda row: row["peakBytes"])["phase"],
        "firstThresholdCrossingWindowEnd": next(
            (row["phase"] for row in phases if row["peakBytes"] > 512 * 1024 * 1024), None),
    }
    (published_dir / (arm + ".phases.jsonl")).write_text("".join(json.dumps(row) + "\n" for row in phases))
(published_dir / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
print(json.dumps(result, indent=2))
