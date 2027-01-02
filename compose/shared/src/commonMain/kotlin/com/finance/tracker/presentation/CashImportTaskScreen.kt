package com.finance.tracker.presentation

import androidx.compose.ui.input.key.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_arrow_back
import com.finance.tracker.resources.ic_arrow_forward
import com.finance.tracker.resources.ic_check
import com.finance.tracker.resources.ic_info
import org.jetbrains.compose.resources.painterResource
import io.github.vinceglb.filekit.PlatformFile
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
    onBack: () -> Unit, onDone: () -> Unit,
    fileSource: (PlatformFile) -> BoundedFileSource, demoStatement: FileSource? = null,
) = CompositionLocalProvider(LocalWebFormMenus provides isWebPlatform) {
    val connection = LocalSessionConnection.current
    val currentConnection by rememberUpdatedState(connection)
    val canContinueWrite by rememberUpdatedState(canWrite && connection.canSubmit)
    val state by task.state.collectAsStateWithLifecycle()
    val accountState by account.state.collectAsStateWithLifecycle()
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
    var processingOpen by remember { mutableStateOf(false) }
    var selectedItem by remember { mutableStateOf<ImportProjectedItem?>(null) }
    var accountForm by remember { mutableStateOf<ImportSourceAccount?>(null) }
    var accountDirty by remember { mutableStateOf(false) }
    LaunchedEffect(accountForm, processingOpen) {
        // 主任务提示不得漂入账户表单或处理明细；账户只保留自己的读取/保存提示。
        if (accountForm != null && notice?.source != "account") notice = null
        if (processingOpen) notice = null
    }
    var discardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var exitNavigation by remember { mutableStateOf<(() -> Unit)?>(null) }
    var closingTaskId by remember { mutableStateOf<Long?>(null) }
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
        if (state.errorCode in closedImportSessions) {
            selectedItem = null
            processingOpen = false
        }
        if (state.activeRequest == null && state.errorCode == "import_account_currency_required") {
            mappingStep = true
            selectedItem = null
            processingOpen = false
            account.refreshAccounts()
        }
        if (state.activeRequest == null && state.errorCode == "import_session_draft_too_large" && state.previewContentRejected) {
            mappingStep = false
            selectedItem = null
            processingOpen = false
            rejectedFileToken = fileToken
            task.acknowledgePreviewContentNotice()
        }
    }
    val reviewItemsFlow = remember(state.plan?.planId, state.filter, repository) {
        val planId = state.plan?.planId
        val filter = state.filter
        if (planId == null) flowOf(PagingData.empty())
        else Pager(
            config = PagingConfig(pageSize = 20, initialLoadSize = 20, prefetchDistance = 5,
                enablePlaceholders = true, jumpThreshold = 20),
            pagingSourceFactory = { CashImportItemsPagingSource(repository, planId, filter, onFailure = task::pageFailed) {
                task.markItemsLoaded(planId, filter)
            } },
        ).flow
    }
    val reviewRows = reviewItemsFlow.collectAsLazyPagingItems()

    fun closeAccountForm() {
        accountForm = null
        accountDirty = false
    }

    LaunchedEffect(task) { task.restore() }
    DisposableEffect(task, account) { onDispose { task.detach(); account.detach(); files.clear(); replacementPassword = null } }
    LaunchedEffect(auxiliaryAttempt) {
        auxiliaryReady = false
        auxiliaryFailed = false
        auxiliaryFailure = null
        try {
            if (finance is CashCatalogRepository) {
                val catalog = finance.fetchCashCatalog()
                categories = catalog.categories.items
                options = catalog.options
                account.restore(catalog.accounts)
            } else {
                categories = finance.fetchCashCategories().items
                options = finance.fetchLedgerOptions()
                account.restore()
            }
            auxiliaryReady = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { auxiliaryFailed = true; auxiliaryFailure = failure
            if (failure !is DomainFailure || failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error")
                createDiagnosticLogger().record(DiagnosticFeature.CASH_IMPORT, DiagnosticAction.LOAD, "unknown_error", null, failure::class.simpleName)
        }
    }
    val currentAccounts = accountState.accounts.map { Account(it.id.toLong(), it.name, it.type, it.active, it.currencies) }
    LaunchedEffect(state.receipt?.receiptId) { if (state.receipt?.let(::importTaskHasUnexpectedFailure) == false) onDone() }
    LaunchedEffect(state.receipt?.receiptId, state.errorCode, connection.ready, state.busy) {
        if (!state.busy && connection.ready && state.receipt != null && state.receipt?.pendingItemCount == null &&
            state.errorCode == "read_snapshot_changed") {
            kotlinx.coroutines.delay(5_000)
            task.refresh()
        }
    }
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
            val sourceRef = accountForm?.sourceAccountRef
            account.consumeCreatedAccount()
            if (sourceRef != null && accountState.accounts.any { it.id == createdId }) {
                closeAccountForm()
                selectAccount(sourceRef, createdId)
            }
        }
    }
    fun completeExit() {
        val action = exitNavigation
        exitNavigation = null
        action?.invoke()
    }
    LaunchedEffect(state.taskId, state.busy, state.receipt, state.errorCode, closingTaskId) {
        val closing = closingTaskId ?: return@LaunchedEffect
        if (state.busy) return@LaunchedEffect
        if (state.taskId != closing) {
            closingTaskId = null
            completeExit()
        } else if (state.errorCode != null || state.receipt != null) {
            // 取消与提交并发时先显示实际收据，不能将提交当作取消。
            closingTaskId = null
            exitNavigation = null
        }
    }
    fun closeTask(action: () -> Unit) {
        val current = task.state.value
        val accounts = account.state.value
        if (current.receipt == null && (cashImportLoadBlocked(auxiliaryFailed, accounts) || current.internalFailure != null || accounts.internalFailure != null)) {
            action()
            return
        }
        when (val decision = importTaskExitAction(current, accounts)) {
            ImportTaskExitAction.BLOCK -> showBusyNotice()
            ImportTaskExitAction.KEEP_RECOVERY -> action()
            ImportTaskExitAction.FINISH, ImportTaskExitAction.CANCEL -> {
                exitNavigation = action
                closingTaskId = current.taskId
                if (decision == ImportTaskExitAction.FINISH) task.startNew() else task.cancel()
            }
        }
    }
    fun requestExit(action: () -> Unit) {
        if (task.state.value.activelyImporting) return
        if (account.state.value.busy || task.state.value.busy) { showBusyNotice(); return }
        if (accountDirty && account.state.value.pendingKeys.isEmpty()) {
            discardAction = {
                accountDirty = false
                accountForm = null
                closeTask(action)
            }
        } else closeTask(action)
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
        onError = { notice = ImportTaskNotice("picker", "copy_cb28b5a6f2"); replacementPassword = null; replacing = null; retryingLocal = null }, onResult = { result -> receive(result?.map(fileSource)) }) else null
    fun pick(ref: String?, password: String? = null) { replacing = ref; replacementPassword = password; if (notice?.source == "picker") notice = null; if (demoStatement != null) receive(listOf(demoStatement)) else picker?.launch() }
    val result = state.receipt != null || state.receiptToFetch != null || state.hasSubmission
    val busy = state.busy || accountState.busy || closingTaskId != null || connection.checking
    LaunchedEffect(busy) { if (!busy && notice?.source == "busy") notice = null }
    val hasProcessing = state.phase == ImportTaskPhase.REVIEW && (state.plan?.summary?.get("duplicate") ?: 0L) +
        (state.plan?.summary?.get("skip") ?: 0L) + (state.plan?.summary?.get("relations_failed") ?: 0L) > 0L
    val title = localizedText("cash_import_title")
    val canDismissLayer = selectedItem == null && !processingOpen && accountForm == null &&
        discardAction == null
    PlatformModalEscapeHandler(enabled = isWebPlatform && canDismissLayer, onEscape = { requestExit(onBack) })
    val importContent: @Composable () -> Unit = {
      Surface(Modifier.fillMaxSize().testTag("cash.import.dialog").semantics { paneTitle = title },
          shape = RectangleShape, color = MaterialTheme.colorScheme.surface) {
       Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
          if (state.activelyImporting) {
              PlatformControlAccessibility("cash.import.close", ControlAccessibilityState.Button(false))
          }
          ModalHeader(ModalHeaderVariant.FullScreenDialog, onClose = { requestExit(onBack) },
              closeEnabled = !state.activelyImporting && (!busy || state.busy || accountState.busy),
              headerTestTag = "cash.import.header", closeTestTag = "cash.import.close") {
              Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          HorizontalDivider()
          Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = CashImportHorizontalContentInset).padding(top = 24.dp)
              .testTag("cash.import.task"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (accountForm == null && selectedItem == null && !processingOpen) SessionConnectionNotice()
        if ((state.busy || accountState.busy || closingTaskId != null) && pendingFiles.isEmpty() && canDismissLayer) {
            val label = localizedText("copy_1cac8ac7f5")
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = label })
        }
        if (!canWrite) FinanceNoticeBanner(localizedText("copy_dd9a4bdee0"), NoticeTone.ERROR, compact = true)
        if (state.activelyImporting) CashImportWaiting(state)
        else if (result) key(state.receipt?.receiptId, state.submission) { CashImportTaskResult(state, sizeClass, canWrite,
            onContinue = {
                if (state.needsNewLedgerPreview) auxiliaryAttempt++
                task.continueSubmission { canContinueWrite }
            },
            onRefresh = task::refresh, onReturn = { requestExit(onBack) },
            enabled = !busy) }
        else if (state.errorCode in closedImportSessions) {
            StateMessage(cashImportTaskErrorText(requireNotNull(state.errorCode)), isError = true,
                modifier = Modifier.testTag("cash.import.ended")) {
                TextButton(onClick = { requestExit(onBack) }, enabled = !busy) { Text(localizedText("copy_6c14bd7f6f")) }
            }
        }
        else if (cashImportLoadBlocked(auxiliaryFailed, accountState) || state.internalFailure != null || accountState.internalFailure != null) {
            val code = if (state.internalFailure == null) cashImportLoadMessageCode(auxiliaryFailure, accountState) else null
            val retryable = state.internalFailure == null && accountState.internalFailure == null &&
                cashImportRecoverableCode((auxiliaryFailure as? DomainFailure)?.code ?: accountState.errorCode)
            StateMessage(
                text = if (code != null) cashImportTaskErrorText(code)
                    else localizedText("cash_import_system_error"),
                isError = true,
                modifier = Modifier.testTag("cash.import.blocked"),
                action = if (retryable) ({
                    TextButton(
                        onClick = { if (auxiliaryFailed) auxiliaryAttempt++ else account.restore() },
                        enabled = !busy,
                        modifier = Modifier.testTag("cash.import.load-retry"),
                    ) { Text(localizedText("copy_e2d53a6d3a")) }
                }) else null,
            )
        }
        else {
            val step = if (state.phase == ImportTaskPhase.REVIEW) 2 else if (mappingStep) 1 else 0
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                // 表单步骤与居中 720 表单同轴；核对步骤与整宽列表同轴（父级已留 24 px）。
                CashImportTaskSteps(step, Modifier.then(
                    if (step < 2) Modifier.widthIn(max = 720.dp) else Modifier
                ).fillMaxWidth())
            }
            val stepWidthModifier = Modifier.align(Alignment.CenterHorizontally)
                .then(if (step < 2) Modifier.widthIn(max = 720.dp) else Modifier)
            state.errorCode?.takeUnless { it == "import_session_draft_too_large" && state.previewContentRejected }
                ?.let { FinanceNoticeBanner(cashImportTaskErrorText(it), NoticeTone.ERROR, stepWidthModifier, compact = true, liveRegion = true) }
            state.errorDiagnostic?.let { CashImportDiagnostic(it) }
            if (state.plan?.invalidatedChoices?.isNotEmpty() == true) {
                FinanceNoticeBanner(localizedText("cash_import_preview_invalid"), NoticeTone.WARNING, stepWidthModifier, compact = true)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (state.phase == ImportTaskPhase.REVIEW) CashImportReviewList(state, reviewRows, categories, options, sizeClass, listState,
                    onFilter = task::selectReviewFilter,
                    onOpen = { item -> selectedItem = item; if (item.itemId !in state.details) task.loadDetail(item.itemId) },
                    onProcessing = if (hasProcessing) ({ processingOpen = true; task.loadProcessing() }) else null,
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
                        val source = file.retrySource(files, state.localFileFailures.firstOrNull { it.clientFileRef == file.clientFileRef })
                        if (source == null) pick(file.fileRef, password.takeIf(String::isNotEmpty))
                        else {
                            pendingFiles = pendingFiles + (file.clientFileRef to CashImportPendingFile(file.clientFileRef, source.name, state.context?.revision))
                            task.upload(listOf(ImportUpload(file.clientFileRef, source, password.takeIf(String::isNotEmpty))), file.fileRef)
                        }
                    }, onRetryLocal = { failure ->
                        val ref = failure.clientFileRef
                        val source = files[ref].takeUnless { failure.needsNewFile }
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
                        accountForm = source
                    }, mappingStep = mappingStep,
                    showAccountFeedback = accountForm == null, previewTooLarge = previewTooLarge,
                    modifier = Modifier.fillMaxSize())
            }
            HorizontalDivider()
            Row(Modifier.align(Alignment.CenterHorizontally).then(if (step < 2) Modifier.widthIn(max = 720.dp) else Modifier).fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                if (state.phase == ImportTaskPhase.PREPARE && !mappingStep && state.needsContextRefresh) {
                    Button(onClick = task::refresh, enabled = connection.ready && !busy,
                        modifier = Modifier.testTag("cash.import.refresh-files")) { Text(localizedText("copy_e2d53a6d3a")) }
                } else if (state.phase == ImportTaskPhase.PREPARE && !mappingStep && hasImportFiles) {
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
                    val canConfirm = !busy && canContinueWrite && state.canConfirm &&
                        cashImportAccountsReadyForConfirmation(auxiliaryReady, accountState)
                    PlatformControlAccessibility("cash.import.confirm", ControlAccessibilityState.Button(canConfirm))
                    Button(onClick = {
                        if (canContinueWrite && cashImportAccountsReadyForConfirmation(auxiliaryReady, account.state.value)) {
                            task.confirm()
                        }
                    },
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
                    val suggestedSnapshots = groups.mapNotNull { group ->
                        group.suggestedAccount?.takeIf { suggested ->
                            accountState.accounts.any { it.id == suggested.accountId && it.currencies == suggested.currencies }
                        }?.let { it.accountId to it }
                    }.toMap()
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
        if (accountForm == null && !processingOpen) SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(bottom = 64.dp).testTag("cash.import.file-notice"))
       }
      }
    }
    if (isWebPlatform) {
        importContent()
    } else {
        Dialog(
            onDismissRequest = { requestExit(onBack) },
            properties = secondaryPageDialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
        ) { importContent() }
    }
    if (processingOpen && state.plan != null) CashImportProcessingPanel(
        state, sizeClass, snackbar,
        onMore = { task.loadProcessing(append = true) },
        onRetry = { task.loadProcessing() },
        onClose = {
            if (task.state.value.busy) showBusyNotice()
            else processingOpen = false
        },
    )
    val item = selectedItem
    if (item != null && state.plan != null) CashImportPreviewPanel(item, state.details[item.itemId], state.plan!!.planId, state.busy,
        sizeClass, currentAccounts, categories, options, state.errorCode, canRetry = !busy && canWrite,
        onUpdateChoice = {
            task.editRow(it)
            selectedItem = null
            if (task.state.value.previewDirty) task.preview()
        },
        onRetry = { task.loadDetail(item.itemId) }, onClose = { selectedItem = null })
    accountForm?.let { source ->
        val pendingCreation = accountState.pendingCreation
        CashImportAccountForm(false, state.busy || accountState.busy, sizeClass, canWrite, accountState.errorCode,
            snackbar = snackbar, retrySave = pendingCreation != null,
            existingAccounts = accountState.accounts,
            initialName = pendingCreation?.name ?: source.displayName,
            initialType = pendingCreation?.type ?: cashImportAccountTypeForName(source.displayName),
            sourceCurrencies = true,
            initialCurrencies = pendingCreation?.currencies ?: source.currencies,
            onDirty = { accountDirty = it }, onClose = {
                if (account.state.value.busy || task.state.value.busy) showBusyNotice()
                else if (account.state.value.pendingKeys.isNotEmpty()) { closeAccountForm(); account.resolvePending() }
                else if (accountDirty) discardAction = {
                    if (account.state.value.busy || task.state.value.busy) showBusyNotice()
                    else if (account.state.value.pendingKeys.isNotEmpty()) { closeAccountForm(); account.resolvePending() }
                    else { closeAccountForm(); account.refreshAccounts() }
                } else { closeAccountForm(); account.refreshAccounts() }
            }, onSave = { name, type, codes ->
                if (currentConnection.canSubmit) account.create(name, type, codes, source.sourceAccountRef)
            })
    }
    if (discardAction != null) FinanceAlertDialog(onDismissRequest = { discardAction = null }, title = { Text(localizedText("cash_import_discard_edit")) },
        confirmButton = { TextButton(onClick = { val action = discardAction; discardAction = null; action?.invoke() }) { Text(localizedText("ledger_record_discard_confirm")) } },
        dismissButton = { TextButton(onClick = { discardAction = null }) { Text(localizedText("cash_import_continue_edit")) } })

}

