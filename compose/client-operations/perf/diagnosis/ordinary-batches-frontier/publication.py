
from pathlib import Path
import sys
bench=Path(sys.argv[1])
def edit(file,changes):
 p=bench/file
 s=p.read_text()
 for start,end,replacements in changes:
  a=s.index(start)
  b=s.index(end,a) if end else len(s)
  t=s[a:b]
  for old,new in replacements:
   assert t.count(old)==1,(file,old,t.count(old))
   t=t.replace(old,new)
  s=s[:a]+t+s[b:]
 p.write_text(s)

edit('operations-benchmarks.mjs', [
 ('protoOf(editingBenchmarks$slambda).doResume_', 'protoOf(editingBenchmarks$slambda).create_', [
  ('          suspendResult = prepare(', "          globalThis.ftBatchesProbe.start(this.$this$scenario_1.index_1);\n          suspendResult = prepare("),
  ('          this.batch0__1 = suspendResult;', "          globalThis.ftBatchesProbe.mark('prepare_return');\n          this.batch0__1 = suspendResult;"),
  ('          var listed = suspendResult;', "          globalThis.ftBatchesProbe.mark('list_return');\n          var listed = suspendResult;"),
  ('          suspendResult = cancel(', "          globalThis.ftBatchesProbe.mark('cancel_start');\n          suspendResult = cancel("),
  ('        case 3:\n          return Unit_instance;', "        case 3:\n          globalThis.ftBatchesProbe.mark('cancel_return');\n          globalThis.ftBatchesProbe.finish();\n          return Unit_instance;")]),
])
edit('regular-runtime.mjs', [('export function beginOperationMemory()', 'export function nowMs()',[
 ('    operationMemory = startPeakRss();',"    globalThis.ftBatchesProbe.mark('list_measure_start');\n    operationMemory = startPeakRss();"),
 ('    return recording.readPeakBytes();',"    const peak = recording.readPeakBytes();\n    globalThis.ftBatchesProbe.mark('list_measure_end', peak);\n    return peak;")])])
edit('production-host.mjs', [('export function traceCashPhase', 'function* stateTextChunks',[
 ('    const destination = process.env.FT_DIAGNOSTIC_CASH_PHASES;', "    if (phase.startsWith('ledger_') || phase.startsWith('cache_')) globalThis.ftBatchesProbe.mark(phase,count);\n    const destination = process.env.FT_DIAGNOSTIC_CASH_PHASES;")])])
edit('ledger-snapshot.mjs', [('        readLedgerSnapshot(slot, manifest)', '            const facts = [];', [
 ('        readLedgerSnapshot(slot, manifest) {', "        readLedgerSnapshot(slot, manifest) {\n            globalThis.ftBatchesProbe.mark('ledger_full_plaintext_reassemble');")])])

edit('ledger-snapshot.mjs', [('        writeLedgerSnapshot(slot, meta,', '\n        publishLedgerSections,', [
 ('            validateIdentity(meta);', "            globalThis.ftBatchesProbe.mark('ledger_publish_start');\n            validateIdentity(meta);"),
 ('            });\n        },', "            });\n            globalThis.ftBatchesProbe.mark('ledger_publish_return');\n        },")])])
if 'function writeSnapshotSidecar' in (bench/'ledger-snapshot.mjs').read_text():
 edit('ledger-snapshot.mjs', [('    function writeSnapshotSidecar(', '\n    return {', [
  ("        if (typeof proof !== 'function') return;", "        if (typeof proof !== 'function') return;\n        if (name === preparationSlot(slot)) globalThis.ftBatchesProbe.mark('preparation_sidecar_write_start');"),
  ('                try { write(name, text); }', "                try {\n                    write(name, text);\n                    if (name === preparationSlot(slot)) globalThis.ftBatchesProbe.mark('preparation_sidecar_write_end',text.length);\n                }")])])
