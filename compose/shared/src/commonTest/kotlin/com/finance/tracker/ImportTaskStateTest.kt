package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*
import kotlin.test.*

class ImportTaskStateTest {
    @Test fun retryableRequestsKeepTheirConfirmationActionWithoutOfferingCancellation() {
        val remote = ImportTaskUiState(frozenCommand = ImportFrozenCommand("plan", 1, "key"),
            submission = ImportSubmissionState.RETRY_ORIGINAL, errorCode = "commit_failed")
        assertTrue(remote.showRecoveryAction)
        assertFalse(remote.copy(internalFailure = IllegalStateException("bug")).showRecoveryAction)
        assertNotNull(remote.retryOriginal().activeRequest)
        assertTrue(remote.copy(submission = ImportSubmissionState.UNKNOWN).showRecoveryAction)
        assertFalse(remote.copy(receipt = receipt()).showRecoveryAction)
    }

    @Test fun unknownSubmissionBlocksEditsAndRejectsUnrelatedDeliveries() {
        val state = ImportTaskUiState(frozenCommand = ImportFrozenCommand("ip_one", 4, "original"), submission = ImportSubmissionState.UNKNOWN)
        assertTrue(state.hasSubmission)
        assertFalse(state.canEdit)
        assertFalse(state.canConfirm)
        assertFalse(state.canAddFiles)
        assertFalse(state.canRemoveFiles)
        assertSame(state, state.beginRequest())
        assertSame(state, state.beginCancellation())
        assertSame(state, state.uploadStarted())
        val checking = state.beginResolution()
        val request = assertNotNull(checking.activeRequest)
        assertNull(checking.acceptReceipt(request, receipt().copy(planId = "other")).receipt)
        assertNull(checking.acceptReceipt(request.copy(sequence = request.sequence + 1), receipt()).receipt)
        val accepted = checking.acceptReceipt(request, receipt(), state.frozenCommand, "s1")
        assertEquals(receipt(), accepted.receipt)
        assertFalse(accepted.hasSubmission)
    }

    @Test fun refreshKeepsUnsavedAccountChoiceIncludingNoAccount() {
        for (target in listOf(ImportAccountTarget("a2", 8), ImportAccountTarget(null, null))) {
            val initial = ImportTaskUiState(context = context(null))
            val selected = initial.selectAccount("src", target)
            val started = selected.beginRequest()
            val refreshed = started.acceptContext(started.activeRequest!!, context(null))
            assertEquals(selected.choices.accountSelections, refreshed.choices.accountSelections)
            assertTrue(refreshed.previewDirty)
        }
    }
    @Test fun importAccountTypeMatchesTheExistingNameRule() {
        assertEquals("loan", cashImportAccountTypeForName("花呗账户"))
        assertEquals("loan", cashImportAccountTypeForName("招商银行信用卡"))
        assertEquals("cash", cashImportAccountTypeForName("微信零钱"))
    }

