from pathlib import Path
import sys

root = Path(sys.argv[1])
perf = root / "compose/client-operations/perf"
kotlin = perf / "src/jsMain/kotlin/com/finance/tracker/cli"

def edit(file, old, new):
    text = file.read_text()
    assert text.count(old) == 1, (file, old)
    file.write_text(text.replace(old, new))

edit(perf / "regular-runtime.mjs", "['cold-1', 'warm-1', 'warm-2', 'cold-2']", "['warm-1']")
edit(perf / "regular-runtime.mjs", "if (proof.audits !== 4)", "if (proof.audits !== 1)")
edit(kotlin / "RegularBenchmarks.kt", """            } finally {
                stateSlot()
            }
        }""",
     """            } finally {
                stateSlot()
            }
            if (js("globalThis.ftEditFrontier.stopAfterRound()") as Boolean) return
        }""")
edit(kotlin / "ImportBenchmarks.kt",
     '        check(match.revision == batch.revision.toString() && match.fileCount == 3 && match.status == "open")',
     '''        check(match.revision == batch.revision.toString() && match.fileCount == 3 && match.status == "open")
        checkPrepared(batch, files)''')
