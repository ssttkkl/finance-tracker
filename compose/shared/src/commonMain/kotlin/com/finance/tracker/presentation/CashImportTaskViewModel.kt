package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

private val invalidPreviewCodes = closedImportSessions + setOf("plan_changed", "session_changed", "cash_import_worker_failed")

class CashImportTaskViewModel(
    private val repository: CashImportLifecycleRepository,
    private val recovery: ImportRecoveryStore,
    private val newKey: () -> String = { Random.nextBytes(24).joinToString("") { it.toUByte().toString(16).padStart(2, '0') } },
) : ViewModel() {
    private val mutableState = MutableStateFlow(ImportTaskUiState(recoveryReady = false))
    val state: StateFlow<ImportTaskUiState> = mutableState.asStateFlow()
    private var job: Job? = null
    private var recoverySessionId: String? = null
    private var resolvedSubmission: ImportRecoveryPointer.Submission? = null
    private val uploadQueue = ArrayDeque<ImportUpload>()
    private val uploadJobs = mutableSetOf<Job>()
    private val inFlightUploads = mutableSetOf<String>()
    private var uploadGeneration = 0
    private var selectionOrder = 0L

    fun detach() {
        uploadGeneration++
        uploadQueue.clear()
        inFlightUploads.clear()
        uploadJobs.toList().forEach { it.cancel() }
        uploadJobs.clear()
        job?.cancel()
        job = null
        recoverySessionId = null
        resolvedSubmission = null
        mutableState.value = ImportTaskUiState(recoveryReady = false)
    }

    private suspend fun restoreKnownReceipt(request: ImportTaskRequest, receiptId: String) {
        mutableState.value = state.value.copy(recoveryReady = true, receiptToFetch = receiptId)
        repository.restoreReceipt(receiptId) { publishReceipt(request, it) }
    }

    fun restore() {
        if (state.value.busy || state.value.recoveryReady) return
        execute(state.value.beginRequest()) { request ->
            val pointer = recovery.load()
            if (!current(request)) return@execute
            when (pointer) {
                null -> mutableState.value = state.value.copy(recoveryReady = true)
                is ImportRecoveryPointer.Session -> {
                    recoverySessionId = pointer.sessionId
                    mutableState.value = state.value.copy(recoveryReady = true, needsContextRefresh = true)
                    loadContext(request, pointer.sessionId)
                    val context = state.value.context
                    if (current(request) && state.value.receipt == null && context?.state == "open" && context.lastPlanId != null) {
                        val plan = repository.plan(context.lastPlanId)
                        publishPlan(request, plan, state.value.choices)
                    }
                }
                is ImportRecoveryPointer.Submission -> {
                    recoverySessionId = pointer.sessionId
                    mutableState.value = state.value.copy(recoveryReady = true, frozenCommand = pointer.command,
                        submission = ImportSubmissionState.CHECKING, needsContextRefresh = true)
                    resolveRequest(request, pointer.command)
                }
                is ImportRecoveryPointer.Receipt -> restoreKnownReceipt(request, pointer.receiptId)
            }
        }
    }

    fun refresh() {
        val before = state.value
        if (before.internalFailure != null) return
        if (!before.recoveryReady || before.busy || before.hasSubmission) return
        before.receipt?.let { receipt ->
            if (before.receiptSaveFailed) execute(before.beginRequest()) { saveReceiptAndLoadCounts(it, receipt) }
            else if (receipt.pendingItemCount == null) execute(before.beginRequest()) { loadPendingCounts(it, receipt) }
            return
        }
        before.receiptToFetch?.let { receiptId ->
            execute(before.beginRequest()) { restoreKnownReceipt(it, receiptId) }
            return
        }
        val sessionId = before.context?.sessionId ?: recoverySessionId ?: return
        execute(before.beginRequest().copy(needsContextRefresh = true)) { request ->
            loadContext(request, sessionId)
        }
    }

    fun upload(files: List<ImportUpload>, replacingFileRef: String? = null) {
        if (files.isEmpty()) return
        if (replacingFileRef != null) {
            uploadReplacement(files, replacingFileRef)
            return
        }
        if (!state.value.canAddFiles) return
        val known = (state.value.context?.files?.map { it.clientFileRef }.orEmpty() +
            uploadQueue.map { it.clientFileRef } + inFlightUploads).toSet()
        val unique = files.filterNot { it.clientFileRef in known }
        val accepted = unique.take((20 - known.size).coerceAtLeast(0))
        val rejected = unique.drop(accepted.size)
        if (rejected.isNotEmpty()) mutableState.value = state.value.copy(
            localFileFailures = state.value.localFileFailures.filterNot { old -> rejected.any { it.clientFileRef == old.clientFileRef } } +
                rejected.map { ImportLocalFileFailure(it.clientFileRef, "import_file_too_many") },
            unprocessedFileRefs = (state.value.unprocessedFileRefs + rejected.map { it.clientFileRef }).distinct())
        if (accepted.isEmpty()) return
        val retryRefs = accepted.mapTo(mutableSetOf()) { it.clientFileRef }
        mutableState.value = state.value.withoutFileFailures(retryRefs)
        val generation = uploadGeneration
        // 选择顺序在并发读取文件前确定，不能用上传完成顺序代替。
        val savedOrder = state.value.context?.files?.maxOfOrNull { it.selectionOrder ?: 0L }
        selectionOrder = maxOf(selectionOrder, savedOrder ?: 0L)
        for (file in accepted) {
            val ordered = ImportUpload(file.clientFileRef, file.file, file.password, file.sourceHint, ++selectionOrder)
            uploadQueue.addLast(ordered)
        }
        pumpUploads(generation)
    }

    private fun uploadReplacement(files: List<ImportUpload>, replacingFileRef: String) {
        if (!state.value.canEdit) return
        val file = files.singleOrNull() ?: return
        mutableState.value = state.value.withoutFileFailures(setOf(file.clientFileRef))
        execute(state.value.beginRequest()) { request ->
            flushChoices(request)
            if (!current(request)) return@execute
            val session = state.value.context ?: return@execute
            var replacement: ImportContext? = null
            val batch = try {
                repository.upload(files, session, replacingFileRef) { replacement = it }
            } catch (failure: DomainFailure) {
                if (failure.status == 401 || !failure.isUploadInterruption()) throw failure
                if (current(request)) applyUploadFailure(file, failure)
                return@execute
            }
            replacement?.let { adoptContext(request, it) }
            if (current(request)) applyUploadOutcome(file, batch)
        }
    }

    private fun pumpUploads(generation: Int) {
        if (state.value.internalFailure != null) return
        if (generation != uploadGeneration) return
        val current = state.value
        if (!current.canAddFiles) {
            dropQueuedAsUnprocessed()
            return
        }
        if (current.context == null) {
            if (current.activeRequest != null || recoverySessionId != null) return
            if (uploadJobs.isEmpty() && uploadQueue.isNotEmpty()) startUpload(uploadQueue.removeFirst(), generation)
            return
        }
        if (current.previewDirty && current.activeUploads == 0 && current.activeRequest != null) return
        if (current.previewDirty && !current.canAdjustRejectedPreviewFiles && current.activeUploads == 0) {
            execute(current.beginRequest()) { request ->
                try {
                    flushChoices(request)
                    if (this.current(request) && !state.value.needsContextRefresh && (!state.value.previewDirty || state.value.canAdjustRejectedPreviewFiles))
                        mutableState.value = state.value.copy(phase = ImportTaskPhase.PREPARE)
                    else dropQueuedAsUnprocessed()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (cause: Exception) { dropQueuedAsUnprocessed(cause.safeFailure().code); throw cause }
            }
            return
        }
        while (uploadJobs.size < MAX_CONCURRENT_IMPORT_UPLOADS && uploadQueue.isNotEmpty()) {
            startUpload(uploadQueue.removeFirst(), generation)
        }
    }

    private fun dropQueuedAsUnprocessed(code: String = state.value.errorCode ?: "request_failed") {
        if (uploadQueue.isEmpty()) return
        mutableState.value = state.value.copy(
            localFileFailures = state.value.localFileFailures + uploadQueue.map { ImportLocalFileFailure(it.clientFileRef, code) },
            unprocessedFileRefs = (state.value.unprocessedFileRefs + uploadQueue.map { it.clientFileRef }).distinct())
        uploadQueue.clear()
    }

    private fun startUpload(item: ImportUpload, generation: Int) {
        val started = state.value.uploadStarted()
        if (started === state.value) {
            mutableState.value = state.value.copy(
                unprocessedFileRefs = (state.value.unprocessedFileRefs + item.clientFileRef).distinct())
            return
        }
        mutableState.value = started
        inFlightUploads += item.clientFileRef
        lateinit var launched: Job
        launched = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                uploadOne(item, generation)
            } finally {
                if (generation == uploadGeneration) {
                    inFlightUploads -= item.clientFileRef
                    uploadJobs.remove(launched)
                    mutableState.value = state.value.uploadFinished()
                    pumpUploads(generation)
                    if (state.value.internalFailure == null && uploadJobs.isEmpty() && uploadQueue.isEmpty() &&
                        (state.value.needsContextRefresh || state.value.receiptToFetch != null)) refresh()
                }
            }
        }
        uploadJobs += launched
        launched.start()
    }

    private suspend fun uploadOne(item: ImportUpload, generation: Int) {
        try {
            val session = state.value.context ?: repository.createSession().also { created ->
                if (generation != uploadGeneration) return
                recovery.save(created.recoveryPointer())
                if (generation != uploadGeneration) return
                recoverySessionId = created.sessionId
                mutableState.value = state.value.acceptUploadedContext(created)
            }
            val batch = repository.upload(listOf(item), session) { context ->
                if (generation != uploadGeneration) throw CancellationException("import_task_detached")
                // 上传前已保存会话引用，追加文件只改变会话版本。
                mutableState.value = state.value.acceptUploadedContext(context)
            }
            if (generation != uploadGeneration) return
            applyUploadOutcome(item, batch)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (cause: Exception) {
            if (generation == uploadGeneration) {
                if (cause is DomainFailure && cause.isUploadInterruption()) applyUploadFailure(item, cause)
                else stopForInternalFailure(cause)
            }
        }
    }

    private fun applyUploadOutcome(item: ImportUpload, batch: ImportUploadBatch) {
        val local = batch.localFailures.distinctBy { it.clientFileRef }
        if (local.isNotEmpty()) mutableState.value = state.value.copy(
            localFileFailures = state.value.localFileFailures.filterNot { old -> local.any { it.clientFileRef == old.clientFileRef } } + local)
        batch.interruption?.let { applyUploadInterruption(item, it) }
    }

    private fun applyUploadFailure(item: ImportUpload, failure: DomainFailure) =
        applyUploadInterruption(item, ImportUploadInterruption(failure.code, failure.status, failure.receiptId,
            listOf(item.clientFileRef), failure.diagnostic))

    private fun applyUploadInterruption(item: ImportUpload, failure: ImportUploadInterruption) {
        val stop = state.value.context == null || failure.status in 500..599 ||
            failure.diagnostic != null || failure.code in FATAL_IMPORT_UPLOAD_CODES
        val failed = failure.unprocessedFileRefs.ifEmpty { listOf(item.clientFileRef) }
        val paused = if (stop) uploadQueue.map { it.clientFileRef } else emptyList()
        val all = (failed + paused).toSet()
        val current = state.value
        val sessionError = current.context == null || failure.code in closedImportSessions
        mutableState.value = current.copy(
            localFileFailures = current.localFileFailures.filterNot { it.clientFileRef in all } +
                all.map { if (it in failed) ImportLocalFileFailure(it, failure.code, failure.diagnostic)
                    else ImportLocalFileFailure(it, "import_upload_paused") },
            unprocessedFileRefs = (current.unprocessedFileRefs + all).distinct(),
            errorCode = if (sessionError) failure.code else current.errorCode,
            needsContextRefresh = current.needsContextRefresh || current.context != null)
        if (stop) uploadQueue.clear()
    }

    fun removeLocalFileFailure(clientFileRef: String) {
        // 本地失败项不写服务端，上传进行中也可移除。
        if (!state.value.canRemoveFiles) return
        mutableState.value = state.value.withoutFileFailures(setOf(clientFileRef))
    }

    private fun ImportTaskUiState.withoutFileFailures(refs: Set<String>): ImportTaskUiState {
        val cleared = context == null && localFileFailures.any { it.clientFileRef in refs && it.code == errorCode }
        return copy(localFileFailures = localFileFailures.filterNot { it.clientFileRef in refs },
            unprocessedFileRefs = unprocessedFileRefs.filterNot { it in refs }, errorCode = errorCode.takeUnless { cleared })
    }

    fun removeFile(fileRef: String) = changeFile { context ->
        repository.removeFile(context.sessionId, fileRef, context.revision ?: invalidTask())
    }

    private fun changeFile(action: suspend (ImportContext) -> ImportContext) {
        if (!state.value.canEdit || state.value.context == null) return
        execute(state.value.beginRequest()) { request ->
            flushChoices(request)
            if (current(request)) {
                mutableState.value = state.value.copy(needsContextRefresh = true)
                adoptContext(request, action(state.value.context ?: invalidTask()))
            }
        }
    }

    fun showPreparation() { if (state.value.canEdit) mutableState.value = state.value.copy(phase = ImportTaskPhase.PREPARE) }

    fun acknowledgePreviewContentNotice() {
        val before = state.value
        if (before.previewContentRejected && before.errorCode == "import_session_draft_too_large")
            mutableState.value = before.copy(errorCode = null, errorDiagnostic = null)
    }

    fun selectAccount(sourceRef: String, target: ImportAccountTarget) = edit { it.selectAccount(sourceRef, target) }
    fun setMergeSameNameAcrossChannels(enabled: Boolean) = edit { it.setMergeSameNameAcrossChannels(enabled) }
    fun selectReviewFilter(value: String) = edit { it.changeFilter(value) }
    fun editRow(choice: ImportRecordChoice) = edit { it.editRow(choice) }
    fun editEntry(choice: ImportEntryChoice) = edit { it.editEntry(choice) }

    fun restartPreview() {
        val before = state.value
        val sessionId = before.context?.sessionId ?: recoverySessionId ?: return
        if (!before.recoveryReady || before.busy || before.hasSubmission || before.receipt != null) return
        execute(before.beginRequest().copy(needsContextRefresh = true)) { request ->
            if (before.errorCode == "cash_import_worker_failed") {
                buildPlan(request)
                return@execute
            }
            loadContext(request, sessionId)
            if (current(request) && state.value.receipt == null && state.value.context?.state == "open" && state.value.context?.canPreview == true) {
                mutableState.value = state.value.copy(choices = state.value.choices.copy(entries = emptyList()))
                buildPlan(request)
            }
        }
    }

    fun preview() {
        if (!state.value.canEdit || state.value.context?.canPreview != true) return
        execute(state.value.beginRequest()) { buildPlan(it) }
    }

    private suspend fun flushChoices(request: ImportTaskRequest) {
        if (state.value.previewDirty && !state.value.canAdjustRejectedPreviewFiles) buildPlan(request)
    }

    private suspend fun buildPlan(request: ImportTaskRequest) {
        val before = state.value
        val context = before.context ?: invalidTask()
        val choices = before.choices
        mutableState.value = before.copy(needsContextRefresh = true)
        val plan = try { repository.preview(context.sessionId, context.revision ?: invalidTask(), before.plan?.planId ?: context.lastPlanId, choices) }
        catch (failure: DomainFailure) {
            val missingCurrency = failure.status == 422 && failure.code == "import_account_currency_required"
            if (missingCurrency || failure.status == 422 && failure.code == "import_session_draft_too_large" || failure.isRejectedWriteSetSize()) {
                val code = if (missingCurrency) failure.code else "import_session_draft_too_large"
                if (current(request)) mutableState.value = state.value.rejectPreviewContent(code)
                return
            }
            if (failure.code !in setOf("plan_input_invalid", "import_payload_invalid")) throw failure
            if (current(request)) mutableState.value = state.value.rejectInvalidPreviewInput(failure.code)
            return
        }
        publishPlan(request, plan, choices)
    }

    private suspend fun publishPlan(request: ImportTaskRequest, plan: ImportPlan, choices: ImportChoiceSet) {
        if (!current(request)) return
        mutableState.value = state.value.acceptPlan(request, plan, choices)
    }

    fun markItemsLoaded(planId: String, filter: String) {
        mutableState.value = state.value.itemsLoaded(planId, filter)
    }

    fun pageFailed(planId: String, filter: String, cause: Throwable) {
        val current = state.value
        if (current.plan?.planId != planId || current.filter != filter || current.phase != ImportTaskPhase.REVIEW ||
            current.hasSubmission || current.receipt != null) return
        if (cause !is DomainFailure || cause.category == FailureCategory.UNKNOWN || cause.code == "internal_error") {
            stopForInternalFailure(cause)
        } else if (cause.code in invalidPreviewCodes) {
            mutableState.value = current.copy(needsContextRefresh = true, itemsInitialized = false,
                errorCode = cause.code.takeIf { it in closedImportSessions })
        }
    }

    fun loadDetail(itemId: String) {
        val before = state.value
        val planId = before.plan?.planId ?: return
        if (!before.canEdit) return
        execute(before.beginRequest()) { request ->
            val detail = repository.item(planId, itemId)
            if (current(request)) mutableState.value = state.value.acceptDetail(request, planId, detail)
        }
    }

    fun loadProcessing(append: Boolean = false) {
        val before = state.value
        val planId = before.plan?.planId ?: return
        if (!before.canEdit || append && before.processingNextCursor == null) return
        execute(before.beginRequest()) { request ->
            val page = repository.processing(planId, if (append) before.processingNextCursor else null)
            if (current(request)) mutableState.value = state.value.acceptProcessingPage(request, planId, page, append)
        }
    }

    fun confirm() {
        if (!state.value.canConfirm) return
        execute(state.value.beginConfirmation(newKey())) { sendOriginal(it) }
    }

    fun retryOriginal() {
        execute(state.value.retryOriginal()) { sendOriginal(it) }
    }

    private suspend fun sendOriginal(request: ImportTaskRequest) {
        val command = state.value.frozenCommand ?: return
        val sessionId = state.value.context?.sessionId ?: recoverySessionId ?: invalidTask()
        try {
            recovery.save(ImportRecoveryPointer.Submission(sessionId, command))
        }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (cause: Exception) {
            if (cause !is DomainFailure || cause.category == FailureCategory.UNKNOWN) {
                if (current(request)) {
                    stopForInternalFailure(cause)
                    mutableState.value = state.value.confirmationFailed(request,
                        DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN, commitState = "not_committed", cause = cause))
                }
                return
            }
            if (current(request)) mutableState.value = state.value.confirmationFailed(request,
                DomainFailure(cause.safeFailure().code, 0, FailureCategory.RECOVERABLE, commitState = "not_committed", cause = cause))
            return
        }
        if (!current(request)) return
        repository.confirmInSession(sessionId, command, { stage ->
            if (current(request)) mutableState.value = state.value.copy(workStage = stage)
        }) { receipt ->
            publishReceipt(request, receipt, command)
        }
    }

    fun continueSubmission(canSubmit: () -> Boolean) {
        val before = state.value
        if (before.busy || before.receipt == null && !canSubmit()) return
        if (before.submission == ImportSubmissionState.RETRY_ORIGINAL) {
            retryOriginal()
            return
        }
        val command = before.frozenCommand ?: return
        execute(before.beginResolution()) { request ->
            resolveRequest(request, command)
            if (before.needsNewLedgerPreview) {
                val resolved = state.value
                if (current(request) && canSubmit() && resolved.receipt == null && !resolved.hasSubmission &&
                    resolved.submission == ImportSubmissionState.IDLE && resolved.context?.canPreview == true) {
                    buildPlan(request)
                }
                return@execute
            }
            if (current(request) && canSubmit() && state.value.internalFailure == null &&
                state.value.submission == ImportSubmissionState.RETRY_ORIGINAL &&
                state.value.frozenCommand == command && state.value.receipt == null) {
                mutableState.value = state.value.copy(submission = ImportSubmissionState.SAVING, errorCode = null)
                sendOriginal(request)
            }
        }
    }

    fun resolve() {
        val command = state.value.frozenCommand ?: return
        execute(state.value.beginResolution()) { resolveRequest(it, command) }
    }

    fun loadResults(kind: ImportResultKind, append: Boolean = false) {
        val before = state.value
        val receiptId = before.receipt?.receiptId ?: return
        val previous = before.resultPages[kind]
        if (before.busy || append && previous?.nextAfter == null) return
        val after = if (append) previous?.nextAfter ?: return else "0"
        execute(before.beginRequest()) { request ->
            val page = repository.results(receiptId, kind, after)
            if (!current(request) || state.value.receipt?.receiptId != receiptId) return@execute
            val latestVersion = state.value.resultProjectionVersionFloor
            check(page.projectionVersion == 0L && page.projectionRefs.isEmpty() ||
                page.projectionVersion > 0 && page.projectionVersion >= latestVersion) { "import_result_version_regressed" }
            val old = previous.takeIf { append }
            val refs = (old?.projectionRefs?.takeIf { old.projectionVersion == page.projectionVersion }.orEmpty() + page.projectionRefs)
                .distinctBy { it.transactionId }
            val combined = page.copy(items = (old?.items.orEmpty() + page.items).distinctBy { it.resultId }, projectionRefs = refs)
            val pages = state.value.resultPages.mapValues { (_, value) ->
                if (value.projectionVersion == page.projectionVersion) value else value.copy(projectionRefs = emptyList(), projectionVersion = page.projectionVersion)
            }
            mutableState.value = state.value.copy(resultPages = pages + (kind to combined),
                resultProjectionVersionFloor = maxOf(latestVersion, page.projectionVersion), errorCode = null, errorDiagnostic = null)
        }
    }

    fun cancel() {
        val before = state.value
        val started = before.beginCancellation()
        if (started === before) return
        val sessionId = before.context?.sessionId ?: recoverySessionId
        execute(started) { request ->
            if (sessionId != null) {
                try {
                    val cancelled = repository.cancel(sessionId)
                    if (!current(request)) return@execute
                    if (cancelled.sessionId != sessionId || cancelled.state != "cancelled") invalidTask()
                } catch (failure: DomainFailure) {
                    if (!current(request)) return@execute
                    val command = before.frozenCommand ?: resolvedSubmission?.takeIf { it.sessionId == sessionId }?.command
                    if (repository.requiresResolutionBeforeRetry && command != null &&
                        failure.status == 409 && failure.code == "import_batch_already_committed") {
                        mutableState.value = state.value.copy(frozenCommand = command, submission = ImportSubmissionState.CHECKING)
                        resolveRequest(request, command)
                        return@execute
                    }
                    // 已确认在别处提交，且本机没有需要核实的操作时，只清理本地会话。
                    val committedElsewhere = command == null && before.errorCode == "import_batch_already_committed" &&
                        failure.status == 409 && failure.code == before.errorCode
                    val gone = committedElsewhere || failure.code == "session_expired" && failure.status == 410 ||
                        failure.code == "session_not_found" && failure.status == 404 ||
                        failure.code == "session_closed" && failure.status == 409
                    if (!gone) throw failure
                }
            }
            clearTask(request, cancelled = true)
        }
    }

    fun startNew() {
        val before = state.value
        if (before.busy || before.hasSubmission || before.receiptToFetch != null ||
            before.receipt == null && before.context?.state != "cancelled") return
        execute(before.beginRequest()) { clearTask(it) }
    }

    private suspend fun clearTask(request: ImportTaskRequest, cancelled: Boolean = false) {
        if (!current(request)) return
        uploadGeneration++
        uploadQueue.clear()
        inFlightUploads.clear()
        uploadJobs.toList().forEach { it.cancel() }
        uploadJobs.clear()
        recovery.clear()
        if (!current(request)) return
        recoverySessionId = null
        resolvedSubmission = null
        mutableState.value = ImportTaskUiState(recoveryReady = true, cancelledTaskId = request.taskId.takeIf { cancelled })
    }

    private suspend fun resolveRequest(request: ImportTaskRequest, command: ImportFrozenCommand) {
        val sessionId = state.value.context?.sessionId ?: recoverySessionId ?: invalidTask()
        val result = repository.resolveInSession(sessionId, command) { receipt ->
            if (!current(request)) throw CancellationException("import_task_detached")
            publishReceipt(request, receipt, command, resolved = true)
        }
        if (!current(request)) return
        mutableState.value = state.value.acceptResolution(request, result, command, sessionId).copy(busy = true)
        if (state.value.receipt == null && result.status == "not_committed") {
            if (repository.requiresResolutionBeforeRetry)
                resolvedSubmission = ImportRecoveryPointer.Submission(sessionId, command)
            loadContext(request, sessionId)
        }
    }

    private suspend fun loadContext(request: ImportTaskRequest, sessionId: String) = adoptContext(request, repository.context(sessionId))

    private suspend fun adoptContext(request: ImportTaskRequest, context: ImportContext) {
        if (!current(request)) return
        val before = state.value
        val next = before.acceptContext(request, context)
        if (next.context != context) {
            if (before.context?.sessionId == context.sessionId &&
                (context.revision ?: 0) <= (before.context.revision ?: 0)) return
            invalidTask()
        }
        recoverySessionId = context.sessionId
        val previousFiles = before.context?.files.orEmpty().associateBy { it.clientFileRef }
        val accepted = context.files.filter { file ->
            file.status in setOf("ready", "partial") ||
                previousFiles[file.clientFileRef]?.fileRef?.let { it != file.fileRef } == true
        }.mapTo(mutableSetOf()) { it.clientFileRef }
        mutableState.value = next.withoutFileFailures(accepted).copy(busy = true, needsContextRefresh = true)
        if (context.state == "committed" && context.receiptId != null) publishReceipt(request, repository.receipt(context.receiptId))
        else {
            recovery.save(context.recoveryPointer())
            if (current(request)) mutableState.value = state.value.copy(needsContextRefresh = false)
        }
    }

    private suspend fun publishReceipt(
        request: ImportTaskRequest, receipt: ImportReceipt, originalCommand: ImportFrozenCommand? = null,
        resolved: Boolean = false,
    ) {
        if (!current(request)) {
            if (originalCommand != null) throw CancellationException("import_task_detached")
            return
        }
        val before = state.value
        val sessionId = before.context?.sessionId ?: recoverySessionId
        val accepted = if (resolved) {
            before.acceptResolution(request, ImportResolveResult("committed", receipt), originalCommand, sessionId)
        } else before.acceptReceipt(request, receipt, originalCommand, sessionId)
        mutableState.value = accepted.copy(busy = true)
        if (originalCommand != null) check(state.value.receipt == receipt) { "import_receipt_not_accepted" }
        if (state.value.receipt?.receiptId == receipt.receiptId) {
            saveReceiptAndLoadCounts(request, receipt)
        }
        if (originalCommand != null && !current(request)) throw CancellationException("import_task_detached")
    }

    private suspend fun saveReceiptAndLoadCounts(request: ImportTaskRequest, receipt: ImportReceipt) {
        try {
            recovery.save(ImportRecoveryPointer.Receipt(receipt.receiptId))
        } catch (failure: DomainFailure) {
            if (failure.code != "import_recovery_unavailable") throw failure
            throw DomainFailure("import_receipt_save_failed", failure.status, failure.category, cause = failure)
        }
        if (!current(request)) return
        mutableState.value = state.value.copy(errorCode = null, errorDiagnostic = null)
        if (receipt.pendingItemCount == null) loadPendingCounts(request, receipt)
    }

    private suspend fun loadPendingCounts(request: ImportTaskRequest, receipt: ImportReceipt) {
        val updated = repository.withPendingCounts(receipt)
        if (current(request) && state.value.receipt?.receiptId == updated.receiptId) {
            mutableState.value = state.value.copy(receipt = updated, errorCode = null, errorDiagnostic = null)
        }
    }

    private fun ImportContext.recoveryPointer(): ImportRecoveryPointer =
        resolvedSubmission?.takeIf { it.sessionId == sessionId } ?: ImportRecoveryPointer.Session(sessionId)

    private fun edit(action: (ImportTaskUiState) -> ImportTaskUiState) {
        try { mutableState.value = action(state.value) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (cause: Exception) {
            val failure = cause.safeFailure()
            if (failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") stopForInternalFailure(cause)
            else mutableState.value = state.value.copy(errorCode = failure.code, errorDiagnostic = failure.diagnostic)
        }
    }

    private fun current(request: ImportTaskRequest): Boolean = state.value.activeRequest == request

    private fun stopForInternalFailure(cause: Throwable) {
        uploadQueue.clear()
        mutableState.value = state.value.copy(internalFailure = cause, errorCode = "unknown_error", needsContextRefresh = true)
        com.finance.tracker.core.createDiagnosticLogger().record(com.finance.tracker.core.DiagnosticFeature.CASH_IMPORT,
            com.finance.tracker.core.DiagnosticAction.LOAD, "unknown_error", null, cause::class.simpleName)
    }

    private fun execute(started: ImportTaskUiState, action: suspend (ImportTaskRequest) -> Unit) {
        if (started === state.value) return
        val request = started.activeRequest ?: return
        mutableState.value = started
        job = viewModelScope.launch {
            try { action(request) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (cause: Exception) {
                if (current(request)) {
                    val failure = cause.safeFailure()
                    if (failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") stopForInternalFailure(cause)
                    mutableState.value = if (state.value.hasSubmission) state.value.confirmationFailed(request, failure, repository.requiresResolutionBeforeRetry)
                    else state.value.copy(errorCode = failure.code, errorDiagnostic = failure.diagnostic, needsContextRefresh = state.value.needsContextRefresh || failure.code in invalidPreviewCodes)
                }
            } finally {
                mutableState.value = state.value.finishRequest(request)
                if (uploadQueue.isNotEmpty() && state.value.taskId == request.taskId) pumpUploads(uploadGeneration)
            }
        }
    }
}

private fun DomainFailure.isUploadInterruption(): Boolean =
    category == FailureCategory.RECOVERABLE && code != "internal_error"

private fun DomainFailure.isRejectedWriteSetSize(): Boolean = code == "payload_too_large" && commitState == "not_committed"

private const val MAX_CONCURRENT_IMPORT_UPLOADS = 3
private val FATAL_IMPORT_UPLOAD_CODES = closedImportSessions + setOf("import_internal_error", "cash_import_worker_failed", "session_closed", "session_committed", "session_expired", "session_not_found", "workspace_forbidden")
private fun Throwable.safeFailure(): DomainFailure = this as? DomainFailure ?: DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN, cause = this)
private fun invalidTask(): Nothing = throw DomainFailure("import_input_invalid", 0, FailureCategory.RECOVERABLE)
