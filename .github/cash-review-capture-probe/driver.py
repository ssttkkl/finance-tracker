from pathlib import Path
import sys

path = Path(sys.argv[1])
code = path.read_text()
code = code.replace("import { availableParallelism", "import { DatabaseSync } from 'node:sqlite';\nimport { availableParallelism")
code = code.replace("const expected = { rows: 14424, posted: 12724, duplicates: 1700, relations: 2995, missingIds: 6 };",
                    "const expected = { rows: 295, posted: 262, duplicates: 32, relations: 129, missingIds: 1 };")
code = code.replace("{ csv: 6, pdf: 5, xls: 2, xlsx: 6 }", "{ csv: 3, xls: 1 }")
code = code.replace("manifest.files.length, 19", "manifest.files.length, 4")
code = code.replace("password_required).length, 3", "password_required).length, 0")
code = code.replace("prepared.files.length, 19", "prepared.files.length, 4")
code = code.replace("assert.equal(prepared.source_accounts.length, 8);", "")
code = code.replace("verifyPreparedFiles(prepared, expectedFiles, 'prepare', preparationReport);", """
        const badName = 'alipay-bad.csv';
        const badFile = prepared.files.find(file => file.name === badName);
        assert.deepEqual([badFile?.status, badFile?.code], ['failed', 'statement_unreadable']);
        checks.badSource = { name: badName, code: badFile.code };
        verifyPreparedFiles({ ...prepared, files: prepared.files.filter(file => file.name !== badName) },
            expectedFiles.filter(name => name !== badName), 'prepare', preparationReport);""")
code = code.replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (false) {\n            const [, controlCsv]", 1)
code = code.replace("const run = async (args, { input, state = primaryState, flow =",
                    "const run = async (args, { input, state = primaryState, client = ft, trace, flow =")
code = code.replace("await measureCommand(ft, [...args", "await measureCommand(client, [...args")
code = code.replace("collectGc: !diagnosticInstall && args[0] === 'import' && args[1] === 'review',", "collectGc: false,")
code = code.replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {",
                    "env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(trace ? { FT_DIAGNOSTIC_CASH_PHASES: trace } : {}), ...(flow ? {")
code = code.replace("NODE_OPTIONS: `--import=${new URL('./client-request-clock.mjs', import.meta.url).href}`,",
                    """NODE_OPTIONS: [`--import=${new URL('./client-request-clock.mjs', import.meta.url).href}`,
                            ...(flow === 'review' ? [`--import=${pathToFileURL(process.env.FT_DIAGNOSTIC_REVIEW_CLOCK).href}`] : [])].join(' '),
                        FT_DIAGNOSTIC_REVIEW_EPOCH: String(reviewEpoch),""")
code = code.replace("        let sequence = 0;", "        let sequence = 0;\n        const reviewEpoch = Date.now();")
start = code.index("        const reviewStart = observed.length;")
stop = code.index("        checks.completed = true;\n    } catch", start)
code = code[:start] + Path(__file__).with_name("comparison.mjs.txt").read_text() + code[stop:]
assert "client = ft, trace, flow" in code and "FT_DIAGNOSTIC_CASH_PHASES: trace" in code
assert "collectGc: false," in code and "await measureCommand(client" in code
path.write_text(code)
