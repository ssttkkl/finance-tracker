from collections import defaultdict
from pathlib import Path
import json
import statistics
import sys

root = Path(sys.argv[1])
report = json.loads((root / "summary.json").read_text())
rows=defaultdict(dict)
for line in (root / "phase-scalars.jsonl").read_text().splitlines():
    row=json.loads(line)
    rows[row["arm"],row["scenario"],row["iteration"]][row["phase"]]=row
for arm in report["arms"]:
    for name, data in arm["metrics"].items():
        for start,end,key in [("measurement_start","measurement_end","cpuCommandMs"),
                             ("sample_start","assertions_and_cancel_done","cpuFullRoundMs")]:
            samples=[]
            for i in range(5,35):
                pair=rows[arm["arm"],name,i]
                a,b=pair[start]["cpu"],pair[end]["cpu"]
                samples.append(sum(b[k]-a[k] for k in ("user","system"))/1000)
            data[key]={"median":statistics.median(samples),"p95":sorted(samples)[28]}
print(json.dumps(report,indent=2))
