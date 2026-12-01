from pathlib import Path
import json
import sys

root = Path(sys.argv[1])
def lines(name):
    return [json.loads(line) for line in (root / name).read_text().splitlines()]
identity = json.loads((root / "identity.json").read_text())
rows = lines("phase-scalars.jsonl")
samples = lines("warm-1-samples.jsonl")
assert len({r["pid"] for r in rows}) == 1
assert all(s["asserted"] and s["id"] == "import.batches" and s.get("warmup", False) == (i < 5) for i,s in enumerate(samples))
assert identity["audits"] == 1 and identity["arms"] == [{"arm": "warm-1", "pages": 0}]
assert not any(r["phase"] in {"ledger_cache_decoded", "ledger_publish_end", "summary_full_fallback"} for r in rows)
first_over = next((r for r in rows if r["phase"] != "natural_gc" and r["vmHwm"] > 268435456), None)
assert first_over is None or len(samples) == min(35, first_over["iteration"] + 2)
for phase in ("file_read_start", "file_read_end", "capture_input_digest", "file_capture_end", "file_summary_encoded",
              "file_write_start", "file_write_end", "file_checkpoint_end", "saved_summary_read_start",
              "saved_summary_read_end", "summary_decoded"):
    selected = [r for r in rows if r["phase"] == phase]
    assert [(r["iteration"], r["file"]) for r in selected] == [(i, f) for i in range(len(samples)) for f in range(3)], phase
digests = [sorted({r["digest"] for r in rows if r["phase"] == "capture_input_digest" and r["file"] == f}) for f in range(3)]
assert all(len(d) == 1 for d in digests) and len({d[0] for d in digests}) == 3
print(json.dumps({"authority": identity["authority"], "rounds": len(samples), "firstOver": first_over, "captureDigests": digests}, indent=2))
