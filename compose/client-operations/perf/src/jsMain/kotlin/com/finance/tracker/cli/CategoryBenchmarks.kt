package com.finance.tracker.cli

import com.finance.tracker.client.CashCategoryPatch
import com.finance.tracker.client.EditCashCategory
import com.finance.tracker.client.cashCategoryDirectory
import com.finance.tracker.client.diagnosticLedgerRowStatistics
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.client.takeDiagnosticInitialLedgerRows
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive

@JsModule("node:crypto")
private external object DetachedRowsCrypto {
    fun createHash(algorithm: String): dynamic
}

internal suspend fun Suite.categoryBenchmarks() {
    val workspace = categoryWorkspace
    if (snapshotSection) {
        categoryDirectoryBenchmark(workspace)
        return
    }
    val first = fixture.firstCategory as String
    val second = fixture.secondCategory as String
    val unused = fixture.unusedCategory as String
    val rows = fixture.categoryRows
    val entries = Array(100) { rows[it].entryId as String }.toList()

    scenario("category.create") {
        val name = "Perf added category $index"
        val input = EditCashCategory(name, null, "Synthetic category description", categoryRevision(workspace))
        val value = withMaintenance(origin) { measure { it.createCategory(workspace, input) } }
        check(value.name == name && value.parentId == null && value.description == input.description)
        check(count("categories", workspace) == 1001)
        hostCall("clientFixture", "restore-created-category", workspace, value.id)
    }
    scenario("category.edit") {
        val name = "Perf renamed category $index"
        val revision = categoryRevision(workspace)
        val value = withMaintenance(origin) {
            measure { it.updateCategory(workspace, first, CashCategoryPatch(revision, name = name)) }
        }
        check(value.id == first && value.name == name && value.path == listOf(name))
        withMaintenance(origin) {
            check(it.updateCategory(workspace, first, CashCategoryPatch(categoryRevision(workspace), name = "Perf Category 0000")).id == first)
        }
    }
    scenario("category.reorder") {
        val revision = categoryRevision(workspace)
        val value = withMaintenance(origin) {
            measure { it.reorderCategory(workspace, second, "before", revision, null) }
        }
        check(value.id == second && value.sortOrder == 0)
        withMaintenance(origin) {
            check(it.reorderCategory(workspace, second, "after", categoryRevision(workspace), null).sortOrder == 1)
        }
    }
    scenario("category.delete-impact") {
        val value = withMaintenance(origin) { measure { it.categoryDeletionImpact(workspace, first) } }
        check(value.categoryId == first && value.directUsageCount > 0 && value.childCount == 0)
    }
    scenario("category.delete") {
        val original = hostCall("captureCategory", unused)
        val impact = withMaintenance(origin) { it.categoryDeletionImpact(workspace, unused) }
        check(impact.directUsageCount == 0 && impact.childCount == 0)
        val value = withMaintenance(origin) {
            measure { it.deleteCategory(workspace, unused, impact.revision, impact.categoryRevision, impact.directUsageCount) }
        }
        check(value.categoryId == unused && value.clearedTransactionCount == 0 && count("categories", workspace) == 999)
        hostCall("restoreCategory", original)
    }
    scenario("category.batch-classify") {
        val base = ledgerRevision(workspace)
        val value = withMaintenance(origin) { measure { it.categorize(workspace, entries, base, second) } }
        check(value.projectionCount == 100 && value.updatedTransactionCount == 100 &&
            value.categoryId == second && value.projectionVersion > base)
        val classifiedCount = hostCall("categoryAssignmentCount", workspace, entries.toTypedArray(), second) as Int
        check(classifiedCount == 100)
        withMaintenance(origin) {
            val restored = it.categorize(workspace, entries, value.projectionVersion, null)
            check(restored.projectionCount == 100 && restored.updatedTransactionCount == 100 && restored.categoryId == null)
        }
        val unclassifiedCount = hostCall("categoryAssignmentCount", workspace, entries.toTypedArray(), null) as Int
        check(unclassifiedCount == 100)
    }
    scenario("category.cash-delete-impact") {
        val base = ledgerRevision(workspace)
        val value = withMaintenance(origin) { measure { it.deletionImpact(workspace, entries, base) } }
        check(value.projectionCount == 100 && value.transactionCount == 100 && value.relationGroupCount == 0)
        check(count("rows", workspace) == 10000)
    }
    scenario("category.batch-delete") {
        val base = ledgerRevision(workspace)
        val value = withMaintenance(origin) { measure { it.delete(workspace, entries, base) } }
        check(value.deleted && value.projectionCount == 100 && value.transactionCount == 100 &&
            value.relationGroupCount == 0 && value.projectionVersion > base)
        check(count("rows", workspace) == 9900)
        hostCall("restoreDeletedRows", workspace, rows)
        check(count("rows", workspace) == 10000)
    }
    select(this.workspace)
}

