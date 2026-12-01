from pathlib import Path
import sys
p=Path(sys.argv[1])
s=p.read_text()
s="import { confirmResidency } from './confirm-residency.mjs';\n"+s
anchors=[
("    let worker;","    let worker;\n    let stopConfirmObservation;"),
("        const confirmation = {","        stopConfirmObservation = confirmResidency(evidenceDir, java, server, worker);\n        const confirmation = {"),
("        const firstStart = observed.length;","        evidence.confirmationPrefixComplete = true;\n        checks.completed = true;\n        return;\n\n        const firstStart = observed.length;"),
("            evidence.runnerFactsAfter = collectRunnerFacts();","            if (stopConfirmObservation) await stopConfirmObservation();\n            evidence.runnerFactsAfter = collectRunnerFacts();"),
]
for before,after in anchors:
    assert s.count(before)==1, before
    s=s.replace(before,after)
p.write_text(s)
