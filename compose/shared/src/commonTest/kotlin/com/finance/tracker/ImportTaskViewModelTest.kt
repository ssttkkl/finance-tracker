package com.finance.tracker

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.data.*
import com.finance.tracker.presentation.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import androidx.paging.PagingSource
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ImportTaskViewModelTest {
    @Test fun reopeningAReceiptAfterNetworkFailureDoesNotResubmit() = runTest { task { vm, repo, store ->
        store.pointer = ImportRecoveryPointer.Receipt("receipt1")
        repo.receiptFailure = DomainFailure("request_failed", 503, FailureCategory.RECOVERABLE)
        vm.restore(); advanceUntilIdle()
        assertEquals("receipt1", vm.state.value.receiptToFetch)
        repo.receiptFailure = null
        vm.refresh(); advanceUntilIdle()
        assertEquals("receipt1", vm.state.value.receipt?.receiptId)
        assertNull(vm.state.value.receiptToFetch)
        assertTrue(repo.confirmations.isEmpty())
    } }

    @Test fun confirmationWaitsForTheReceiptPointer() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) { entered.complete(Unit); release.await() } }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); entered.await()
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
        assertTrue(store.pointer is ImportRecoveryPointer.Submission)
        assertEquals(0, repo.confirmationCompletions)
        release.complete(Unit); advanceUntilIdle()
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertEquals(1, repo.confirmationCompletions)
        assertNull(vm.state.value.internalFailure)
    } }

    @Test fun retryAfterLocalReceiptWriteFailureSavesItBeforeReadingCounts() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt().copy(needsAttentionCount = null, pendingItemCount = null)
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) {
            throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
        } }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); advanceUntilIdle()
        assertTrue(vm.state.value.receiptSaveFailed)
        assertEquals(repo.confirmationReceipt, vm.state.value.receipt)
        assertTrue(store.pointer is ImportRecoveryPointer.Submission)
        assertEquals(0, repo.pendingReads)
        store.beforeSave = {}
        vm.refresh(); advanceUntilIdle()
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertNull(vm.state.value.errorCode)
        assertEquals(0L, vm.state.value.receipt?.pendingItemCount)
        assertEquals(1, repo.pendingReads)
        assertEquals(1, repo.confirmations.size)
    } }

    @Test fun retryAfterLocalReceiptWriteFailureDoesNotReadKnownCounts() = runTest { task { vm, repo, store ->
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) {
            throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
        } }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); advanceUntilIdle()
        assertTrue(vm.state.value.receiptSaveFailed)
        store.beforeSave = {}
        vm.refresh(); advanceUntilIdle()
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertNull(vm.state.value.errorCode)
        assertEquals(0, repo.pendingReads)
        assertEquals(1, repo.confirmations.size)
    } }

    @Test fun acceptedFileIssueIsNotMaskedByAnUnneededSessionSave() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle()
        var writes = 0
        store.beforeSave = {
            if (++writes == 1) throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
        }
        val issue = ImportIssue("statement_unreadable", "请重新选择文件", null, "file", "reselect_file")
        val failed = ImportContextFile("ref", "slot", "one.csv", null, "failed", 0, listOf(issue), true)
        repo.uploadHandler = { _, _, progress ->
            repo.current = repo.current.copy(revision = 4, files = listOf(failed))
            progress(repo.current)
            ImportUploadBatch(repo.current, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("slot", taskFile())))
        advanceUntilIdle()
        assertEquals(failed, vm.state.value.context?.files?.single())
        assertTrue(vm.state.value.localFileFailures.isEmpty())
        assertTrue(vm.state.value.unprocessedFileRefs.isEmpty())
        assertEquals(0, writes)
        assertEquals(1, repo.uploadCalls.size)
        assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
    } }

    @Test fun failedReceiptDeliveryKeepsSuccessAndTheOriginalSubmission() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt()
        val bug = IllegalStateException("recovery save failed")
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) throw bug }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); advanceUntilIdle()
        assertEquals(repo.confirmationReceipt, vm.state.value.receipt)
        assertEquals(ImportSubmissionState.COMPLETE, vm.state.value.submission)
        assertSame(bug, vm.state.value.internalFailure)
        assertTrue(store.pointer is ImportRecoveryPointer.Submission)
        assertEquals(0, repo.confirmationCompletions)
        assertEquals(1, repo.confirmations.size)
        vm.confirm(); vm.retryOriginal(); advanceUntilIdle()
        assertEquals(1, repo.confirmations.size)
    } }

    @Test fun originalSubmissionRecoveryDeliversTheReceiptBeforeReturning() = runTest { task { vm, repo, store ->
        val command = ImportFrozenCommand(TASK_PLAN, 3, "original")
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, command)
        repo.resolutions.add(ImportResolveResult("committed", taskReceipt()))
        repo.afterResolutionDelivery = {
            assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
            assertEquals(taskReceipt(), vm.state.value.receipt)
        }
        vm.restore(); advanceUntilIdle()
        assertEquals(listOf(TASK_PLAN to "original"), repo.resolveCalls)
        assertEquals(1, repo.resolutionCompletions)
        assertNull(vm.state.value.frozenCommand)
        assertNull(vm.state.value.internalFailure)
    } }

    @Test fun repeatedDeliverySavesTheSameReceiptWithoutRepeatingTheConfirmation() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt()
        repo.deliverTwice = true
        var deliveries = 0
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) deliveries++ }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); advanceUntilIdle()
        assertEquals(2, deliveries)
        assertEquals(1, repo.confirmations.size)
        assertEquals(1, repo.confirmationCompletions)
        assertEquals(repo.confirmationReceipt, vm.state.value.receipt)
        assertNull(vm.state.value.internalFailure)
    } }

    @Test fun malformedReceiptCannotClearAnUnresolvedCommand() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt().copy(operationKind = "account_create")
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); advanceUntilIdle()
        assertNull(vm.state.value.receipt)
        assertNotNull(vm.state.value.frozenCommand)
        assertTrue(store.pointer is ImportRecoveryPointer.Submission)
        assertEquals(0, repo.confirmationCompletions)
        assertNotNull(vm.state.value.internalFailure)
        assertEquals(1, repo.confirmations.size)
    } }

    @Test fun detachDuringReceiptDeliveryDoesNotPublishToAnotherTask() = runTest { task { vm, repo, store ->
        repo.confirmationReceipt = taskReceipt()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        store.beforeSave = { if (it is ImportRecoveryPointer.Receipt) { entered.complete(Unit); withContext(NonCancellable) { release.await() } } }
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.confirm(); entered.await()
        vm.detach(); release.complete(Unit); advanceUntilIdle()
        assertEquals(0, repo.confirmationCompletions)
        assertNull(vm.state.value.receipt)
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertEquals(1, repo.confirmations.size)
    } }

    @Test fun uploadBugStopsQueueAndKeepsOriginalCause() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val bug = IllegalStateException("mapping bug")
        repo.uploadHandler = { _, _, _ -> throw bug }
        vm.upload((1..6).map { ImportUpload("bug-$it", taskFile()) })
        advanceUntilIdle()
        assertTrue(repo.uploadCalls.size <= 3)
        assertSame(bug, vm.state.value.internalFailure)
        assertTrue(vm.state.value.localFileFailures.isEmpty())
        assertFalse(vm.state.value.canAddFiles)
    } }

    @Test fun uploadBugStopsQueueWithoutLosingAcceptedContext() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val bug = IllegalStateException("upload failed after progress")
        repo.uploadHandler = { _, _, progress -> progress(repo.current); throw bug }
        vm.upload((1..6).map { ImportUpload("bug-$it", taskFile()) })
        advanceUntilIdle()
        assertSame(bug, vm.state.value.internalFailure)
        assertEquals(repo.current.sessionId, vm.state.value.context?.sessionId)
        assertTrue(vm.state.value.localFileFailures.isEmpty())
    } }
    @Test fun explicitRestartDiscardsOldEntryTargetBeforeRebuildingTheCurrentPlan() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.loadDetail("one"); advanceUntilIdle()
        vm.editEntry(ImportEntryChoice("ie_whole", StructuredObject(mapOf("note" to StructuredText("old target")))))
        vm.preview(); advanceUntilIdle()
        assertTrue(vm.state.value.choices.entries.isNotEmpty())
        repo.previewFailure = DomainFailure("plan_changed", 409, FailureCategory.RECOVERABLE)
        vm.preview(); advanceUntilIdle()
        assertTrue(vm.state.value.needsContextRefresh)
        repo.previewFailure = null
        vm.restartPreview(); advanceUntilIdle()
        assertTrue(assertNotNull(repo.lastChoices).entries.isEmpty())
        assertTrue(vm.state.value.choices.entries.isEmpty())
        assertTrue(vm.state.value.canConfirm)
    } }

    @Test fun workerFailureRetriesTheSameUnpublishedChoices() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.loadDetail("one"); advanceUntilIdle()
        vm.editEntry(ImportEntryChoice("ie_whole", StructuredObject(mapOf("note" to StructuredText("keep this edit")))))
        val original = vm.state.value.choices
        assertTrue(original.entries.isNotEmpty())
        repo.previewFailure = DomainFailure("cash_import_worker_failed", 0, FailureCategory.RECOVERABLE)
        vm.preview(); advanceUntilIdle()
        assertFalse(vm.state.value.canConfirm)
        assertEquals(original, vm.state.value.choices)
        assertTrue(repo.confirmations.isEmpty())

        repo.previewFailure = null
        vm.restartPreview(); advanceUntilIdle()
        assertEquals(original, repo.lastChoices)
        assertTrue(vm.state.value.canConfirm)
    } }

    @Test fun explicitPendingPageFailureBlocksConfirmationUntilItIsLoaded() = runTest { task { vm, repo, _ ->
        repo.pendingCount = 1
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.selectReviewFilter("pending")
        assertEquals("pending", vm.state.value.filter)
        repo.pageFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        val source = CashImportItemsPagingSource(repo, TASK_PLAN, "pending") { vm.markItemsLoaded(TASK_PLAN, "pending") }
        assertTrue(source.load(PagingSource.LoadParams.Refresh(0, 20, true)) is PagingSource.LoadResult.Error)
        assertFalse(vm.state.value.itemsInitialized)
        assertFalse(vm.state.value.canConfirm)
        vm.confirm(); advanceUntilIdle()
        assertTrue(repo.confirmations.isEmpty())
        repo.pageFailure = null
        repo.pages.add(ImportItemPage(listOf(taskItem("pending-page")), null))
        assertTrue(source.load(PagingSource.LoadParams.Refresh(0, 20, true)) is PagingSource.LoadResult.Page)
        assertTrue(vm.state.value.canConfirm)
        assertTrue(vm.state.value.details.isEmpty())
    } }

    @Test fun previewAndRestoreDefaultToAll() = runTest { task { vm, repo, store ->
        repo.pendingCount = 1
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        assertEquals("all", vm.state.value.filter)
        assertFalse(vm.state.value.itemsInitialized)
        assertTrue(repo.pageCalls.isEmpty())
        val restored = CashImportTaskViewModel(repo, store)
        restored.restore(); advanceUntilIdle()
        assertEquals("all", restored.state.value.filter)
        assertFalse(restored.state.value.itemsInitialized)
        repo.pages.add(ImportItemPage(listOf(taskItem("pending-page")), null))
        val source = CashImportItemsPagingSource(repo, TASK_PLAN, "all") { vm.markItemsLoaded(TASK_PLAN, "all") }
        val result = source.load(PagingSource.LoadParams.Refresh(0, 20, true)) as PagingSource.LoadResult.Page
        assertEquals(listOf("pending-page"), result.data.map { it.itemId })
        assertTrue(vm.state.value.itemsInitialized)
        assertEquals(listOf<Pair<String?, String>>(null to "all"), repo.pageCalls)
        assertTrue(vm.state.value.details.isEmpty())
    } }

    @Test fun aClosedSessionCannotConfirmAfterTheFirstPreviewPage() = runTest {
        for ((code, status) in listOf("import_batch_expired" to 410, "import_batch_not_found" to 404,
            "import_batch_already_committed" to 409)) task { vm, repo, _ ->
            repo.pendingCount = 2
            vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
            vm.selectReviewFilter("pending")
            vm.markItemsLoaded(TASK_PLAN, "pending")
            assertTrue(vm.state.value.canConfirm)
            repo.pageFailure = DomainFailure(code, status, FailureCategory.RECOVERABLE)
            val source = CashImportItemsPagingSource(repo, TASK_PLAN, "pending", onFailure = vm::pageFailed)
            assertTrue(source.load(PagingSource.LoadParams.Append(1, 1, true)) is PagingSource.LoadResult.Error)
            assertFalse(vm.state.value.canConfirm)
            assertEquals(code, vm.state.value.errorCode)
            assertNull(vm.state.value.internalFailure)
            val taskId = vm.state.value.taskId
            if (status == 409) repo.cancelFailure = repo.pageFailure
            vm.cancel(); advanceUntilIdle()
            assertEquals(taskId, vm.state.value.cancelledTaskId)
        }
    }

    @Test fun invalidatedPageRequiresANewPlanAndAStaleFilterCannotUnlockIt() = runTest { task { vm, repo, _ ->
        repo.pendingCount = 2
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        vm.selectReviewFilter("pending")
        vm.markItemsLoaded(TASK_PLAN, "pending")
        assertTrue(vm.state.value.canConfirm)
        repo.pageFailure = DomainFailure("plan_changed", 409, FailureCategory.RECOVERABLE)
        val source = CashImportItemsPagingSource(repo, TASK_PLAN, "pending", onFailure = vm::pageFailed)
        assertTrue(source.load(PagingSource.LoadParams.Append(1, 1, true)) is PagingSource.LoadResult.Error)
        assertFalse(vm.state.value.canConfirm)
        assertTrue(vm.state.value.needsContextRefresh)
        assertNull(vm.state.value.internalFailure)
        repo.pageFailure = null
        vm.restartPreview(); advanceUntilIdle()
        vm.selectReviewFilter("all")
        vm.markItemsLoaded(TASK_PLAN, "pending")
        assertFalse(vm.state.value.itemsInitialized)
    } }

    @Test fun importItemsPagingSourceLoadsAbsolutePageWithFilteredPlaceholderCounts() = runTest {
        val repo = TaskRepository()
        val items = (0 until 20).map { taskItem("pending-$it") }
        repo.pages.add(ImportItemPage(items, null, startIndex = 40, totalCount = 100))
        var pageLoaded = false
        val source = CashImportItemsPagingSource(repo, TASK_PLAN, "pending") { pageLoaded = true }
        val result = source.load(PagingSource.LoadParams.Refresh(40, 20, true)) as PagingSource.LoadResult.Page
        assertTrue(pageLoaded)
        assertEquals(40, result.itemsBefore)
        assertEquals(20, result.prevKey)
        assertEquals(60, result.nextKey)
        assertEquals(20, result.data.size)
        assertEquals(40, result.itemsAfter)
        assertEquals(listOf<Triple<Int?, Int, String>>(Triple(40, 20, "pending")), repo.indexedCalls)
    }

    @Test fun definiteRollbackCanCancelOnlyAfterServerAndLocalRecoveryClear() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("commit_failed", 503, FailureCategory.RECOVERABLE, commitState = "not_committed") }
        vm.confirm(); advanceUntilIdle()
        assertEquals(ImportSubmissionState.RETRY_ORIGINAL, vm.state.value.submission)
        val taskId = vm.state.value.taskId
        vm.cancel(); advanceUntilIdle()
        assertEquals(1, repo.cancelCalls)
        assertNull(store.pointer)
        assertNull(vm.state.value.frozenCommand)
        assertNotEquals(taskId, vm.state.value.taskId)
        assertEquals(taskId, vm.state.value.cancelledTaskId)
    } }

    @Test fun resolveRetryOriginalAlsoAllowsCancellingRecoveredFrozenRequest() = runTest { task { vm, repo, store ->
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, ImportFrozenCommand(TASK_PLAN, 2, "original"))
        repo.resolutions.add(ImportResolveResult("retry_original", null))
        vm.restore(); advanceUntilIdle()
        vm.cancel(); advanceUntilIdle()
        assertEquals(1, repo.cancelCalls)
        assertNull(store.pointer)
        assertTrue(repo.confirmations.isEmpty())
    } }

    @Test fun lostCancellationAfterDefiniteRollbackRetainsOriginalSubmissionUntilResolved() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("commit_failed", 503, FailureCategory.RECOVERABLE, commitState = "not_committed") }
        vm.confirm(); advanceUntilIdle()
        val pointer = store.pointer
        repo.failCancel = true
        vm.cancel(); advanceUntilIdle()
        assertEquals(1, repo.cancelCalls)
        assertEquals(pointer, store.pointer)
        assertEquals(ImportSubmissionState.UNKNOWN, vm.state.value.submission)
        assertNull(vm.state.value.cancelledTaskId)
        repo.resolutions.add(ImportResolveResult("not_committed", null))
        vm.resolve(); advanceUntilIdle()
        assertEquals("cancelled", vm.state.value.context?.state)
        assertNotNull(store.pointer)
        repo.failCancel = false
        vm.cancel(); advanceUntilIdle()
        assertNull(store.pointer)
    } }

    @Test fun concurrentCommitWinningCancellationRetainsOriginalThenPublishesActualReceipt() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("commit_failed", 503, FailureCategory.RECOVERABLE, commitState = "not_committed") }
        vm.confirm(); advanceUntilIdle()
        val pointer = store.pointer
        repo.cancelFailure = DomainFailure("session_committed", 409, FailureCategory.RECOVERABLE, receiptId = "receipt1")
        vm.cancel(); advanceUntilIdle()
        assertEquals(1, repo.cancelCalls)
        assertEquals(pointer, store.pointer)
        assertNull(vm.state.value.receipt)
        repo.resolutions.add(ImportResolveResult("committed", taskReceipt()))
        vm.resolve(); advanceUntilIdle()
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertEquals("receipt1", vm.state.value.receipt?.receiptId)
        assertNull(vm.state.value.cancelledTaskId)
    } }

    @Test fun localClearFailureAfterCancellingFrozenRequestDoesNotPretendExitSucceeded() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("commit_failed", 503, FailureCategory.RECOVERABLE, commitState = "not_committed") }
        vm.confirm(); advanceUntilIdle()
        val pointer = store.pointer
        store.failClear = true
        vm.cancel(); advanceUntilIdle()
        assertEquals("cancelled", repo.current.state)
        assertEquals(pointer, store.pointer)
        assertNull(vm.state.value.cancelledTaskId)
        assertNotNull(vm.state.value.frozenCommand)
        assertFalse(vm.state.value.canEdit)
    } }

    @Test fun oldPlanNotCommittedDoesNotAuthorizeExitUntilOpenReplacementSessionIsCancelled() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE) }
        vm.confirm(); advanceUntilIdle()
        repo.current = repo.current.copy(lastPlanId = "newer", revision = 4)
        repo.resolutions.add(ImportResolveResult("not_committed", null))
        vm.resolve(); advanceUntilIdle()
        assertEquals("open", vm.state.value.context?.state)
        assertNull(vm.state.value.cancelledTaskId)
        assertNotNull(store.pointer)
        val sourceTask = vm.state.value.taskId
        vm.cancel(); advanceUntilIdle()
        assertEquals("cancelled", repo.current.state)
        assertEquals(sourceTask, vm.state.value.cancelledTaskId)
        assertNull(store.pointer)
    } }

    @Test fun cancellationDoesNotPublishCompletionWhileLocalClearIsStillInFlight() = runTest { task { vm, _, store ->
        vm.restore(); advanceUntilIdle()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        store.beforeClear = { started.complete(Unit); release.await() }
        val sourceTask = vm.state.value.taskId
        vm.cancel(); started.await()
        assertTrue(vm.state.value.busy)
        assertNull(vm.state.value.cancelledTaskId)
        assertNotNull(store.pointer)
        release.complete(Unit); advanceUntilIdle()
        assertEquals(sourceTask, vm.state.value.cancelledTaskId)
        assertNull(store.pointer)
    } }

    @Test fun cancellationLosingRaceToCommitPreservesRecoveryUntilActualReceipt() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.current = repo.current.copy(state = "committed", revision = null, canPreview = false, lastPlanId = null, receiptId = "receipt1")
        repo.cancelFailure = DomainFailure("session_committed", 409, FailureCategory.RECOVERABLE, receiptId = "receipt1")
        vm.cancel(); advanceUntilIdle()
        assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
        assertFalse(vm.state.value.canEdit)
        vm.refresh(); advanceUntilIdle()
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertTrue(repo.confirmations.isEmpty())
    } }

    @Test fun mismatchedCancellationStatusNeverDiscardsRecovery() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle()
        repo.cancelFailure = DomainFailure("session_expired", 503, FailureCategory.RECOVERABLE)
        vm.cancel(); advanceUntilIdle()
        assertNotNull(store.pointer)
        assertNotNull(vm.state.value.context)
        assertFalse(vm.state.value.canEdit)
    } }

    @Test fun lateResultPageCannotRepopulateDetachedTask() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        repo.beforeResults = { withContext(NonCancellable) { started.complete(Unit); release.await() } }
        repo.resultPages.add(ImportResultPage(listOf(taskResult("1", "101")), null, listOf(ImportProjectionRef("101", "projection")), 10))
        vm.loadResults(ImportResultKind.ROW); started.await()
        vm.detach(); release.complete(Unit); advanceUntilIdle()
        assertTrue(vm.state.value.resultPages.isEmpty())
        assertNull(vm.state.value.receipt)
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
    } }

    @Test fun failedLocalClearAfterServerCancellationCannotPretendTaskIsGone() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        store.failClear = true
        vm.cancel(); advanceUntilIdle()
        assertEquals("cancelled", repo.current.state)
        assertNotNull(store.pointer)
        assertFalse(vm.state.value.canEdit)
        vm.refresh(); advanceUntilIdle()
        assertEquals("cancelled", vm.state.value.context?.state)
        store.failClear = false
        vm.startNew(); advanceUntilIdle()
        assertNull(store.pointer)
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun cancelledSessionAlreadyGoneCanClearOnlyItsLocalRecoveryPointer() = runTest { task { _, _, _ ->
        for (code in listOf("session_expired", "session_not_found", "session_closed")) {
            val repo = TaskRepository()
            val store = TaskRecovery()
            val vm = CashImportTaskViewModel(repo, store)
            vm.restore(); advanceUntilIdle()
            repo.cancelFailure = DomainFailure(code, when (code) { "session_not_found" -> 404; "session_closed" -> 409; else -> 410 }, FailureCategory.RECOVERABLE)
            vm.cancel(); advanceUntilIdle()
            assertNull(store.pointer)
            assertEquals(1, repo.cancelCalls)
            assertTrue(vm.state.value.canEdit)
        }
    } }

    @Test fun actualResultsAccumulateOutcomesButOnlyKeepLatestProjectionReferences() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        repo.resultPages.addAll(listOf(
            ImportResultPage(listOf(taskResult("1", "101")), "9007199254740993", listOf(ImportProjectionRef("101", "old")), 10),
            ImportResultPage(listOf(taskResult("2", "102")), null, listOf(ImportProjectionRef("102", "new")), 11),
            ImportResultPage(emptyList(), null, emptyList(), 12)))
        vm.loadResults(ImportResultKind.ROW); advanceUntilIdle()
        vm.loadResults(ImportResultKind.ROW, append = true); advanceUntilIdle()
        val rows = assertNotNull(vm.state.value.resultPages[ImportResultKind.ROW])
        assertEquals(listOf("1", "2"), rows.items.map { it.resultId })
        assertEquals(listOf(ImportProjectionRef("102", "new")), rows.projectionRefs)
        assertEquals(listOf("0", "9007199254740993"), repo.resultCalls.map { it.third })
        vm.loadResults(ImportResultKind.RELATION); advanceUntilIdle()
        assertTrue(vm.state.value.resultPages[ImportResultKind.ROW]!!.projectionRefs.isEmpty())
        assertEquals(12, vm.state.value.resultPages[ImportResultKind.ROW]!!.projectionVersion)
        assertFalse(vm.state.value.itemsInitialized)
    } }

    @Test fun unavailableCurrentLocationsKeepPermanentOutcomesAndCanRecoverAtANewerVersion() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        repo.resultPages.addAll(listOf(
            ImportResultPage(listOf(taskResult("1", "101")), "1", listOf(ImportProjectionRef("101", "old")), 10),
            ImportResultPage(listOf(taskResult("2", "102")), "2", emptyList(), 0),
            ImportResultPage(listOf(taskResult("3", "103")), null, listOf(ImportProjectionRef("103", "current")), 11)))
        vm.loadResults(ImportResultKind.ROW); advanceUntilIdle()
        vm.loadResults(ImportResultKind.ROW, append = true); advanceUntilIdle()
        val withoutLocations = assertNotNull(vm.state.value.resultPages[ImportResultKind.ROW])
        assertEquals(listOf("1", "2"), withoutLocations.items.map { it.resultId })
        assertTrue(withoutLocations.projectionRefs.isEmpty())
        assertEquals(0, withoutLocations.projectionVersion)
        assertNull(vm.state.value.internalFailure)
        assertNull(vm.state.value.errorCode)
        vm.loadResults(ImportResultKind.ROW, append = true); advanceUntilIdle()
        val recovered = assertNotNull(vm.state.value.resultPages[ImportResultKind.ROW])
        assertEquals(listOf("1", "2", "3"), recovered.items.map { it.resultId })
        assertEquals(listOf(ImportProjectionRef("103", "current")), recovered.projectionRefs)
        assertEquals(11, recovered.projectionVersion)
    } }

    @Test fun anUnavailableCurrentSnapshotDoesNotForgetThePreviousResultVersionFloor() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        repo.resultPages.addAll(listOf(
            ImportResultPage(listOf(taskResult("1", "101")), null, listOf(ImportProjectionRef("101", "new")), 10),
            ImportResultPage(emptyList(), null, emptyList(), 0),
            ImportResultPage(emptyList(), null, listOf(ImportProjectionRef("101", "stale")), 9)))
        vm.loadResults(ImportResultKind.ROW); advanceUntilIdle()
        vm.loadResults(ImportResultKind.RELATION); advanceUntilIdle()
        assertNull(vm.state.value.internalFailure)
        assertTrue(assertNotNull(vm.state.value.resultPages[ImportResultKind.ROW]).projectionRefs.isEmpty())
        assertEquals("1", vm.state.value.resultPages[ImportResultKind.ROW]?.items?.single()?.resultId)
        vm.loadResults(ImportResultKind.RELATION); advanceUntilIdle()
        assertIs<IllegalStateException>(vm.state.value.internalFailure)
        assertTrue(assertNotNull(vm.state.value.resultPages[ImportResultKind.RELATION]).projectionRefs.isEmpty())
    } }

    @Test fun staleResultVersionCannotReplaceCurrentNavigationReferences() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        repo.resultPages.addAll(listOf(
            ImportResultPage(listOf(taskResult("1", "101")), null, listOf(ImportProjectionRef("101", "new")), 10),
            ImportResultPage(emptyList(), null, listOf(ImportProjectionRef("101", "old")), 9)))
        vm.loadResults(ImportResultKind.ROW); advanceUntilIdle()
        vm.loadResults(ImportResultKind.ROW); advanceUntilIdle()
        assertEquals(listOf(ImportProjectionRef("101", "new")), vm.state.value.resultPages[ImportResultKind.ROW]!!.projectionRefs)
        assertEquals("unknown_error", vm.state.value.errorCode)
        assertIs<IllegalStateException>(vm.state.value.internalFailure)
    } }

    @Test fun confirmedCancellationClearsRecoveryAndStartsFreshTask() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        val before = vm.state.value.taskId
        vm.cancel(); advanceUntilIdle()
        assertEquals(1, repo.cancelCalls)
        assertNull(store.pointer)
        assertNull(vm.state.value.context)
        assertNotEquals(before, vm.state.value.taskId)
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun unknownSubmissionCannotBeDiscardedByCancelOrStartNew() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { throw DomainFailure("commit_state_unknown", 0, FailureCategory.RECOVERABLE) }
        vm.confirm(); advanceUntilIdle()
        val pointer = store.pointer
        vm.cancel(); vm.startNew(); advanceUntilIdle()
        assertEquals(pointer, store.pointer)
        assertEquals(0, repo.cancelCalls)
        assertEquals(ImportSubmissionState.UNKNOWN, vm.state.value.submission)
    } }

    @Test fun definiteResultStartsNewOnlyAfterRecoveryClearSucceeds() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle(); vm.confirm(); advanceUntilIdle()
        store.failClear = true
        vm.startNew(); advanceUntilIdle()
        assertNotNull(vm.state.value.receipt)
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertFalse(vm.state.value.receiptSaveFailed)
        var saves = 0
        store.beforeSave = { saves++ }
        vm.refresh(); advanceUntilIdle()
        assertEquals(0, saves)
        assertEquals(0, repo.pendingReads)
        assertEquals(1, repo.confirmations.size)
        store.failClear = false
        vm.startNew(); advanceUntilIdle()
        assertNull(store.pointer)
        assertNull(vm.state.value.receipt)
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun lostCancellationResponseRequiresRefreshBeforeStartingNew() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.failCancel = true
        vm.cancel(); advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        assertFalse(vm.state.value.canConfirm)
        vm.startNew(); advanceUntilIdle()
        assertNotNull(store.pointer)
        repo.failCancel = false
        vm.refresh(); advanceUntilIdle()
        assertEquals("cancelled", vm.state.value.context?.state)
        vm.startNew(); advanceUntilIdle()
        assertNull(store.pointer)
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun lostFileCommandResponseLocksRemoveUntilRefresh() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        vm.preview(); advanceUntilIdle()
        assertTrue(vm.state.value.canConfirm)
        repo.failFileMutation = true
        vm.removeFile("f1")
        advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        assertFalse(vm.state.value.canConfirm)
        vm.confirm(); advanceUntilIdle(); assertTrue(repo.confirmations.isEmpty())
        repo.failFileMutation = false
        vm.refresh(); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertEquals(repo.current.revision, vm.state.value.context?.revision)
        assertNull(vm.state.value.plan)
    } }

    @Test fun lostPreviewResponseLocksPreviousPlanUntilRefresh() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.failPreview = true
        vm.preview(); advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        assertFalse(vm.state.value.canConfirm)
        vm.confirm(); advanceUntilIdle(); assertTrue(repo.confirmations.isEmpty())
        repo.failPreview = false
        vm.refresh(); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertNull(vm.state.value.plan)
    } }

    @Test fun interruptedUploadRefreshesLatestContextAndKeepsFailures() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadAction = { progress ->
            progress(repo.current)
            repo.current = repo.current.copy(revision = 4)
            ImportUploadBatch(repo.current.copy(revision = 2), listOf(ImportLocalFileFailure("bad", "import_file_read_failed")),
                ImportUploadInterruption("request_failed", 0, null, listOf("uncertain", "remaining")))
        }
        vm.upload(listOf(ImportUpload("first", taskFile()))); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertEquals(listOf("uncertain", "remaining"), vm.state.value.unprocessedFileRefs)
        assertTrue(vm.state.value.localFileFailures.any { it.clientFileRef == "bad" })
        assertEquals(4, vm.state.value.context?.revision)
    } }

    @Test fun restoredSessionContinuesAfterLastSelectionEvenWhenSomeLocalReadsFailed() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(revision = 3, files = listOf(1L, 5L).map {
            ImportContextFile("saved$it", "file$it", "file$it.csv", "alipay", "ready", 1,
                emptyList(), false, selectionOrder = it)
        })
        vm.restore(); advanceUntilIdle()
        var received: Long? = null
        repo.uploadHandler = { files, _, _ ->
            received = files.single().selectionOrder
            ImportUploadBatch(repo.current, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("next", taskFile())))
        advanceUntilIdle()
        assertEquals(6L, received)
    } }

    @Test fun concurrentUploadsStartAtMostThreeAndDrainQueue() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        var active = 0
        var maxActive = 0
        val started = mutableListOf<String>()
        val orders = mutableListOf<Long?>()
        repo.uploadHandler = { files, _, onContext ->
            val upload = files.single()
            started += upload.clientFileRef
            orders += upload.selectionOrder
            active++; maxActive = maxOf(maxActive, active)
            gate.await()
            val base = repo.current
            val updated = base.copy(revision = (base.revision ?: 0) + 1,
                files = base.files + ImportContextFile("ref-${upload.clientFileRef}", upload.clientFileRef,
                    upload.file.name, "alipay", "ready", 1, emptyList(), false))
            repo.current = updated
            onContext(updated)
            active--
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload((1..4).map { ImportUpload("file$it", taskFile()) })
        runCurrent()
        assertEquals(3, maxActive)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(4, started.distinct().size)
        assertTrue(orders.filterNotNull().zipWithNext().all { (a, b) -> a < b })
        assertEquals(4, orders.filterNotNull().size)
        assertEquals(6, vm.state.value.context?.revision)
        assertTrue(vm.state.value.canAddFiles)
    } }

    @Test fun failedUploadDoesNotBlockOtherQueuedFiles() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { files, _, onContext ->
            val upload = files.single()
            if (upload.clientFileRef == "bad") throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
            val base = repo.current
            val updated = base.copy(revision = (base.revision ?: 0) + 1,
                files = base.files + ImportContextFile("ref-${upload.clientFileRef}", upload.clientFileRef,
                    upload.file.name, "alipay", "ready", 1, emptyList(), false))
            repo.current = updated
            onContext(updated)
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("good", taskFile()), ImportUpload("bad", taskFile()), ImportUpload("also-good", taskFile())))
        advanceUntilIdle()
        assertEquals(setOf("good", "also-good"), vm.state.value.context?.files?.map { it.clientFileRef }?.toSet())
        assertEquals(listOf("bad"), vm.state.value.unprocessedFileRefs)
        assertEquals(ImportLocalFileFailure("bad", "request_failed"), vm.state.value.localFileFailures.single())
        assertTrue(vm.state.value.canAddFiles)
    } }

    @Test fun retryingFailedUploadClearsOnlyItsOldFailureBeforeSending() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { files, _, _ ->
            ImportUploadBatch(null, listOf(ImportLocalFileFailure(files.single().clientFileRef, "import_file_read_failed")), null)
        }
        vm.upload(listOf(ImportUpload("bad", taskFile()), ImportUpload("other", taskFile())))
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        repo.uploadHandler = { files, _, progress ->
            gate.await()
            val file = files.single()
            val updated = repo.current.copy(revision = 3, files = listOf(
                ImportContextFile("retried", file.clientFileRef, file.file.name, "alipay", "ready", 1, emptyList(), false)))
            repo.current = updated; progress(updated)
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("bad", taskFile()))); runCurrent()
        assertEquals(listOf("other"), vm.state.value.localFileFailures.map { it.clientFileRef })
        assertEquals(1, vm.state.value.activeUploads)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("bad"), vm.state.value.context?.files?.map { it.clientFileRef })
        assertEquals(listOf("other"), vm.state.value.localFileFailures.map { it.clientFileRef })
    } }

    @Test fun removingLocalFailurePreservesOtherFilesAndDoesNotSendServerRemoval() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { files, _, _ ->
            ImportUploadBatch(null, emptyList(), ImportUploadInterruption("request_failed", 0, null, listOf(files.single().clientFileRef)))
        }
        vm.upload(listOf(ImportUpload("bad", taskFile()), ImportUpload("other", taskFile())))
        advanceUntilIdle()
        val before = vm.state.value.context
        vm.removeLocalFileFailure("bad")
        assertEquals(listOf("other"), vm.state.value.localFileFailures.map { it.clientFileRef })
        assertEquals(listOf("other"), vm.state.value.unprocessedFileRefs)
        assertEquals(before, vm.state.value.context)
        assertTrue(repo.events.isEmpty())
    } }

    @Test fun retryingOverCapacityFileKeepsOneFailureRow() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(files = (1..20).map {
            ImportContextFile("f$it", "c$it", "$it.csv", "alipay", "ready", 1, emptyList(), false)
        })
        vm.restore(); advanceUntilIdle()
        repeat(3) { vm.upload(listOf(ImportUpload("extra", taskFile()))) }
        assertEquals(listOf(ImportLocalFileFailure("extra", "import_file_too_many")), vm.state.value.localFileFailures)
        assertTrue(repo.uploadCalls.isEmpty())
    } }

    @Test fun oversizedPreviewAllowsRepeatedFileChangesWithoutRefreezingAndKeepsAccounts() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "synthetic", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        val target = ImportAccountTarget("2", 1)
        vm.selectAccount("src", target)
        val before = vm.state.value.context
        var previews = 0
        repo.beforePreview = { previews++ }
        repo.previewFailure = DomainFailure("payload_too_large", 0, FailureCategory.RECOVERABLE, commitState = "not_committed")
        vm.preview(); advanceUntilIdle()
        assertEquals(ImportTaskPhase.PREPARE, vm.state.value.phase)
        assertTrue(vm.state.value.canEdit)
        assertEquals(before, vm.state.value.context)
        assertFalse(vm.state.value.canConfirm)
        vm.acknowledgePreviewContentNotice()
        assertNull(vm.state.value.errorCode)
        assertTrue(vm.state.value.canAdjustRejectedPreviewFiles)
        vm.acknowledgePreviewContentNotice()
        vm.removeFile("first"); advanceUntilIdle()
        vm.removeFile("second"); advanceUntilIdle()
        assertEquals(listOf("remove:2", "remove:3"), repo.events)
        repo.uploadHandler = { files, context, progress ->
            assertEquals(4, context.revision)
            repo.current = repo.current.copy(revision = 5, files = listOf(ImportContextFile("new", files.single().clientFileRef,
                "synthetic.csv", "wechat", "ready", 1, emptyList(), false)))
            progress(repo.current)
            ImportUploadBatch(repo.current, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("new", taskFile()))); advanceUntilIdle()
        assertEquals(1, previews)
        assertEquals(listOf(ImportAccountSelection("src", target)), vm.state.value.choices.accountSelections)
        assertEquals(listOf("new"), vm.state.value.context?.files?.map { it.fileRef })
        repo.previewFailure = null
        vm.preview(); advanceUntilIdle()
        assertEquals(2, previews)
        assertEquals(listOf(ImportAccountSelection("src", target)), repo.lastChoices?.accountSelections)
        assertTrue(vm.state.value.canConfirm)
    } }

    @Test fun oversizedRepreviewDropsLocalPlanAndFiltersRemovedSourceAccounts() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "synthetic", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        vm.preview(); advanceUntilIdle()
        val published = vm.state.value.context
        assertTrue(vm.state.value.canConfirm)
        repo.previewFailure = DomainFailure("import_session_draft_too_large", 422, FailureCategory.RECOVERABLE)
        vm.preview(); advanceUntilIdle()
        assertEquals(ImportTaskPhase.PREPARE, vm.state.value.phase)
        assertNull(vm.state.value.plan)
        assertEquals(published, vm.state.value.context)
        vm.confirm(); advanceUntilIdle()
        assertTrue(repo.confirmations.isEmpty())
        repo.current = repo.current.copy(sourceAccounts = emptyList())
        vm.removeFile("first"); advanceUntilIdle()
        assertTrue(vm.state.value.choices.accountSelections.isEmpty())
        assertEquals(listOf("preview:2", "remove:3"), repo.events)
        repo.failFileMutation = true
        vm.removeFile("second"); advanceUntilIdle()
        assertTrue(vm.state.value.needsContextRefresh)
        assertFalse(vm.state.value.canEdit)
    } }

    @Test fun oversizedChoiceFlushKeepsQueuedUploadsAndLaterAccountEditsEditable() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "synthetic", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        var previews = 0
        repo.beforePreview = { previews++ }
        repo.previewFailure = DomainFailure("import_session_draft_too_large", 422, FailureCategory.RECOVERABLE)
        repo.uploadHandler = { _, _, progress -> progress(repo.current); ImportUploadBatch(repo.current, emptyList(), null) }
        vm.upload(listOf(ImportUpload("first", taskFile()))); advanceUntilIdle()
        assertEquals(listOf("first"), repo.uploadCalls.flatMap { it.first })
        assertTrue(vm.state.value.localFileFailures.isEmpty())
        vm.selectAccount("src", ImportAccountTarget("3", 2))
        vm.upload(listOf(ImportUpload("second", taskFile()))); advanceUntilIdle()
        assertEquals(listOf("first", "second"), repo.uploadCalls.flatMap { it.first })
        assertEquals(1, previews)
        assertEquals(listOf(ImportAccountSelection("src", ImportAccountTarget("3", 2))), vm.state.value.choices.accountSelections)
    } }

    @Test fun rejectedPreviewAppendWaitsForActiveReplacement() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.previewFailure = DomainFailure("import_session_draft_too_large", 422, FailureCategory.RECOVERABLE)
        vm.preview(); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        repo.uploadHandler = { files, context, progress ->
            if (files.single().clientFileRef == "replacement") gate.await()
            else assertEquals(3, context.revision)
            repo.current = repo.current.copy(revision = assertNotNull(context.revision) + 1)
            progress(repo.current)
            ImportUploadBatch(repo.current, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("replacement", taskFile())), "old"); runCurrent()
        vm.upload(listOf(ImportUpload("append", taskFile()))); runCurrent()
        assertEquals(listOf("replacement"), repo.uploadCalls.flatMap { it.first })
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("replacement", "append"), repo.uploadCalls.flatMap { it.first })
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun aggregateCapacityAndUnknownPreviewFailuresKeepExistingRecoveryProtection() = runTest {
        for ((code, status) in listOf("import_session_capacity_exceeded" to 503, "request_failed" to 0, "import_session_draft_too_large" to 503)) task { vm, repo, _ ->
            vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
            repo.previewFailure = DomainFailure(code, status, FailureCategory.RECOVERABLE)
            vm.preview(); advanceUntilIdle()
            assertTrue(vm.state.value.needsContextRefresh)
            assertFalse(vm.state.value.canEdit)
            assertFalse(vm.state.value.canConfirm)
            vm.removeFile("first"); advanceUntilIdle()
            assertEquals(listOf("preview:2"), repo.events)
        }
    }

    @Test fun appendSavesAccountSelectionBeforeStartingUploads() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "零钱", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        val target = ImportAccountTarget("2", 1)
        vm.selectAccount("src", target)
        repo.uploadHandler = { files, _, onContext ->
            assertEquals(listOf(ImportAccountSelection("src", target)), repo.lastChoices?.accountSelections)
            val updated = repo.current.copy(revision = (repo.current.revision ?: 0) + 1,
                files = repo.current.files + ImportContextFile("new", files.single().clientFileRef, "new.csv", "wechat", "ready", 1, emptyList(), false))
            repo.current = updated; onContext(updated)
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("new", taskFile()))); advanceUntilIdle()
        assertEquals(listOf(ImportAccountSelection("src", target)), vm.state.value.choices.accountSelections)
        assertEquals(ImportTaskPhase.PREPARE, vm.state.value.phase)
    } }

    @Test fun additionsWaitForTheFirstSessionPointerToBeSaved() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        store.beforeSave = { gate.await() }
        repo.uploadHandler = { _, context, _ -> ImportUploadBatch(context, emptyList(), null) }
        vm.upload(listOf(ImportUpload("first", taskFile()))); runCurrent()
        vm.upload(listOf(ImportUpload("added", taskFile()))); runCurrent()
        assertTrue(repo.uploadCalls.isEmpty())
        assertNull(vm.state.value.context)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("first", "added"), repo.uploadCalls.flatMap { it.first })
        assertEquals(1, repo.sessionCreateCalls)
    } }

    @Test fun failedSessionSaveCannotStartQueuedUploads() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        store.failSave = true
        val files = listOf(ImportUpload("first", taskFile()), ImportUpload("second", taskFile()))
        repo.uploadHandler = { _, context, _ -> ImportUploadBatch(context, emptyList(), null) }
        vm.upload(files); advanceUntilIdle()
        assertTrue(repo.uploadCalls.isEmpty())
        assertNull(store.pointer)
        assertNull(vm.state.value.context)
        assertEquals("import_recovery_unavailable", vm.state.value.errorCode)
        assertEquals(listOf("first", "second"), vm.state.value.unprocessedFileRefs)
        store.failSave = false
        vm.upload(files); advanceUntilIdle()
        assertEquals(listOf("first", "second"), repo.uploadCalls.flatMap { it.first })
        assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
    } }

    @Test fun detachedSessionCreationCannotPublishOrStartUploading() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        repo.sessionCreate = { withContext(NonCancellable) { gate.await(); repo.current } }
        vm.upload(listOf(ImportUpload("first", taskFile()))); runCurrent()
        assertEquals(1, repo.sessionCreateCalls)
        vm.detach()
        gate.complete(Unit); advanceUntilIdle()
        assertNull(vm.state.value.context)
        assertNull(store.pointer)
        assertTrue(repo.uploadCalls.isEmpty())
    } }

    @Test fun firstLocalFileFailureKeepsTheSameSessionForNextFile() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { files, context, onContext ->
            assertEquals(TASK_SESSION, context.sessionId)
            assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
            if (files.single().clientFileRef == "bad") ImportUploadBatch(null, listOf(ImportLocalFileFailure("bad", "import_file_read_failed")), null)
            else {
                val updated = repo.current.copy(files = listOf(ImportContextFile("good", "good", "good.csv", "wechat", "ready", 1, emptyList(), false)))
                repo.current = updated; onContext(updated)
                ImportUploadBatch(updated, emptyList(), null)
            }
        }
        vm.upload(listOf(ImportUpload("bad", taskFile()), ImportUpload("good", taskFile()))); advanceUntilIdle()
        assertEquals(1, repo.sessionCreateCalls)
        assertEquals(listOf("bad", "good"), repo.uploadCalls.flatMap { it.first })
        assertEquals(listOf("good"), vm.state.value.context?.files?.map { it.clientFileRef })
        assertEquals(listOf(ImportLocalFileFailure("bad", "import_file_read_failed")), vm.state.value.localFileFailures)
        assertNull(vm.state.value.errorCode)
    } }

    @Test fun appendingDuringChoiceSaveWaitsForSavedChoices() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "零钱", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        val gate = CompletableDeferred<Unit>()
        repo.beforePreview = { gate.await() }
        repo.uploadHandler = { _, _, progress -> progress(repo.current); ImportUploadBatch(repo.current, emptyList(), null) }
        vm.upload(listOf(ImportUpload("first", taskFile()))); runCurrent()
        vm.upload(listOf(ImportUpload("second", taskFile()))); runCurrent()
        assertTrue(repo.uploadCalls.isEmpty())
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("first", "second"), repo.uploadCalls.flatMap { it.first })
        assertEquals(listOf(ImportAccountSelection("src", ImportAccountTarget("2", 1))), vm.state.value.choices.accountSelections)
    } }

    @Test fun firstUploadCreatesEmptySessionBeforeReadingFiles() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        val session = repo.current.copy(sessionId = "split-session", revision = 0, files = emptyList())
        var sawSession: String? = null
        repo.sessionCreate = { session }
        repo.uploadHandler = { files, context, progress ->
            sawSession = context.sessionId
            val updated = session.copy(files = files.map { ImportContextFile("ref", it.clientFileRef, it.file.name, "alipay", "ready", 1, emptyList(), false) })
            repo.current = updated
            progress(updated)
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("first", taskFile()))); advanceUntilIdle()
        assertEquals(1, repo.sessionCreateCalls)
        assertEquals("split-session", sawSession)
        assertEquals("split-session", vm.state.value.context?.sessionId)
    } }

    @Test fun failedCreationDoesNotReadFilesAndExplicitRetryCreatesOneSession() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        repo.sessionCreate = { throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE) }
        val first = ImportUpload("first", taskFile())
        vm.upload(listOf(first)); advanceUntilIdle()
        assertTrue(repo.uploadCalls.isEmpty())
        assertNull(store.pointer)
        assertTrue(vm.state.value.canAddFiles)
        repo.sessionCreate = { repo.current }
        repo.uploadHandler = { _, context, _ -> ImportUploadBatch(context, emptyList(), null) }
        vm.upload(listOf(first)); advanceUntilIdle()
        assertEquals(2, repo.sessionCreateCalls)
        assertEquals(listOf("first"), repo.uploadCalls.single().first)
        assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
    } }

    @Test fun failedFirstUploadAllowsRetryInsteadOfBlocking() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { _, _, _ -> ImportUploadBatch(null, emptyList(), ImportUploadInterruption("request_failed", 0, null, listOf("first"))) }
        vm.upload(listOf(ImportUpload("first", taskFile()))); advanceUntilIdle()
        assertTrue(vm.state.value.canAddFiles)
        vm.upload(listOf(ImportUpload("second", taskFile()))); advanceUntilIdle()
        assertEquals(2, repo.uploadCalls.size)
    } }

    @Test fun missingCurrencyAtPreviewKeepsAccountSelectionAndAllowsFileChanges() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "零钱", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        repo.previewFailure = DomainFailure("import_account_currency_required", 422, FailureCategory.RECOVERABLE)
        vm.preview(); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertEquals("2", vm.state.value.choices.accountSelections.single().target.accountId)
        assertTrue(vm.state.value.canAdjustRejectedPreviewFiles)
        vm.upload(listOf(ImportUpload("queued", taskFile()))); advanceUntilIdle()
        assertEquals(1, repo.uploadCalls.size)
    } }

    @Test fun failedChoiceValidationStopsQueueWithoutRetry() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "零钱", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        var previews = 0
        repo.beforePreview = { previews++ }
        repo.previewFailure = DomainFailure("plan_input_invalid", 422, FailureCategory.RECOVERABLE)
        vm.upload(listOf(ImportUpload("queued", taskFile()))); advanceUntilIdle()
        assertEquals(1, previews)
        assertTrue(repo.uploadCalls.isEmpty())
        assertEquals("queued", vm.state.value.localFileFailures.single().clientFileRef)
        assertFalse(vm.state.value.busy)
    } }

    @Test fun excessFilesRemainVisibleAsFailures() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(files = (1..19).map { ImportContextFile("ref$it", "old$it", "old$it.csv", "wechat", "ready", 1, emptyList(), false) })
        vm.restore(); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        repo.uploadHandler = { _, _, _ -> gate.await(); ImportUploadBatch(repo.current, emptyList(), null) }
        vm.upload(listOf(ImportUpload("new1", taskFile()), ImportUpload("new2", taskFile()))); runCurrent()
        assertEquals(listOf(ImportLocalFileFailure("new2", "import_file_too_many")), vm.state.value.localFileFailures)
        assertEquals(listOf("new2"), vm.state.value.unprocessedFileRefs)
        gate.complete(Unit); advanceUntilIdle()
    } }

    @Test fun failedChoiceSaveKeepsQueuedFileFailureAndDoesNotUpload() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        vm.setMergeSameNameAcrossChannels(false)
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "零钱", listOf("CNY"), 1, null, "none", null)))
        vm.refresh(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget("2", 1))
        repo.previewFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        vm.upload(listOf(ImportUpload("queued", taskFile()))); advanceUntilIdle()
        assertTrue(repo.uploadCalls.isEmpty())
        assertEquals(listOf(ImportLocalFileFailure("queued", "request_failed")), vm.state.value.localFileFailures)
        assertTrue(vm.state.value.needsContextRefresh)
    } }

    @Test fun refreshRemovesFailureOnlyAfterServerConfirmsFileSucceeded() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { _, _, _ ->
            repo.current = repo.current.copy(revision = 4, files = listOf(ImportContextFile("found", "uncertain", "uncertain.csv", "wechat", "ready", 1, emptyList(), false)))
            ImportUploadBatch(null, emptyList(), ImportUploadInterruption("request_failed", 0, null, listOf("uncertain")))
        }
        vm.upload(listOf(ImportUpload("uncertain", taskFile()))); advanceUntilIdle()
        assertTrue(vm.state.value.localFileFailures.isEmpty())
        assertTrue(vm.state.value.unprocessedFileRefs.isEmpty())
        assertEquals("uncertain", vm.state.value.context?.files?.single()?.clientFileRef)
    } }

    @Test fun firstUploadCreatesSessionAloneThenRunsRemainingInParallel() = runTest { task { vm, repo, store ->
        store.pointer = null
        vm.restore(); advanceUntilIdle()
        val firstGate = CompletableDeferred<Unit>()
        val restGate = CompletableDeferred<Unit>()
        var active = 0
        var maxActive = 0
        repo.uploadHandler = { files, context, onContext ->
            active++; maxActive = maxOf(maxActive, active)
            assertEquals(TASK_SESSION, context.sessionId)
            if (files.single().clientFileRef == "file1") firstGate.await() else restGate.await()
            val base = repo.current
            val updated = base.copy(revision = assertNotNull(base.revision) + 1,
                files = base.files + ImportContextFile("ref-${files.single().clientFileRef}", files.single().clientFileRef,
                    files.single().file.name, "alipay", "ready", 1, emptyList(), false))
            repo.current = updated
            onContext(updated)
            active--
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.upload((1..4).map { ImportUpload("file$it", taskFile()) })
        runCurrent()
        assertEquals(1, active)
        firstGate.complete(Unit)
        runCurrent()
        assertEquals(3, maxActive)
        restGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, repo.sessionCreateCalls)
        assertEquals(4, repo.uploadCalls.size)
        assertEquals((1..4).map { "file$it" }, vm.state.value.context?.files?.map { it.clientFileRef })
    } }

    @Test fun uploadWaitsForRecoveredSessionBeforeCreatingNewOne() = runTest { task { vm, repo, store ->
        store.pointer = ImportRecoveryPointer.Session(TASK_SESSION)
        val gate = CompletableDeferred<Unit>()
        repo.contextGate = gate
        repo.uploadHandler = { files, base, onContext ->
            val updated = base.copy(revision = assertNotNull(base.revision) + 1,
                files = base.files + ImportContextFile("ref-${files.single().clientFileRef}", files.single().clientFileRef,
                    files.single().file.name, "alipay", "ready", 1, emptyList(), false))
            repo.current = updated
            onContext(updated)
            ImportUploadBatch(updated, emptyList(), null)
        }
        vm.restore()
        runCurrent()
        vm.upload(listOf(ImportUpload("file1", taskFile())))
        runCurrent()
        assertTrue(repo.uploadCalls.isEmpty())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(TASK_SESSION, repo.uploadCalls.single().second.sessionId)
    } }

    @Test fun replacingAFileCanRecoverFromServiceAndContextReadFailuresInPlace() = runTest {
        for ((status, beforeUpload) in listOf("failed" to false, "password_required" to false, "failed" to true)) task { vm, repo, _ ->
            val issue = ImportIssue("statement_unreadable", "请重新选择文件", null, "file", "reselect_file")
            val file = ImportContextFile("old", "slot", "one.csv", null, status, 0, listOf(issue), true)
            repo.current = repo.current.copy(files = listOf(file), canPreview = false)
            vm.restore(); advanceUntilIdle()
            val fresh = taskFile()
            val replacement = ImportUpload("slot", fresh, if (status == "password_required") "entry" else null)
            val diagnostic = ImportDiagnostic("0123456789abcdef0123456789abcdef", "file_read", "request", emptyList(), 0)
            repo.uploadHandler = { _, ctx, _ ->
                if (beforeUpload) throw DomainFailure("import_internal_error", 503, FailureCategory.RECOVERABLE, diagnostic = diagnostic)
                ImportUploadBatch(ctx, emptyList(), ImportUploadInterruption("import_internal_error", 503,
                    null, listOf("slot"), diagnostic))
            }
            vm.upload(listOf(replacement), file.fileRef); advanceUntilIdle()
            assertEquals(diagnostic, vm.state.value.localFileFailures.single().diagnostic)
            assertNull(vm.state.value.errorDiagnostic)
            assertTrue(vm.state.value.needsContextRefresh)
            repo.contextFailure = DomainFailure("request_failed", 503, FailureCategory.RECOVERABLE)
            vm.refresh(); advanceUntilIdle()
            assertTrue(vm.state.value.needsContextRefresh)
            repo.contextFailure = null
            vm.refresh(); advanceUntilIdle()
            val refreshed = vm.state.value
            assertTrue(refreshed.canEdit)
            assertEquals(ImportTaskPhase.PREPARE, refreshed.phase)
            assertEquals(1, repo.uploadCalls.size)
            assertEquals(listOf("slot"), refreshed.unprocessedFileRefs)
            val failure = refreshed.localFileFailures.single()
            assertEquals("import_internal_error", failure.code)
            assertEquals(diagnostic, failure.diagnostic)
            assertNull(refreshed.errorDiagnostic)
            assertSame(fresh, file.retrySource(mapOf("slot" to fresh), failure))
            assertTrue(repo.events.isEmpty())
            repo.uploadHandler = { files, _, progress ->
                assertSame(fresh, files.single().file)
                repo.current = repo.current.copy(revision = 3, canPreview = true,
                    files = listOf(file.copy(fileRef = "new", status = "ready", issues = emptyList())))
                progress(repo.current)
                ImportUploadBatch(repo.current, emptyList(), null)
            }
            vm.upload(listOf(replacement), file.fileRef); advanceUntilIdle()
            assertEquals("new", vm.state.value.context?.files?.single()?.fileRef)
            assertTrue(vm.state.value.localFileFailures.isEmpty())
            assertTrue(vm.state.value.unprocessedFileRefs.isEmpty())
            assertNull(vm.state.value.errorDiagnostic)
        }
    }

    @Test fun serviceFailureStopsQueuedUploadsAndKeepsTheDiagnostic() = runTest {
        for (status in listOf(500, 503)) task { vm, repo, _ ->
            vm.restore(); advanceUntilIdle()
            val code = if (status == 500) "import_internal_error" else "import_session_storage_unavailable"
            val release = CompletableDeferred<Unit>()
            fun diagnosticFor(ref: String) = ImportDiagnostic(ref.last().toString().repeat(32), "file_read", "request", emptyList(), 0)
            repo.uploadHandler = { files, context, _ ->
                release.await()
                val ref = files.single().clientFileRef
                val diagnostic = diagnosticFor(ref)
                if (status == 503) throw DomainFailure(code, status, FailureCategory.RECOVERABLE, diagnostic = diagnostic)
                ImportUploadBatch(context, emptyList(), ImportUploadInterruption(code, status, null, listOf(ref), diagnostic))
            }
            val uploads = (1..6).map { ImportUpload("file$it", taskFile()) }
            vm.upload(uploads); runCurrent()
            release.complete(Unit)
            advanceUntilIdle()
            assertTrue(repo.uploadCalls.size in 2..3)
            assertNull(vm.state.value.errorCode)
            assertNull(vm.state.value.errorDiagnostic)
            assertEquals(uploads.map { it.clientFileRef }.toSet(), vm.state.value.unprocessedFileRefs.toSet())
            assertEquals(repo.current.sessionId, vm.state.value.context?.sessionId)
            assertNull(vm.state.value.internalFailure)
            assertFalse(vm.state.value.canConfirm)
            val refs = vm.state.value.localFileFailures.filter { it.code == code }.map { it.clientFileRef }
            assertEquals(repo.uploadCalls.size, refs.size)
            for (ref in refs) {
                val failure = vm.state.value.localFileFailures.single { it.clientFileRef == ref }
                assertEquals(diagnosticFor(ref), failure.diagnostic)
                vm.removeLocalFileFailure(ref)
                assertNull(vm.state.value.errorDiagnostic)
            }
            assertNull(vm.state.value.errorCode)
            assertNull(vm.state.value.errorDiagnostic)
            assertTrue(vm.state.value.localFileFailures.all { it.code == "import_upload_paused" })
        }
    }

    @Test fun replacementAcceptedBeforeRecoveryStorageFailsIsNotAnUnprocessedFile() = runTest { task { vm, repo, store ->
        val old = ImportContextFile("old", "slot", "old.csv", null, "failed", 0, emptyList(), true)
        repo.current = repo.current.copy(files = listOf(old), canPreview = false)
        vm.restore(); advanceUntilIdle()
        store.failSave = true
        repo.uploadHandler = { _, ctx, progress ->
            repo.current = ctx.copy(revision = 3, files = listOf(old.copy(fileRef = "new", status = "ready")))
            progress(repo.current)
            ImportUploadBatch(repo.current, emptyList(), null)
        }
        vm.upload(listOf(ImportUpload("slot", taskFile())), old.fileRef); advanceUntilIdle()
        assertEquals("import_recovery_unavailable", vm.state.value.errorCode)
        assertTrue(vm.state.value.localFileFailures.isEmpty())
        assertTrue(vm.state.value.unprocessedFileRefs.isEmpty())
        assertTrue(vm.state.value.needsContextRefresh)
        store.failSave = false
        vm.refresh(); advanceUntilIdle()
        assertEquals("new", vm.state.value.context?.files?.single()?.fileRef)
        assertEquals(1, repo.uploadCalls.size)
    } }

    @Test fun fatalUploadMarksQueuedFilesAsUnprocessed() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.uploadHandler = { files, _, _ ->
            ImportUploadBatch(null, emptyList(), ImportUploadInterruption("session_closed", 409, null, listOf(files.single().clientFileRef)))
        }
        vm.upload((1..4).map { ImportUpload("file$it", taskFile()) })
        advanceUntilIdle()
        assertEquals((1..4).map { "file$it" }.toSet(), vm.state.value.unprocessedFileRefs.toSet())
    } }

    @Test fun cancelClearsQueuedUploadsInsteadOfStartingNewSession() = runTest { task { vm, repo, store ->
        store.pointer = ImportRecoveryPointer.Session(TASK_SESSION)
        repo.contextFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        vm.restore(); advanceUntilIdle()
        assertNull(vm.state.value.context)
        vm.upload(listOf(ImportUpload("file1", taskFile()))); runCurrent()
        assertTrue(repo.uploadCalls.isEmpty())
        vm.cancel(); advanceUntilIdle()
        assertNull(vm.state.value.context)
        assertTrue(repo.uploadCalls.isEmpty())
        assertEquals(0, vm.state.value.activeUploads)
    } }

    @Test fun fileChangeFlushesCompleteChoicesBeforeChangingCurrentRevision() = runTest { task { vm, repo, _ ->
        repo.current = repo.current.copy(sourceAccounts = listOf(ImportSourceAccount("src", "wechat", "synthetic", listOf("CNY"), 1, null, "none", null)))
        vm.restore(); advanceUntilIdle()
        vm.selectAccount("src", ImportAccountTarget(null, null))
        vm.removeFile("f1"); advanceUntilIdle()
        assertEquals(listOf("preview:2", "remove:3"), repo.events)
        assertTrue(repo.lastChoices?.accountSelections.orEmpty().isEmpty())
        assertEquals(repo.lastChoices, vm.state.value.choices)
        assertEquals(4, vm.state.value.context?.revision)
        assertNull(vm.state.value.plan)
    } }

    @Test fun pagesDetailsAndRowChoicesUseCurrentPlanAndFullInputs() = runTest { task { vm, repo, _ ->
        repo.pendingCount = 2
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        repo.pages.addAll(listOf(ImportItemPage(listOf(taskItem("one")), null, totalCount = 2),
            ImportItemPage(listOf(taskItem("two")), null, totalCount = 2)))
        val source = CashImportItemsPagingSource(repo, TASK_PLAN, "pending") { vm.markItemsLoaded(TASK_PLAN, "pending") }
        val first = source.load(PagingSource.LoadParams.Refresh(0, 1, true)) as PagingSource.LoadResult.Page
        val next = source.load(PagingSource.LoadParams.Append(assertNotNull(first.nextKey), 1, true)) as PagingSource.LoadResult.Page
        assertEquals(listOf("one", "two"), (first.data + next.data).map { it.itemId })
        assertEquals(listOf<Triple<Int?, Int, String>>(Triple(0, 1, "pending"), Triple(1, 1, "pending")), repo.indexedCalls)
        assertTrue(vm.state.value.details.isEmpty())
        vm.loadDetail("one"); advanceUntilIdle()
        assertEquals(setOf("one"), vm.state.value.details.keys)
        vm.editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("note" to StructuredNull))))
        vm.preview(); advanceUntilIdle()
        assertEquals(StructuredNull, repo.lastChoices?.rows?.single()?.patch?.fields?.get("note"))
        assertTrue(vm.state.value.details.isEmpty())
    } }

    @Test fun anotherPlanCommittedInSameSessionIsAuthoritativeDuringResolution() = runTest { task { _, repo, store ->
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, ImportFrozenCommand(TASK_PLAN, 3, "original"))
        val other = taskReceipt().copy(planId = "newer", importSessionRevision = 4)
        repo.resolutions.add(ImportResolveResult("committed", other))
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); advanceUntilIdle()
        assertEquals(other, vm.state.value.receipt)
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
        assertTrue(repo.confirmations.isEmpty())
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
    } }

    @Test fun normalRefreshFailureLocksExistingPlanUntilSuccessfulRefresh() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        assertTrue(vm.state.value.canConfirm)
        repo.contextFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        vm.refresh(); advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        assertFalse(vm.state.value.canConfirm)
        vm.confirm(); advanceUntilIdle()
        assertTrue(repo.confirmations.isEmpty())
        repo.contextFailure = null
        vm.refresh(); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertNull(vm.state.value.plan)
    } }

    @Test fun recoveryReadFailureKeepsTaskBlockedUntilRefreshSucceeds() = runTest { task { vm, repo, _ ->
        repo.contextFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        vm.restore(); advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        repo.contextFailure = null
        vm.refresh(); advanceUntilIdle()
        assertTrue(vm.state.value.canEdit)
        assertEquals(2, repo.contextReads)
    } }

    @Test fun failedReceiptReadCannotStartAnotherTaskAndCanRetryRead() = runTest { task { _, repo, store ->
        store.pointer = ImportRecoveryPointer.Receipt("receipt1")
        repo.receiptFailure = DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); advanceUntilIdle()
        assertFalse(vm.state.value.canEdit)
        repo.receiptFailure = null
        vm.refresh(); advanceUntilIdle()
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
    } }

    @Test fun contextSaveAfterResolutionKeepsBusyAndEditingBlocked() = runTest { task { _, repo, store ->
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, ImportFrozenCommand(TASK_PLAN, 3, "original"))
        repo.resolutions.add(ImportResolveResult("not_committed", null))
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        store.beforeSave = { if (it is ImportRecoveryPointer.Session) { started.complete(Unit); release.await() } }
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); started.await()
        try { assertFalse(vm.state.value.canEdit); assertTrue(vm.state.value.busy) }
        finally { release.complete(Unit); advanceUntilIdle() }
        assertTrue(vm.state.value.canEdit)
    } }

    @Test fun detachedUploadProgressStopsRemainingFilesEvenIfRepositoryIgnoresCancellation() = runTest { task { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var continued = false
        repo.uploadAction = { progress ->
            withContext(NonCancellable) {
                started.complete(Unit); release.await(); progress(repo.current); continued = true
                ImportUploadBatch(repo.current, emptyList(), null)
            }
        }
        vm.upload(listOf(ImportUpload("file1", object : FileSource {
            override val name = "synthetic.csv"
            override val mediaType: String? = null
            override val size: Long? = 1
            override suspend fun read() = byteArrayOf(1)
        })))
        started.await(); vm.detach(); release.complete(Unit); advanceUntilIdle()
        assertFalse(continued)
        assertNull(vm.state.value.context)
    } }

    @Test fun confirmsOnceAndSavesOriginalCommandBeforeSending() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle()
        vm.preview(); advanceUntilIdle()
        repo.beforeConfirm = { command -> assertEquals(ImportRecoveryPointer.Submission(TASK_SESSION, command), store.pointer) }
        vm.confirm(); vm.confirm(); advanceUntilIdle()
        assertEquals(listOf(ImportFrozenCommand(TASK_PLAN, 3, "original")), repo.confirmations)
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.pointer)
        assertFalse(vm.state.value.itemsInitialized)
    } }

    @Test fun failedLocalSaveNeverSendsAndRetriesSameFrozenCommand() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        store.failSave = true
        vm.confirm(); advanceUntilIdle()
        assertTrue(repo.confirmations.isEmpty())
        assertEquals(ImportSubmissionState.RETRY_ORIGINAL, vm.state.value.submission)
        assertEquals("import_recovery_unavailable", vm.state.value.errorCode)
        store.failSave = false
        vm.retryOriginal(); advanceUntilIdle()
        assertEquals(listOf(ImportFrozenCommand(TASK_PLAN, 3, "original")), repo.confirmations)
    } }

    @Test fun unknownRestoredSubmissionResolvesBeforeReadingContextOrResending() = runTest { task { _, repo, store ->
        val original = ImportFrozenCommand(TASK_PLAN, 3, "original")
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, original)
        repo.resolutions.addAll(listOf(ImportResolveResult("pending", null), ImportResolveResult("retry_original", null)))
        val vm = CashImportTaskViewModel(repo, store, newKey = { "must-not-replace" })
        vm.restore(); advanceUntilIdle()
        assertEquals(0, repo.contextReads)
        assertTrue(repo.confirmations.isEmpty())
        assertEquals(ImportSubmissionState.UNKNOWN, vm.state.value.submission)
        vm.continueSubmission { true }; advanceUntilIdle()
        assertEquals(listOf(original), repo.confirmations)
        assertEquals(listOf(TASK_PLAN to "original", TASK_PLAN to "original"), repo.resolveCalls)
    } }

    @Test fun authoritativeNotCommittedRefreshesContextAndRestoresExactChoices() = runTest { task { _, repo, store ->
        store.pointer = ImportRecoveryPointer.Submission(TASK_SESSION, ImportFrozenCommand(TASK_PLAN, 3, "original"))
        repo.resolutions.add(ImportResolveResult("not_committed", null))
        val choices = ImportChoiceSet(rows = listOf(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("note" to StructuredNull)))))
        repo.current = repo.current.copy(lastChoices = choices)
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); advanceUntilIdle()
        assertEquals(1, repo.contextReads)
        assertEquals(choices, vm.state.value.choices)
        assertNull(vm.state.value.frozenCommand)
        assertTrue(vm.state.value.canEdit)
        assertEquals(ImportRecoveryPointer.Session(TASK_SESSION), store.pointer)
        assertTrue(repo.confirmations.isEmpty())
    } }

    @Test fun lateConfirmationAfterDetachCannotPublishOrReplaceRecoveryPointer() = runTest { task { vm, repo, store ->
        vm.restore(); advanceUntilIdle(); vm.preview(); advanceUntilIdle()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        repo.beforeConfirm = { withContext(NonCancellable) { started.complete(Unit); release.await() } }
        vm.confirm(); started.await()
        val frozen = store.pointer
        vm.detach()
        release.complete(Unit); advanceUntilIdle()
        assertNull(vm.state.value.receipt)
        assertEquals(frozen, store.pointer)
        assertFalse(vm.state.value.canEdit)
    } }

    @Test fun receiptRestoreDoesNotNeedExpiredParsedContext() = runTest { task { _, repo, store ->
        store.pointer = ImportRecoveryPointer.Receipt("receipt1")
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); advanceUntilIdle()
        assertEquals(0, repo.contextReads)
        assertEquals(ImportTaskPhase.RESULT, vm.state.value.phase)
        assertEquals("receipt1", vm.state.value.receipt?.receiptId)
        assertTrue(repo.resolveCalls.isEmpty())
    } }

    @Test fun badRecoveryNeverSilentlyStartsFreshImport() = runTest { task { _, repo, store ->
        store.failLoad = true
        val vm = CashImportTaskViewModel(repo, store)
        vm.restore(); advanceUntilIdle()
        assertEquals("import_recovery_invalid", vm.state.value.errorCode)
        assertFalse(vm.state.value.canEdit)
        vm.preview(); vm.confirm(); advanceUntilIdle()
        assertEquals(0, repo.contextReads)
        assertTrue(repo.confirmations.isEmpty())
    } }

    private suspend fun TestScope.task(block: suspend TestScope.(CashImportTaskViewModel, TaskRepository, TaskRecovery) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = TaskRepository(); val store = TaskRecovery()
            block(CashImportTaskViewModel(repo, store, newKey = { "original" }), repo, store)
        } finally { Dispatchers.resetMain() }
    }
}

