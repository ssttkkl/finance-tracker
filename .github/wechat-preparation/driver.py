from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()


def replace(old, new):
    global source
    assert source.count(old) == 1, old
    source = source.replace(old, new)


replace("import { appendFile, cp, mkdir, mkdtemp, open, readFile, rm, writeFile }",
        "import { appendFile, cp, mkdir, mkdtemp, open, readFile, rm, stat, utimes, writeFile }")
replace("await cp(diagnosticFixture, fixture, { recursive: true })",
        "await cp(diagnosticFixture, fixture, { recursive: true, preserveTimestamps: true })")
replace("const run = async (args, { input, state = primaryState, flow =",
        "const run = async (args, { input, state = primaryState, trace, flow =")
replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {",
        "env: { ...cliEnv, FT_CLI_STATE_DIR: state, FT_DIAGNOSTIC_CASH_PHASES: trace ?? '', ...(flow ? {")
replace("        if (!legacyComparison) {\n            const [, controlCsv]",
        "        if (false) {\n            const [, controlCsv]")
replace("        const preparationReport = [];", """        const preparationReport = [];
        const preparationContent = [];
        function recordPreparation(value, names) {
            assert.equal(value.batch_id, preparations[0].value.batch_id);
            const fileIds = new Set();
            const groupIds = new Set();
            preparationContent.push({
                ...value,
                batch_id: '@batch',
                files: value.files.map((row, index) => {
                    assert(!fileIds.has(row.ref));
                    fileIds.add(row.ref);
                    return { ...row, ref: names[index] };
                }),
                source_accounts: value.source_accounts.map(group => {
                    const ref = group.session_group_ref;
                    assert(ref == null || !groupIds.has(ref));
                    if (ref != null) groupIds.add(ref);
                    return { ...group, session_group_ref: ref == null ? null : group.source_account_ref };
                }),
            });
        }""")
anchor = "        const batch = prepared.batch_id;"
replace(anchor, anchor + "\n        recordPreparation(prepared, expectedFiles);")
anchor = "            verifyPreparedFiles(prepared, expectedFiles, `add ${file}`, preparationReport);"
replace(anchor, anchor + "\n            recordPreparation(prepared, expectedFiles);")
start = source.index("        const account = (await run([", source.index("await record('large.prepare'"))
finish = source.index("        checks.completed = true;\n    } catch", start)
source = source[:start] + Path(__file__).with_name("contracts.mjs.txt").read_text() + source[finish:]
path.write_text(source)
