package com.finance.tracker

import com.finance.tracker.app.*
import com.finance.tracker.core.*
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CashCategoryViewModelTest {
    @Test
    fun changedDirectoryRequiresNewDeleteActionAndStaleUsageClosesConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashCategoryRepository()
            var reads = 0
            var writes = 0
            val repository = object : CashCategoryRepository by base {
                override suspend fun fetchCashCategories() =
                    base.fetchCashCategories().copy(revision = (++reads).toLong())
                override suspend fun fetchCashCategoryDeletionImpact(id: String) =
                    CashCategoryDeleteImpact(id, 2, 1, childCount = 0, directUsageCount = 12)
                override suspend fun deleteCashCategory(id: String, impact: CashCategoryDeleteImpact): CashCategoryDeleteResult {
                    writes++
                    throw DomainFailure("category.revision_conflict", 409, FailureCategory.RECOVERABLE)
                }
            }
            val vm = CashCategoryViewModel(repository)
            vm.load()
            advanceUntilIdle()
            vm.requestDelete(vm.state.value.directory!!.items.single(), true)
            advanceUntilIdle()
            assertNull(vm.state.value.deleting)
            assertEquals(2L, vm.state.value.directory!!.revision)
            assertEquals("category_delete_changed", vm.state.value.deleteFailure?.code)
            vm.requestDelete(vm.state.value.directory!!.items.single(), true)
            advanceUntilIdle()
            assertEquals(12, vm.state.value.deleteImpact?.directUsageCount)
            vm.confirmDelete(true)
            advanceUntilIdle()
            assertNull(vm.state.value.deleting)
            assertNull(vm.state.value.deleteImpact)
            assertEquals(3L, vm.state.value.directory!!.revision)
            vm.confirmDelete(true)
            advanceUntilIdle()
            assertEquals(1, writes)
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun conflictReadFailureNeverSubmitsTheDraftAgainstAnUnseenRevision() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashCategoryRepository()
            var reads = 0
            val writes = mutableListOf<Long>()
            val repository = object : CashCategoryRepository by base {
                override suspend fun fetchCashCategories(): CashCategoryDirectory {
                    if (++reads == 2) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                    return base.fetchCashCategories().copy(revision = reads.toLong())
                }
                override suspend fun createCashCategory(name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult {
                    writes += expectedRevision
                    if (expectedRevision == 1L) throw DomainFailure("category.revision_conflict", 409, FailureCategory.RECOVERABLE)
                    return CashCategoryWriteResult("new", 4)
                }
            }
            val vm = CashCategoryViewModel(repository)
            vm.load()
            advanceUntilIdle()
            vm.startCreate()
            vm.updateDraft(vm.state.value.draft!!.copy(name = "吃饭"))
            vm.save(true)
            advanceUntilIdle()
            vm.save(true)
            advanceUntilIdle()
            assertEquals(listOf(1L), writes)
            assertEquals(1L, vm.state.value.directory?.revision)
            assertEquals("吃饭", vm.state.value.draft?.name)
            vm.load()
            advanceUntilIdle()
            assertEquals(3L, vm.state.value.directory?.revision)
            assertEquals(listOf(1L), writes)
            vm.save(true)
            advanceUntilIdle()
            assertEquals(listOf(1L, 3L), writes)
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun staleRenameKeepsDraftAndUsesRefreshedDirectoryOnlyOnExplicitRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashCategoryRepository()
            val revisions = mutableListOf<Long>()
            val repository = object : CashCategoryRepository by base {
                override suspend fun fetchCashCategories() =
                    base.fetchCashCategories().copy(revision = if (revisions.isEmpty()) 1 else 2)
                override suspend fun updateCashCategory(id: String, name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult {
                    revisions += expectedRevision
                    if (expectedRevision == 1L) throw DomainFailure("category.revision_conflict", 409, FailureCategory.RECOVERABLE)
                    return CashCategoryWriteResult(id, 3)
                }
            }
            val vm = CashCategoryViewModel(repository)
            vm.load()
            advanceUntilIdle()
            vm.edit(vm.state.value.directory!!.items.single())
            vm.updateDraft(vm.state.value.draft!!.copy(name = "吃饭"))
            vm.save(true)
            advanceUntilIdle()
            assertEquals(listOf(1L), revisions)
            assertEquals("吃饭", vm.state.value.draft?.name)
            assertEquals("category.revision_conflict", vm.state.value.editorErrorCode)
            assertEquals(2L, vm.state.value.directory?.revision)
            vm.save(true)
            advanceUntilIdle()
            assertEquals(listOf(1L, 2L), revisions)
            assertNull(vm.state.value.draft)
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun savedCategoryDoesNotStayEditableIfDirectoryReadFails() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashCategoryRepository()
            val repository = object : CashCategoryRepository by base {
                override suspend fun fetchCashCategories(): CashCategoryDirectory {
                    if (base.createdNames.isNotEmpty()) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                    return base.fetchCashCategories()
                }
            }
            val vm = CashCategoryViewModel(repository)
            vm.load()
            advanceUntilIdle()
            vm.startCreate()
            vm.updateDraft(vm.state.value.draft!!.copy(name = "吃饭"))
            vm.save(true)
            advanceUntilIdle()
            assertNull(vm.state.value.draft)
            assertEquals("network_unavailable", vm.state.value.errorCode)
            assertEquals("food", vm.state.value.directory?.items?.single()?.id)
            assertEquals(listOf("吃饭"), base.createdNames)
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun createsCategoryThroughRepositoryAndRefreshesDirectoryState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeCashCategoryRepository()
            val viewModel = CashCategoryViewModel(repository)
            viewModel.load()
            advanceUntilIdle()
            viewModel.startCreate()
            viewModel.updateDraft(viewModel.state.value.draft!!.copy(name = "Dining"))
            viewModel.save(canWrite = true)
            advanceUntilIdle()

            assertEquals(listOf("Dining"), repository.createdNames)
            assertNull(viewModel.state.value.draft)
            assertFalse(viewModel.state.value.loading)
            assertEquals("Dining", viewModel.state.value.directory?.items?.last()?.name)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun requiresDeleteImpactBeforeConfirmingDeletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeCashCategoryRepository()
            val viewModel = CashCategoryViewModel(repository)
            viewModel.load()
            advanceUntilIdle()
            val item = viewModel.state.value.directory!!.items.single()
            viewModel.requestDelete(item, canWrite = true)
            advanceUntilIdle()

            assertNotNull(viewModel.state.value.deleteImpact)
            assertEquals(0, repository.deletedIds.size)
            viewModel.confirmDelete(canWrite = true)
            advanceUntilIdle()

            assertEquals(listOf(item.id), repository.deletedIds)
            assertNull(viewModel.state.value.deleting)
        } finally {
            Dispatchers.resetMain()
        }
    }
    @Test
    fun unknownDeletionAfterDismissalNeedsOnlineRefreshBeforeAnotherWrite() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashCategoryRepository()
            val response = CompletableDeferred<Unit>()
            var allowRefresh = false
            var writes = 0
            val repository = object : CashCategoryRepository by base {
                override suspend fun deleteCashCategory(id: String, impact: CashCategoryDeleteImpact): CashCategoryDeleteResult {
                    writes++
                    response.await()
                    throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                }
            }
            val viewModel = CashCategoryViewModel(repository, refreshFactsForReview = {
                if (!allowRefresh) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
            })
            viewModel.load()
            advanceUntilIdle()
            val item = viewModel.state.value.directory!!.items.single()
            viewModel.requestDelete(item, canWrite = true)
            advanceUntilIdle()
            viewModel.confirmDelete(canWrite = true)
            runCurrent()
            viewModel.dismissDelete()
            response.complete(Unit)
            advanceUntilIdle()
            assertTrue(viewModel.state.value.deleteFailure?.unknown == true)
            assertNull(viewModel.state.value.deleting)

            viewModel.verifyDeletion()
            advanceUntilIdle()
            assertTrue(viewModel.state.value.deleteFailure?.unknown == true)
            viewModel.requestDelete(item, canWrite = true)
            viewModel.confirmDelete(canWrite = true)
            advanceUntilIdle()
            assertEquals(1, writes)

            allowRefresh = true
            viewModel.verifyDeletion()
            advanceUntilIdle()
            assertEquals("action_facts_refreshed", viewModel.state.value.deleteFailure?.code)
        } finally {
            Dispatchers.resetMain()
        }
    }

}

