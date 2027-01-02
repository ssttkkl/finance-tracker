package com.finance.tracker

import com.finance.tracker.app.*
import com.finance.tracker.core.*
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*
import androidx.paging.PagingSource
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CashLedgerViewModelTest {
    @Test fun successfulImportReturnsToDefaultFiltersOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashLedgerRepository()
            val vm = CashLedgerViewModel(base, base)
            vm.initialize()
            vm.updateFilters(CashFilters(counterparty = "Cafe", confirmationStatus = "pending", hideZeroAmount = false))
            val before = vm.state.value.listRevision
            vm.reloadAfterImport()
            advanceUntilIdle()
            assertEquals(CashFilters(), vm.state.value.filters)
            assertEquals(before + 1, vm.state.value.listRevision)
            vm.reloadAfterImport()
            assertEquals(before + 2, vm.state.value.listRevision)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun failedNetworkRefreshDisablesActionsOnPreviousRows() = runTest {
        val page = FakeCashLedgerRepository().fetchCashPage(CashFilters(), startIndex = 0)
        val state = CashLedgerUiState(page = page, listLoadErrorCode = "network_unavailable")
        assertTrue(state.displayingPreviousRows)
    }

    @Test fun accountCreatedWhileRefreshingSurvivesAnOlderCatalogResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (fail in listOf(false, true)) {
                val base = FakeCashLedgerRepository()
                val old = CompletableDeferred<CashCatalog>()
                val created = Account(2, "新账户", "cash")
                val initial = CashCatalog(listOf(Account(1, "已有账户", "cash")), LedgerOptions(), CashCategoryDirectory(1, emptyList()))
                var calls = 0
                val repo = object : CashLedgerRepository by base, CashCategoryRepository by base, CashCatalogRepository {
                    override suspend fun fetchCashCatalog() = when (++calls) {
                        1 -> initial
                        2 -> old.await()
                        else -> initial.copy(accounts = listOf(created.copy(name = "已改名")))
                    }
                }
                val vm = CashLedgerViewModel(repo, repo)
                vm.initialize()
                runCurrent()
                vm.loadReferences()
                runCurrent()
                vm.adoptCreatedAccount(created)
                if (fail) old.completeExceptionally(DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE))
                else old.complete(initial)
                runCurrent()
                assertEquals(initial.accounts + created, vm.state.value.accounts)
                assertTrue(vm.state.value.accountsReady)
                assertNull(vm.state.value.referencesErrorCode)
                vm.loadReferences()
                runCurrent()
                assertEquals("已改名", vm.state.value.accounts.single().name)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun olderCatalogCannotReplaceNewDataOrReportLateErrors() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (fail in listOf(true, false)) {
                val base = FakeCashLedgerRepository()
                val first = CompletableDeferred<CashCatalog>()
                val latest = CashCatalog(listOf(Account(2, "新账户", "cash")), LedgerOptions(), CashCategoryDirectory(2, emptyList()))
                var calls = 0
                val repository = object : CashLedgerRepository by base, CashCategoryRepository by base, CashCatalogRepository {
                    override suspend fun fetchCashCatalog() = if (++calls == 1) first.await() else latest
                }
                val vm = CashLedgerViewModel(repository, repository)
                vm.initialize()
                runCurrent()
                vm.loadReferences()
                runCurrent()
                if (fail) first.completeExceptionally(DomainFailure("network_error", 0, FailureCategory.RECOVERABLE))
                else first.complete(latest.copy(accounts = emptyList()))
                runCurrent()
                assertTrue(vm.state.value.accountsReady)
                assertNull(vm.state.value.referencesErrorCode)
                assertEquals(latest.accounts, vm.state.value.accounts)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun onlineReferencesUseOneWorkspaceRequest() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val calls = mutableListOf<String>()
        val engine = io.ktor.client.engine.mock.MockEngine { request ->
            calls.add(request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("x-ft-workspace-id"))
            respond("""{"accounts":[{"id":3,"name":"零钱","type":"cash","active":true,"currencies":["CNY"]}],
                "categories":{"revision":2,"items":[{"id":"a","parent_id":null,"description":null,"name":"早餐","ancestors":[],"depth":1,"sort_order":0,"revision":2}]},
                "options":{"record_types":[],"relation_types":[{"value":"transfer_pair","label":"个人转账"}]}}""")
        }
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), engine)
        try {
            val repository = KtorFinanceRepository(api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w"))
            val vm = CashLedgerViewModel(repository, repository)
            vm.initialize()
            vm.state.first { it.accountsReady || it.referencesErrorCode != null }
            assertEquals(listOf("/api/v1/cash-ledger/catalog"), calls)
            assertEquals("零钱", vm.state.value.accounts.single().name)
            assertEquals("早餐", vm.state.value.categories.single().name)
            assertEquals("个人转账", vm.state.value.options.relationTypes.single().label)
            assertTrue(vm.state.value.accountsReady)
        } finally {
            api.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun explicitRefreshInvalidatesOnceAndReloadOnlyInvalidatesTheListing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashLedgerRepository()
            var catalogs = 0
            val repository = object : CashLedgerRepository by base, CashCategoryRepository by base, CashCatalogRepository {
                override suspend fun fetchCashCatalog(): CashCatalog {
                    catalogs++
                    return CashCatalog(emptyList(), LedgerOptions(), CashCategoryDirectory(1, emptyList()))
                }
            }
            val viewModel = CashLedgerViewModel(repository, repository)
            viewModel.updateFilters(CashFilters(counterparty = "kept filter"))
            val before = viewModel.state.value.listRevision
            viewModel.refresh()
            viewModel.refresh()
            assertTrue(viewModel.state.value.refreshingFacts)
            advanceUntilIdle()
            assertEquals(1, catalogs)
            assertFalse(viewModel.state.value.refreshingFacts)
            assertEquals(before + 1, viewModel.state.value.listRevision)
            assertEquals("kept filter", viewModel.state.value.filters.counterparty)
            viewModel.reload()
            advanceUntilIdle()
            assertEquals(1, catalogs)
            assertEquals(before + 2, viewModel.state.value.listRevision)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun unverifiedClassificationStaysBlockedUntilStrictReviewSucceeds() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashLedgerRepository()
            var submitted = 0
            var strictReviewAvailable = false
            val repository = object : CashLedgerRepository by base {
                override suspend fun classifyCashProjections(
                    ids: List<String>, projectionVersion: Long, categoryId: String?,
                ): CashClassificationResult {
                    submitted++
                    throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                }

                override suspend fun refreshCashLedgerForReview() {
                    if (!strictReviewAvailable) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                }

                override suspend fun fetchCashPage(
                    filters: CashFilters, cursor: String?, startIndex: Int?, projectionVersion: Long?,
                    limit: Int, expectedSnapshot: String?,
                ): CashPage = throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
            }
            val viewModel = CashLedgerViewModel(repository, base)
            viewModel.toggleSelection("row-1", true)
            viewModel.setSelectedCategory("food")
            viewModel.classifySelection(canWrite = true)
            advanceUntilIdle()
            assertTrue(viewModel.state.value.needsActionReview)

            viewModel.refresh()
            advanceUntilIdle()
            viewModel.loadFirstPage()
            assertEquals("network_unavailable", viewModel.state.value.listLoadErrorCode)
            viewModel.reviewActionResult()
            advanceUntilIdle()
            assertTrue(viewModel.state.value.needsActionReview)
            assertEquals("network_unavailable", viewModel.state.value.listLoadErrorCode)
            assertEquals("network_unavailable", viewModel.state.value.actionReviewErrorCode)
            viewModel.toggleSelection("row-1", true)
            viewModel.classifySelection(canWrite = true)
            advanceUntilIdle()
            assertEquals(1, submitted)

            strictReviewAvailable = true
            viewModel.reviewActionResult()
            advanceUntilIdle()
            assertFalse(viewModel.state.value.needsActionReview)
            assertNull(viewModel.state.value.listLoadErrorCode)
            assertTrue(viewModel.state.value.selectedIds.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun deletionRequiresTheSameSelectionShownInTheConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashLedgerRepository()
            var deleted = 0
            val repository = object : CashLedgerRepository by base {
                override suspend fun deleteCashProjections(
                    ids: List<String>, projectionVersion: Long,
                ): CashProjectionDeleteResult {
                    deleted++
                    return base.deleteCashProjections(ids, projectionVersion)
                }
            }
            val viewModel = CashLedgerViewModel(repository, base)
            viewModel.toggleSelection("row-1", true)
            viewModel.requestDeleteSelection(canWrite = true)
            advanceUntilIdle()
            assertEquals(1, viewModel.state.value.deleteProjectionImpact?.projectionCount)
            viewModel.toggleSelection("row-2", true)
            viewModel.confirmDeleteSelection(canWrite = true)
            advanceUntilIdle()
            assertEquals(0, deleted)
            assertEquals("projection.version_conflict", viewModel.state.value.deleteFailure?.code)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun versionResponseCannotRestartANewerListing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (filterChanged in listOf(true, false)) {
                val base = FakeCashLedgerRepository()
                val version = CompletableDeferred<Long>()
                val repo = object : CashLedgerRepository by base, CashCategoryRepository by base, CashCatalogRepository {
                    override suspend fun ledgerVersion() = version.await()
                    override suspend fun fetchCashCatalog() = CashCatalog(emptyList(), LedgerOptions(), CashCategoryDirectory(1, emptyList()))
                }
                val vm = CashLedgerViewModel(repo, repo)
                vm.loadFirstPage()
                val poll = launch { vm.pollOnce() }
                runCurrent()
                if (filterChanged) vm.updateFilters(CashFilters(counterparty = "Cafe")) else vm.reload()
                val revision = vm.state.value.listRevision
                version.complete(4L)
                poll.join()
                assertEquals(revision, vm.state.value.listRevision)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun versionResponseCannotInvalidateAReplacementPageForTheSameQuery() = runTest {
        val base = FakeCashLedgerRepository()
        val version = CompletableDeferred<Long>()
        val repository = object : CashLedgerRepository by base {
            override suspend fun ledgerVersion() = version.await()
        }
        val vm = CashLedgerViewModel(repository, base)
        vm.loadFirstPage()
        val poll = launch { vm.pollOnce() }
        runCurrent()
        base.totalRows++
        vm.loadFirstPage()
        assertEquals(base.totalRows, vm.state.value.page?.totalCount)
        version.complete(4L)
        poll.join()
        assertEquals(0, vm.state.value.listRevision)
    }

    private suspend fun CashLedgerViewModel.loadFirstPage() {
        val current = state.value
        pagingSource(current.filters, current.listRevision).load(
            PagingSource.LoadParams.Refresh(null, 20, placeholdersEnabled = true),
        )
    }

    @Test fun pollOnceReadsOnlyTheOnlineVersionOfTheVisiblePage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val base = FakeCashLedgerRepository()
            var version = 3L
            var calls = 0
            val repository = object : CashLedgerRepository by base {
                override suspend fun ledgerVersion(): Long {
                    calls++
                    return version
                }
            }
            val vm = CashLedgerViewModel(repository, base)
            vm.pollOnce()
            assertEquals(0, calls)
            vm.loadFirstPage()
            vm.pollOnce()
            assertEquals(1, calls)
            assertEquals(0, vm.state.value.listRevision)
            version++
            vm.pollOnce()
            assertEquals(2, calls)
            assertEquals(1, vm.state.value.listRevision)
            vm.pollOnce()
            assertEquals(2, calls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun newLedgerAndClearFiltersRestoreZeroAmountHiding() {
        val repository = FakeCashLedgerRepository()
        val viewModel = CashLedgerViewModel(repository, repository)

        assertTrue(viewModel.state.value.filters.hideZeroAmount)
        viewModel.updateFilters(CashFilters(hideZeroAmount = false))
        assertFalse(viewModel.state.value.filters.hideZeroAmount)
        viewModel.clearFilters()
        assertTrue(viewModel.state.value.filters.hideZeroAmount)
        assertTrue(CashLedgerViewModel(repository, repository).state.value.filters.hideZeroAmount)
    }

    @Test
    fun reportsFilterValidationErrorsWithFixedFields() {
        val logger = RecordingDiagnosticLogger()
        val repository = FakeCashLedgerRepository()
        val viewModel = CashLedgerViewModel(repository, repository, diagnostics = logger)

        viewModel.reportInvalidAmountFilter()

        assertEquals(
            listOf(
                RecordedDiagnostic(
                    DiagnosticFeature.CASH_LEDGER,
                    DiagnosticAction.VALIDATE_INPUT,
                    "invalid_filter",
                    null,
                    "InputValidationFailure",
                ),
            ),
            logger.entries,
        )
    }

    @Test
    fun initializeLoadsReferenceDataWithoutDuplicatingPagingRequests() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val accounts = CompletableDeferred<List<Account>>()
            val repository = FakeCashLedgerRepository(delayedAccounts = accounts)
            val viewModel = CashLedgerViewModel(repository, repository)

            viewModel.initialize()
            runCurrent()
            assertEquals(emptyList(), viewModel.state.value.accounts)

            accounts.complete(listOf(Account(1, "Cash", "cash")))
            advanceUntilIdle()

            assertEquals("Cash", viewModel.state.value.accounts.single().name)
            assertEquals(emptyList(), repository.pageCursors)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pagingSourceLoadsAbsoluteOrdinalsAndInvalidatesOnVersionChange() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeCashLedgerRepository()
            val source = CashProjectionPagingSource(repository, CashFilters()) { _, _ -> }
            val first = source.load(PagingSource.LoadParams.Refresh(key = null, loadSize = 2, placeholdersEnabled = true)) as PagingSource.LoadResult.Page<Int, CashProjection>
            val seek = source.load(PagingSource.LoadParams.Refresh(key = 3, loadSize = 2, placeholdersEnabled = true)) as PagingSource.LoadResult.Page<Int, CashProjection>

            assertEquals(listOf("row-0", "row-1"), first.data.map { it.projectionId })
            assertEquals(0, first.itemsBefore)
            assertEquals(3, first.itemsAfter)
            assertEquals(2, first.nextKey)
            assertEquals(listOf("row-3", "row-4"), seek.data.map { it.projectionId })
            assertEquals(3, seek.itemsBefore)
            assertEquals(0, seek.itemsAfter)
            assertEquals(1, seek.prevKey)
            assertEquals(listOf(0, 3), repository.pageIndexes)
            assertEquals(listOf<Long?>(null, 3L), repository.pageVersions)

            repository.totalRows = 96
            val lastPartialPage = source.load(
                PagingSource.LoadParams.Refresh(key = 85, loadSize = 20, placeholdersEnabled = true),
            ) as PagingSource.LoadResult.Page<Int, CashProjection>
            assertEquals(listOf("row-85", "row-86", "row-87", "row-88", "row-89", "row-90", "row-91", "row-92", "row-93", "row-94", "row-95"), lastPartialPage.data.map { it.projectionId })
            assertEquals(65, lastPartialPage.prevKey)

            repository.nextPageProjectionVersion = 4L
            val invalidatedSource = CashProjectionPagingSource(repository, CashFilters()) { _, _ -> }
            invalidatedSource.load(PagingSource.LoadParams.Refresh(key = null, loadSize = 2, placeholdersEnabled = true))
            val invalidated = invalidatedSource.load(PagingSource.LoadParams.Refresh(key = 2, loadSize = 2, placeholdersEnabled = true))
            assertTrue(invalidated is PagingSource.LoadResult.Invalid)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun filterChangesReplaceRowsAndReadOnlyUserCannotClassify() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeCashLedgerRepository()
            val viewModel = CashLedgerViewModel(repository, repository)
            viewModel.initialize()
            advanceUntilIdle()

            val filters = CashFilters(counterparty = "Market")
            viewModel.updateFilters(filters)
            advanceUntilIdle()
            viewModel.setSelectedCategory("food")
            viewModel.toggleSelection("first", selected = true)
            viewModel.classifySelection(canWrite = false)
            advanceUntilIdle()

            assertEquals(filters, viewModel.state.value.filters)
            assertNull(viewModel.state.value.page)
            assertEquals(1, viewModel.state.value.listRevision)
            assertEquals(0, repository.classificationCalls)
            assertFalse(viewModel.state.value.classifyBusy)
        } finally {
            Dispatchers.resetMain()
        }
    }


}

private class FakeCashLedgerRepository(
    private val delayedAccounts: CompletableDeferred<List<Account>>? = null,
) : CashLedgerRepository, CashCategoryRepository {
    val pageCursors = mutableListOf<String?>()
    val pageIndexes = mutableListOf<Int>()
    val pageVersions = mutableListOf<Long?>()
    val pageFilters = mutableListOf<CashFilters>()
    var classificationCalls = 0
    var nextPageProjectionVersion = 3L
    var totalRows = 5

    override suspend fun fetchCashPage(filters: CashFilters, cursor: String?, startIndex: Int?, projectionVersion: Long?, limit: Int, expectedSnapshot: String?): CashPage {
        pageCursors += cursor
        pageFilters += filters
        val index = startIndex ?: 0
        pageIndexes += index
        pageVersions += projectionVersion
        val version = if (projectionVersion == null) 3L else nextPageProjectionVersion
        val rows = (0 until totalRows).map { projection("row-$it") }.drop(index).take(limit)
        return CashPage(
            projectionVersion = version,
            items = rows,
            pageSize = rows.size,
            startIndex = index,
            totalCount = totalRows,
            itemsBefore = index,
            itemsAfter = totalRows - index - rows.size,
        )
    }

    override suspend fun fetchCashAccounts() = delayedAccounts?.await() ?: listOf(Account(1, "Cash", "cash"))
    override suspend fun fetchCashCategories() = CashCategoryDirectory(1, listOf(CashCategory("food", name = "Food")))
    override suspend fun createCashCategory(name: String, parentId: String?, description: String, expectedRevision: Long) = CashCategoryWriteResult("new", expectedRevision + 1)
    override suspend fun updateCashCategory(id: String, name: String, parentId: String?, description: String, expectedRevision: Long) = CashCategoryWriteResult(id, expectedRevision + 1)
    override suspend fun reorderCashCategory(id: String, direction: String, expectedRevision: Long, targetId: String?) = CashCategoryWriteResult(id, expectedRevision + 1)
    override suspend fun fetchCashCategoryDeletionImpact(id: String) = CashCategoryDeleteImpact(id, 1, 1, 0, 0)
    override suspend fun deleteCashCategory(id: String, impact: CashCategoryDeleteImpact) = CashCategoryDeleteResult(id, 0, impact.revision)
    override suspend fun fetchLedgerOptions() = LedgerOptions(
        recordTypes = listOf(RecordTypeOption("consumption", "消费")),
    )
    override suspend fun classifyCashProjections(ids: List<String>, projectionVersion: Long, categoryId: String?): CashClassificationResult {
        classificationCalls++
        return CashClassificationResult(projectionVersion, ids.size, ids.size, categoryId)
    }
    override suspend fun fetchCashProjectionDeleteImpact(ids: List<String>, projectionVersion: Long) =
        CashProjectionDeleteImpact(ids.size, ids.size, 0)
    override suspend fun deleteCashProjections(ids: List<String>, projectionVersion: Long) =
        CashProjectionDeleteResult(ids.size, ids.size, 0, true, projectionVersion)
    private fun projection(id: String) = CashProjection(
        projectionId = id,
        occurredAt = "2026-09-26T09:00:00Z",
        amount = "-10",
        currency = "CNY",
        economicType = "expense",
        recordId = "record-$id",
        transactionId = "record-$id",
    )

    private fun cashRecord(id: String) = CashRecord(
        id = id,
        occurredAt = "2026-09-26T09:00:00Z",
        amount = "-10",
        currency = "CNY",
        accountName = "Cash",
        recordType = "consumption",
    )
}
