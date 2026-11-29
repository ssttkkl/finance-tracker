import sys
from pathlib import Path

directory = Path(sys.argv[1])
path = directory / "large-bench.mjs"
source = path.read_text()
source = source.replace("import assert from 'node:assert/strict';",
                        "import assert from 'node:assert/strict';\nimport { DatabaseSync } from 'node:sqlite';")
source = source.replace("import { fileURLToPath }", "import { fileURLToPath, pathToFileURL }")
source = source.replace("const run = async (args, { input, state = primaryState, flow =",
                        "const run = async (args, { input, state = primaryState, client = ft, trace = false, beforeSubmit, flow =")
source = source.replace("requestFlow = { id: flow, concurrent, beginRss:", "requestFlow = { id: flow, concurrent, beforeSubmit, beginRss:")
source = source.replace("env: { ...cliEnv, FT_CLI_STATE_DIR: state, ...(flow ? {",
                        """env: { ...cliEnv, FT_CLI_STATE_DIR: state,
                        ...(trace ? { FT_FROZEN_WINDOW_TRACE: join(evidenceDir, label + '.frozen-window.jsonl') } : {}),
                        ...(flow ? {""")
source = source.replace("await measureCommand(ft,", "await measureCommand(client,")
start = source.index("        const diagnosticFixture =")
stop = source.index("        const keyPath =", start)
source = source[:start] + source[stop:]
start = source.index("            const cancellable = await prepareControl('cancel');")
end = source.index("        checks.completed = true;\n    } catch", start)
source = source[:start] + Path(__file__).with_name("compare.mjs.txt").read_text() + source[end:]
path.write_text(source)

request = directory / "large-support.mjs"
source = request.read_text().replace("import {", "import { createHash } from 'node:crypto';\nimport {", 1)
source = source.replace("""            observation.events = [];
        }""","""            observation.events = [];
            flow?.beforeSubmit?.();
            const digest = createHash('sha256');
            incoming.on('data', chunk => digest.update(chunk));
            incoming.on('end', () => { observation.sha256 = digest.digest('hex'); });
        }""", 1)
request.write_text(source)