private const val TASK_SESSION = "b22756f7-bdf3-4315-92b3-79fd14a4abd7"
private const val TASK_PLAN = "61aae347-16c4-4970-9897-9861c2be53fa"
private fun taskReceipt() = ImportReceipt("receipt1", TASK_PLAN, "import_confirm", true, "2026-10-23T00:00:00Z", "complete", emptyMap(), 0, 0, 1, null, null, null, null,
    importSessionId = TASK_SESSION, importSessionRevision = 3)
private fun taskFile() = object : FileSource {
    override val name = "synthetic.csv"
    override val mediaType: String? = null
    override val size: Long? = 1
    override suspend fun read() = byteArrayOf(1)
}
private fun taskItem(id: String) = ImportProjectedItem(id, "pending", "draft", ImportDisplay(null, null, null, null, null, emptyList()), false, emptyList(), emptyList(), true)
private fun taskResult(id: String, transactionId: String) = ImportResultItem(id, "row", "f:r$id", "created_posted", null, null, null, transactionId, null, null)

private class TaskRecovery : ImportRecoveryStore {
    var pointer: ImportRecoveryPointer? = ImportRecoveryPointer.Session(TASK_SESSION)
    var failLoad = false; var failSave = false
    var failClear = false
    var beforeClear: suspend () -> Unit = {}
    var beforeSave: suspend (ImportRecoveryPointer) -> Unit = {}
    override suspend fun load(): ImportRecoveryPointer? {
        if (failLoad) throw DomainFailure("import_recovery_invalid", 0, FailureCategory.RECOVERABLE)
        return pointer
    }
    override suspend fun save(value: ImportRecoveryPointer) {
        beforeSave(value)
        if (failSave) throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
        pointer = value
    }
    override suspend fun clear() {
        beforeClear()
        if (failClear) throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
        pointer = null
    }
}

