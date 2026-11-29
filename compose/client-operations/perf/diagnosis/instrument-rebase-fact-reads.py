"""Apply diagnostic scalar hooks to a disposable checkout of 67736080."""
from pathlib import Path
import hashlib
import json
import re

root = Path.cwd()
domain = root / "compose/business-domain/src/commonMain/kotlin/com/finance/tracker/business/domain"
bench = root / "compose/client-operations/perf/src/jsMain/kotlin/com/finance/tracker/cli"
perf = root / "compose/client-operations/perf"
changed = {}
sites = []


def update(path, text):
    if path not in changed:
        changed[path] = hashlib.sha256(path.read_bytes()).hexdigest() if path.exists() else None
    path.write_text(text)


def replace(path, old, new):
    text = path.read_text()
    assert text.count(old) == 1, (path, old, text.count(old))
    update(path, text.replace(old, new))


def trace(path, mnemonic, statement):
    replace(path, statement, f'    rebaseProbePhase("{mnemonic}")\n' + statement)


def retained(path, mnemonic, statement, fields):
    payload = ''.join(f'    rebaseProbeRetained("{mnemonic}.{field}", {expression})\n' for field, expression in fields.items())
    replace(path, statement, payload + statement)


update(domain / "RebaseFactReadsProbe.kt", '''package com.finance.tracker.business.domain

var cashImportRebaseFactProbe: ((String, String, String, Int) -> Unit)? = null

internal fun rebaseProbePhase(site: String) {
    cashImportRebaseFactProbe?.invoke("phase", site, "", 0)
}

internal fun rebaseProbeRetained(collection: String, count: Int) {
    cashImportRebaseFactProbe?.invoke("retained", "", collection, count)
}

internal fun <T : Collection<*>> T.rebaseObserved(site: String, collection: String, mode: String): T {
    cashImportRebaseFactProbe?.invoke(mode, site, collection, size)
    return this
}
''')

# Observe only whole-collection operators at their actual call sites. The original collections and all lambdas
# are preserved. Short-circuit operators, if ever added, must be reported separately from full scans.
operations = {
    "filter": "scan", "filterNot": "scan", "filterValues": "scan", "map": "scan", "mapNotNull": "scan",
    "flatMap": "scan", "forEach": "scan", "associate": "index", "associateBy": "index",
    "associateTo": "index", "associateByTo": "index", "groupBy": "index", "sortedBy": "sort", "sortedWith": "sort",
    "any": "upper_bound", "none": "upper_bound", "firstOrNull": "upper_bound",
}
operators = "|".join(operations)
path_pattern = r"(?:(?:source|snapshot)\.)?(?:facts|data)\."
names = r"(?:cash[A-Z]\w*|transactionRelations|accountAliases|stmtAccountMappings|statementAccountMappings|accounts)"
call = re.compile(rf"({path_pattern}({names}))\.(?P<operation>{operators})\b")
iteration = re.compile(rf"(\bin )({path_pattern}({names}))(?=\))")
names = {
    "LocalCashSourceSnapshot.kt", "LocalCashImportCandidates.kt", "LocalCashRelationContext.kt",
    "LocalCashImportOperations.kt", "LocalCashImportPreviewPreparation.kt", "LocalCashImportPreviewSnapshot.kt",
    "LocalCashImportRelationDiscovery.kt", "LocalCashImportPreviewPlan.kt", "LocalCashImportEntryWrites.kt",
    "LocalCashImportPreviewRead.kt",
    "LocalCashImportSourceWrites.kt", "LocalCashImportRelationWrites.kt", "LocalCashImportTransactionWrites.kt",
    "LocalCashImportWriteConclusion.kt", "LocalCashImportConclusion.kt", "LocalCashImportEntryEdits.kt",
    "LocalCashImportExistingValues.kt", "CashImportWriteSetEntryEdits.kt", "LocalCashImportSplitValues.kt",
}
for path in sorted(domain.glob("*.kt")):
    if path.name not in names:
        continue
    lines = path.read_text().splitlines(keepends=True)
    for lineno, line in enumerate(lines, 1):
        def observe(expression, collection, mode):
            site = f"{path.stem}:{lineno}"
            sites.append((site, collection, mode))
            return f'{expression}.rebaseObserved("{site}", "{collection}", "{mode}")'

        line = call.sub(lambda hit: observe(hit[1], hit[2], operations[hit["operation"]]) + "." + hit["operation"], line)
        # The named direct loops below have no break or non-local return. Other iterators are unobserved.
        if path.name in {"LocalCashImportCandidates.kt", "LocalCashRelationContext.kt", "LocalCashImportSourceWrites.kt"}:
            line = iteration.sub(lambda hit: hit[1] + observe(hit[2], hit[3], "scan"), line)
        lines[lineno - 1] = line
    result = "".join(lines)
    if result != path.read_text():
        update(path, result)

