package com.finance.tracker.presentation

import com.finance.tracker.domain.*
import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.business.contracts.CashImportConfirmationStatus
import kotlin.random.Random

enum class ImportTaskPhase { PREPARE, REVIEW, RESULT }
enum class ImportSubmissionState { IDLE, SAVING, UNKNOWN, CHECKING, RETRY_ORIGINAL, COMPLETE }
data class ImportTaskRequest(val taskId: Long, val sequence: Long)

data class ImportTaskUiState(
    val taskId: Long = Random.nextLong(),
    val requestSequence: Long = 0,
    val activeRequest: ImportTaskRequest? = null,
    val resultFiles: List<ImportPlanFile> = emptyList(),
    val cancelledTaskId: Long? = null,
    val phase: ImportTaskPhase = ImportTaskPhase.PREPARE,
    val context: ImportContext? = null,
    val mergeSameNameAcrossChannels: Boolean = true,
    val plan: ImportPlan? = null,
    val choices: ImportChoiceSet = ImportChoiceSet(),
    val items: List<ImportProjectedItem> = emptyList(),
    val nextCursor: String? = null,
    val itemsInitialized: Boolean = false,
    val filter: String = "all",
    val requestedFilter: String? = null,
    val details: Map<String, ImportItemDetail> = emptyMap(),
    val processingItems: List<ImportProcessingDetail> = emptyList(),
    val processingNextCursor: String? = null,
    val processingInitialized: Boolean = false,
    val receipt: ImportReceipt? = null,
    val resultPages: Map<ImportResultKind, ImportResultPage> = emptyMap(),
    val resultProjectionVersionFloor: Long = 0,
    val receiptToFetch: String? = null,
    val frozenCommand: ImportFrozenCommand? = null,
    val recoveryBatchId: String? = null,
    val submission: ImportSubmissionState = ImportSubmissionState.IDLE,
    val previewDirty: Boolean = false,
    val previewContentRejected: Boolean = false,
    val needsContextRefresh: Boolean = false,
    val recoveryReady: Boolean = true,
    val localFileFailures: List<ImportLocalFileFailure> = emptyList(),
    val unprocessedFileRefs: List<String> = emptyList(),
    val busy: Boolean = false,
    val activeUploads: Int = 0,
    val errorCode: String? = null,
    val errorDiagnostic: ImportDiagnostic? = null,
    val internalFailure: Throwable? = null,
    val completionRetryExhausted: Boolean = false,
    val workStage: ImportWorkStage? = null,
    val observedConfirmation: CashImportConfirmation? = null,
    val cancellationError: String? = null,
    val requestingCancellation: Boolean = false,
) {
    val activelyImporting: Boolean get() = busy && activeRequest != null && !confirmationCancelled && internalFailure == null &&
        (hasSubmission || workStage != null)
    val confirmationStatus: CashImportConfirmationStatus? get() = observedConfirmation?.status
    val confirmationCancelled: Boolean get() = confirmationStatus == CashImportConfirmationStatus.CANCELLED
    val canCancelConfirmation: Boolean get() = !requestingCancellation && hasCancellableOperation
    val hasCancellableOperation: Boolean get() = activelyImporting && recoveryBatchId != null && receipt == null &&
        confirmationStatus in setOf(CashImportConfirmationStatus.ACCEPTED, CashImportConfirmationStatus.RUNNING)
    val hasSubmission: Boolean get() = frozenCommand != null || recoveryBatchId != null
    val needsNewLedgerPreview: Boolean get() = receipt == null && frozenCommand != null &&
        errorCode == "ledger_version_mismatch" && submission == ImportSubmissionState.UNKNOWN
    val showRecoveryAction: Boolean get() = if (confirmationCancelled) false else if (receipt != null) recoveryBatchId != null && internalFailure == null &&
        submission in setOf(ImportSubmissionState.COMPLETE, ImportSubmissionState.CHECKING) else
        (internalFailure == null || submission != ImportSubmissionState.RETRY_ORIGINAL) && hasSubmission

    private val canEditIgnoringBusy: Boolean get() = internalFailure == null && recoveryReady && submission == ImportSubmissionState.IDLE &&
        !needsContextRefresh && !hasSubmission && receipt == null && receiptToFetch == null && (context == null || context.state == "open")
    val canEdit: Boolean get() = canEditIgnoringBusy && !busy
    val canAdjustRejectedPreviewFiles: Boolean get() = previewContentRejected && plan == null && canEditIgnoringBusy
    val canAddFiles: Boolean get() = internalFailure == null && recoveryReady && submission == ImportSubmissionState.IDLE && !hasSubmission && receipt == null &&
        receiptToFetch == null && phase == ImportTaskPhase.PREPARE && (context == null || context.state == "open")
    val canConfirm: Boolean get() = canEdit && phase == ImportTaskPhase.REVIEW && itemsInitialized && !previewDirty && !needsContextRefresh &&
        plan?.canCommit == true && context?.revision == plan.sessionRevision

    /** 上传进行中只阻塞编辑；已上传文件仍可排队移除，等上传结束后执行。 */
    val canRemoveFilesWhileUploading: Boolean get() = activeUploads > 0 && canEditIgnoringBusy

    /** 移除文件（服务端已上传文件或本地失败项）：上传中放行并排队，其余阻塞原因不放行。 */
    val canRemoveFiles: Boolean get() = canEdit || canRemoveFilesWhileUploading

    private fun requestStarted(): ImportTaskUiState = copy(requestSequence = requestSequence + 1,
        activeRequest = ImportTaskRequest(taskId, requestSequence + 1), busy = true)

    fun beginCancellation(): ImportTaskUiState = if (recoveryBatchId != null || !recoveryReady || busy || receipt != null || receiptToFetch != null ||
        hasSubmission && submission != ImportSubmissionState.RETRY_ORIGINAL) this
        else requestStarted().copy(needsContextRefresh = true)

    fun beginRequest(): ImportTaskUiState = if (busy || hasSubmission) this else requestStarted()
    fun finishRequest(request: ImportTaskRequest): ImportTaskUiState = if (activeRequest != request) this else copy(activeRequest = null, busy = activeUploads > 0, workStage = null)

    fun uploadStarted(): ImportTaskUiState = if (hasSubmission || receipt != null) this
        else copy(activeUploads = activeUploads + 1, busy = true)
    fun uploadFinished(): ImportTaskUiState {
        val remaining = (activeUploads - 1).coerceAtLeast(0)
        return copy(activeUploads = remaining, busy = activeRequest != null || remaining > 0)
    }

    fun acceptContext(request: ImportTaskRequest, value: ImportContext): ImportTaskUiState {
        if (activeRequest != request || hasSubmission || receipt != null || phase == ImportTaskPhase.RESULT ||
            context != null && (context.sessionId != value.sessionId || (value.revision ?: 0) < (context.revision ?: 0)) && value.state != "committed") return this
        if (context != null && context.sessionId != value.sessionId) return this
        return mergedContext(value)
    }

    fun acceptUploadedContext(value: ImportContext): ImportTaskUiState {
        if (hasSubmission || receipt != null || phase == ImportTaskPhase.RESULT) return this
        if (context != null && context.sessionId != value.sessionId) return this
        if (context != null && (value.revision ?: 0) < (context.revision ?: 0) && value.state != "committed") return this
        return mergedContext(value, preserveUploadState = true)
    }

    private fun mergedContext(value: ImportContext, preserveUploadState: Boolean = false): ImportTaskUiState {
        val serverChoices = value.lastChoices ?: ImportChoiceSet(accountSelections = value.sourceAccounts.mapNotNull { group ->
            val target = group.selection ?: group.suggestion?.takeIf { it.accountId != null && it.revision != null }
            target?.let { ImportAccountSelection(group.sourceAccountRef, it) }
        })
        val preserveLocal = previewDirty && context?.sessionId == value.sessionId
        val existingRefs = context?.sourceAccounts.orEmpty().map { it.sourceAccountRef }.toSet()
        val validRefs = value.sourceAccounts.map { it.sourceAccountRef }.toSet()
        val restored = if (preserveLocal) serverChoices.copy(accountSelections =
            choices.accountSelections.filter { it.sourceAccountRef in validRefs } +
                serverChoices.accountSelections.filter { it.sourceAccountRef !in existingRefs }) else serverChoices
        val normalizedSelections = if (mergeSameNameAcrossChannels)
            normalizeMergedAccountSelections(value.sourceAccounts, restored.accountSelections) else restored.accountSelections
        val normalizedChoices = restored.copy(accountSelections = normalizedSelections)
        return copy(phase = ImportTaskPhase.PREPARE, context = value, choices = normalizedChoices, plan = null,
            items = emptyList(), nextCursor = null, itemsInitialized = false, details = emptyMap(),
            processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
            receiptToFetch = value.receiptId, previewDirty = preserveLocal || normalizedChoices != restored,
            previewContentRejected = previewContentRejected && context?.sessionId == value.sessionId && value.state == "open",
            needsContextRefresh = preserveUploadState && needsContextRefresh,
            errorCode = errorCode.takeIf { preserveUploadState }, errorDiagnostic = errorDiagnostic.takeIf { preserveUploadState })
    }

    fun acceptPlan(request: ImportTaskRequest, value: ImportPlan, submitted: ImportChoiceSet): ImportTaskUiState {
        if (activeRequest != request || hasSubmission || receipt != null || phase == ImportTaskPhase.RESULT || context?.sessionId != value.sessionId || value.sessionRevision < (context.revision ?: 0)) return this
        val selected = if ((value.itemCounts["pending"] ?: 0L) == 0L) "all" else requestedFilter ?: "pending"
        return copy(phase = ImportTaskPhase.REVIEW, plan = value, choices = submitted,
            context = context.copy(revision = value.sessionRevision, lastPlanId = value.planId, lastChoices = submitted),
            items = if (selected == "all") value.items else emptyList(),
            nextCursor = value.nextCursor.takeIf { selected == "all" }, filter = selected,
            itemsInitialized = selected == "all" && (value.itemCounts["all"] ?: value.items.size.toLong()) == 0L,
            details = emptyMap(), processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
            previewDirty = false, previewContentRejected = false, needsContextRefresh = false, errorCode = null, errorDiagnostic = null)
    }

    fun selectAccount(sourceRef: String, target: ImportAccountTarget): ImportTaskUiState {
        if (!canEdit) return this
        if (context?.sourceAccounts?.none { it.sourceAccountRef == sourceRef } != false ||
            target.accountId == null && target.revision != null || target.accountId != null && (target.revision ?: 0) <= 0) invalidTaskChoice()
        val refs = accountSelectionCluster(context?.sourceAccounts.orEmpty(), sourceRef, mergeSameNameAcrossChannels)
        val updated = choices.accountSelections.filterNot { it.sourceAccountRef in refs } +
            if (target.accountId == null) emptyList() else refs.map { ImportAccountSelection(it, target) }
        return copy(choices = choices.copy(accountSelections = updated), previewDirty = true, errorCode = null, errorDiagnostic = null)
    }

    fun setMergeSameNameAcrossChannels(enabled: Boolean): ImportTaskUiState {
        if (!canEdit || mergeSameNameAcrossChannels == enabled) return this
        val accounts = context?.sourceAccounts.orEmpty()
        val selections = if (enabled) normalizeMergedAccountSelections(accounts, choices.accountSelections) else choices.accountSelections
        return copy(mergeSameNameAcrossChannels = enabled,
            choices = if (selections == choices.accountSelections) choices else choices.copy(accountSelections = selections),
            previewDirty = previewDirty || selections != choices.accountSelections, errorCode = null, errorDiagnostic = null)
    }

    fun editRow(choice: ImportRecordChoice): ImportTaskUiState {
        if (!canEdit) return this
        val member = details.values.flatMap { it.members }.firstOrNull { it.rowRef == choice.rowRef } ?: invalidTaskChoice()
        if (choice.action.name.lowercase() !in member.allowedActions ||
            choice.action == ImportRowDecision.KEEP_EXISTING && member.rowRevision == null ||
            choice.action == ImportRowDecision.KEEP_EXISTING && choice.patch.fields.isNotEmpty() ||
            choice.patch.fields.keys.any { it !in member.editableFields }) invalidTaskChoice()
        val previous = choices.rows.firstOrNull { it.rowRef == choice.rowRef && it.action == ImportRowDecision.APPLY }
        val updated = if (choice.action == ImportRowDecision.APPLY) choice.copy(patch = StructuredObject(previous?.patch?.fields.orEmpty() + choice.patch.fields)) else choice
        return copy(choices = choices.copy(rows = choices.rows.filterNot { it.rowRef == choice.rowRef } + updated), previewDirty = true, errorCode = null, errorDiagnostic = null)
    }

    fun rejectInvalidPreviewInput(code: String): ImportTaskUiState = copy(
        choices = choices.copy(rows = emptyList(), entries = emptyList(), relations = emptyList()),
        previewDirty = true, needsContextRefresh = false, errorCode = code, errorDiagnostic = null)

    fun rejectOversizedPreview(): ImportTaskUiState = copy(
        phase = ImportTaskPhase.PREPARE, plan = null,
        items = emptyList(), nextCursor = null, itemsInitialized = false, details = emptyMap(),
        processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
        previewDirty = true, previewContentRejected = true, needsContextRefresh = false,
        errorCode = "import_session_draft_too_large", errorDiagnostic = null)

    fun editEntry(choice: ImportEntryChoice): ImportTaskUiState {
        if (!canEdit) return this
        val entry = details.values.mapNotNull { it.entry }.firstOrNull { it.editRef == choice.editRef } ?: invalidTaskChoice()
        if (choice.patch.fields.keys.any { it !in entry.editableFields || it !in cashPublicEntryFields }) invalidTaskChoice()
        val previous = choices.entries.firstOrNull { it.editRef == choice.editRef }?.patch?.fields.orEmpty()
        val updated = choice.copy(patch = StructuredObject(previous + choice.patch.fields))
        return copy(choices = choices.copy(entries = choices.entries.filterNot { it.editRef == choice.editRef } + updated),
            previewDirty = true, errorCode = null, errorDiagnostic = null)
    }

    fun editPair(choice: ImportPairChoice): ImportTaskUiState {
        if (!canEdit) return this
        val group = details.values.flatMap { it.relationChoices }.firstOrNull { it.suggestionId == choice.suggestionId } ?: invalidTaskChoice()
        if (choice.action.name.lowercase() !in group.allowedActions || choice.candidateId != null && group.candidates.none { it.candidateId == choice.candidateId }) invalidTaskChoice()
        // 保留旧失效决定供服务端阻止复活；当前合法新决定由服务端按组重验。
        return copy(choices = choices.copy(relations = choices.relations.filterNot { it.suggestionId == choice.suggestionId } + choice), previewDirty = true, errorCode = null, errorDiagnostic = null)
    }

    fun changeFilter(value: String): ImportTaskUiState {
        if (!canEdit || plan == null) return this
        if (value !in setOf("all", "confirmed", "pending")) invalidTaskChoice()
        if (filter == value) return copy(requestedFilter = value)
        return copy(filter = value, requestedFilter = value, items = emptyList(), nextCursor = null, itemsInitialized = false, errorCode = null, errorDiagnostic = null)
    }

    fun acceptItemPage(request: ImportTaskRequest, planId: String, requestedFilter: String, page: ImportItemPage, append: Boolean): ImportTaskUiState {
        if (activeRequest != request || receipt != null || phase == ImportTaskPhase.RESULT || plan?.planId != planId || filter != requestedFilter || hasSubmission) return this
        return copy(items = ((if (append) items else emptyList()) + page.items).distinctBy { it.itemId },
            nextCursor = page.nextCursor, itemsInitialized = true, errorCode = null, errorDiagnostic = null)
    }

    fun acceptDetail(request: ImportTaskRequest, planId: String, detail: ImportItemDetail): ImportTaskUiState {
        if (activeRequest != request || receipt != null || phase == ImportTaskPhase.RESULT || plan?.planId != planId || hasSubmission) return this
        return copy(details = details + (detail.itemId to detail), errorCode = null, errorDiagnostic = null)
    }

    fun acceptProcessingPage(request: ImportTaskRequest, planId: String, page: ImportProcessingPage, append: Boolean): ImportTaskUiState {
        if (activeRequest != request || receipt != null || phase == ImportTaskPhase.RESULT || plan?.planId != planId || hasSubmission) return this
        return copy(processingItems = (if (append) processingItems else emptyList()) + page.items,
            processingNextCursor = page.nextCursor, processingInitialized = true, errorCode = null, errorDiagnostic = null)
    }

    fun beginConfirmation(key: String): ImportTaskUiState {
        if (!canConfirm) return this
        if (!key.matches(Regex("[A-Za-z0-9_:.~-]{1,255}"))) invalidTaskChoice()
        val current = plan ?: return this
        return requestStarted().copy(frozenCommand = ImportFrozenCommand(current.planId, current.sessionRevision, key),
            recoveryBatchId = context?.takeIf { it.origin == ImportContextOrigin.LOCAL }?.sessionId,
            submission = ImportSubmissionState.SAVING, busy = true, errorCode = null, errorDiagnostic = null,
            completionRetryExhausted = false, observedConfirmation = null, cancellationError = null, workStage = ImportWorkStage.PREPARING)
    }

    fun confirmationFailed(request: ImportTaskRequest, failure: DomainFailure, requiresResolution: Boolean = false): ImportTaskUiState {
        if (activeRequest != request || !hasSubmission) return this
        if (failure.code == "import_cancelled" && confirmationCancelled && receipt == null) return copy(
            cancellationError = null, busy = false, errorCode = null, errorDiagnostic = null)
        if (receipt != null) return if (recoveryBatchId == null) this else copy(submission = ImportSubmissionState.COMPLETE,
            busy = false, errorCode = failure.code, errorDiagnostic = failure.diagnostic)
        return copy(submission = if (!requiresResolution && failure.commitState == "not_committed") ImportSubmissionState.RETRY_ORIGINAL else ImportSubmissionState.UNKNOWN,
            busy = false, errorCode = failure.code, errorDiagnostic = failure.diagnostic, receiptToFetch = failure.receiptId.takeIf { failure.code == "session_committed" })
    }

    fun beginResolution(): ImportTaskUiState {
        if (!hasSubmission || busy || receipt != null && (recoveryBatchId == null || internalFailure != null)) return this
        return requestStarted().copy(submission = ImportSubmissionState.CHECKING, busy = true, errorCode = null, errorDiagnostic = null,
            observedConfirmation = null, workStage = ImportWorkStage.VERIFYING)
    }

    fun retryOriginal(): ImportTaskUiState {
        if (submission != ImportSubmissionState.RETRY_ORIGINAL || !hasSubmission || busy || internalFailure != null) return this
        return requestStarted().copy(submission = ImportSubmissionState.SAVING, busy = true, errorCode = null, errorDiagnostic = null,
            observedConfirmation = null, workStage = ImportWorkStage.VERIFYING)
    }

    fun acceptResolution(request: ImportTaskRequest, value: ImportResolveResult, originalCommand: ImportFrozenCommand? = null, sessionId: String? = null): ImportTaskUiState {
        if (activeRequest != request || frozenCommand == null || receipt != null) return this
        return when (value.status) {
            "committed" -> value.receipt?.takeIf { it.committed &&
                (it.operationKind == "import_confirm" && sessionId != null && it.importSessionId == sessionId &&
                    originalCommand == frozenCommand && it.planId != null &&
                    (if (it.planId == frozenCommand.planId) it.importSessionRevision == frozenCommand.revision
                     else (it.importSessionRevision ?: 0) > frozenCommand.revision) ||
                    it.operationKind == "import" && sameImportSession(frozenCommand.planId, it.planId) ||
                    it.isWriteSetReceipt() && originalCommand == frozenCommand) }?.let {
                copy(receiptToFetch = it.receiptId, plan = plan.takeIf { old -> it.operationKind == "cash_write_set" || old?.planId == it.planId },
                    resultFiles = resultFiles.takeIf { _ -> it.operationKind == "cash_write_set" || frozenCommand.planId == it.planId }.orEmpty())
                    .acceptReceipt(request, it, originalCommand)
            }
                ?: copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = "request_failed", errorDiagnostic = null)
            "pending" -> copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = null, errorDiagnostic = null)
            "retry_original" -> copy(submission = ImportSubmissionState.RETRY_ORIGINAL, busy = false, errorCode = null, errorDiagnostic = null)
            "not_committed" -> copy(phase = ImportTaskPhase.PREPARE, submission = ImportSubmissionState.IDLE,
                frozenCommand = null, plan = null, items = emptyList(), nextCursor = null, itemsInitialized = false,
                details = emptyMap(), processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
                previewDirty = true, needsContextRefresh = true, busy = false, receiptToFetch = null, errorCode = null, errorDiagnostic = null)
            else -> copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = "request_failed", errorDiagnostic = null)
        }
    }

    fun acceptReceipt(request: ImportTaskRequest, value: ImportReceipt, originalCommand: ImportFrozenCommand? = null, originalBatchId: String? = null): ImportTaskUiState {
        if (activeRequest != request) return this
        if (receipt != null) {
            if (!receipt.acceptsCompletedLocalView(value) || recoveryBatchId == null || originalBatchId != recoveryBatchId ||
                !value.committed || !value.isWriteSetReceipt()) return this
            return copy(receipt = value, recoveryBatchId = null, frozenCommand = null, submission = ImportSubmissionState.COMPLETE,
                errorCode = null, errorDiagnostic = null, needsContextRefresh = false, completionRetryExhausted = false)
        }
        val restored = receiptToFetch == value.receiptId
        val correlated = frozenCommand != null && originalCommand == frozenCommand
        val batchCorrelated = recoveryBatchId != null && originalBatchId == recoveryBatchId
        val accepted = if (value.operationKind == "cash_write_set") value.isWriteSetReceipt() && (correlated || batchCorrelated || restored)
            else (frozenCommand != null && frozenCommand.planId == value.planId || restored) &&
                (originalCommand == null || correlated) && originalBatchId == null && recoveryBatchId == null
        if (!accepted) {
            return copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = "request_failed", errorDiagnostic = null)
        }
        if (!value.committed) return copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = "request_failed", errorDiagnostic = null)
        return copy(phase = ImportTaskPhase.RESULT, resultFiles = plan?.files ?: resultFiles, plan = null, receipt = value, receiptToFetch = null, frozenCommand = null, recoveryBatchId = null,
            submission = ImportSubmissionState.COMPLETE, busy = false, errorCode = null, errorDiagnostic = null,
            items = emptyList(), nextCursor = null, itemsInitialized = false, details = emptyMap(),
            processingItems = emptyList(), processingNextCursor = null, processingInitialized = false)
    }

    internal fun acceptCompletionFailure(request: ImportTaskRequest, value: ImportReceipt, batchId: String,
        originalBatchId: String?, failure: DomainFailure): ImportTaskUiState {
        if (activeRequest != request || originalBatchId != batchId || !value.committed || !value.isWriteSetReceipt()) return this
        val displayed = when {
            receipt == null || receipt.acceptsCompletedLocalView(value) -> value
            value.acceptsCompletedLocalView(receipt) -> receipt
            else -> return this
        }
        val accepted = if (receipt == null) acceptReceipt(request, value, originalBatchId = batchId) else this
        if (accepted.receipt == null) return this
        return accepted.copy(receipt = displayed, recoveryBatchId = batchId, frozenCommand = null, submission = ImportSubmissionState.COMPLETE,
            errorCode = failure.code, errorDiagnostic = failure.diagnostic, needsContextRefresh = true)
    }
}

