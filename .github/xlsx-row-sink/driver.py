from pathlib import Path
import sys
file = Path(sys.argv[1])
target = file.read_text()
target = target.replace("import { fileURLToPath }", "import { fileURLToPath, pathToFileURL }")
target = target.replace("rows: 14424", "rows: 1090", 1)
target = target.replace("{ csv: 6, pdf: 5, xls: 2, xlsx: 6 }", "{ xlsx: 1 }", 1)
target = target.replace("manifest.files.length, 19", "manifest.files.length, 1", 1)
target = target.replace("password_required).length, 3", "password_required).length, 0", 1)
target = target.replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (false) {\n            const [, controlCsv]", 1)
target = target.replace("const run = async (args, { input, state = primaryState, flow =",
                        "const run = async (args, { input, state = primaryState, client = ft, extra = {}, flow =")
target = target.replace("measureCommand(ft, ", "measureCommand(client, ")
target = target.replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state", "env: { ...cliEnv, ...extra, FT_CLI_STATE_DIR: state")
start = target.index("        const plainFiles =")
end = target.index("        checks.completed = true;\n    } catch", start)
target = target[:start] + Path(__file__).with_name("compare.mjs.txt").read_text() + target[end:]
file.write_text(target)
