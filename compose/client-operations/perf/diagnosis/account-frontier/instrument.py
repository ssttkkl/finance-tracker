from pathlib import Path
import sys
tree=Path(sys.argv[1])
perf=tree/"compose/client-operations/perf"
sources=perf/"src/jsMain/kotlin/com/finance/tracker/cli"

def edit(path,old,new):
    text=path.read_text()
    assert text.count(old)==1,(str(path),old)
    path.write_text(text.replace(old,new))

account=sources/"AccountBenchmarks.kt"
edit(account,"private suspend fun Suite.accountSnapshotBenchmarks() {","""private suspend fun Suite.accountSnapshotBenchmarks() {
    js("globalThis.ftAccountFrontier?.mark('before_login')")""")
edit(account,"    val snapshot = withClient(origin) { it.ledger(workspace).ledger.snapshot }","""    js("globalThis.ftAccountFrontier?.mark('before_preload')")
    val snapshot = withClient(origin) { it.ledger(workspace).ledger.snapshot }
    js("globalThis.ftAccountFrontier?.mark('after_preload')")""")
edit(account,'    scenario("account.selection") {','''    js("globalThis.ftAccountFrontier?.mark('directory_finished')")
    scenario("account.selection") {''')
edit(account,'''        check(value.accountId == account && value.currencies == listOf("CNY") && value.capabilities["can_update"] == true)
    }
}''','''        check(value.accountId == account && value.currencies == listOf("CNY") && value.capabilities["can_update"] == true)
    }
    js("globalThis.ftAccountFrontier?.mark('selection_finished')")
}''')
bench=sources/"RegularBenchmarks.kt"
edit(bench,"                sample.run()","""                js("globalThis.ftAccountFrontier?.start(id, iteration)")
                sample.run()""")
edit(bench,"        baselineRss = BenchmarkRuntime.beginOperationMemory()","""        js("globalThis.ftAccountFrontier?.mark('window_start')")
        baselineRss = BenchmarkRuntime.beginOperationMemory()""")
edit(bench,"            peakRss = BenchmarkRuntime.endOperationMemory()","""            peakRss = BenchmarkRuntime.endOperationMemory()
            js("globalThis.ftAccountFrontier?.mark('window_end')")""")
runtime=perf/"regular-runtime.mjs"
edit(runtime,"import { startPeakRss } from './peak-rss.mjs';","""import { startPeakRss } from './peak-rss.mjs';
import { sampleProcess } from './account-frontier-probe.mjs';""")
edit(runtime,"                    await runWorker(host, group, undefined, undefined, 'snapshot');","""                    await runWorker(host, group, undefined, undefined, 'snapshot');
                    if (group === 'account' && process.env.FT_ACCOUNT_FRONTIER) continue;""")
edit(runtime,"    const [code, signal] = await once(child, 'exit');","""    const stop = group === 'account' && section === 'snapshot' && process.env.FT_ACCOUNT_FRONTIER
        ? sampleProcess(child.pid) : () => {};
    const [code, signal] = await once(child, 'exit');
    stop();""")
host=tree/"compose/cli/npm/lib/host.mjs"
edit(host,"export function traceCashPhase(phase, count = null) {","""export function traceCashPhase(phase, count = null) {
    if (phase.startsWith('ledger_')) globalThis.ftAccountFrontier?.mark(phase);""")