/** 同名来源账户合并：名称相同即为一组（≥2 个），与来源渠道及同名候选数量无关。 */
internal fun mergeableAccountClusters(accounts: List<ImportSourceAccount>): List<List<ImportSourceAccount>> =
    accounts.groupBy { it.displayName }.values.filter { it.size > 1 }

private fun accountSelectionCluster(
    accounts: List<ImportSourceAccount>, sourceRef: String, mergeEnabled: Boolean,
): List<String> = if (mergeEnabled) mergeableAccountClusters(accounts)
    .firstOrNull { cluster -> cluster.any { it.sourceAccountRef == sourceRef } }
    ?.map { it.sourceAccountRef } ?: listOf(sourceRef) else listOf(sourceRef)

private fun normalizeMergedAccountSelections(
    accounts: List<ImportSourceAccount>, selections: List<ImportAccountSelection>,
): List<ImportAccountSelection> {
    var result = selections.distinctBy { it.sourceAccountRef }
    for (cluster in mergeableAccountClusters(accounts)) {
        val refs = cluster.map { it.sourceAccountRef }.toSet()
        val targets = cluster.map { source -> result.firstOrNull { it.sourceAccountRef == source.sourceAccountRef }?.target }
        result = result.filterNot { it.sourceAccountRef in refs }
        val target = targets.firstOrNull()
        if (target?.accountId != null && targets.all { it == target }) {
            result = result + refs.map { ImportAccountSelection(it, target) }
        }
    }
    return result
}

