package com.finance.tracker.presentation

import com.finance.tracker.domain.*
import kotlin.random.Random

internal val closedImportSessions = setOf("import_batch_expired", "import_batch_not_found", "import_batch_already_committed")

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
    val workStage: ImportWorkStage? = null,
) {
    val activelyImporting: Boolean get() = busy && activeRequest != null && internalFailure == null &&
        (hasSubmission || workStage != null)
    val hasSubmission: Boolean get() = frozenCommand != null
    val receiptSaveFailed: Boolean get() = receipt != null && errorCode == "import_receipt_save_failed"
    val needsNewLedgerPreview: Boolean get() = receipt == null && frozenCommand != null &&
        errorCode == "ledger_version_mismatch" && submission == ImportSubmissionState.UNKNOWN
    val showRecoveryAction: Boolean get() = receipt == null &&
        (internalFailure == null || submission != ImportSubmissionState.RETRY_ORIGINAL) && hasSubmission

    private val canEditIgnoringBusy: Boolean get() = internalFailure == null && recoveryReady && submission == ImportSubmissionState.IDLE &&
        !needsContextRefresh && !hasSubmission && receipt == null && receiptToFetch == null && (context == null || context.state == "open")
    val canEdit: Boolean get() = canEditIgnoringBusy && !busy
    val canAdjustRejectedPreviewFiles: Boolean get() = previewContentRejected && plan == null && canEditIgnoringBusy
    val canAddFiles: Boolean get() = (!needsContextRefresh || busy) && internalFailure == null && recoveryReady && submission == ImportSubmissionState.IDLE && !hasSubmission && receipt == null &&
        receiptToFetch == null && phase == ImportTaskPhase.PREPARE && (context == null || context.state == "open")
    val canConfirm: Boolean get() = canEdit && phase == ImportTaskPhase.REVIEW && itemsInitialized && !previewDirty && !needsContextRefresh &&
        plan?.canCommit == true && context?.revision == plan.sessionRevision

    /** 上传进行中只阻塞编辑；已上传文件仍可排队移除，等上传结束后执行。 */
    val canRemoveFilesWhileUploading: Boolean get() = activeUploads > 0 && canEditIgnoringBusy

    /** 移除文件（服务端已上传文件或本地失败项）：上传中放行并排队，其余阻塞原因不放行。 */
    val canRemoveFiles: Boolean get() = canEdit || canRemoveFilesWhileUploading

    private fun requestStarted(): ImportTaskUiState = copy(requestSequence = requestSequence + 1,
        activeRequest = ImportTaskRequest(taskId, requestSequence + 1), busy = true)

    fun beginCancellation(): ImportTaskUiState = if (!recoveryReady || busy || receipt != null || receiptToFetch != null ||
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
        // 恢复时保留原计划的独立映射，显式开启合并才清空冲突。
        val restoringPlan = value.lastPlanId != null && !preserveLocal
        val merge = mergeSameNameAcrossChannels && (!restoringPlan || !hasIndependentSelections(value.sourceAccounts, restored.accountSelections))
        val normalizedChoices = if (merge && !restoringPlan) restored.copy(
            accountSelections = normalizeMergedAccountSelections(value.sourceAccounts, restored.accountSelections)) else restored
        return copy(phase = ImportTaskPhase.PREPARE, context = value, choices = normalizedChoices, plan = null,
            mergeSameNameAcrossChannels = merge,
            itemsInitialized = false, details = emptyMap(),
            processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
            receiptToFetch = value.receiptId, previewDirty = preserveLocal || normalizedChoices != restored,
            previewContentRejected = previewContentRejected && context?.sessionId == value.sessionId && value.state == "open",
            needsContextRefresh = preserveUploadState && needsContextRefresh,
            errorCode = errorCode.takeIf { preserveUploadState }, errorDiagnostic = errorDiagnostic.takeIf { preserveUploadState })
    }

    fun acceptPlan(request: ImportTaskRequest, value: ImportPlan, submitted: ImportChoiceSet): ImportTaskUiState {
        if (activeRequest != request || hasSubmission || receipt != null || phase == ImportTaskPhase.RESULT || context?.sessionId != value.sessionId || value.sessionRevision < (context.revision ?: 0)) return this
        val selected = requestedFilter?.takeIf { (value.itemCounts[it] ?: 0L) > 0 } ?: "all"
        return copy(phase = ImportTaskPhase.REVIEW, plan = value, choices = submitted,
            context = context.copy(revision = value.sessionRevision, lastPlanId = value.planId, lastChoices = submitted),
            filter = selected,
            itemsInitialized = selected == "all" && (value.itemCounts["all"] ?: value.items.size.toLong()) == 0L,
            details = emptyMap(), processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
            previewDirty = false, previewContentRejected = false, needsContextRefresh = false, errorCode = null, errorDiagnostic = null)
    }

    fun selectAccount(sourceRef: String, target: ImportAccountTarget): ImportTaskUiState {
        if (!canEdit) return this
        if (context?.sourceAccounts?.none { it.sourceAccountRef == sourceRef } != false ||
            target.accountId == null && target.revision != null || target.accountId != null && (target.revision ?: 0) <= 0) invalidTaskChoice()
        val refs = accountSelectionCluster(context.sourceAccounts, sourceRef, mergeSameNameAcrossChannels)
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
        choices = choices.copy(rows = emptyList(), entries = emptyList()),
        previewDirty = true, needsContextRefresh = false, errorCode = code, errorDiagnostic = null)

    fun rejectPreviewContent(code: String): ImportTaskUiState = copy(
        phase = ImportTaskPhase.PREPARE, plan = null,
        itemsInitialized = false, details = emptyMap(),
        processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
        previewDirty = true, previewContentRejected = true, needsContextRefresh = false,
        errorCode = code, errorDiagnostic = null)

    fun editEntry(choice: ImportEntryChoice): ImportTaskUiState {
        if (!canEdit) return this
        val entry = details.values.mapNotNull { it.entry }.firstOrNull { it.editRef == choice.editRef } ?: invalidTaskChoice()
        if (choice.patch.fields.keys.any { it !in entry.editableFields || it !in cashPublicEntryFields }) invalidTaskChoice()
        val previous = choices.entries.firstOrNull { it.editRef == choice.editRef }?.patch?.fields.orEmpty()
        val updated = choice.copy(patch = StructuredObject(previous + choice.patch.fields))
        return copy(choices = choices.copy(entries = choices.entries.filterNot { it.editRef == choice.editRef } + updated),
            previewDirty = true, errorCode = null, errorDiagnostic = null)
    }

    fun changeFilter(value: String): ImportTaskUiState {
        if (!canEdit || plan == null) return this
        if (value !in setOf("all", "confirmed", "pending", "draft", "relation", "deferred", "duplicate", "skip")) invalidTaskChoice()
        if (filter == value) return copy(requestedFilter = value)
        return copy(filter = value, requestedFilter = value, itemsInitialized = false, errorCode = null, errorDiagnostic = null)
    }

    fun itemsLoaded(planId: String, loadedFilter: String): ImportTaskUiState {
        if (phase != ImportTaskPhase.REVIEW || hasSubmission || receipt != null || itemsInitialized ||
            plan?.planId != planId || filter != loadedFilter) return this
        return copy(itemsInitialized = true)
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
            submission = ImportSubmissionState.SAVING, busy = true, errorCode = null, errorDiagnostic = null,
            workStage = ImportWorkStage.PREPARING)
    }

    fun confirmationFailed(request: ImportTaskRequest, failure: DomainFailure, requiresResolution: Boolean = false): ImportTaskUiState {
        if (activeRequest != request || !hasSubmission) return this
        if (receipt != null) return this
        return copy(submission = if (!requiresResolution && failure.commitState == "not_committed") ImportSubmissionState.RETRY_ORIGINAL else ImportSubmissionState.UNKNOWN,
            busy = false, errorCode = failure.code, errorDiagnostic = failure.diagnostic, receiptToFetch = failure.receiptId.takeIf { failure.code == "session_committed" })
    }

    fun beginResolution(): ImportTaskUiState {
        if (!hasSubmission || busy || receipt != null) return this
        return requestStarted().copy(submission = ImportSubmissionState.CHECKING, busy = true, errorCode = null, errorDiagnostic = null,
            workStage = ImportWorkStage.VERIFYING)
    }

    fun retryOriginal(): ImportTaskUiState {
        if (submission != ImportSubmissionState.RETRY_ORIGINAL || !hasSubmission || busy || internalFailure != null) return this
        return requestStarted().copy(submission = ImportSubmissionState.SAVING, busy = true, errorCode = null, errorDiagnostic = null,
            workStage = ImportWorkStage.VERIFYING)
    }

    fun acceptResolution(request: ImportTaskRequest, value: ImportResolveResult, originalCommand: ImportFrozenCommand? = null, sessionId: String? = context?.sessionId): ImportTaskUiState {
        if (activeRequest != request || frozenCommand == null || receipt != null) return this
        return when (value.status) {
            "committed" -> {
                val saved = value.receipt
                if (originalCommand != frozenCommand || saved == null || sessionId == null ||
                    saved.importSessionId != sessionId) return unknownReceipt()
                val samePlan = saved.planId == frozenCommand.planId
                val revision = saved.importSessionRevision ?: return unknownReceipt()
                if (samePlan && revision != frozenCommand.revision || !samePlan && revision <= frozenCommand.revision)
                    return unknownReceipt()
                completed(saved, keepFiles = samePlan)
            }
            "pending" -> copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = null, errorDiagnostic = null)
            "retry_original" -> copy(submission = ImportSubmissionState.RETRY_ORIGINAL, busy = false, errorCode = null, errorDiagnostic = null)
            "not_committed" -> copy(phase = ImportTaskPhase.PREPARE, submission = ImportSubmissionState.IDLE,
                frozenCommand = null, plan = null, itemsInitialized = false,
                details = emptyMap(), processingItems = emptyList(), processingNextCursor = null, processingInitialized = false,
                previewDirty = true, needsContextRefresh = true, busy = false, receiptToFetch = null, errorCode = null, errorDiagnostic = null)
            else -> copy(submission = ImportSubmissionState.UNKNOWN, busy = false, errorCode = "request_failed", errorDiagnostic = null)
        }
    }

    fun acceptReceipt(
        request: ImportTaskRequest, value: ImportReceipt, originalCommand: ImportFrozenCommand? = null,
        sessionId: String? = context?.sessionId,
    ): ImportTaskUiState {
        if (activeRequest != request || receipt != null) return this
        if (frozenCommand == null) {
            if (originalCommand != null || receiptToFetch != value.receiptId ||
                sessionId != null && sessionId != value.importSessionId) return unknownReceipt()
        } else if (originalCommand != frozenCommand || value.planId != frozenCommand.planId ||
            value.importSessionRevision != frozenCommand.revision || value.importSessionId != sessionId) {
            return unknownReceipt()
        }
        return completed(value, keepFiles = plan?.planId == value.planId)
    }

    private fun unknownReceipt() = copy(submission = ImportSubmissionState.UNKNOWN, busy = false,
        errorCode = "request_failed", errorDiagnostic = null)

    private fun completed(value: ImportReceipt, keepFiles: Boolean): ImportTaskUiState {
        if (!value.committed || value.operationKind != "import_confirm" || value.receiptId.isBlank() ||
            value.planId.isNullOrBlank() || value.importSessionId.isNullOrBlank() ||
            (value.importSessionRevision ?: 0) < 2) return unknownReceipt()
        return copy(phase = ImportTaskPhase.RESULT, resultFiles = if (keepFiles) plan?.files ?: resultFiles else emptyList(),
            plan = null, receipt = value, receiptToFetch = null, frozenCommand = null,
            submission = ImportSubmissionState.COMPLETE, busy = false, errorCode = null, errorDiagnostic = null,
            itemsInitialized = false, details = emptyMap(),
            processingItems = emptyList(), processingNextCursor = null, processingInitialized = false)
    }
}

