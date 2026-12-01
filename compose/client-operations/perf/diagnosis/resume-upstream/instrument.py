import sys
from pathlib import Path

tree = Path(sys.argv[1])
backend = tree / "compose/backend/src/main/kotlin/com/finance/tracker/backend"

def replace(path, before, after):
    text = path.read_text()
    assert text.count(before) == 1, (path.name, before, text.count(before))
    path.write_text(text.replace(before, after))

def kotlin(file, before, after):
    replace(backend / f"{file}.kt", before, after)

kotlin("CashImportConfirmationService", "        val started = System.nanoTime()\n        val stages", "        ResumeUpstreamTrace.begin()\n        val started = System.nanoTime()\n        val stages")
kotlin("CashImportConfirmationService", '            serverDiagnosticLog.info("cash_import_execution', '            ResumeUpstreamTrace.finish()\n            serverDiagnosticLog.info("cash_import_execution')
kotlin("CashSqlTransaction", "try {val result=call(target,method,args);controls(actions);", "try {val result=ResumeUpstreamTrace.jdbc(method.name,text) { call(target,method,args) };controls(actions);")
kotlin("CashSqlTransaction", "try {val result=call(connection,method,args);success=true", "try {val result=ResumeUpstreamTrace.jdbc(method.name,args?.firstOrNull() as? String) { call(connection,method,args) };success=true")
kotlin("LedgerSnapshotRepository", "        categoryDirectoryRevision = categoryDirectoryRevision(),\n    )", "        categoryDirectoryRevision = categoryDirectoryRevision(),\n    ).also(ResumeUpstreamTrace::facts)")
kotlin("CashImportWriteSetSubmissionService", "                        val value = action()", "                        val value = ResumeUpstreamTrace.time(name, action)")
kotlin("CashImportWriteSetSubmissionService", "val graph = sourceRepository.readConfirmedImportSources(seeds, sources.before.cashTransactions.size)", 'val graph = ResumeUpstreamTrace.time("entries.confirmed_graph_read") { sourceRepository.readConfirmedImportSources(seeds, sources.before.cashTransactions.size) }')
kotlin("CashImportWriteSetSubmissionService", "val projections = buildCashProjections(graph.facts, graph.relations).projections", 'val projections = ResumeUpstreamTrace.time("entries.projection") { buildCashProjections(graph.facts, graph.relations).projections }')
kotlin("CashImportWriteSetSubmissionService", "val finalEntries = finishCashImportWriteSetEntries(context, sources.changes, projections, ::resolve)", 'val finalEntries = ResumeUpstreamTrace.time("entries.write") { finishCashImportWriteSetEntries(context, sources.changes, projections, ::resolve) }')
kotlin("CashImportWriteSetSubmissionService", "val facts = if (replay) LedgerSnapshotRepository(c, expectedWorkspace, database.sqlite).facts() else null", 'val facts = if (replay) ResumeUpstreamTrace.time("submit_revalidation.facts") { LedgerSnapshotRepository(c, expectedWorkspace, database.sqlite).facts() } else null')
kotlin("CashImportWriteSetSources", "val identities = resolveCashImportWriteSetSourceIdentities(context, changes)", 'val identities = ResumeUpstreamTrace.time("identity") { resolveCashImportWriteSetSourceIdentities(context, changes) }')
kotlin("CashImportWriteSetSources", "val prepared = prepareCashImportWriteSetSourceValues(changes, before, aliases)", 'val prepared = ResumeUpstreamTrace.time("normalize") { prepareCashImportWriteSetSourceValues(changes, before, aliases) }')
kotlin("CashImportWriteSetBindings", "val changes = prepareCashImportWriteSetBindings(sources.changes, sources.before, sources.aliases)", 'val changes = ResumeUpstreamTrace.time("normalize") { prepareCashImportWriteSetBindings(sources.changes, sources.before, sources.aliases) }')
kotlin("CashImportWriteSetEntries", "val facts=LedgerSnapshotRepository(context.connection,context.workspace,context.sqlite).facts()", 'val facts=ResumeUpstreamTrace.time("final_facts") { LedgerSnapshotRepository(context.connection,context.workspace,context.sqlite).facts() }')
kotlin("CashImportWriteSetEntries", "validateCashWriteSetEntryResults(expected,facts) {identifiers.getValue(it).toString()}", 'ResumeUpstreamTrace.time("validate") { validateCashWriteSetEntryResults(expected,facts) { identifiers.getValue(it).toString() } }')
kotlin("ReceiptRepository", "val summary=normalizeReceiptSummary(resultSummary);val items=normalizeReceiptResults(results)", 'ResumeUpstreamTrace.point("receipt_start")\n        val summary=ResumeUpstreamTrace.time("normalize_summary") { normalizeReceiptSummary(resultSummary) }\n        val items=ResumeUpstreamTrace.time("normalize_results") { normalizeReceiptResults(results) }\n        ResumeUpstreamTrace.receiptRows(items.size)\n        ResumeUpstreamTrace.point("receipt_normalized")')
kotlin("ReceiptRepository", "val records = items.map { item ->", 'val records = ResumeUpstreamTrace.time("construct_records") { items.map { item ->')
kotlin("ReceiptRepository", "        }\n        if (records.isNotEmpty()) sql.batchInsert(records).execute()\n        return get(owner,id)!!", '''        } }
        ResumeUpstreamTrace.point("receipt_records")
        if (records.isNotEmpty()) ResumeUpstreamTrace.time("jooq_batch") { sql.batchInsert(records).execute() }
        ResumeUpstreamTrace.point("receipt_batch_end")
        return ResumeUpstreamTrace.time("read_back") { get(owner,id)!! }.also { ResumeUpstreamTrace.point("receipt_read_back") }''')
replace(tree / "compose/client-operations/perf/large-bench.mjs", "            await run(['workspace', 'use', workspace]);", "            if (process.env.FT_RESUME_UPSTREAM_ONLY === '1') return;\n            await run(['workspace', 'use', workspace]);")