private fun invalidTaskChoice(): Nothing = throw DomainFailure("import_input_invalid", 0, FailureCategory.RECOVERABLE)

private fun sameImportSession(expected: String, actual: String?): Boolean {
    if (expected == actual) return true
    val pattern = Regex("ip_([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{16})")
    val first = pattern.matchEntire(expected)?.groupValues?.get(1) ?: return false
    return actual?.let { pattern.matchEntire(it)?.groupValues?.get(1) } == first
}

private fun ImportReceipt.isWriteSetReceipt(): Boolean {
    val sequence = ledgerSeq?.toLongOrNull() ?: return false
    return receiptId.isNotBlank() && operationKind == "cash_write_set" && planId == null && writeSetResult != null &&
        sequence >= 0 && sequence.toString() == ledgerSeq
}

private fun ImportReceipt.acceptsCompletedLocalView(value: ImportReceipt): Boolean {
    if (copy(status = value.status, summary = value.summary) != value) return false
    val localCounts = setOf("duplicate", "skipped", "relations_failed")
    if (summary.filterKeys { it !in localCounts } != value.summary.filterKeys { it !in localCounts } ||
        !value.summary.keys.containsAll(summary.keys)) return false
    if (localCounts.any { (summary[it] ?: 0L) < 0 || (value.summary[it] ?: 0L) < (summary[it] ?: 0L) }) return false
    return value.status == status || status !in setOf("partial", "failed") && value.status in setOf("partial", "failed")
}
