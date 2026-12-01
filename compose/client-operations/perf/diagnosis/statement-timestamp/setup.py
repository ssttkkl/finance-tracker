from pathlib import Path
import sys

tree = Path(sys.argv[1])
perf = tree / "compose/client-operations/perf"
runtime = perf / "regular-runtime.mjs"

def edit(path, before, after):
    text = path.read_text()
    assert text.count(before) == 1, (str(path), before)
    path.write_text(text.replace(before, after))

edit(runtime, "['cold-1', 'warm-1', 'warm-2', 'cold-2']", "['warm-old-1', 'warm-new-1', 'warm-new-2', 'warm-old-2']")
edit(runtime, """            FT_PERF_EVENTS: join(output, arm + '-samples.jsonl'),
        });""", """            FT_PERF_EVENTS: join(output, arm + '-samples.jsonl'),
        }, arm.includes('-new-') ? process.env.FT_TIMESTAMP_ALTERNATE : process.argv[1]);""")
edit(runtime, "section = 'operations', extra = {})", "section = 'operations', extra = {}, entry = process.argv[1])")
edit(runtime, "const child = fork(process.argv[1], [], {", "const child = fork(entry, [], {")
probe = Path(sys.argv[2])
edit(probe, "...process.memoryUsage(), ...extra,", "...process.memoryUsage(), cpu:process.cpuUsage(), ...extra,")
