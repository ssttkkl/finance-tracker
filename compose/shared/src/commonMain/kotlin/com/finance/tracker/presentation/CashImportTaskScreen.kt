package com.finance.tracker.presentation

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import com.finance.tracker.business.contracts.CashImportConfirmationStatus
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.finance.tracker.core.*
import com.finance.tracker.data.PlatformCashImportFileSource
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_arrow_back
import com.finance.tracker.resources.ic_arrow_forward
import com.finance.tracker.resources.ic_check
import org.jetbrains.compose.resources.painterResource
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.FileKitType
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlin.random.Random

private data class ImportTaskNotice(val source: String, val textKey: String, val count: Int? = null, val retry: (() -> Unit)? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CashImportTaskScreen(repository: CashImportLifecycleRepository, finance: FinanceRepository,
    task: CashImportTaskViewModel, account: ImportAccountViewModel, workspaceId: String,
    sizeClass: WindowSizeClass, canWrite: Boolean, registerExit: (((() -> Unit) -> Unit)?) -> Unit,
    onBack: () -> Unit, onDone: () -> Unit, onReviewPending: (List<String>?) -> Unit,
    onCompletionPending: () -> Unit, demoStatement: FileSource? = null) {
    val connection = LocalSessionConnection.current
    val currentConnection by rememberUpdatedState(connection)
    val canContinueWrite by rememberUpdatedState(canWrite && connection.canSubmit)
    val state by task.state.collectAsStateWithLifecycle()
    val accountState by account.state.collectAsStateWithLifecycle()
    var accounts by remember { mutableStateOf<List<Account>>(emptyList()) }
    var categories by remember { mutableStateOf<List<CashCategory>>(emptyList()) }
    var options by remember { mutableStateOf(LedgerOptions()) }
    var auxiliaryReady by remember { mutableStateOf(false) }
    var auxiliaryFailed by remember { mutableStateOf(false) }
    var auxiliaryFailure by remember { mutableStateOf<Throwable?>(null) }
    var auxiliaryAttempt by remember { mutableStateOf(0) }
    var fileNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingFiles by remember { mutableStateOf<Map<String, CashImportPendingFile>>(emptyMap()) }
    var queuedFileRemovals by remember(state.taskId) { mutableStateOf<Set<String>>(emptySet()) }
    var hiddenClientFileRefs by remember(state.taskId) { mutableStateOf<Set<String>>(emptySet()) }
    var activeFileRemovals by remember(state.taskId) { mutableStateOf<Set<String>>(emptySet()) }
    val files = remember { mutableMapOf<String, FileSource>() }
    var replacing by remember { mutableStateOf<String?>(null) }
    var retryingLocal by remember { mutableStateOf<String?>(null) }
    var replacementPassword by remember { mutableStateOf<String?>(null) }
    val snackbar = remember(state.taskId) { SnackbarHostState() }
    var notice by remember(state.taskId) { mutableStateOf<ImportTaskNotice?>(null) }
    val noticeText = notice?.let { if (it.count == null) localizedText(it.textKey) else localizedText(it.textKey, it.count) }
    val retryLabel = localizedText("copy_e2d53a6d3a")
    LaunchedEffect(notice, noticeText) {
        val shown = notice ?: return@LaunchedEffect
        val message = noticeText?.takeIf(String::isNotEmpty) ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(
            message,
            actionLabel = retryLabel.takeIf { shown.retry != null },
            withDismissAction = shown.retry != null,
        )
        if (notice == shown) {
            notice = null
            if (result == SnackbarResult.ActionPerformed) shown.retry?.invoke()
        }
    }
    val fileStepNotice = cashImportFileStepNotice(state)
    LaunchedEffect(fileStepNotice) {
        if (notice?.source == "files" && notice?.textKey != fileStepNotice) notice = null
    }
    var selectedItem by remember { mutableStateOf<ImportProjectedItem?>(null) }
    var accountForm by remember { mutableStateOf<String?>(null) }
    var accountFormSource by remember { mutableStateOf<ImportSourceAccount?>(null) }
    var accountCreateSourceRef by remember { mutableStateOf<String?>(null) }
    var accountDirty by remember { mutableStateOf(false) }
    LaunchedEffect(accountForm) {
        if (accountForm != null && notice?.source != "account") notice = null
    }
    var discardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var exitDialog by remember { mutableStateOf<ImportTaskExitAction?>(null) }
    val headerFocus = remember { FocusRequester() }
    val cancelButtonFocus = remember { FocusRequester() }
    var restoreFocus by remember(state.taskId) { mutableStateOf<FocusRequester?>(null) }
    var cancelOperation by remember(state.taskId) { mutableStateOf<String?>(null) }
    val canCancel = state.canCancelConfirmation && canContinueWrite
    LaunchedEffect(canCancel, state.observedConfirmation?.operationId) {
        if (!canCancel || cancelOperation != state.observedConfirmation?.operationId) cancelOperation = null
    }
    LaunchedEffect(cancelOperation) {
        if (cancelOperation == null) {
            if (canCancel && state.activelyImporting) restoreFocus?.requestFocus()
            restoreFocus = null
        }
    }
    var exitChoice by remember(exitDialog) { mutableStateOf<String?>(null) }
    var exitNavigation by remember { mutableStateOf<(() -> Unit)?>(null) }
    var closingTaskId by remember { mutableStateOf<Long?>(null) }
    var undoAfterClose by remember { mutableStateOf(false) }
    var undoStarted by remember { mutableStateOf(false) }
    fun showBusyNotice() { notice = ImportTaskNotice("busy", "cash_import_busy_exit") }
    fun selectAccount(ref: String, id: String) {
        if (notice?.source == "account") notice = null
        account.loadSelectionAccount(id,
            onLoaded = { task.selectAccount(ref, ImportAccountTarget(it.accountId, it.revision)) },
            onReadFailure = { notice = ImportTaskNotice("account", "cash_import_account_read_failed", retry = { selectAccount(ref, id) }) })
    }
    val listState = rememberLazyListState()
    var mappingStep by remember(state.taskId) { mutableStateOf(false) }
    val fileToken = buildString {
        state.context?.files.orEmpty().forEach { append(it.clientFileRef).append(':').append(it.status).append('|') }
        pendingFiles.keys.sorted().forEach { append(it).append('|') }
    }
    var rejectedFileToken by remember(state.taskId) { mutableStateOf<String?>(null) }
    val previewTooLarge = rejectedFileToken != null && rejectedFileToken == fileToken
    LaunchedEffect(state.taskId, state.requestSequence, state.activeRequest, state.errorCode, fileToken) {
        if (state.activeRequest == null && state.errorCode == "import_session_draft_too_large" && state.previewContentRejected) {
            mappingStep = false
            selectedItem = null
            rejectedFileToken = fileToken
            task.acknowledgePreviewContentNotice()
        }
    }
    val reviewItemsFlow = remember(state.plan?.planId, state.filter, repository) {
        val planId = state.plan?.planId
        if (planId == null) flowOf(PagingData.empty())
        else Pager(
            config = PagingConfig(pageSize = 20, initialLoadSize = 20, prefetchDistance = 5,
                enablePlaceholders = true, jumpThreshold = 20),
            pagingSourceFactory = { CashImportItemsPagingSource(repository, planId, state.filter, onInternalFailure = task::failPageContract) {
                task.markItemsLoaded(planId, state.filter)
            } },
        ).flow
    }
    val reviewRows = reviewItemsFlow.collectAsLazyPagingItems()

    fun closeAccountForm() {
        accountForm = null
        accountFormSource = null
        accountCreateSourceRef = null
        accountDirty = false
    }

    LaunchedEffect(task, account) { task.restore(); account.restore() }
    DisposableEffect(task, account) { onDispose { task.closeView(); account.detach(); files.clear(); replacementPassword = null } }
    LaunchedEffect(auxiliaryAttempt) {
        auxiliaryReady = false
        auxiliaryFailed = false
        auxiliaryFailure = null
        try {
            accounts = finance.fetchCashAccounts(); categories = finance.fetchCashCategories().items
            options = finance.fetchLedgerOptions(); auxiliaryReady = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { auxiliaryFailed = true; auxiliaryFailure = failure
            if (failure !is DomainFailure || failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error")
                createDiagnosticLogger().record(DiagnosticFeature.CASH_IMPORT, DiagnosticAction.LOAD, "unknown_error", null, failure::class.simpleName)
        }
    }
    val currentAccounts = accounts.filterNot { cached -> accountState.accounts.any { it.id == cached.id.toString() } } +
        accountState.accounts.map { fresh -> Account(fresh.id.toLong(), fresh.name, fresh.type, fresh.active, fresh.currencies) }
    LaunchedEffect(state.receipt?.receiptId) { if (state.receipt != null) onDone() }
    LaunchedEffect(state.plan?.planId) { selectedItem = null }
    LaunchedEffect(state.context?.files, state.busy, pendingFiles) {
        if (state.busy) return@LaunchedEffect
        val retained = state.context?.files.orEmpty().filter { it.canRetry }.map { it.clientFileRef }.toSet()
        files.keys.retainAll(retained + state.localFileFailures.map { it.clientFileRef } + state.unprocessedFileRefs + pendingFiles.keys)
    }
    LaunchedEffect(state.context?.files, state.localFileFailures, state.unprocessedFileRefs, state.errorCode,
        state.busy, queuedFileRemovals, activeFileRemovals) {
        if (state.busy) return@LaunchedEffect
        val byClientRef = state.context?.files.orEmpty().associateBy { it.clientFileRef }
        for (clientRef in queuedFileRemovals) {
            val file = byClientRef[clientRef]
            when {
                file != null && state.canEdit && clientRef !in activeFileRemovals -> {
                    activeFileRemovals = activeFileRemovals + clientRef
                    task.removeFile(file.fileRef)
                    return@LaunchedEffect
                }
                clientRef in activeFileRemovals && state.errorCode != null -> {
                    queuedFileRemovals = queuedFileRemovals - clientRef
                    activeFileRemovals = activeFileRemovals - clientRef
                    hiddenClientFileRefs = hiddenClientFileRefs - clientRef
                }
                else -> {
                    queuedFileRemovals = queuedFileRemovals - clientRef
                    activeFileRemovals = activeFileRemovals - clientRef
                    hiddenClientFileRefs = hiddenClientFileRefs - clientRef
                }
            }
        }
    }
    LaunchedEffect(state.context?.files, state.context?.revision, state.localFileFailures, state.unprocessedFileRefs,
        state.errorCode, state.busy) {
        val revision = state.context?.revision
        val failures = state.localFileFailures.mapTo(mutableSetOf()) { it.clientFileRef } + state.unprocessedFileRefs
        val uploaded = state.context?.files.orEmpty().associateBy { it.clientFileRef }
        pendingFiles = pendingFiles.mapValues { (clientRef, pending) ->
            if (pending.parseSucceeded != null) pending
            else if (clientRef in failures) pending.copy(parseSucceeded = false)
            else {
                val file = uploaded[clientRef]
                val contextAdvanced = pending.startingRevision == null || revision != null && revision > pending.startingRevision
                when {
                    file != null && contextAdvanced && file.status in setOf("ready", "partial") -> pending.copy(parseSucceeded = true)
                    file != null && contextAdvanced && file.status in setOf("failed", "password_required") -> pending.copy(parseSucceeded = false)
                    !state.busy && state.errorCode != null -> pending.copy(parseSucceeded = false)
                    else -> pending
                }
            }
        }
    }
    LaunchedEffect(accountState.busy, accountState.createdAccountId, accountState.pendingCreation, accountForm) {
        if (accountState.busy) return@LaunchedEffect
        val createdId = accountState.createdAccountId
        if (createdId != null) {
            val sourceRef = accountCreateSourceRef
            account.consumeCreatedAccount()
            if (accountForm == "new" && sourceRef != null && accountState.accounts.any { it.id == createdId }) {
                closeAccountForm()
                selectAccount(sourceRef, createdId)
            }
        }
    }
    fun completeExit() {
        val action = exitNavigation
        exitNavigation = null
        exitDialog = null
        val latest = task.state.value
        if (action != null && latest.receipt != null && latest.recoveryBatchId != null && latest.internalFailure == null) {
            onCompletionPending()
        }
        action?.invoke()
    }
    fun closeTask(undo: Boolean) {
        if (undo && !currentConnection.canSubmit) return
        val decision = importTaskExitAction(task.state.value, account.state.value)
        if (decision == ImportTaskExitAction.BLOCK) { showBusyNotice(); return }
        if (decision == ImportTaskExitAction.KEEP_RECOVERY) { completeExit(); return }
        if (undo && decision != ImportTaskExitAction.ASK_ACCOUNTS) { exitDialog = decision.takeIf { it == ImportTaskExitAction.ACCOUNT_UNKNOWN }; return }
        exitDialog = null; undoAfterClose = undo; closingTaskId = state.taskId
        if (state.receipt != null) task.startNew() else task.cancel()
    }
    LaunchedEffect(state.taskId, state.busy, accountState.busy, closingTaskId, undoStarted) {
        val old = closingTaskId ?: return@LaunchedEffect
        if (state.taskId != old && !state.busy) {
            if (undoAfterClose && !undoStarted) {
                if (!currentConnection.canSubmit) {
                    closingTaskId = null; undoAfterClose = false; exitDialog = ImportTaskExitAction.ASK_ACCOUNTS
                } else { undoStarted = true; account.undo(canSubmit = { currentConnection.canSubmit }) }
            }
            else if (!accountState.busy) {
                closingTaskId = null; undoStarted = false
                if (undoAfterClose && (accountState.undoFailures.isNotEmpty() || accountState.pendingKeys.isNotEmpty())) exitDialog = ImportTaskExitAction.ACCOUNT_UNKNOWN
                else completeExit()
            }
        } else if (!state.busy && state.errorCode != null) { closingTaskId = null; undoStarted = false }
    }
    fun requestExit(action: () -> Unit) {
        if (cancelOperation != null) { cancelOperation = null; return }
        val current = task.state.value
        if (current.activelyImporting) {
            if (current.canCancelConfirmation && canContinueWrite) {
                if (restoreFocus == null) restoreFocus = headerFocus
                cancelOperation = current.observedConfirmation?.operationId
            }
            return
        }
        if (task.state.value.confirmationCancelled) { task.finishCancelledConfirmation(action); return }
        if (account.state.value.busy || task.state.value.busy) { showBusyNotice(); return }
        if (account.state.value.pendingKeys.isNotEmpty()) {
            exitNavigation = action
            completeExit()
            return
        }
        if (cashImportLoadBlocked(auxiliaryFailed, account.state.value) || task.state.value.internalFailure != null || account.state.value.internalFailure != null) { action(); return }
        if (accountDirty) { discardAction = { accountDirty = false; accountForm = null; exitNavigation = action
            when (val decision = importTaskExitAction(task.state.value, account.state.value)) {
                ImportTaskExitAction.BLOCK -> showBusyNotice()
                ImportTaskExitAction.KEEP_RECOVERY -> completeExit()
                ImportTaskExitAction.FINISH, ImportTaskExitAction.CANCEL -> closeTask(false)
                else -> exitDialog = decision
            }
        }; return }
        exitNavigation = action
        when (val decision = importTaskExitAction(task.state.value, account.state.value)) {
            ImportTaskExitAction.BLOCK -> showBusyNotice()
            ImportTaskExitAction.KEEP_RECOVERY -> completeExit()
            ImportTaskExitAction.FINISH, ImportTaskExitAction.CANCEL -> closeTask(false)
            else -> exitDialog = decision
        }
    }
    val latestExit by rememberUpdatedState<(()->Unit)->Unit> { requestExit(it) }
    DisposableEffect(registerExit) { registerExit { latestExit(it) }; onDispose { registerExit(null) } }
    fun receive(sources: List<FileSource>?) {
        if (sources.isNullOrEmpty()) { replacementPassword = null; replacing = null; retryingLocal = null; return }
        val previous = replacing?.let { ref -> state.context?.files?.firstOrNull { it.fileRef == ref } }
        if (replacing != null && (previous == null || sources.size != 1) || retryingLocal != null && sources.size != 1) {
            notice = ImportTaskNotice("picker", "cash_import_reselect_one_file"); replacementPassword = null; replacing = null; retryingLocal = null; return
        }
        val uploads = sources.map { source ->
            val ref = previous?.clientFileRef ?: retryingLocal ?: "file-${Random.nextLong().toULong().toString(16)}"
            files[ref] = source; fileNames = fileNames + (ref to source.name)
            pendingFiles = pendingFiles + (ref to CashImportPendingFile(ref, source.name, state.context?.revision))
            ImportUpload(ref, source, replacementPassword)
        }
        task.upload(uploads, replacing)
        val rejected = task.state.value.localFileFailures.count { failed ->
            failed.code == "import_file_too_many" && uploads.any { it.clientFileRef == failed.clientFileRef }
        }
        if (rejected > 0) notice = ImportTaskNotice("capacity", "cash_import_capacity_notice", rejected)
        replacing = null; retryingLocal = null; replacementPassword = null
    }
    val picker = if (demoStatement == null) rememberFilePickerLauncher(
        type = FileKitType.File(listOf("csv", "xls", "xlsx", "pdf")), mode = FileKitMode.Multiple(maxItems = 20),
        onError = { notice = ImportTaskNotice("picker", "copy_cb28b5a6f2"); replacementPassword = null; replacing = null; retryingLocal = null }, onResult = { result -> receive(result?.map(::PlatformCashImportFileSource)) }) else null
    fun pick(ref: String?, password: String? = null) { replacing = ref; replacementPassword = password; if (notice?.source == "picker") notice = null; if (demoStatement != null) receive(listOf(demoStatement)) else picker?.launch() }
    val result = state.receipt != null || state.hasSubmission
    val busy = state.busy || accountState.busy || closingTaskId != null || connection.checking
    LaunchedEffect(busy) { if (!busy && notice?.source == "busy") notice = null }
    val title = localizedText("cash_import_title")
    val canDismissLayer = selectedItem == null && accountForm == null &&
        discardAction == null && exitDialog == null
    PlatformModalEscapeHandler(enabled = isWebPlatform && canDismissLayer, onEscape = { requestExit(onBack) })
    val importContent: @Composable () -> Unit = {
      Surface(Modifier.fillMaxSize().testTag("cash.import.dialog").semantics { paneTitle = title },
          shape = RectangleShape, color = MaterialTheme.colorScheme.surface) {
       Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
          if (state.activelyImporting) {
              PlatformControlAccessibility("cash.import.close", ControlAccessibilityState.Button(canCancel))
          }
          ModalHeader(ModalHeaderVariant.FullScreenDialog, modifier = Modifier.focusRequester(headerFocus), onClose = { requestExit(onBack) },
              closeEnabled = if (state.activelyImporting) canCancel else !busy || state.busy || accountState.busy,
              closeLabel = localizedText(if (state.activelyImporting) "cash_import_cancel_confirmation" else "copy_6c14bd7f6f"), headerTestTag = "cash.import.header", closeTestTag = "cash.import.close") {
              Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          HorizontalDivider()
          Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = CashImportHorizontalContentInset).padding(top = 24.dp)
              .testTag("cash.import.task"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (accountForm == null && selectedItem == null) SessionConnectionNotice()
        if ((state.busy || accountState.busy || closingTaskId != null) && pendingFiles.isEmpty() && canDismissLayer) {
            val label = localizedText("copy_1cac8ac7f5")
            val progressWidth = if (state.activelyImporting) Modifier.widthIn(max = CashImportFormMaxWidth) else Modifier
            LinearProgressIndicator(
                progressWidth.align(Alignment.CenterHorizontally).fillMaxWidth().semantics { contentDescription = label },
            )
        }
        if (!canWrite) Text(localizedText("copy_dd9a4bdee0"), color = MaterialTheme.colorScheme.error)
        if (state.activelyImporting) CashImportWaiting(
            state, canCancel, cancelButtonFocus,
            modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = CashImportFormMaxWidth),
            onCancel = {
                restoreFocus = cancelButtonFocus
                requestExit(onBack)
            },
        )
        else if (result) key(state.receipt?.receiptId, state.submission) { CashImportTaskResult(state, canWrite,
            onContinue = { task.continueSubmission { canContinueWrite } },
            onReturn = { requestExit(onBack) },
            onReviewPending = { importTransactionIds -> requestExit { onReviewPending(importTransactionIds) } }, enabled = !busy) }
        else if (cashImportLoadBlocked(auxiliaryFailed, accountState) || state.internalFailure != null || accountState.internalFailure != null) {
            val recoverable = auxiliaryFailure as? DomainFailure
            val code = recoverable?.code ?: accountState.errorCode
            val programError = state.internalFailure != null || accountState.internalFailure != null
            // 4xx 业务码显示具体原因；5xx 与程序错误仍显示“系统错误”，避免把服务端故障说成可自助处理。
            val businessMessage = !programError && code != null && (recoverable == null || recoverable.status in 400..499)
            val retryable = !programError && cashImportRecoverableCode(code)
            StateMessage(
                text = if (businessMessage && code != null) cashImportTaskErrorText(code)
                    else localizedText("cash_import_system_error"),
                isError = true,
                modifier = Modifier.testTag("cash.import.blocked"),
            ) {
                if (retryable) TextButton(onClick = { if (auxiliaryFailed) auxiliaryAttempt++ else account.restore() }, enabled = !busy,
                    modifier = Modifier.testTag("cash.import.load-retry")) { Text(localizedText("copy_e2d53a6d3a")) }
            }
        }
        else {
            val step = if (state.phase == ImportTaskPhase.REVIEW) 2 else if (mappingStep) 1 else 0
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                // 表单步骤与居中 720 表单同轴；核对步骤与整宽列表同轴（父级已留 24 px）。
                CashImportTaskSteps(step, Modifier.then(
                    if (step < 2) Modifier.widthIn(max = CashImportFormMaxWidth) else Modifier
                ).fillMaxWidth())
            }
            if (step == 2) Text(
                localizedText("cash_import_step_review_description"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
            state.errorCode?.takeUnless { it == "import_session_draft_too_large" && state.previewContentRejected }
                ?.let { Text(cashImportTaskErrorText(it), color = MaterialTheme.colorScheme.error) }
            state.errorDiagnostic?.let { CashImportDiagnostic(it) }
            if (state.plan?.invalidatedChoices?.isNotEmpty() == true) Text(localizedText("cash_import_preview_invalid"), color = MaterialTheme.colorScheme.error)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (state.phase == ImportTaskPhase.REVIEW) CashImportReviewList(state, reviewRows, categories, options, sizeClass, listState,
                    onFilter = task::selectReviewFilter,
                    onOpen = { item -> selectedItem = item; if (item.itemId !in state.details) task.loadDetail(item.itemId) },
                    modifier = Modifier.fillMaxSize())
                else CashImportPreparation(if (canWrite && connection.ready && !connection.checking) state else state.copy(busy = true),
                    accountState, canWrite && connection.ready && !connection.checking, fileNames,
                    pendingFiles.values.toList(), hiddenClientFileRefs,
                    { ref -> pendingFiles = pendingFiles - ref }, { ref ->
                        pendingFiles = pendingFiles - ref
                        queuedFileRemovals = queuedFileRemovals + ref
                        hiddenClientFileRefs = hiddenClientFileRefs + ref
                    }, { pick(it) },
                    onRetry = { file, password ->
                        val source = files[file.clientFileRef]
                        if (source == null) pick(file.fileRef, password.takeIf(String::isNotEmpty))
                        else {
                            pendingFiles = pendingFiles + (file.clientFileRef to CashImportPendingFile(file.clientFileRef, source.name, state.context?.revision))
                            task.upload(listOf(ImportUpload(file.clientFileRef, source, password.takeIf(String::isNotEmpty))), file.fileRef)
                        }
                    }, onRetryLocal = { ref ->
                        val source = files[ref]
                        if (source == null) { retryingLocal = ref; pick(null) }
                        else {
                            pendingFiles = pendingFiles + (ref to CashImportPendingFile(ref, source.name, state.context?.revision))
                            task.upload(listOf(ImportUpload(ref, source)))
                        }
                    }, onRemoveLocal = { ref ->
                        task.removeLocalFileFailure(ref)
                        files.remove(ref); fileNames = fileNames - ref; pendingFiles = pendingFiles - ref
                    }, onRemove = { fileRef ->
                        val uploaded = state.context?.files?.firstOrNull { it.fileRef == fileRef }
                        uploaded?.clientFileRef?.let(task::removeLocalFileFailure)
                        val clientRef = uploaded?.clientFileRef
                        if (clientRef != null && state.canRemoveFilesWhileUploading) {
                            // 上传进行中不能立即改上下文：先隐藏该行，等上传结束后执行移除。
                            queuedFileRemovals = queuedFileRemovals + clientRef
                            hiddenClientFileRefs = hiddenClientFileRefs + clientRef
                        } else task.removeFile(fileRef)
                    },
                    onSelectAccount = { ref, id -> if (id == null) task.selectAccount(ref, ImportAccountTarget(null, null))
                        else selectAccount(ref, id) },
                    onMergeSameNameAcrossChannels = task::setMergeSameNameAcrossChannels,
                    onCreateAccount = { source ->
                        if (accountState.pendingKeys.isNotEmpty() &&
                            source.sourceAccountRef != accountState.pendingCreation?.sourceRef) {
                            notice = ImportTaskNotice("account", "cash_import_account_save_incomplete")
                            return@CashImportPreparation
                        }
                        accountForm = "new"
                        accountFormSource = source
                        accountCreateSourceRef = source.sourceAccountRef
                    }, mappingStep = mappingStep,
                    showAccountFeedback = accountForm == null, previewTooLarge = previewTooLarge,
                    modifier = Modifier.fillMaxSize())
            }
            HorizontalDivider()
            Row(Modifier.align(Alignment.CenterHorizontally).then(if (step < 2) Modifier.widthIn(max = CashImportFormMaxWidth) else Modifier).fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (state.phase == ImportTaskPhase.REVIEW) TextButton(onClick = { mappingStep = true; task.showPreparation() }, enabled = !busy && state.canEdit,
                    modifier = Modifier.testTag("cash.import.back-accounts")) {
                    Icon(painterResource(Res.drawable.ic_arrow_back), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(localizedText("cash_import_previous"))
                }
                else if (mappingStep) TextButton(onClick = { mappingStep = false }, enabled = !busy,
                    modifier = Modifier.testTag("cash.import.back-files")) {
                    Icon(painterResource(Res.drawable.ic_arrow_back), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(localizedText("cash_import_previous"))
                }
                Spacer(Modifier.weight(1f))
                val hasImportFiles = pendingFiles.isNotEmpty() || files.isNotEmpty() || !state.context?.files.isNullOrEmpty()
                if (state.phase == ImportTaskPhase.PREPARE && !mappingStep && hasImportFiles) {
                  val blockedReason = fileStepNotice?.let { localizedText(it) }
                  Button(onClick = {
                    if (blockedReason == null) mappingStep = true
                    else notice = ImportTaskNotice("files", requireNotNull(fileStepNotice))
                  }, enabled = connection.ready && !busy && pendingFiles.isEmpty() && canWrite && state.canEdit && (blockedReason != null || state.context?.canPreview == true),
                    colors = if (blockedReason == null) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.testTag("cash.import.to-accounts").semantics { if (blockedReason != null) stateDescription = blockedReason }) {
                    Text(localizedText("cash_import_next"))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                  }
                }
                else if (state.needsContextRefresh || state.plan?.invalidatedChoices?.isNotEmpty() == true) Button(onClick = task::restartPreview,
                    enabled = connection.ready && !busy && canWrite, modifier = Modifier.testTag("cash.import.restart")) { Text(localizedText("cash_import_restart_review")) }
                else if (state.phase == ImportTaskPhase.REVIEW && !state.previewDirty) {
                    val canConfirm = !busy && canWrite && connection.canSubmit && state.canConfirm && accountState.pendingKeys.isEmpty()
                    PlatformControlAccessibility("cash.import.confirm", ControlAccessibilityState.Button(canConfirm))
                    Button(onClick = { if (currentConnection.canSubmit && account.state.value.pendingKeys.isEmpty()) task.confirm() },
                        enabled = canConfirm, modifier = Modifier.testTag("cash.import.confirm")) {
                        Icon(painterResource(Res.drawable.ic_check), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(localizedText("cash_import_confirm_all"))
                    }
                } else Button(onClick = {
                    val groups = state.context?.sourceAccounts.orEmpty()
                    val selections = state.choices.accountSelections.associateBy { it.sourceAccountRef }
                    val currenciesByAccount = linkedMapOf<String, MutableSet<String>>()
                    for (group in groups) {
                        val accountId = selections[group.sourceAccountRef]?.target?.accountId ?: continue
                        currenciesByAccount.getOrPut(accountId) { linkedSetOf() }.addAll(group.currencies)
                    }
                    val suggestedSnapshots = groups.mapNotNull { group -> group.suggestedAccount?.let { it.accountId to it } }.toMap()
                    account.ensureCurrencies(currenciesByAccount.mapValues { it.value.toList() }, suggestedSnapshots,
                        canSubmit = { canContinueWrite }) { latestAccounts ->
                        for (group in groups) {
                            val current = selections[group.sourceAccountRef]?.target ?: continue
                            val accountId = current.accountId ?: continue
                            val latest = latestAccounts[accountId] ?: continue
                            task.selectAccount(group.sourceAccountRef, ImportAccountTarget(accountId, latest.revision))
                        }
                        task.preview()
                    }
                }, enabled = connection.ready && !busy && canWrite && auxiliaryReady && accountState.ready && state.canEdit && state.context?.canPreview == true,
                    modifier = Modifier.testTag("cash.import.review")) {
                    Text(localizedText("cash_import_next"))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                }
            }
        }
          }
        }
        if (accountForm == null) SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(bottom = 64.dp).testTag("cash.import.file-notice"))
       }
      }
    }
    if (isWebPlatform) {
        importContent()
    } else {
        Dialog(onDismissRequest = { requestExit(onBack) }, properties = DialogProperties(
            usePlatformDefaultWidth = false, dismissOnBackPress = !isWebPlatform, dismissOnClickOutside = false,
        )) { importContent() }
    }
    val item = selectedItem
    if (item != null && state.plan != null) CashImportPreviewPanel(item, state.details[item.itemId], state.plan!!.planId, state.busy,
        sizeClass, currentAccounts, categories, options, state.errorCode, canRetry = !busy && canWrite,
        onRetry = { task.loadDetail(item.itemId) }, onClose = { selectedItem = null })
    accountForm?.let { id ->
        val current = accountState.currentAccounts[id]
        val pendingCreation = accountState.pendingCreation.takeIf { id == "new" }
        CashImportAccountForm(current, id != "new" && current == null, state.busy || accountState.busy, sizeClass, canWrite, accountState.errorCode,
            snackbar = snackbar, retrySave = pendingCreation != null,
            initialName = pendingCreation?.name ?: accountFormSource?.displayName.orEmpty(),
            webPopup = true,
            initialType = pendingCreation?.type ?: cashImportAccountTypeForName(accountFormSource?.displayName.orEmpty()),
            initialCurrencies = pendingCreation?.currencies ?: accountFormSource?.currencies.orEmpty(),
            onDirty = { accountDirty = it }, onClose = {
                if (account.state.value.busy || task.state.value.busy) showBusyNotice()
                else if (account.state.value.pendingKeys.isNotEmpty()) { closeAccountForm(); account.resolvePending() }
                else if (accountDirty) discardAction = {
                    if (account.state.value.busy || task.state.value.busy) showBusyNotice()
                    else if (account.state.value.pendingKeys.isNotEmpty()) { closeAccountForm(); account.resolvePending() }
                    else { closeAccountForm(); account.refreshAccounts() }
                } else { closeAccountForm(); account.refreshAccounts() }
            }, onSave = save@{ name, type, codes, active ->
                if (!currentConnection.canSubmit) return@save
                if (id == "new") {
                    account.create(name, type, codes, accountCreateSourceRef)
                }
                else if (current != null) account.update(current, StructuredObject(buildMap {
                    if (name != current.name) put("name", StructuredText(name))
                    if (codes != current.currencies) put("currencies", StructuredArray(codes.map(::StructuredText)))
                    if (active != current.active) put("active", StructuredBoolean(active))
                }))
            })
    }
    cancelOperation?.takeIf { canCancel && it == state.observedConfirmation?.operationId }?.let { operation ->
        val keepFocus = remember { FocusRequester() }
        val confirmFocus = remember { FocusRequester() }
        fun Modifier.cycleTab(target: FocusRequester) = onPreviewKeyEvent { event ->
            if (event.key != Key.Tab) false else {
                if (event.type == KeyEventType.KeyDown) target.requestFocus()
                true
            }
        }
        FinanceAlertDialog(onDismissRequest = { cancelOperation = null },
            title = { Text(localizedText("cash_import_cancel_question")) },
            text = { Text(localizedText("cash_import_cancel_explanation")) },
            dismissButton = {
                TextButton(onClick = { cancelOperation = null }, modifier = Modifier.cycleTab(confirmFocus).focusRequester(keepFocus)) {
                    Text(localizedText("cash_import_continue_import"))
                }
                LaunchedEffect(operation) { keepFocus.requestFocus() }
            }, confirmButton = {
                TextButton(onClick = {
                    cancelOperation = null
                    task.cancelConfirmation(operation) { canContinueWrite }
                }, modifier = Modifier.cycleTab(keepFocus).focusRequester(confirmFocus).testTag("cash.import.confirm-cancel")) { Text(localizedText("cash_import_confirm_cancel")) }
            })
    }
    if (discardAction != null) FinanceAlertDialog(onDismissRequest = { discardAction = null }, title = { Text(localizedText("cash_import_discard_edit")) },
        confirmButton = { TextButton(onClick = { val action = discardAction; discardAction = null; action?.invoke() }) { Text(localizedText("cash_import_discard")) } },
        dismissButton = { TextButton(onClick = { discardAction = null }) { Text(localizedText("cash_import_continue_edit")) } })
    if (exitDialog == ImportTaskExitAction.ACCOUNT_UNKNOWN) {
        FinanceAlertDialog(onDismissRequest = { exitDialog = null },
            title = { Text(localizedText("cash_import_undo_failed")) },
            confirmButton = { TextButton(onClick = ::completeExit) { Text(localizedText("cash_import_back_ledger")) } })
    } else if (exitDialog == ImportTaskExitAction.ASK_ACCOUNTS) {
        FinanceAlertDialog(onDismissRequest = { exitDialog = null }, title = { Text(localizedText("cash_import_account_exit")) },
            text = { Column(Modifier.selectableGroup()) {
                SessionConnectionNotice()
                Text(localizedText("cash_import_account_exit_body"))
                val choices = listOf("cash_import_undo_exit", "cash_import_keep_exit")
                choices.forEach { choice ->
                    val choiceEnabled = !busy && (choice != "cash_import_undo_exit" || connection.canSubmit)
                    Row(Modifier.fillMaxWidth().selectable(selected = exitChoice == choice, enabled = choiceEnabled,
                    role = Role.RadioButton, onClick = { exitChoice = choice }), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = exitChoice == choice, onClick = null, enabled = choiceEnabled)
                    Text(localizedText(choice))
                } }
            } }, confirmButton = { TextButton(onClick = {
                when (exitChoice) {
                    "cash_import_undo_exit" -> closeTask(true)
                    "cash_import_keep_exit" -> if (state.context == null && state.receipt == null && !state.hasSubmission) completeExit() else closeTask(false)
                }
            }, enabled = !busy && exitChoice != null && (exitChoice != "cash_import_undo_exit" || connection.canSubmit)) { Text(localizedText(exitChoice ?: "copy_fadf24dbc5")) }
            }, dismissButton = { TextButton(onClick = { exitDialog = null }) { Text(localizedText("cash_import_continue_edit")) } })
    }

}

@Composable
private fun CashImportWaiting(
    state: ImportTaskUiState,
    canCancel: Boolean,
    focus: FocusRequester,
    modifier: Modifier = Modifier,
    onCancel: () -> Unit,
) {
    val stage = when {
        state.requestingCancellation -> "cash_import_cancel_sending"
        state.confirmationStatus == CashImportConfirmationStatus.CANCEL_REQUESTED -> "cash_import_confirmation_cancelling"
        state.confirmationStatus == CashImportConfirmationStatus.ACCEPTED -> "cash_import_wait_queued"
        state.confirmationStatus == CashImportConfirmationStatus.RUNNING -> "cash_import_wait_saving"
        state.confirmationStatus == CashImportConfirmationStatus.COMMITTED -> "cash_import_wait_archiving"
        else -> when (state.workStage) {
            ImportWorkStage.PREPARING -> "cash_import_wait_preparing"
            ImportWorkStage.SUBMITTING -> "cash_import_confirmation_submitting"
            ImportWorkStage.RECHECKING -> "cash_import_wait_rechecking"
            ImportWorkStage.ARCHIVING -> "cash_import_wait_archiving"
            ImportWorkStage.REFRESHING -> "cash_import_wait_refreshing"
            ImportWorkStage.VERIFYING, null -> "cash_import_wait_verifying"
        }
    }
    Column(modifier.fillMaxSize().testTag("cash.import.waiting")) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(localizedText("cash_import_confirmation_running"), style = MaterialTheme.typography.headlineMedium)
            Text(localizedText(stage), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.cancellationError?.let { code ->
                Text(if (code == "import_cancel_not_recorded") localizedText("cash_import_confirmation_cancel_not_recorded")
                    else cashImportTaskErrorText(code), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically) {
            PlatformControlAccessibility("cash.import.cancel-confirmation", ControlAccessibilityState.Button(canCancel))
            TextButton(onClick = onCancel, enabled = canCancel, modifier = Modifier.focusRequester(focus).testTag("cash.import.cancel-confirmation")) {
                Text(localizedText("cash_import_cancel_confirmation"))
            }
        }
    }
}

@Composable
private fun CashImportTaskResult(state: ImportTaskUiState, canWrite: Boolean,
    onContinue: () -> Unit, onReturn: () -> Unit,
    onReviewPending: (List<String>?) -> Unit, enabled: Boolean) {
    val connection = LocalSessionConnection.current
    val receipt = state.receipt
    val failed = receipt?.let(::importTaskHasUnexpectedFailure) == true ||
        state.submission == ImportSubmissionState.RETRY_ORIGINAL && state.errorCode != null
    Column(Modifier.fillMaxSize().testTag("cash.import.result"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = CashImportFormMaxWidth).fillMaxWidth().padding(top = 32.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                val heading = when {
                    receipt == null && state.confirmationCancelled -> "cash_import_confirmation_cancelled"
                    failed -> "cash_import_error"
                    receipt != null && (receipt.pendingItemCount ?: 0) > 0 -> "cash_import_complete_attention"
                    receipt != null -> "cash_import_complete"
                    else -> "cash_import_unknown"
                }
                Text(localizedText(heading), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.headlineMedium)
                if (receipt == null) state.cancellationError?.let { code ->
                    val text = if (code == "import_cancel_not_recorded") localizedText("cash_import_confirmation_cancel_not_recorded")
                        else cashImportTaskErrorText(code)
                    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                }
                if (failed) {
                    if (receipt?.commitOutcome?.hasBusinessWrites == true) Text(localizedText("cash_import_partial_saved"))
                    val reasons = receipt?.commitOutcome?.reasonCodes.orEmpty()
                    if (reasons.isEmpty()) Text(state.errorCode?.let { cashImportTaskErrorText(it) } ?: localizedText("cash_import_system_error"))
                    else reasons.distinct().forEach { Text(cashImportTaskErrorText(it)) }
                } else if (receipt != null) {
                    Text(localizedText(if (receipt.status == "no_changes") "cash_import_no_changes" else "cash_import_processing",
                        importTaskProcessedRows(receipt).toString()), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    CashImportResultCounts(receipt)
                    receipt.pendingItemCount?.takeIf { it > 0 }?.let { Text(localizedText("cash_pending_count", it.toString())) }
                } else {
                    state.errorCode?.let { Text(cashImportTaskErrorText(it), color = MaterialTheme.colorScheme.error) }
                }
                if (receipt != null && state.recoveryBatchId != null && !state.busy) {
                    Text(localizedText(if (state.completionRetryExhausted || state.internalFailure != null)
                        "cash_import_ledger_update_delayed" else "cash_import_ledger_update_pending"))
                }
                state.errorDiagnostic?.let { CashImportDiagnostic(it) }
            }
        }
        HorizontalDivider()
        FlowRow(Modifier.fillMaxWidth().heightIn(min = 56.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.Center) {
            if (receipt == null && state.confirmationCancelled) {
                val canReturn = enabled && !state.requestingCancellation
                PlatformControlAccessibility("cash.import.return", ControlAccessibilityState.Button(canReturn))
                Button(onClick = onReturn, enabled = canReturn, modifier = Modifier.testTag("cash.import.return")) {
                    Text(localizedText("cash_import_back_ledger"))
                }
            } else if (receipt == null && !state.busy && state.showRecoveryAction) {
                val canContinue = enabled && canWrite && connection.canSubmit
                PlatformControlAccessibility("cash.import.resolve", ControlAccessibilityState.Button(canContinue))
                Button(onClick = { if (canContinue) onContinue() }, enabled = canContinue,
                    modifier = Modifier.testTag("cash.import.resolve")) {
                    Icon(painterResource(Res.drawable.ic_check), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(localizedText("cash_import_confirm_all"))
                }
            } else if (receipt != null) {
                val canReview = !failed && state.recoveryBatchId == null && (receipt.pendingItemCount ?: 0) > 0
                val canOpen = enabled && (state.recoveryBatchId == null || state.completionRetryExhausted || state.internalFailure != null)
                val ledgerLabel = localizedText(if (state.recoveryBatchId == null && !failed) "cash_import_view_ledger" else "cash_import_back_ledger")
                PlatformControlAccessibility("cash.import.return", ControlAccessibilityState.Button(canOpen))
                if (canReview) {
                    PlatformControlAccessibility("cash.import.review-pending", ControlAccessibilityState.Button(canOpen))
                    TextButton(onClick = onReturn, enabled = canOpen,
                        modifier = Modifier.testTag("cash.import.return")) {
                        Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(ledgerLabel)
                    }
                    Button(onClick = { onReviewPending(receipt.pendingTransactionIds) }, enabled = canOpen,
                        modifier = Modifier.testTag("cash.import.review-pending")) {
                        Text(localizedText(if (receipt.pendingTransactionIds == null) "cash_import_view_all_pending" else "cash_import_review_pending"))
                    }
                } else Button(onClick = onReturn, enabled = canOpen,
                    modifier = Modifier.testTag("cash.import.return")) {
                    Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(ledgerLabel)
                }
            }
        }
    }
}

@Composable
private fun CashImportResultCounts(receipt: ImportReceipt) {
    val summary = receipt.summary
    val savedDrafts = summary["saved_draft"] ?: 0L
    val createdDrafts = if (savedDrafts == 0L) 0L else receipt.createdDraftCount
    val updatedDrafts = createdDrafts?.let { savedDrafts - it }
    val finalizedDrafts = summary["finalized_draft"] ?: 0L
    val duplicates = summary["duplicate"] ?: 0L
    val skipped = summary["skipped"] ?: 0L

    val metrics = listOf(
        Triple("created_posted", "cash_import_result_created", createdDrafts?.plus(summary["created_posted"] ?: 0L)),
        Triple("updated_posted", "cash_import_result_updated", updatedDrafts?.plus((summary["updated_posted"] ?: 0L) + finalizedDrafts)),
        Triple("skipped", "cash_import_result_skipped_total", duplicates + skipped),
    )
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        metrics.forEach { (field, label, count) ->
            Column(
                Modifier.weight(1f).testTag("cash.import.result.metric.$field"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val display = when (count) {
                    null -> localizedText("cash_import_result_count_unavailable")
                    0L -> "-"
                    else -> count.toString()
                }
                Text(display, style = MaterialTheme.typography.headlineMedium)
                Text(localizedText(label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    HorizontalDivider()

    val notices = listOf(
        CashImportCountNotice("created_draft", "cash_import_result_created", "cash_import_result_drafts", "cash_import_result_drafts_detail", createdDrafts ?: 0L),
        CashImportCountNotice("updated_draft", "cash_import_result_updated", "cash_import_result_updated_drafts", "cash_import_result_drafts_detail", updatedDrafts ?: 0L),
        CashImportCountNotice("finalized_draft", "cash_import_result_updated", "cash_import_result_finalized", "cash_import_result_finalized_detail", finalizedDrafts),
        CashImportCountNotice("duplicate", "cash_import_result_skipped_total", "cash_import_result_duplicate", "cash_import_result_duplicate_detail", duplicates),
        CashImportCountNotice("skipped", "cash_import_result_skipped_total", "cash_import_result_skipped", null, skipped),
    ).filter { it.count > 0 }
    if (createdDrafts == null) Text(localizedText("cash_import_result_draft_breakdown_unavailable", savedDrafts.toString()))
    if (notices.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (notice in notices) {
                CashRecordStatusBanner(
                    title = localizedText("cash_import_result_notice_title", localizedText(notice.metric), localizedText(notice.label)),
                    message = notice.detail?.let { localizedText(it, notice.count.toString()) }
                        ?: cashImportSkippedDetails(notice.count, receipt.skippedByReason),
                    modifier = Modifier.testTag("cash.import.result.notice.${notice.field}"),
                )
            }
        }
    }
}

private data class CashImportCountNotice(val field: String, val metric: String, val label: String,
    val detail: String?, val count: Long)

@Composable
private fun cashImportSkippedDetails(count: Long, reasons: Map<String, Long>): String {
    val groups = reasons.entries.groupingBy { entry ->
        when (entry.key) {
            "row_not_selected" -> "cash_import_skip_unselected"
            "unpaid_closed" -> "cash_import_skip_unpaid"
            "failed_repay" -> "cash_import_skip_failed_repayment"
            "account_opening" -> "cash_import_skip_account_opening"
            "row_unreadable", "funding_unreadable" -> "cash_import_skip_unreadable"
            "fixed_field_conflict" -> "cash_import_skip_existing_conflict"
            "source_identity_conflict", "source_document_conflict", "batch_identity_conflict" -> "cash_import_skip_source_conflict"
            "relation_endpoint_incompatible" -> "cash_import_skip_relation_conflict"
            "category_unavailable" -> "cash_import_skip_category_unavailable"
            "field_not_editable", "invalid_field", "invalid_record_type", "batch_choice_conflict" -> "cash_import_skip_invalid_fields"
            "account_missing", "account_unavailable", "account_changed", "account_currency_missing" -> "cash_import_skip_account_invalid"
            else -> "cash_import_skip_other"
        }
    }.fold(0L) { sum, entry -> sum + entry.value }
    return buildList {
        for ((reason, amount) in groups.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })) {
            add(localizedText("cash_import_skip_reason_line", localizedText(reason), amount.toString()))
        }
        val missing = count - groups.values.sum()
        if (missing > 0) add(localizedText("cash_import_result_skipped_detail", missing.toString()))
    }.joinToString("\n")
}

@Composable
private fun CashImportTaskSteps(current: Int, modifier: Modifier = Modifier) {
    Row(modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("cash_import_step_file", "cash_import_step_account", "cash_import_step_review").forEachIndexed { index, label ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${if (index < current) "✓" else (index + 1).toString()}  ${localizedText(label)}", style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (index == current) FontWeight.Bold else FontWeight.Normal,
                    color = if (index <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(thickness = if (index == current) 2.dp else 1.dp,
                    color = if (index <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

internal fun cashImportLoadBlocked(auxiliaryFailed: Boolean, accounts: ImportAccountUiState): Boolean =
    auxiliaryFailed || (!accounts.ready && !accounts.busy && accounts.errorCode != null)

internal fun importTaskHasUnexpectedFailure(receipt: ImportReceipt): Boolean =
    receipt.commitOutcome?.hasNewFailures ?: (receipt.status == "failed")

internal fun importTaskProcessedRows(receipt: ImportReceipt): Long =
    listOf("created_posted", "updated_posted", "saved_draft", "finalized_draft", "duplicate", "skipped").sumOf { receipt.summary[it] ?: 0L }