p = domain / "LocalCashSourceSnapshot.kt"
replace(p, "    val read = LocalCashSourceRead(snapshot.facts)", '    rebaseProbePhase("source_matching_start")\n    val read = LocalCashSourceRead(snapshot.facts)')
replace(p, "        .prepare(files, resolvedFields)", '''        .prepare(files, resolvedFields).also {
            rebaseProbeRetained("source.distinct_records_for_batch", it.records.size)
            rebaseProbeRetained("source.occurrences", it.rows.rows.size)
            rebaseProbePhase("source_matching_end")
        }''')
replace(p, 'bindings.groupBy { it.transactionId }', 'bindings.rebaseObserved("source.bindings_by_transaction", "cashSourceBindings", "index_derived").groupBy { it.transactionId }')
replace(p, ' })).groupBy { it.cashTransactionId }', ' })).rebaseObserved("source.components_by_transaction", "cashTransactionComponents", "index_derived").groupBy { it.cashTransactionId }')
replace(p, 'val direct = bindings.filter', 'val direct = bindings.rebaseObserved("source.bindings_per_file", "cashSourceBindings", "scan").filter')
replace(p, 'val byId = eligible.associateBy', 'val byId = eligible.rebaseObserved("source.eligible_by_id", "cashTransactions", "index_derived").associateBy')
replace(p, 'val byTime = eligible.mapNotNull', 'val byTime = eligible.rebaseObserved("source.eligible_times", "cashTransactions", "scan_derived").mapNotNull')
replace(p, '}.groupBy({ it.first }, { it.second })', '}.rebaseObserved("source.eligible_by_time", "cashTransactions", "index_derived").groupBy({ it.first }, { it.second })')
replace(p, '        return selected.values.map { tx ->', '''        rebaseProbeRetained("source.records_per_file", selected.size)
        rebaseProbeRetained("source.direct_ids_per_file", direct.size)
        rebaseProbeRetained("source.distinct_times_per_file", times.size)
        return selected.values.map { tx ->''')
replace(p, "            bindings.filter { it.transactionId in alive", '            bindings.rebaseObserved("source.documents_bindings", "cashSourceBindings", "scan").filter { it.transactionId in alive')

p = domain / "LocalCashImportCandidates.kt"
replace(p, '    if (query.windows.isEmpty()', '    rebaseProbePhase("discovery_candidate_lookup_start")\n    if (query.windows.isEmpty()')
replace(p, 'if (query.windows.isEmpty() && query.hardKeys.isEmpty()) return emptySet()', '''if (query.windows.isEmpty() && query.hardKeys.isEmpty()) {
        rebaseProbeRetained("discovery.candidates", 0)
        rebaseProbePhase("discovery_candidate_lookup_end")
        return emptySet()
    }''')
