from pathlib import Path
import sys

root = Path(sys.argv[1])
perf = root / "compose/client-operations/perf"
kotlin = perf / "src/jsMain/kotlin/com/finance/tracker/cli"

def edit(path, old, new):
    text = path.read_text()
    if text.count(old) != 1:
        raise ValueError(f"{path}: expected one match for {old!r}, found {text.count(old)}")
    path.write_text(text.replace(old, new))

edit(kotlin / "RegularBenchmarks.kt", "                sample.run()", """                js("globalThis.ftEditFrontier.start(id, iteration)")
                sample.run()
                js("globalThis.ftEditFrontier.mark('assertions_and_cancel_done')")""")
edit(kotlin / "RegularBenchmarks.kt", "        baselineRss = BenchmarkRuntime.beginOperationMemory()", """        js("globalThis.ftEditFrontier.mark('measurement_start')")
        baselineRss = BenchmarkRuntime.beginOperationMemory()""")
edit(kotlin / "RegularBenchmarks.kt", "            peakRss = BenchmarkRuntime.endOperationMemory()", """            peakRss = BenchmarkRuntime.endOperationMemory()
            js("globalThis.ftEditFrontier.mark('measurement_end')")""")
edit(kotlin / "ImportBenchmarks.kt", "    imports.prepare(workspace, names.map { statements.source(it) })", """    js("globalThis.ftEditFrontier.mark('prepare_start')")
    imports.prepare(workspace, names.map { statements.source(it) }).also {
        js("globalThis.ftEditFrontier.mark('prepare_return')")
    }""")
edit(kotlin / "ImportBenchmarks.kt", "    withCashImport(origin) { it.cancel(workspace, batch.batchId, batch.revision) }", """    js("globalThis.ftEditFrontier.mark('cancel_start')")
    withCashImport(origin) { it.cancel(workspace, batch.batchId, batch.revision) }
    js("globalThis.ftEditFrontier.mark('cancel_return')")""")
edit(kotlin / "ImportBenchmarks.kt", "    if (includeReadScenarios) {\n        val ws = checkNotNull(prepared.workspace)", """    if (process.env.FT_EDIT_FRONTIER == "1") {
        val ws = checkNotNull(prepared.workspace)
        val work = ws.id as String
        when (process.env.FT_PERF_SHARED_SECTION as String) {
            "prefill", "audit" -> {
                val ledger = withClient(origin) { it.ledger(work) }
                check(ledger.offline == (process.env.FT_PERF_SHARED_SECTION == "audit"))
                val snapshot = ledger.ledger.snapshot
                check(snapshot.facts.cashTransactions.size == 3000)
                val text = benchmarkJson.encodeToString(LedgerSnapshotDto.serializer(), snapshot)
                val digest = js("globalThis.ftEditFrontier.digest(text)") as String
                hostCall("frontierDigest", snapshot.ledgerSeq, digest)
            }
            "operations" -> editingBenchmarks(ImportWorkspace(work, ws.name as String, ws.account as String), files)
            else -> error("Unknown edit frontier worker")
        }
        return
    }
    if (includeReadScenarios) {
        val ws = checkNotNull(prepared.workspace)""")

edit(perf / "regular-host.mjs", "    let dropResponse;", """    let dropResponse;
    let frontierOffline = false;
    let frontierAuthority;
    let frontierAudits = 0;""")
edit(perf / "regular-host.mjs", "        requests.push(entry);", """        requests.push(entry);
        if (frontierOffline) {
            incoming.socket.destroy();
            return;
        }""")
edit(perf / "regular-host.mjs", "            requestMark() { return requests.length; },", """            requestMark() { return requests.length; },
            frontierOffline(value) { frontierOffline = value; },
            frontierDigest(sequence, digest) {
                if (!/^[0-9a-f]{64}$/.test(digest)) throw new Error('Invalid digest');
                const value = sequence + ':' + digest;
                if (frontierAuthority === undefined) frontierAuthority = value;
                if (frontierAuthority !== value) throw new Error('Authority differs between arms');
                if (frontierOffline) frontierAudits++;
            },
            frontierProof() { return { authority: frontierAuthority, audits: frontierAudits }; },""")
edit(perf / "regular-runtime.mjs", "import { appendFileSync } from 'node:fs';", """import { appendFileSync, cpSync, rmSync } from 'node:fs';""")
edit(perf / "regular-runtime.mjs", """                    await runWorker(host, group, undefined, undefined, 'fixture');""", """                    await runWorker(host, group, undefined, undefined, 'fixture');
                    if (process.env.FT_EDIT_FRONTIER === '1') {
                        await runEditFrontier(host, group);
                        continue;
                    }""")
edit(perf / "regular-runtime.mjs", "async function runWorker(host, group, scenario, clientFixture, section = 'operations') {", """async function runEditFrontier(host, group) {
    const root = host.configuration().root;
    const state = join(root, 'state-owner');
    const cold = join(root, 'edit-cold');
    const warm = join(root, 'edit-warm');
    const output = process.env.FT_PERF_ARTIFACTS;
    const route = '/api/v1/ledger/snapshot/pages';
    cpSync(state, cold, { recursive: true });
    const prefill = host.requestMark();
    await runWorker(host, group, undefined, undefined, 'prefill');
    if (host.requestCount(prefill, 'GET', route) < 1) throw new Error('Prefill failed to obtain a new authority');
    cpSync(state, warm, { recursive: true });
    const arms = [];
    for (const arm of ['cold-1', 'warm-1', 'warm-2', 'cold-2']) {
        rmSync(state, { recursive: true });
        cpSync(arm.startsWith('cold') ? cold : warm, state, { recursive: true });
        const mark = host.requestMark();
        await runWorker(host, group, undefined, undefined, 'operations', {
            FT_EDIT_ARM: arm,
            FT_PERF_EVENTS: join(output, arm + '-samples.jsonl'),
        });
        const pages = host.requestCount(mark, 'GET', route);
        if (arm.startsWith('cold') ? pages < 1 : pages !== 0) throw new Error('Unexpected snapshot traffic in ' + arm);
        if (host.writeCount(mark) !== 0) throw new Error('Unexpected remote business changes in ' + arm);
        arms.push({ arm, pages });
        host.frontierOffline(true);
        try { await runWorker(host, group, undefined, undefined, 'audit'); }
        finally { host.frontierOffline(false); }
    }
    const proof = host.frontierProof();
    if (proof.audits !== 4) throw new Error('Missing independent offline checks');
    appendFileSync(join(output, 'identity.json'), JSON.stringify({ arms, ...proof }));
}

async function runWorker(host, group, scenario, clientFixture, section = 'operations', extra = {}) {""")
edit(perf / "regular-runtime.mjs", "            FT_PERF_SHARED_SECTION: section,", """            FT_PERF_SHARED_SECTION: section,
            ...extra,""")

edit(root / "compose/cli/npm/lib/host.mjs", "export function traceCashPhase(phase, count = null) {", """export function traceCashPhase(phase, count = null) {
    if (phase.startsWith('ledger_')) globalThis.ftEditFrontier?.mark(phase);""")
edit(root / "compose/cli/src/jsMain/kotlin/com/finance/tracker/cli/NodeHost.kt",
     "        database.writeLedgerSnapshot(slot, meta, cursorFactory, accounts?.let { it::text }, preparation)",
     """        js("globalThis.ftEditFrontier.mark('ledger_publish_start')")
        database.writeLedgerSnapshot(slot, meta, cursorFactory, accounts?.let { it::text }, preparation)
        js("globalThis.ftEditFrontier.mark('ledger_publish_end')")""")