internal fun importAccountsByName(accounts: List<ImportSourceAccount>): List<List<ImportSourceAccount>> =
    accounts.groupBy { it.displayName }.values.toList()

private fun accountSelectionCluster(
    accounts: List<ImportSourceAccount>, sourceRef: String, mergeEnabled: Boolean,
): List<String> = if (mergeEnabled) importAccountsByName(accounts)
    .firstOrNull { cluster -> cluster.any { it.sourceAccountRef == sourceRef } }
    ?.map { it.sourceAccountRef } ?: listOf(sourceRef) else listOf(sourceRef)

private fun hasIndependentSelections(accounts: List<ImportSourceAccount>, selections: List<ImportAccountSelection>): Boolean {
    val targets = selections.associate { it.sourceAccountRef to it.target }
    return importAccountsByName(accounts).any { cluster ->
        cluster.map { targets[it.sourceAccountRef]?.takeIf { target -> target.accountId != null } }.distinct().size > 1
    }
}

private fun normalizeMergedAccountSelections(
    accounts: List<ImportSourceAccount>, selections: List<ImportAccountSelection>,
): List<ImportAccountSelection> {
    var result = selections.distinctBy { it.sourceAccountRef }
    for (cluster in importAccountsByName(accounts)) {
        if (cluster.size == 1) continue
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