replace(p, '    }.associateBy { it.id }\n    val result', '    }.rebaseObserved("discovery.eligible_by_id", "cashTransactions", "index_derived").associateBy { it.id }\n    val result')
replace(p, ' in eligible.values) {', ' in eligible.values.rebaseObserved("discovery.time_windows", "cashTransactions", "scan_derived")) {')
replace(p, '        .groupBy({ it.accountId!!', '        .rebaseObserved("discovery.components_by_account", "cashTransactionComponents", "index_derived").groupBy({ it.accountId!!')
replace(p, '    return result\n}', '''    rebaseProbeRetained("discovery.candidates", result.size)
    rebaseProbeRetained("discovery.eligible", eligible.size)
    rebaseProbeRetained("discovery.hard_key_requests", query.hardKeys.size)
    rebaseProbeRetained("discovery.time_windows", query.windows.size)
    rebaseProbeRetained("discovery.decoded_platform_parents", platformKeys.size)
    rebaseProbePhase("discovery_candidate_lookup_end")
    return result
}''')

p = domain / "LocalCashRelationContext.kt"
trace(p, "relation_context_start", "    if (seedIds.any")
retained(p, "relation_context", "    return CashRelationReadContext", {
    "wanted": "wanted.size", "closed_transactions": "closure.size", "formal_transactions": "formal.size",
    "closed_components": "parts.size", "relations": "rows.size", "decision_group_edges": "groupMembers.size", "funding": "funding.size",
})
replace(p, '    return CashRelationReadContext', '    rebaseProbePhase("relation_context_before_result")\n    return CashRelationReadContext')

p = domain / "LocalCashImportBusinessPlan.kt"
for start, statement in [
    ("calculate_start", "    val (plan, sources) = localCashImportBusinessPlan("),
    ("calculate_freeze_start", "    val frozen = freezeLocalCashImportPreviewPlan(plan, workspace)"),
    ("write_set_start", "    val changes = buildLocalCashImportWriteSet(source, files"),
    ("write_set_end", "    return CalculatedImportPlan(plan, frozen, changes)"),
    ("prepare_operations_start", "    val operations = prepareOwnedLocalCashImportOperations(files, source"),
    ("prepare_operations_end", "    @Suppress(\"UNCHECKED_CAST\") val entries = choices"),
    ("preview_overlay_start", "    val preview = buildOwnedLocalCashImportPreviewSnapshot"),
    ("preview_overlay_end", "    val seeds = cashImportPreviewDiscoverySeeds(preview)"),
    ("discover_relations_start", "    val proposals = if (seeds.isEmpty())"),
    ("present_and_edit_start", "    val plan = completeLocalCashImportPreviewPlan"),
    ("present_and_edit_end", "    requireActive()\n    return LocalPreparedImportPlan"),
]:
    trace(p, start, statement)
retained(p, "prepare", '    rebaseProbePhase("prepare_operations_end")', {"operations": "operations.operations.size", "row_decisions": "operations.rows.size", "source_candidate_sets": "operations.candidateSets.size"})
retained(p, "discovery", '    rebaseProbePhase("present_and_edit_start")', {"seed_transactions": "seeds.size", "proposals": "proposals.size"})

p = domain / "LocalCashImportEntryWrites.kt"
for function, phase, body in [
    ("buildLocalCashImportEntryWrites", "entry_write", "LocalEntryWrites(source.facts, plan, changes).build()"),
]:
    replace(p, body, f'run {{ rebaseProbePhase("{phase}_start"); {body}.also {{ rebaseProbePhase("{phase}_end") }} }}')
