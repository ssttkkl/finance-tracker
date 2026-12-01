import sys
from pathlib import Path

tree = Path(sys.argv[1])
perf = tree / "compose/client-operations/perf"
library = tree / "compose/cli/build/npm/lib"

def replace(path, before, after):
    text = path.read_text()
    assert text.count(before) == 1, (path.name, before, text.count(before))
    path.write_text(text.replace(before, after))

client = library / "FinanceTracker-client-operations.mjs"
key = "function capture($this, ledger, source, prepareRows, $completion) {"
replace(client, key, key + '''
  globalThis.ftPrepareFile = source.name_1;
  globalThis.ftPrepareSample?.('file-enter');''')
key = "function capturePayload($this, file) {"
replace(client, key, key + "\n  globalThis.ftPrepareSample?.('original-capture-encode-start');")

domain = library / "FinanceTracker-business-domain.mjs"
s = domain.read_text()
a = s.index("function streamPrepareCashStatement(fileRef, filename, mediaType, lastModified, source, bytes, raw) {")
b = s.index("\nfunction ", a + 1)
f = s[a:b]
f = f.replace("  var digest = sha256Hex(bytes);", "  globalThis.ftPrepareSample?.('raw-ready');\n  var digest = sha256Hex(bytes);")
f = f.replace("  var template = ", "  globalThis.ftPrepareSample?.('segments-ready');\n  var template = ")
assert f.count("ftPrepareSample") == 2
domain.write_text(s[:a] + f + s[b:])

host = library / "host.mjs"
key = "                database.exec('COMMIT; BEGIN IMMEDIATE');"
replace(host, key, '''                globalThis.ftPrepareSample?.('checkpoint-start');
''' + key + "\n                globalThis.ftPrepareSample?.('checkpoint-return');")

bench = perf / "large-bench.mjs"
replace(bench, "        if (!legacyComparison) {\n            const [, controlCsv] = ordinaryLedgerCsv();",
    "        if (!legacyComparison && process.env.FT_PREPARE_PREFIX_ONLY !== '1') {\n            const [, controlCsv] = ordinaryLedgerCsv();")
replace(bench, "        verifyPreparedFiles(prepared, expectedFiles, 'prepare', preparationReport);", '''        verifyPreparedFiles(prepared, expectedFiles, 'prepare', preparationReport);
        if (process.env.FT_PREPARE_PREFIX_ONLY === '1') {
            assert.equal(prepared.files.length, 16);
            assert.equal(prepared.source_accounts.length, 5);
            await record('large.prepare-prefix', preparations[0], { files:16, groups:5 });
            return;
        }''')