internal class TaskRepository : CashImportLifecycleRepository {
    var current = ImportContext(TASK_SESSION, 2, "future", "open", emptyList(), emptyList(), ImportChoiceSet(), null, true, null)
    var contextReads = 0
    var pageFailure: DomainFailure? = null
    var pendingCount = 0L
    var latestPlan: ImportPlan? = null
    var previewFailure: DomainFailure? = null
    var failPreview = false
    var failFileMutation = false
    var failCancel = false
    var cancelFailure: DomainFailure? = null
    var cancelCalls = 0
    val resultPages = ArrayDeque<ImportResultPage>()
    val resultCalls = mutableListOf<Triple<String, ImportResultKind, String>>()
    var beforeResults: suspend () -> Unit = {}
    var contextFailure: DomainFailure? = null
    var receiptFailure: DomainFailure? = null
    var uploadAction: (suspend (suspend (ImportContext) -> Unit) -> ImportUploadBatch)? = null
    var uploadHandler: (suspend (List<ImportUpload>, ImportContext, suspend (ImportContext) -> Unit) -> ImportUploadBatch)? = null
    var sessionCreate: (suspend () -> ImportContext)? = null
    var sessionCreateCalls = 0
    var contextGate: CompletableDeferred<Unit>? = null
    val uploadCalls = mutableListOf<Pair<List<String>, ImportContext>>()
    val events = mutableListOf<String>()
    var lastChoices: ImportChoiceSet? = null
    var beforePreview: suspend () -> Unit = {}
    val pages = ArrayDeque<ImportItemPage>()
    val pageCalls = mutableListOf<Pair<String?, String>>()
    val indexedCalls = mutableListOf<Triple<Int?, Int, String>>()
    val confirmations = mutableListOf<ImportFrozenCommand>()
    val resolveCalls = mutableListOf<Pair<String, String>>()
    val resolutions = ArrayDeque<ImportResolveResult>()
    var confirmationReceipt = taskReceipt()
    var pendingReads = 0
    override suspend fun withPendingCounts(receipt: ImportReceipt): ImportReceipt {
        pendingReads++
        return receipt.copy(pendingItemCount = 0, needsAttentionCount = 0)
    }
    var deliverTwice = false
    var confirmationCompletions = 0
    var resolutionCompletions = 0
    var afterResolutionDelivery: suspend () -> Unit = {}
    var beforeConfirm: suspend (ImportFrozenCommand) -> Unit = {}
    override suspend fun context(sessionId: String): ImportContext { contextReads++; contextGate?.await(); contextFailure?.let { throw it }; return current }
    override suspend fun preview(sessionId: String, revision: Long, previousPlanId: String?, choices: ImportChoiceSet): ImportPlan {
        beforePreview()
        previewFailure?.let { throw it }
        events += "preview:$revision"; lastChoices = choices
        current = current.copy(revision = revision + 1, lastPlanId = TASK_PLAN, lastChoices = choices)
        if (failPreview) throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        return ImportPlan(TASK_PLAN, TASK_SESSION, revision + 1, "future", emptyMap(), mapOf("pending" to pendingCount, "all" to pendingCount), true, emptyList(), emptyList(), "all-cursor", emptyList()).also { latestPlan = it }
    }
    override suspend fun confirm(planId: String, revision: Long, idempotencyKey: String): ImportReceipt {
        val command = ImportFrozenCommand(planId, revision, idempotencyKey)
        confirmations += command; beforeConfirm(command); return confirmationReceipt
    }
    override suspend fun confirm(command: ImportFrozenCommand, onCommitted: suspend (ImportReceipt) -> Unit): ImportReceipt {
        val receipt = confirm(command.planId, command.revision, command.idempotencyKey)
        onCommitted(receipt)
        if (deliverTwice) onCommitted(receipt)
        confirmationCompletions++
        return receipt
    }
    override suspend fun resolve(command: ImportFrozenCommand, onCommitted: suspend (ImportReceipt) -> Unit): ImportResolveResult {
        val result = resolve(command.planId, command.idempotencyKey)
        if (result.status == "committed") result.receipt?.let { onCommitted(it); afterResolutionDelivery() }
        resolutionCompletions++
        return result
    }
    override suspend fun resolve(planId: String, idempotencyKey: String): ImportResolveResult {
        resolveCalls += planId to idempotencyKey; return resolutions.removeFirst()
    }
    override suspend fun receipt(receiptId: String): ImportReceipt { receiptFailure?.let { throw it }; return taskReceipt() }
    override suspend fun createSession(): ImportContext {
        sessionCreateCalls++
        return sessionCreate?.invoke() ?: current
    }
    override suspend fun upload(files: List<ImportUpload>, context: ImportContext, replacingFileRef: String?, onContext: suspend (ImportContext) -> Unit): ImportUploadBatch {
        uploadCalls += files.map { it.clientFileRef } to context
        return uploadHandler?.invoke(files, context, onContext) ?: uploadAction?.invoke(onContext) ?: error("unused")
    }
    override suspend fun removeFile(sessionId: String, fileRef: String, revision: Long): ImportContext {
        return mutateFile("remove", revision)
    }
    private fun mutateFile(kind: String, revision: Long): ImportContext {
        events += "$kind:$revision"
        current = current.copy(revision = revision + 1, lastPlanId = null)
        if (failFileMutation) throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        return current
    }
    override suspend fun cancel(sessionId: String): ImportContext {
        cancelCalls++
        cancelFailure?.let { throw it }
        current = current.copy(state = "cancelled", canPreview = false, files = emptyList(), lastPlanId = null)
        if (failCancel) throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        return current
    }
    override suspend fun plan(planId: String): ImportPlan = assertNotNull(latestPlan)
    override suspend fun items(planId: String, cursor: String?, limit: Int, confirmationStatus: String, startIndex: Int?): ImportItemPage {
        assertEquals(TASK_PLAN, planId); pageCalls += cursor to confirmationStatus; indexedCalls += Triple(startIndex, limit, confirmationStatus)
        pageFailure?.let { throw it }
        return pages.removeFirst().let { page -> page.copy(startIndex = startIndex ?: page.startIndex ?: 0, totalCount = page.totalCount ?: page.items.size) }
    }
    override suspend fun item(planId: String, itemId: String) = ImportItemDetail(itemId,
        listOf(ImportMemberDetail("f:r1", null, "create_draft", StructuredObject(emptyMap()), listOf("note"), listOf("apply", "defer"), null)),
        emptyList(), emptyList(), listOf(ImportPairOption("sg_one", "refund_offset", "defer", null, emptyList(), emptyList(), listOf("accept", "defer", "ignore"), null)), emptyList(),
        ImportEntryFields(StructuredObject(mapOf("note" to StructuredText("original"))), listOf("note"), "ie_whole"))
    override suspend fun processing(planId: String, cursor: String?, limit: Int): ImportProcessingPage = error("unused")
    override suspend fun receiptByKey(key: String): ImportReceipt = error("unused")
    override suspend fun results(receiptId: String, kind: ImportResultKind, after: String, limit: Int): ImportResultPage {
        resultCalls += Triple(receiptId, kind, after)
        beforeResults()
        return resultPages.removeFirst()
    }
    override suspend fun accounts(): List<ImportAccountListItem> = error("unused")
    override suspend fun account(accountId: String): ImportAccount = error("unused")
    override suspend fun createAccount(name: String, type: String, currencies: List<String>, idempotencyKey: String): ImportAccount = error("unused")
    override suspend fun updateAccount(accountId: String, revision: Long, patch: StructuredObject, idempotencyKey: String): ImportAccount = error("unused")
    override suspend fun ensureAccountCurrencies(requirements: List<ImportCurrencyRequirement>): List<ImportCurrencyRequirementResult> = error("unused")
    override suspend fun deleteAccount(accountId: String, revision: Long, idempotencyKey: String): ImportAccount = error("unused")
}