p = domain / "LocalCashImportConclusion.kt"
trace(p, "conclusion_start", "    val values = CashImportConclusionValues(source.facts, changes)")
replace(p, '        PlanConclusion(source.facts, plan, values).writeNormalized(append)\n    }', '        PlanConclusion(source.facts, plan, values).writeNormalized(append)\n    }.also { rebaseProbePhase("conclusion_end") }')
p = domain / "LocalCashImportRecalculation.kt"
for start, statement in [
    ("actual_recalculate_enter", "    val original = conclusion()"),
    ("relation_rebind_start", "    val relations = rebindRelations"),
    ("relation_rebind_end", "    val relationInput = relations.inputJson()"),
    ("entry_rebind_start", "    val entries = rebindEntries"),
    ("entry_rebind_end", "    val input = if (entries === relations)"),
    ("final_freeze_start", "    val current = localCashImportConclusion"),
    ("actual_recalculate_return", "    return LocalCashImportRecalculation"),
]:
    trace(p, start, statement)

p = bench / "RegularBenchmarks.kt"
replace(p, '    fun recordSample(encoded: String)', '    fun recordSample(encoded: String)\n    fun rebaseProbe(kind: String, site: String, collection: String, count: Int)')
replace(p, 'internal val process:', '''internal fun rebaseProbe(kind: String, site: String, collection: String, count: Int) =
    BenchmarkRuntime.rebaseProbe(kind, site, collection, count)

internal fun rebasePhase(site: String) = rebaseProbe("phase", site, "", 0)

internal val process:''')
replace(p, "    val host = BenchmarkRuntime.startRegularHost()", '    rebasePhase("benchmark_main_enter")\n    val host = BenchmarkRuntime.startRegularHost()')
replace(p, "        val fixture = host.seed", '        rebasePhase("suite_fixture_start")\n        val fixture = host.seed')
replace(p, "        val suite = Suite", '        rebasePhase("suite_fixture_retained")\n        val suite = Suite')

p = bench / "ImportBenchmarks.kt"
replace(p, "import com.finance.tracker.client.rebaseCashImportReview", "import com.finance.tracker.client.rebaseCashImportReview\nimport com.finance.tracker.business.domain.cashImportRebaseFactProbe")
replace(p, '    scenario("import.rebase") {', '    scenario("import.rebase") {\n        recordFixture(files.fixture)')
replace(p, '            val review = withCashImport(origin) { it.mapAccounts(work, batch.batchId, batch.revision, choices, "UTC") }', '''            rebasePhase("old_review_before")
            val review = withCashImport(origin) { it.mapAccounts(work, batch.batchId, batch.revision, choices, "UTC") }
            rebasePhase("old_review_with_oracle_retained")''')
replace(p, "            val fresh = withClient(origin) { it.ledger(work).ledger.snapshot }", '''            rebasePhase("new_snapshot_before")
            val fresh = withClient(origin) { it.ledger(work).ledger.snapshot }
            rebasePhase("new_snapshot_retained")''')
replace(p, '        val rebased = measure { rebaseCashImportReview(parsed, snapshot, initial.calculation.review) {} }', '''        val requests = markRequests()
        cashImportRebaseFactProbe = ::rebaseProbe
        val rebased = try {
            measure { rebaseCashImportReview(parsed, snapshot, initial.calculation.review) {} }
        } finally {
            cashImportRebaseFactProbe = null
        }
        check(writeCount(requests) == 0)''')
replace(p, '            seedLedger(ws, files)', '            seedLedger(ws, files)\n            rebasePhase("import_ledger_seeded")')

p = perf / "regular-host.mjs"
replace(p, 'let operationMemory;', '''export function rebaseProbe(kind, site, collection, count) {
    globalThis.recordRebaseFactRead?.(kind, site, collection, count);
}

let operationMemory;''')
replace(p, '    operationMemory = startPeakRss();', '    operationMemory = startPeakRss();\n    rebaseProbe("phase", "window_start", "", 0);')
replace(p, '    return recording.readPeakBytes();', '    rebaseProbe("phase", "window_end", "", 0);\n    return recording.readPeakBytes();')

print(json.dumps({"files": {str(path.relative_to(root)): {
    "original": digest, "instrumented": hashlib.sha256(path.read_bytes()).hexdigest(),
} for path, digest in changed.items()}, "direct_sites": sites}, indent=2))