private suspend fun Suite.categoryDirectoryBenchmark(workspace: String) {
    select(workspace)
    val sample = process.env.FT_DIAGNOSTIC_DETACHED_ROW_SAMPLE == "1"
    val tracing = process.env.FT_DIAGNOSTIC_CASH_PHASES != null
    traceCashPhase("ordinary_snapshot_load_start")
    val ledger = withClient(origin) { it.ledger(workspace).ledger }
    val snapshot = ledger.snapshot
    traceCashPhase("ordinary_snapshot_host_closed")
    check(count("categories", workspace) == 1000 && count("rows", workspace) == (if (sample) 3000 else 10000))
    val first = fixture.firstCategory as String
    val before = if (tracing) packCounts(snapshot) else emptyList()
    scenario("category.directory") {
        val value = measure { cashCategoryDirectory(snapshot) }
        check(value.items.size == 1000 && value.revision == 1L && value.items.first().id == first)
        if (index == 4) traceCashPhase("ordinary_directory_warmed")
        if (index == 34) traceCashPhase("ordinary_directory_finished")
    }
    if (!tracing) return
    check(takeDiagnosticInitialLedgerRows(ledger) == null)
    if (process.env.FT_DIAGNOSTIC_DETACHED_ROWS == "1") {
        check(before.size == 4 && before.all { it.size == 5 && it[1] == 0 &&
            it[2] > 0 && it[3] == 0 && it[4] in 1..64 })
    }
    val facts = snapshot.facts
    check(listOf(facts.cashTransactions.size, facts.cashTransactionComponents.size, facts.cashEntries.size,
        facts.cashEntryMembers.size).all { it == 3000 })
    traceCashPhase("ordinary_detached_random_start")
    for (index in listOf(4, 83, 427, 1501, 2995)) {
        val child = facts.cashEntryMembers[index].standaloneValues
        check(facts.cashEntryMembers[index].standaloneValues === child)
        check(facts.cashTransactions[index] === facts.cashTransactions[index])
        check(facts.cashEntries[index] === facts.cashEntries[index])
        check(facts.cashTransactionComponents[index] === facts.cashTransactionComponents[index])
    }
    traceCashPhase("ordinary_detached_random_finish")
    val random = packCounts(snapshot)
    traceCashPhase("ordinary_full_cash_start")
    val page = benchmarkCashFirstPage(snapshot)
    traceCashPhase("ordinary_full_cash_finish", page.items.size)
    val cash = packCounts(snapshot)
    traceCashPhase("ordinary_full_detached_encode_start")
    val digest = detachedDigest(benchmarkJson.encodeToString(snapshot))
    traceCashPhase("ordinary_full_detached_encode_finish")
    val final = packCounts(snapshot)
    if (process.env.FT_DIAGNOSTIC_DETACHED_ROWS == "1") check(final.all { it[0] == it[1] })
    traceCashPhase("ordinary_cache_reopen_start")
    val cached = withClient(origin) { it.ledger(workspace).ledger.snapshot }
    check(detachedDigest(benchmarkJson.encodeToString(cached)) == digest)
    traceCashPhase("ordinary_cache_reopen_finish")
    val result = buildJsonObject {
        put("snapshot", digest)
        put("cashPage", detachedDigest(benchmarkJson.encodeToString(page)))
        fun addCounts(name: String, values: List<List<Int>>) = putJsonArray(name) {
            for (row in values) add(kotlinx.serialization.json.JsonArray(row.map(::JsonPrimitive)))
        }
        addCounts("closed", before)
        addCounts("random", random)
        addCounts("cash", cash)
        addCounts("complete", final)
    }
    println("ORDINARY_DETACHED_PROOF " + result.toString())
}

private fun packCounts(snapshot: LedgerSnapshotDto): List<List<Int>> = snapshot.facts.run {
    listOf(cashTransactions, cashTransactionComponents, cashEntries, cashEntryMembers).map(::diagnosticLedgerRowStatistics)
}

private fun detachedDigest(text: String): String =
    DetachedRowsCrypto.createHash("sha256").update(text).digest("hex") as String

private suspend fun Suite.categoryRevision(workspace: String): Long = (hostCall("categoryRevision", workspace) as Int).toLong()

private suspend fun Suite.ledgerRevision(workspace: String): Long = (hostCall("ledgerRevision", workspace) as Int).toLong()

internal suspend fun restoreFixtureCategory(origin: String, workspace: String, id: String) {
    withMaintenance(origin) { categories ->
        val impact = categories.categoryDeletionImpact(workspace, id)
        categories.deleteCategory(workspace, id, impact.revision, impact.categoryRevision, impact.directUsageCount)
    }
}