private class FakeCashCategoryRepository : CashCategoryRepository {
    val createdNames = mutableListOf<String>()
    val deletedIds = mutableListOf<String>()
    private var items = listOf(CashCategory("food", name = "Food"))

    override suspend fun fetchCashCategories(): CashCategoryDirectory = CashCategoryDirectory(1, items)
    override suspend fun createCashCategory(name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult {
        createdNames += name
        val category = CashCategory("new-${createdNames.size}", parentId, name, description)
        items = items + category
        return CashCategoryWriteResult(category.id, expectedRevision + 1)
    }
    override suspend fun updateCashCategory(id: String, name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult =
        CashCategoryWriteResult(id, expectedRevision + 1)
    override suspend fun reorderCashCategory(id: String, direction: String, expectedRevision: Long, targetId: String?): CashCategoryWriteResult = CashCategoryWriteResult(id, expectedRevision + 1)
    override suspend fun fetchCashCategoryDeletionImpact(id: String): CashCategoryDeleteImpact =
        CashCategoryDeleteImpact(id, 1, 1, childCount = 0, directUsageCount = 0)
    override suspend fun deleteCashCategory(id: String, impact: CashCategoryDeleteImpact): CashCategoryDeleteResult {
        deletedIds += id
        items = items.filterNot { it.id == id }
        return CashCategoryDeleteResult(id, clearedTransactionCount = 0, revision = 2)
    }
}