    @Test fun repeatedMemberApplyPreservesEarlierPatchesAndExplicitNullWhileOtherDecisionsClearThem() {
        val fields = detail().copy(members = listOf(detail().members.single().copy(
            plannedAction = "update_posted", rowRevision = 3,
            editableFields = listOf("amount", "account_id"), allowedActions = listOf("apply", "keep_existing", "defer"))))
        val first = prepared().loadedDetail("ip_one", fields).editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY,
            StructuredObject(mapOf("amount" to StructuredText("-12.5000")))))
        val next = first.loadedPlan(plan("ip_two", 5), first.choices).loadedDetail("ip_two", fields)
            .editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("account_id" to StructuredNull))))
        assertEquals(mapOf("amount" to StructuredText("-12.5000"), "account_id" to StructuredNull), next.choices.rows.single().patch.fields)
        for (decision in listOf(ImportRowDecision.DEFER, ImportRowDecision.KEEP_EXISTING)) {
            val cleared = next.editRow(ImportRecordChoice("f:r1", decision))
            assertTrue(cleared.choices.rows.single().patch.fields.isEmpty())
            val applied = cleared.editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("amount" to StructuredText("-3")))))
            assertEquals(mapOf("amount" to StructuredText("-3")), applied.choices.rows.single().patch.fields)
        }
    }

    @Test fun newMemberCannotKeepExistingEvenIfAnOldServerOffersTheAction() {
        val fields = detail().copy(members = listOf(detail().members.single().copy(
            allowedActions = listOf("apply", "keep_existing", "defer"))))
        val state = prepared().loadedDetail("ip_one", fields)
        assertFailsWith<DomainFailure> { state.editRow(ImportRecordChoice("f:r1", ImportRowDecision.KEEP_EXISTING)) }
        assertTrue(state.choices.rows.isEmpty())
    }

    @Test fun invalidPreviewInputClearsOnlyOptionalDecisionsAndAllowsReviewAgain() {
        val before = prepared().loadedDetail("ip_one", detail())
            .editRow(ImportRecordChoice("f:r1", ImportRowDecision.DEFER))
            .copy(needsContextRefresh = true)
        val after = before.rejectInvalidPreviewInput("plan_input_invalid")
        assertTrue(after.choices.rows.isEmpty())
        assertEquals(before.choices.accountSelections, after.choices.accountSelections)
        assertTrue(after.previewDirty)
        assertFalse(after.needsContextRefresh)
        assertTrue(after.canEdit)
    }

    @Test fun wholeEntryEditUsesOnlyItsExplicitTargetAndPreservesSourceDecisions() {
        val entry = ImportEntryFields(StructuredObject(mapOf("note" to StructuredText("original"))), listOf("note", "category_id"), "ie_whole")
        val original = prepared().loadedDetail("ip_one", detail().copy(entry = entry))
            .editRow(ImportRecordChoice("f:r1", ImportRowDecision.DEFER))
        val edited = original.editEntry(ImportEntryChoice("ie_whole", StructuredObject(mapOf("note" to StructuredText("")))))
            .editEntry(ImportEntryChoice("ie_whole", StructuredObject(mapOf("category_id" to StructuredNull))))
        assertEquals(original.choices.rows, edited.choices.rows)
        assertEquals(StructuredText(""), edited.choices.entries.single().patch.fields["note"])
        assertEquals(StructuredNull, edited.choices.entries.single().patch.fields["category_id"])
        assertTrue(edited.previewDirty)
        assertFailsWith<DomainFailure> { original.editEntry(ImportEntryChoice("invented", StructuredObject(emptyMap()))) }
        assertFailsWith<DomainFailure> { original.editEntry(ImportEntryChoice("ie_whole", StructuredObject(mapOf("amount" to StructuredText("1"))))) }
    }

    @Test fun defaultReviewLoadsPendingPageAndExplicitAllGetsItsOwnPage() {
        val initial = prepared().loadedPlan(plan().copy(itemCounts = mapOf("pending" to 2L)), ImportChoiceSet())
        assertEquals("pending", initial.filter)
        assertFalse(initial.itemsInitialized)
        val pending = initial.changeFilter("pending")
        assertFalse(pending.itemsInitialized)
        val all = initial.changeFilter("all")
        assertEquals("all", all.filter)
        assertFalse(all.itemsInitialized)
        val page = all.itemsLoaded("ip_one", "all")
        assertTrue(page.itemsInitialized)
    }

    @Test fun explicitAllSurvivesRepreviewWhileZeroPendingAutomaticallyShowsAll() {
        val pendingPlan = plan().copy(itemCounts = mapOf("pending" to 2L))
        val initial = prepared().loadedPlan(pendingPlan, ImportChoiceSet())
        val all = initial.changeFilter("all").loadedPlan(pendingPlan.copy(planId = "ip_two", sessionRevision = 5), ImportChoiceSet())
        assertEquals("all", all.filter)
        assertFalse(all.itemsInitialized)
        val cleared = initial.loadedPlan(pendingPlan.copy(itemCounts = mapOf("pending" to 0L)), ImportChoiceSet())
        assertEquals("all", cleared.filter)
        assertFalse(cleared.itemsInitialized)
        val loadedEmpty = cleared.itemsLoaded("ip_one", "all")
        assertTrue(loadedEmpty.itemsInitialized)
        val pendingAgain = cleared.loadedPlan(pendingPlan, ImportChoiceSet())
        assertEquals("pending", pendingAgain.filter)
    }

    @Test fun authoritativeSameSessionReceiptDropsOldPlanButOrdinaryReceiptCannotBypassBinding() {
        val session = "s1"
        val first = "first"
        val other = "other"
        val oldFile = ImportPlanFile("old", "synthetic.csv", "failed", null, emptyList(), "row_unreadable", true)
        val prepared = prepared().let { it.copy(context = it.context!!.copy(sessionId = session),
            plan = it.plan!!.copy(planId = first, sessionId = session, files = listOf(oldFile)), resultFiles = listOf(oldFile)) }
        val pending = prepared.beginConfirmation("original").failed(DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE))
        val receipt = receipt().copy(planId = other, importSessionRevision = 5)
        assertNull(pending.received(receipt).receipt)
        val completed = pending.resolved(ImportResolveResult("committed", receipt))
        assertEquals(receipt, completed.receipt)
        assertTrue(completed.resultFiles.isEmpty())
        assertNull(completed.plan)
        for (invalid in listOf(receipt.copy(importSessionId = "other"), receipt.copy(importSessionRevision = 4),
            receipt.copy(planId = first, operationKind = "account_create"))) {
            val rejected = pending.resolved(ImportResolveResult("committed", invalid))
            assertNull(rejected.receipt)
            assertEquals(ImportSubmissionState.UNKNOWN, rejected.submission)
        }
    }

    @Test fun restoresFullChoicesAndNeverReplacesExplicitClearWithSuggestion() {
        val clear = ImportAccountSelection("src", ImportAccountTarget(null, null))
        val choices = ImportChoiceSet(listOf(clear), listOf(ImportRecordChoice("f:r1", ImportRowDecision.DEFER)))
        val state = ImportTaskUiState().loadedContext(context(choices))
        assertEquals(choices, state.choices)
        assertNull(state.choices.accountSelections.single().target.accountId)
    }

    @Test fun unchangedSuggestionsFillOnlyMissingSelections() {
        val state = ImportTaskUiState().loadedContext(context(null))
        assertEquals("a1", state.choices.accountSelections.single().target.accountId)
        assertEquals(7L, state.choices.accountSelections.single().target.revision)
    }

    @Test fun defaultMergeFansOutSameNameSelectionAcrossChannels() {
        val state = ImportTaskUiState().loadedContext(context(ImportChoiceSet(), listOf(
            sourceAccount("ali", "alipay", "零钱"), sourceAccount("wechat", "wechat", "零钱"),
        )))
        assertTrue(state.mergeSameNameAcrossChannels)
        val selected = state.selectAccount("ali", ImportAccountTarget("target", 9))
        assertEquals(mapOf("ali" to "target", "wechat" to "target"),
            selected.choices.accountSelections.associate { it.sourceAccountRef to it.target.accountId })
        assertTrue(selected.previewDirty)
    }

    @Test fun disablingMergeAllowsDifferentTargetsForChannels() {
        val state = ImportTaskUiState().loadedContext(context(ImportChoiceSet(), listOf(
            sourceAccount("ali", "alipay", "零钱"), sourceAccount("wechat", "wechat", "零钱"),
        )))
        val selectedAlipay = state.selectAccount("ali", ImportAccountTarget("target-a", 9)).setMergeSameNameAcrossChannels(false)
        val selectedWechat = selectedAlipay.selectAccount("wechat", ImportAccountTarget("target-b", 10))
        assertEquals(mapOf("ali" to "target-a", "wechat" to "target-b"),
            selectedWechat.choices.accountSelections.associate { it.sourceAccountRef to it.target.accountId })
        assertFalse(selectedWechat.mergeSameNameAcrossChannels)
    }

    @Test fun restoringIndependentMappingsDoesNotDiscardAnExistingPlanChoice() {
        val accounts = listOf(sourceAccount("ali", "alipay", "银行卡"), sourceAccount("wechat", "wechat", "银行卡"))
        val first = ImportAccountSelection("ali", ImportAccountTarget("a", 7))
        val second = ImportAccountSelection("wechat", ImportAccountTarget("b", 9))
        for (picks in listOf(listOf(first, second), listOf(first))) {
            val saved = ImportChoiceSet(accountSelections = picks)
            val restored = ImportTaskUiState().loadedContext(context(saved, accounts).copy(lastPlanId = "ip_one"))
            assertEquals(saved, restored.choices)
            assertFalse(restored.mergeSameNameAcrossChannels)
            assertFalse(restored.previewDirty)
            assertTrue(restored.setMergeSameNameAcrossChannels(true).choices.accountSelections.isEmpty())
        }
        val shared = ImportChoiceSet(accountSelections = listOf(first, second.copy(target = first.target)))
        assertTrue(ImportTaskUiState().loadedContext(context(shared, accounts).copy(lastPlanId = "ip_one")).mergeSameNameAcrossChannels)
    }

    @Test fun enablingMergeClearsConflictingRestoredSelections() {
        val choices = ImportChoiceSet(accountSelections = listOf(
            ImportAccountSelection("ali", ImportAccountTarget("target-a", 9)),
            ImportAccountSelection("wechat", ImportAccountTarget("target-b", 10)),
        ))
        val state = ImportTaskUiState(mergeSameNameAcrossChannels = false).loadedContext(context(choices, listOf(
            sourceAccount("ali", "alipay", "零钱"), sourceAccount("wechat", "wechat", "零钱"),
        ))).setMergeSameNameAcrossChannels(true)
        assertTrue(state.choices.accountSelections.isEmpty())
        assertTrue(state.previewDirty)
    }

    @Test fun mergedCreationIncludesAllCurrenciesWithoutModifyingTheMembers() {
        val first = sourceAccount("a", "alipay", "银行卡")
        val second = sourceAccount("b", "wechat", "银行卡").copy(currencies = listOf("USD", "CNY"))
        val merged = mergedImportAccount(listOf(first, second))
        assertEquals("a", merged.sourceAccountRef)
        assertEquals(listOf("CNY", "USD"), merged.currencies)
        assertEquals(listOf("CNY"), first.currencies)
    }

    @Test fun sameNameAccountsWithinOneChannelShareOneTarget() {
        val state = ImportTaskUiState().loadedContext(context(ImportChoiceSet(), listOf(
            sourceAccount("ali-one", "alipay", "零钱"), sourceAccount("ali-two", "alipay", "零钱"),
        )))
        val selected = state.selectAccount("ali-one", ImportAccountTarget("target-a", 9))
        assertEquals(mapOf("ali-one" to "target-a", "ali-two" to "target-a"),
            selected.choices.accountSelections.associate { it.sourceAccountRef to it.target.accountId })
    }

    @Test fun repeatedSameNameAccountsAcrossChannelsAllShareOneTarget() {
        val state = ImportTaskUiState().loadedContext(context(ImportChoiceSet(), listOf(
            sourceAccount("ali-one", "alipay", "零钱"), sourceAccount("ali-two", "alipay", "零钱"),
            sourceAccount("wechat", "wechat", "零钱"),
        )))
        val selected = state.selectAccount("wechat", ImportAccountTarget("target", 9))
        assertEquals(mapOf("ali-one" to "target", "ali-two" to "target", "wechat" to "target"),
            selected.choices.accountSelections.associate { it.sourceAccountRef to it.target.accountId })
    }

    @Test fun confirmsOnceWithFrozenPlanRevisionAndKey() {
        val prepared = prepared()
        val sending = prepared.beginConfirmation("original-key")
        assertEquals(ImportFrozenCommand("ip_one", 4, "original-key"), sending.frozenCommand)
        assertEquals(ImportSubmissionState.SAVING, sending.submission)
        assertFalse(sending.canConfirm)
        assertEquals(sending, sending.beginConfirmation("another-key"))
        assertFalse(sending.canEdit)
    }

    @Test fun unknownFailureKeepsFrozenCommandAndBlocksEditing() {
        val sending = prepared().beginConfirmation("original")
        val unknown = sending.failed(DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE))
        assertEquals(ImportSubmissionState.UNKNOWN, unknown.submission)
        assertEquals(sending.frozenCommand, unknown.frozenCommand)
        assertFalse(unknown.canEdit)
        assertFalse(unknown.canConfirm)
    }

    @Test fun resolvePendingRetryAndNotCommittedStayDistinct() {
        val unknown = prepared().beginConfirmation("original").failed(DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN))
        val pending = unknown.resolved(ImportResolveResult("pending", null))
        assertEquals(ImportSubmissionState.UNKNOWN, pending.submission)
        assertEquals(unknown.frozenCommand, pending.frozenCommand)
        val retry = pending.resolved(ImportResolveResult("retry_original", null))
        assertEquals(ImportSubmissionState.RETRY_ORIGINAL, retry.submission)
        assertEquals(unknown.frozenCommand, retry.frozenCommand)
        val absent = pending.resolved(ImportResolveResult("not_committed", null))
        assertNull(absent.frozenCommand)
        assertNull(absent.plan)
        assertTrue(absent.needsContextRefresh)
        assertFalse(absent.canConfirm)
    }

    @Test fun matchingPlanAloneDoesNotMakeAnotherOperationAnImportReceipt() {
        val saving = prepared().beginConfirmation("original")
        val request = assertNotNull(saving.activeRequest)
        val command = assertNotNull(saving.frozenCommand)
        val unrelated = receipt().copy(operationKind = "account_create")
        val rejected = saving.acceptReceipt(request, unrelated, command)
        assertNull(rejected.receipt)
        assertEquals(command, rejected.frozenCommand)
        val result = receipt()
        assertEquals(result, saving.acceptReceipt(request, result, command).receipt)
    }

    @Test fun committedResolutionRequiresRealCommittedReceipt() {
        val unknown = prepared().beginConfirmation("original").failed(DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN))
        assertEquals(ImportSubmissionState.UNKNOWN, unknown.resolved(ImportResolveResult("committed", null)).submission)
        val done = unknown.resolved(ImportResolveResult("committed", receipt()))
        assertEquals(ImportTaskPhase.RESULT, done.phase)
        assertEquals("receipt1", done.receipt?.receiptId)
        assertNull(done.frozenCommand)
        assertFalse(done.canEdit)
    }

    @Test fun newPlanKeepsRowChoicesButClearsOldDetailAndPages() {
        val choices = ImportChoiceSet(rows = listOf(ImportRecordChoice("f:r1", ImportRowDecision.DEFER)))
        val state = prepared().copy(choices = choices, processingItems = listOf(processing()))
        val latest = state.loadedPlan(plan("ip_two", 5), choices)
        assertEquals(choices, latest.choices)
        assertTrue(latest.details.isEmpty())
        assertTrue(latest.processingItems.isEmpty())
        assertEquals("ip_two", latest.context?.lastPlanId)
        assertEquals(5L, latest.context?.revision)
    }

    @Test fun latePagesAndDetailsNeverCrossPlanOrFilter() {
        val state = prepared().copy(itemsInitialized = false).beginRequest()
        val request = assertNotNull(state.activeRequest)
        assertEquals(state, state.itemsLoaded("other-plan", "all"))
        assertEquals(state, state.itemsLoaded("ip_one", "pending"))
        assertEquals(state, state.acceptDetail(request, "other-plan", detail()))
        val filtered = state.finishRequest(request).changeFilter("pending")
        assertFalse(filtered.itemsInitialized)
    }

    @Test fun allowedEditsBecomeDirtyUntilNewPreviewAndCannotUseMissingFields() {
        val state = prepared().loadedDetail("ip_one", detail())
        val changed = state.editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("note" to StructuredText("新备注")))))
        assertTrue(changed.previewDirty)
        assertFalse(changed.canConfirm)
        assertFailsWith<DomainFailure> { state.editRow(ImportRecordChoice("f:r1", ImportRowDecision.APPLY, StructuredObject(mapOf("amount" to StructuredText("9"))))) }
        assertEquals(state.choices, state.beginConfirmation("original").editRow(ImportRecordChoice("f:r1", ImportRowDecision.DEFER)).choices)
    }

    @Test fun oldPlanResponseCannotUndoANewerFileRevision() {
        val newer = prepared().copy(context = context(ImportChoiceSet()).copy(revision = 6, lastPlanId = null), plan = null).beginRequest()
        assertEquals(newer, newer.acceptPlan(assertNotNull(newer.activeRequest), plan(revision = 4), ImportChoiceSet()))
    }

    @Test fun notCommittedResolutionRequiresContextRefreshBeforeAnyMoreEdits() {
        val pending = prepared().beginConfirmation("original").failed(DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN))
        val absent = pending.resolved(ImportResolveResult("not_committed", null))
        assertFalse(absent.canEdit)
        assertEquals(absent, absent.selectAccount("src", ImportAccountTarget("a2", 1)))
    }

    @Test fun internalRollbackKeepsOriginalKeyWithoutOrdinaryRetry() {
        val original = IllegalStateException("invariant")
        val failed = prepared().beginConfirmation("original").failed(
            DomainFailure("internal_error", 500, FailureCategory.UNKNOWN, commitState = "not_committed"))
            .copy(internalFailure = original)
        assertEquals(failed, failed.retryOriginal())
        assertEquals("original", failed.frozenCommand?.idempotencyKey)
    }

    @Test fun knownRollbackRetriesTheSameFrozenRequestAndCommittedResultClearsPreviewRows() {
        val sending = prepared().loadedDetail("ip_one", detail()).beginConfirmation("original")
        val rolledBack = sending.failed(DomainFailure("commit_failed", 503, FailureCategory.RECOVERABLE, commitState = "not_committed"))
        assertEquals(ImportSubmissionState.RETRY_ORIGINAL, rolledBack.submission)
        assertEquals(sending.frozenCommand, rolledBack.retryOriginal().frozenCommand)
        val done = rolledBack.received(receipt())
        assertTrue(done.details.isEmpty())
        assertFalse(done.itemsInitialized)
    }

    @Test fun committedResultRejectsLatePreviewPagesDetailsAndProcessing() {
        val sending = prepared().beginConfirmation("original")
        val request = assertNotNull(sending.activeRequest)
        val done = sending.acceptReceipt(request, receipt(), sending.frozenCommand)
        assertNull(done.plan)
        assertEquals(done, done.itemsLoaded("ip_one", "all"))
        assertEquals(done, done.acceptDetail(request, "ip_one", detail()))
        assertEquals(done, done.acceptProcessingPage(request, "ip_one", ImportProcessingPage(listOf(processing()), null), false))
    }

    @Test fun oldContextRevisionAndOtherSessionCannotOverwriteCurrentPlan() {
        val state = prepared().beginRequest()
        val request = assertNotNull(state.activeRequest)
        assertEquals(state, state.acceptContext(request, context(ImportChoiceSet())))
        assertEquals(state, state.acceptContext(request, context(ImportChoiceSet()).copy(sessionId = "other")))
        val restarted = ImportTaskUiState().beginRequest()
        assertEquals(restarted, restarted.acceptContext(request, context(null)))
    }

    @Test fun oldResolveCannotClearNewFrozenSubmissionAndWrongReceiptCannotCompleteIt() {
        val first = prepared().beginConfirmation("first").failed(DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN)).beginResolution()
        val oldRequest = assertNotNull(first.activeRequest)
        val absent = first.acceptResolution(oldRequest, ImportResolveResult("not_committed", null)).finishRequest(oldRequest)
        val secondPlan = absent.loadedContext(context(ImportChoiceSet())).loadedPlan(plan("ip_two", 5), ImportChoiceSet())
        val second = secondPlan.itemsLoaded("ip_two", secondPlan.filter).beginConfirmation("second")
        assertEquals(second, second.acceptResolution(oldRequest, ImportResolveResult("not_committed", null)))
        assertEquals(second, second.confirmationFailed(oldRequest, DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN)))
        assertEquals(second, second.acceptReceipt(oldRequest, receipt()))
        assertEquals(second, second.finishRequest(oldRequest))
        val wrong = second.acceptReceipt(assertNotNull(second.activeRequest), receipt().copy(planId = "other-plan"))
        assertNull(wrong.receipt)
        assertEquals(second.frozenCommand, wrong.frozenCommand)
    }

    @Test fun wrongSessionOrRevisionCannotCompleteEvenWhenPlanMatches() {
        val sending = prepared().beginConfirmation("original")
        val token = assertNotNull(sending.activeRequest)
        val command = assertNotNull(sending.frozenCommand)
        val current = receipt().copy(operationKind = "import_confirm", importSessionId = "s1", importSessionRevision = command.revision)
        for (wrong in listOf(current.copy(importSessionId = "other"), current.copy(importSessionRevision = command.revision + 1),
            current.copy(operationKind = "import"), current.copy(importSessionId = null))) {
            assertNull(sending.acceptReceipt(token, wrong, command).receipt)
            assertNull(sending.acceptResolution(token, ImportResolveResult("committed", wrong), command, "s1").receipt)
        }
    }

    @Test fun importReceiptRejectsAnotherOperationOrMismatchedRestoredId() {
        val sending = prepared().beginConfirmation("original")
        val request = assertNotNull(sending.activeRequest)
        val command = assertNotNull(sending.frozenCommand)
        val receipt = receipt()
        assertNull(sending.acceptReceipt(request, receipt, command.copy(idempotencyKey = "other")).receipt)
        assertNull(sending.acceptReceipt(request.copy(sequence = request.sequence + 1), receipt, command).receipt)
        val done = sending.acceptReceipt(request, receipt, command)
        assertEquals(ImportTaskPhase.RESULT, done.phase)
        assertEquals(receipt, done.receipt)
        assertEquals(command.planId, done.receipt?.planId)
        val restored = ImportTaskUiState(receiptToFetch = receipt.receiptId).beginRequest()
        val restoreRequest = assertNotNull(restored.activeRequest)
        assertEquals(receipt, restored.acceptReceipt(restoreRequest, receipt).receipt)
        assertNull(restored.acceptReceipt(restoreRequest, receipt.copy(receiptId = "different")).receipt)
        val reopened = restored.copy(context = context(ImportChoiceSet()).copy(state = "committed", receiptId = receipt.receiptId))
        assertNull(reopened.acceptReceipt(restoreRequest, receipt.copy(importSessionId = "other")).receipt)
        assertEquals(receipt, reopened.acceptReceipt(restoreRequest, receipt).receipt)
    }

    @Test fun malformedSuccessCannotCompleteConfirmationOrRestoredReceipt() {
        val sending = prepared().beginConfirmation("original")
        val request = assertNotNull(sending.activeRequest)
        val command = assertNotNull(sending.frozenCommand)
        val good = receipt()
        val invalid = listOf(good.copy(receiptId = ""), good.copy(committed = false), good.copy(operationKind = "account_create"))
        for (receipt in invalid) {
            assertNull(sending.acceptReceipt(request, receipt, command).receipt)
            assertNull(sending.acceptResolution(request, ImportResolveResult("committed", receipt), command).receipt)
            val restored = ImportTaskUiState(receiptToFetch = receipt.receiptId).beginRequest()
            assertNull(restored.acceptReceipt(assertNotNull(restored.activeRequest), receipt).receipt)
        }
        val file = ImportPlanFile("file", "synthetic.csv", "ready", 1, emptyList(), null, false)
        val withFiles = sending.copy(plan = assertNotNull(sending.plan).copy(files = listOf(file)))
        val resolved = withFiles.acceptResolution(request, ImportResolveResult("committed", good), command)
        assertEquals(good, resolved.receipt)
        assertEquals(listOf(file), resolved.resultFiles)
    }

    private fun ImportTaskUiState.loadedContext(value: ImportContext): ImportTaskUiState {
        val requested = beginRequest(); val token = assertNotNull(requested.activeRequest)
        return requested.acceptContext(token, value).finishRequest(token)
    }
    private fun ImportTaskUiState.loadedPlan(value: ImportPlan, choices: ImportChoiceSet): ImportTaskUiState {
        val requested = beginRequest(); val token = assertNotNull(requested.activeRequest)
        return requested.acceptPlan(token, value, choices).finishRequest(token)
    }
    private fun ImportTaskUiState.loadedDetail(planId: String, detail: ImportItemDetail): ImportTaskUiState {
        val requested = beginRequest(); val token = assertNotNull(requested.activeRequest)
        return requested.acceptDetail(token, planId, detail).finishRequest(token)
    }
    private fun ImportTaskUiState.failed(failure: DomainFailure): ImportTaskUiState {
        val token = assertNotNull(activeRequest)
        return confirmationFailed(token, failure).finishRequest(token)
    }
    private fun ImportTaskUiState.resolved(value: ImportResolveResult): ImportTaskUiState {
        val requested = beginResolution(); val token = assertNotNull(requested.activeRequest)
        return requested.acceptResolution(token, value, requested.frozenCommand).finishRequest(token)
    }
    private fun ImportTaskUiState.received(value: ImportReceipt): ImportTaskUiState {
        val requested = if (activeRequest != null) this else beginResolution()
        val token = assertNotNull(requested.activeRequest)
        return requested.acceptReceipt(token, value, requested.frozenCommand).finishRequest(token)
    }

    @Test fun olderUploadedContextCannotReplaceNewerRevision() {
        val base = prepared().copy(context = context(ImportChoiceSet()).copy(revision = 5))
        assertSame(base, base.acceptUploadedContext(base.context!!.copy(revision = 4)))
        assertEquals(6, base.acceptUploadedContext(base.context.copy(revision = 6)).context?.revision)
    }

    @Test fun uploadingBlocksEditingButStillAllowsQueuedFileRemoval() {
        val base = prepared()
        val uploading = base.copy(activeUploads = 1, busy = true)
        assertFalse(uploading.canEdit)
        assertTrue(uploading.canRemoveFilesWhileUploading)
        // 本地失败项同样可在上传中移除。
        assertTrue(uploading.canRemoveFiles)
        // 其它阻塞原因（例如待刷新、会话关闭、只读提交态）不放行移除。
        assertFalse(uploading.copy(needsContextRefresh = true).canRemoveFilesWhileUploading)
        assertFalse(uploading.copy(needsContextRefresh = true).canRemoveFiles)
        assertFalse(uploading.copy(context = uploading.context!!.copy(state = "closed")).canRemoveFilesWhileUploading)
        assertFalse(uploading.copy(submission = ImportSubmissionState.SAVING).canRemoveFilesWhileUploading)
        assertFalse(base.canRemoveFilesWhileUploading)
    }

    private fun prepared(): ImportTaskUiState {
        val context = context(ImportChoiceSet())
        val ready = ImportTaskUiState().loadedContext(context).loadedPlan(plan(), ImportChoiceSet())
        return ready.itemsLoaded("ip_one", ready.filter)
    }
    private fun context(choices: ImportChoiceSet?, sourceAccounts: List<ImportSourceAccount> = listOf(
        sourceAccount("src", "alipay", "零钱", ImportAccountTarget("a1", 7), "confirmed_mapping"),
    )) = ImportContext("s1", 3, "2099-01-01", "open", emptyList(), sourceAccounts, choices, null, true, null)
    private fun sourceAccount(ref: String, sourceType: String, name: String,
        suggestion: ImportAccountTarget? = null, basis: String = "none") =
        ImportSourceAccount(ref, sourceType, name, listOf("CNY"), 1, suggestion, basis, null)
    private fun plan(id: String = "ip_one", revision: Long = 4) = ImportPlan(id, "s1", revision, "2099-01-01", emptyMap(), emptyMap(), true,
        listOf(ImportProjectedItem("item1", "pending", "draft", ImportDisplay(null, null, null, null, null, emptyList()), false,
            listOf(ImportMemberRef("f:r1", null)), emptyList(), true)), emptyList(), "next", emptyList())
    private fun detail() = ImportItemDetail("item1", listOf(ImportMemberDetail("f:r1", null, "create_posted", StructuredObject(emptyMap()),
        listOf("note"), listOf("apply", "defer"), null)), emptyList(), emptyList(), emptyList(), emptyList())
    private fun processing() = ImportProcessingDetail("f", "skip", "未能读取")
    private fun receipt() = ImportReceipt("receipt1", "ip_one", "import_confirm", true, "2026-01-01", "partial", emptyMap(),
        1, 1, 9, null, null, null, null, importSessionId = "s1", importSessionRevision = 4)
}