@Composable
private fun CashImportWaiting(state: ImportTaskUiState) {
    val stage = when (state.workStage) {
        ImportWorkStage.PREPARING -> "cash_import_wait_preparing"
        ImportWorkStage.SUBMITTING -> "cash_import_confirmation_submitting"
        ImportWorkStage.REFRESHING -> "cash_import_wait_refreshing"
        ImportWorkStage.VERIFYING, null -> "cash_import_wait_verifying"
    }
    Column(Modifier.fillMaxSize().testTag("cash.import.waiting")
        .verticalScroll(rememberScrollState()).padding(top = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(localizedText("cash_import_confirmation_running"), style = MaterialTheme.typography.headlineMedium)
        Text(localizedText(stage), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal data class CashImportResultMetric(val field: String, val labelKey: String, val count: Long)

internal fun importResultMetricRows(receipt: ImportReceipt): List<CashImportResultMetric> {
    val specs = listOf(
        "created_posted" to "cash_import_result_created",
        "updated_posted" to "cash_import_result_updated",
        "saved_draft" to "cash_import_result_drafts",
        "finalized_draft" to "cash_import_result_finalized",
        "deferred_update" to "cash_import_defer",
        "duplicate" to "cash_import_result_duplicate",
        "skipped" to "cash_import_result_skipped",
    )
    return specs.mapNotNull { (field, labelKey) ->
        val count = receipt.summary[field] ?: 0L
        if (count > 0L || field == "created_posted") CashImportResultMetric(field, labelKey, count) else null
    }
}

internal data class CashImportRecoveryNoticeSpec(
    val tone: NoticeTone,
    val messageKey: String?,
    val showRetry: Boolean,
)

internal data class CashImportUnknownBannerSpec(
    val tone: NoticeTone,
    val errorCode: String?,
    val fallbackMessageKey: String?,
    val attachRecoveryRetry: Boolean,
)

internal fun cashImportRecoveryNotice(state: ImportTaskUiState, failed: Boolean): CashImportRecoveryNoticeSpec? {
    val receipt = state.receipt
    if (receipt != null && state.errorCode == "import_recovery_unavailable") {
        return CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_exit_failed", showRetry = false)
    }
    if (state.busy || failed) return null
    if (!(state.receiptToFetch != null || state.receiptSaveFailed || (receipt != null && receipt.pendingItemCount == null))) {
        return null
    }
    val isSystemFailure = state.internalFailure != null || state.errorCode == "unknown_error"
    val showRetry = state.internalFailure == null
    return when {
        state.receiptSaveFailed -> CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_receipt_save_failed", showRetry)
        state.errorCode == "read_snapshot_changed" -> CashImportRecoveryNoticeSpec(NoticeTone.INFO, "cash_import_pending_read_wait", showRetry)
        receipt != null -> CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_pending_read_failed", showRetry)
        else -> CashImportRecoveryNoticeSpec(if (isSystemFailure) NoticeTone.ERROR else NoticeTone.WARNING, null, showRetry)
    }
}

internal fun cashImportUnknownResultBanner(
    state: ImportTaskUiState,
    recovery: CashImportRecoveryNoticeSpec?,
): CashImportUnknownBannerSpec? {
    if (state.receipt != null) return null
    val isSystemFailure = state.internalFailure != null || state.errorCode == "unknown_error"
    val mergeRecoveryRetry = recovery != null && recovery.messageKey == null
    val showErrorCode = state.errorCode?.takeUnless { recovery?.messageKey != null && it == "read_snapshot_changed" }
    val fallbackKey = if (showErrorCode == null && (mergeRecoveryRetry || (!state.busy && recovery?.messageKey == null))) {
        "cash_import_unknown"
    } else null
    if (showErrorCode == null && fallbackKey == null) return null
    val tone = when {
        isSystemFailure -> NoticeTone.ERROR
        state.receiptToFetch != null || showErrorCode == null -> NoticeTone.WARNING
        else -> NoticeTone.ERROR
    }
    return CashImportUnknownBannerSpec(
        tone = tone,
        errorCode = showErrorCode,
        fallbackMessageKey = fallbackKey,
        attachRecoveryRetry = mergeRecoveryRetry,
    )
}

@Composable
private fun CashImportResultSummaryCard(receipt: ImportReceipt, modifier: Modifier = Modifier) {
    val noChanges = receipt.status == "no_changes"
    val metrics = importResultMetricRows(receipt)
    Surface(
        modifier = modifier.fillMaxWidth().testTag("cash.import.result.summary"),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(if (noChanges) Res.drawable.ic_info else Res.drawable.ic_check),
                    contentDescription = null,
                    tint = if (noChanges) MaterialTheme.colorScheme.onSurfaceVariant else LocalFinanceColorRoles.current.accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    localizedText("cash_import_processing", importTaskProcessedRows(receipt).toString()),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            HorizontalDivider()
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                metrics.forEach { metric ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            localizedText(metric.labelKey),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            metric.count.toString(),
                            style = MaterialTheme.typography.titleMedium.withTabularNumbers(),
                            color = if (metric.count > 0L) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CashImportTaskResult(state: ImportTaskUiState, sizeClass: WindowSizeClass, canWrite: Boolean,
    onContinue: () -> Unit, onRefresh: () -> Unit, onReturn: () -> Unit,
    enabled: Boolean) {
    val connection = LocalSessionConnection.current
    val receipt = state.receipt
    val failed = receipt?.let(::importTaskHasUnexpectedFailure) == true ||
        state.submission == ImportSubmissionState.RETRY_ORIGINAL && state.errorCode != null
    val recovery = cashImportRecoveryNotice(state, failed)
    val retryAction: (@Composable () -> Unit)? = if (recovery?.showRetry == true) ({
        TextButton(
            onClick = onRefresh,
            enabled = enabled,
            modifier = Modifier.testTag("cash.import.result.retry"),
        ) { Text(localizedText("copy_e2d53a6d3a")) }
    }) else null
    Column(Modifier.fillMaxSize().testTag("cash.import.result"), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(top = 32.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                val heading = when {
                    failed -> "cash_import_error"
                    state.receiptToFetch != null || receipt != null -> "cash_import_complete"
                    else -> "cash_import_unknown"
                }
                Text(localizedText(heading), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.headlineMedium)
                if (failed) {
                    val reasons = receipt?.commitOutcome?.reasonCodes.orEmpty().distinct()
                    val detailMessage = if (reasons.isEmpty()) {
                        state.errorCode?.let { cashImportTaskErrorText(it) } ?: localizedText("cash_import_system_error")
                    } else {
                        reasons.map { cashImportTaskErrorText(it) }.joinToString("\n")
                    }
                    FinanceNoticeBanner(
                        message = detailMessage,
                        tone = NoticeTone.ERROR,
                        title = if (receipt?.commitOutcome?.hasBusinessWrites == true) localizedText("cash_import_partial_saved") else null,
                        liveRegion = true,
                    )
                } else if (receipt != null) {
                    if (receipt.status == "no_changes") {
                        FinanceNoticeBanner(
                            message = localizedText("cash_import_no_changes"),
                            tone = NoticeTone.INFO,
                        )
                    }
                    CashImportResultSummaryCard(receipt)
                    receipt.pendingItemCount?.takeIf { it > 0 }?.let { total ->
                        val related = receipt.pendingRelationCount
                        val pending = when (related) {
                            0L -> localizedText("cash_import_pending_summary", total.toString())
                            total -> localizedText("cash_import_pending_relations", related.toString())
                            else -> localizedText("cash_import_pending_mixed", total.toString(), related.toString())
                        }
                        FinanceNoticeBanner(
                            message = localizedText("cash_import_pending_guide", pending),
                            tone = NoticeTone.WARNING,
                            modifier = Modifier.testTag("cash.import.pending-guide"),
                            compact = sizeClass == WindowSizeClass.COMPACT,
                        )
                    }
                } else {
                    cashImportUnknownResultBanner(state, recovery)?.let { banner ->
                        val message = banner.errorCode?.let { cashImportTaskErrorText(it) }
                            ?: localizedText(requireNotNull(banner.fallbackMessageKey))
                        FinanceNoticeBanner(
                            message = message,
                            tone = banner.tone,
                            liveRegion = true,
                            action = if (banner.attachRecoveryRetry) retryAction else null,
                        )
                    }
                }
                recovery?.messageKey?.let { key ->
                    FinanceNoticeBanner(
                        message = localizedText(key),
                        tone = recovery.tone,
                        liveRegion = true,
                        action = retryAction,
                    )
                }
                state.errorDiagnostic?.let { CashImportDiagnostic(it) }
            }
        }
        HorizontalDivider()
        FlowRow(Modifier.widthIn(max = 720.dp).fillMaxWidth().heightIn(min = 56.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.Center) {
            if (receipt == null && !state.busy && state.showRecoveryAction) {
                val canContinue = enabled && canWrite && connection.canSubmit
                PlatformControlAccessibility("cash.import.resolve", ControlAccessibilityState.Button(canContinue))
                Button(onClick = { if (canContinue) onContinue() }, enabled = canContinue,
                    modifier = Modifier.testTag("cash.import.resolve")) {
                    Icon(painterResource(Res.drawable.ic_check), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(localizedText(if (state.needsNewLedgerPreview) "cash_import_restart_review" else "cash_import_confirm_all"))
                }
            } else if (receipt != null) {
                PlatformControlAccessibility("cash.import.return", ControlAccessibilityState.Button(enabled))
                Button(onClick = onReturn, enabled = enabled, modifier = Modifier.testTag("cash.import.return")) {
                    Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(localizedText("cash_import_back_ledger"))
                }
            }
        }
    }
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

internal fun cashImportAccountsReadyForConfirmation(catalogReady: Boolean, accounts: ImportAccountUiState): Boolean =
    catalogReady && accounts.ready && !accounts.busy && (accounts.pendingKeys.isEmpty() || accounts.verifiedWithoutWrite) && accounts.internalFailure == null

internal fun cashImportLoadMessageCode(failure: Throwable?, accounts: ImportAccountUiState): String? {
    if (accounts.internalFailure != null) return null
    if (failure == null) return accounts.errorCode
    if (failure !is DomainFailure) return null
    return failure.code.takeIf { it == "network_unavailable" || failure.status in 400..499 }
}

internal fun cashImportLoadBlocked(auxiliaryFailed: Boolean, accounts: ImportAccountUiState): Boolean =
    auxiliaryFailed || (!accounts.ready && !accounts.busy && accounts.errorCode != null)

internal fun importTaskHasUnexpectedFailure(receipt: ImportReceipt): Boolean =
    receipt.commitOutcome?.hasNewFailures ?: (receipt.status == "failed")

internal fun importTaskProcessedRows(receipt: ImportReceipt): Long =
    listOf("created_posted", "updated_posted", "deferred_update", "saved_draft", "finalized_draft", "duplicate", "skipped").sumOf { receipt.summary[it] ?: 0L }
