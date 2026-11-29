package com.finance.tracker.cli

import com.finance.tracker.client.CashCategoryPatch
import com.finance.tracker.client.EditCashCategory
import com.finance.tracker.client.cashCategoryDirectory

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
        if (process.env.FT_PERF_CATEGORY_RESTORE_ACTOR == "1") {
            hostCall("clientFixture", "restore-edited-category", workspace, first, categoryRevision(workspace).toString())
        } else {
            withMaintenance(origin) {
                check(it.updateCategory(workspace, first, CashCategoryPatch(categoryRevision(workspace), name = "Perf Category 0000")).id == first)
            }
        }
    }
    scenario("category.reorder") {
        val revision = categoryRevision(workspace)
        val value = withMaintenance(origin) {
            measure { it.reorderCategory(workspace, second, "before", revision, null) }
        }
        check(value.id == second && value.sortOrder == 0)
        if (process.env.FT_PERF_CATEGORY_RESTORE_ACTOR == "1") {
            hostCall("clientFixture", "restore-category-order", workspace, second, categoryRevision(workspace).toString())
        } else {
            withMaintenance(origin) {
                check(it.reorderCategory(workspace, second, "after", categoryRevision(workspace), null).sortOrder == 1)
            }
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
    val snapshot = withClient(origin) { it.ledger(workspace).ledger.snapshot }
    check(count("categories", workspace) == 1000 && count("rows", workspace) == 10000)
    val first = fixture.firstCategory as String
    scenario("category.directory") {
        val value = measure { cashCategoryDirectory(snapshot) }
        check(value.items.size == 1000 && value.revision == 1L && value.items.first().id == first)
    }
}

private suspend fun Suite.categoryRevision(workspace: String): Long = (hostCall("categoryRevision", workspace) as Int).toLong()

private suspend fun Suite.ledgerRevision(workspace: String): Long = (hostCall("ledgerRevision", workspace) as Int).toLong()

internal suspend fun restoreFixtureCategory(origin: String, workspace: String, id: String) {
    withMaintenance(origin) { categories ->
        val impact = categories.categoryDeletionImpact(workspace, id)
        categories.deleteCategory(workspace, id, impact.revision, impact.categoryRevision, impact.directUsageCount)
    }
}
