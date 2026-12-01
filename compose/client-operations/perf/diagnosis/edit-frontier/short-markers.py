from pathlib import Path
import re
import sys

root = Path(sys.argv[1])

def section(file, first, last, replacements):
    path = root / file
    text = path.read_text()
    start = text.index(first)
    end = text.index(last, start)
    code = text[start:end]
    for before, after in replacements:
        assert code.count(before) == 1, (first, before, code.count(before))
        code = code.replace(before, after)
    path.write_text(text[:start] + code + text[end:])

client = "FinanceTracker-client-operations.mjs"
def mark(phase, args="this.index5__1"):
    return f"globalThis.ftEditFrontier.mark('{phase}', {args});"

def before(target, phase, args="this.index5__1"):
    return target, mark(phase, args) + "\n          " + target

section(client, 'protoOf($appendFilesCOROUTINE$).doResume_', 'function $replaceFileCOROUTINE$', [
    before("suspendResult = this.source3__1.read_1(this);", "file_read_start"),
    before("this.state_1 = 3;\n          suspendResult = capture(", "file_read_end", "this.index5__1, { bytes: input.bytes_1.length }"),
    before("var captured = this.TRY_RESULT4__1;", "file_capture_end"),
    before("tmp_9 = ClientCapturedCashImportFile_init_", "file_summary_encoded", "this.index5__1, { hasSummary: summary !== null }"),
    before("suspendResult = save_0(this._this__u8e3s4__1, this.ledger_1.scope_1, this.batch1__1, this.next2__1, file, VOID, this);", "file_write_start"),
    before("this.state_1 = 10;", "file_write_end"),
    before("this.batch1__1 = this.next2__1;", "file_checkpoint_end"),
    before("this.state_1 = 12;\n          suspendResult = prepared_0(", "prepared_start", "null"),
    before("var prepared = suspendResult;", "prepared_end", "null"),
])
section(client, 'protoOf($preparedCOROUTINE$).doResume_', 'function $loadFileCOROUTINE$', [
    before("var tmp1_safe_receiver = tmp0_safe_receiver == null", "saved_summary_read_start", "ordinal"),
    before("var tmp_3;", "saved_summary_read_end", "ordinal"),
    before("this.preparation1__1.add_uxlh3b_k$(summary);", "summary_decoded", "ordinal"),
    before("suspendResult = loadFile(", "summary_full_fallback", "null"),
    before("var context = this.preparation1__1.build_", "summary_build_start", "null"),
    before("return new PreparedCashImport(", "summary_build_end", "null"),
])
section("FinanceTracker-business-domain.mjs", "function streamPrepareCashStatement(", "function streamPrepareCashStatement$consume", [
    ("  var digest = sha256Hex(bytes);", "  var digest = sha256Hex(bytes);\n  globalThis.ftEditFrontier.mark('capture_input_digest', null, { digest });"),
])

def amend_single(file, old, new):
    path = root / file
    text = path.read_text()
    assert text.count(old) == 1, (file, old)
    path.write_text(text.replace(old, new))

amend_single("edit-frontier-probe.mjs", "let iteration;", """let iteration;
let activeFile = null;
let firstOver = null;""")
amend_single("edit-frontier-probe.mjs", "    appendFileSync(process.env.FT_EDIT_TRACE,", """    const memory = process.memoryUsage();
    if (firstOver === null && vmHwm > 268435456 && phase !== 'natural_gc') firstOver = iteration;
    appendFileSync(process.env.FT_EDIT_TRACE,""")
amend_single("edit-frontier-probe.mjs", "...process.memoryUsage(), ...extra,", "...memory, ...extra,")
amend_single("edit-frontier-probe.mjs", "    mark(phase) { if (measuring && scenario) write(phase); },",
    """    mark(phase, file = null, extra = {}) {
        if (!measuring || !scenario) return;
        if (phase === 'file_read_start') activeFile = file;
        write(phase, { file: phase === 'capture_input_digest' ? activeFile : file, ...extra });
    },
    stopAfterRound() { return firstOver !== null && iteration > firstOver; },""")
