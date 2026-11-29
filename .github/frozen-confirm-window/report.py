import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
trace, = path.glob("*.frozen-window.jsonl")
events = [json.loads(row) for row in trace.read_text().splitlines()]
required = ["host_module_entry", "reviewed_sqlite_read", "reviewed_authenticated", "reviewed_utf8_ready",
            "split_start", "split_before_request_decode", "split_request_decoded", "submission_seal_start",
            "frozen_chunk_released_bytes", "submission_seal_complete", "submission_sqlite_bound", "checkpoint_complete", "http_send", "http_status",
            "output_complete"]
position = 0
for event in events:
    if position < len(required) and event["phase"] == required[position]:
        position += 1
    print(event["phase"], f'{event["timeMs"]:.3f}', event["peakBytes"], event["rss"], event["heapUsed"],
          event["arrayBuffers"], event["bytes"])
assert position == len(required), (position, required[position:])
assert [e["bytes"] for e in events if e["phase"] == "http_status"] == [202]
assert [e["bytes"] for e in events if e["phase"] == "frozen_chunk_released_bytes"] == [16757329]
