package com.finance.tracker.presentation

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_account_balance_wallet
import com.finance.tracker.resources.ic_description
import com.finance.tracker.resources.ic_keyboard_arrow_down
import com.finance.tracker.resources.ic_label
import com.finance.tracker.resources.ic_search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.finance.tracker.core.design.FinanceColorRoles
import com.finance.tracker.core.design.GeneratedTokens.Core.Space
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun CashLedgerTaskOverlay(modal: Boolean = false, content: @Composable () -> Unit) {
    if (isWebPlatform && modal) WebRootOverlay(modal = true) {
        WebOverlayHost(remember { WebOverlayController() }, content)
    } else if (isWebPlatform) WebRootOverlay(content = content) else content()
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CashLedgerScreen(
    repository: FinanceRepository,
    session: Session,
    sizeClass: WindowSizeClass,
    onNavigate: (AppPage) -> Unit,
    diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
    cashLedgerReloadRevision: Int = 0,
    maintenanceRepository: CashMaintenanceRepository,
    creationRepository: CashCreationRepository,
    maintenanceRecovery: CashMaintenanceRecoveryStore,
    accountRepository: CashImportLifecycleRepository,
    accountRecovery: ImportAccountRecovery,
    importPendingFilters: CashFilters?,
    onImportPendingFiltersApplied: () -> Unit,
    scaffold: @Composable (
        selectionTitle: (@Composable () -> Unit)?,
        actions: @Composable () -> Unit,
        content: @Composable () -> Unit,
    ) -> Unit,
) {
    val viewModel: CashLedgerViewModel = viewModel(
        key = "cash-ledger:${session.user.email}:${session.activeWorkspaceId.orEmpty()}:${repository.hashCode()}",
        factory = viewModelFactory { initializer { CashLedgerViewModel(repository, repository, diagnostics = diagnostics) } },
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val creationTask: CashCreationViewModel = viewModel(
        key = "cash-creation:${session.user.email}:${session.activeWorkspaceId}:${creationRepository.hashCode()}",
        factory = viewModelFactory { initializer { CashCreationViewModel(creationRepository, session.activeWorkspaceId, session.user.email, diagnostics) } },
    )
    val creationState by creationTask.state.collectAsStateWithLifecycle()
    val accountTask: ImportAccountViewModel = viewModel(
        key = "booking-account:${session.user.email}:${session.activeWorkspaceId}:${accountRecovery.hashCode()}",
        factory = viewModelFactory { initializer { ImportAccountViewModel(accountRepository, accountRecovery, trackRecoveredCreation = true) } },
    )
    val accountState by accountTask.state.collectAsStateWithLifecycle()
    var accountFormOpen by remember(accountTask) { mutableStateOf(false) }
    var accountFormDirty by remember(accountTask) { mutableStateOf(false) }
    var discardAccountForm by remember(accountTask) { mutableStateOf(false) }
    LaunchedEffect(accountFormOpen, accountTask, accountRepository) {
        accountTask.rebindForBooking(accountRepository)
        if (accountFormOpen) {
            if (accountTask.state.value.ready && accountTask.state.value.pendingKeys.isNotEmpty()) accountTask.resolvePending()
            else accountTask.restore()
        }
    }
    LaunchedEffect(accountState.createdAccountId, accountState.busy) {
        val createdId = accountState.createdAccountId ?: return@LaunchedEffect
        if (accountState.busy) return@LaunchedEffect
        accountState.currentAccounts[createdId]?.takeIf { it.active && !it.deleted }?.let { fresh ->
            val account = Account(fresh.accountId.toLong(), fresh.name, fresh.type, true, fresh.currencies)
            viewModel.adoptCreatedAccount(account)
            creationTask.selectCreatedAccount(account)
        }
        accountFormOpen = false
        accountFormDirty = false
        accountTask.consumeCreatedAccount()
    }
    LaunchedEffect(creationState.savedRevision) { if (creationState.savedRevision > 0) viewModel.reload() }
    val currentTask: CashRecordTaskViewModel = viewModel(
        key = "cash-current:${session.user.email}:${session.activeWorkspaceId}:${maintenanceRepository.hashCode()}",
        factory = viewModelFactory { initializer { CashRecordTaskViewModel(maintenanceRepository, maintenanceRecovery) } },
    )
    val currentState by currentTask.state.collectAsStateWithLifecycle()
    var showCurrentDetail by remember(currentTask) { mutableStateOf(false) }
    var openedProjection by remember(currentTask) { mutableStateOf<CashProjection?>(null) }
    LaunchedEffect(currentTask) { currentTask.restore() }
    LaunchedEffect(currentState.recoveryReady) { if (currentState.unresolved) showCurrentDetail = true }
    LaunchedEffect(currentState.savedRevision) {
        if (currentState.savedRevision > 0) {
            viewModel.reload()
        }
    }
    LaunchedEffect(currentState.transactionId, currentState.record?.rowRevision, currentState.busy, currentState.plan?.planId) {
        val record = currentState.record ?: return@LaunchedEffect
        val hasPendingRelations = record.relations.any { it.active && it.state == "draft" }
        if (!currentState.busy && currentState.plan == null && hasPendingRelations &&
            record.isImported) {
            currentTask.beginRelations()
        }
    }
    val pagedRows = viewModel.cashProjections.collectAsLazyPagingItems()
    val listState = rememberLazyListState()
    val filterScroll = if (sizeClass == WindowSizeClass.COMPACT) {
        val bar = rememberTopAppBarState()
        TopAppBarDefaults.enterAlwaysScrollBehavior(
            state = bar,
            canScroll = { bar.heightOffset < 0f || listState.canScrollForward || listState.canScrollBackward },
        )
    } else null
    if (isWebPlatform && filterScroll != null) {
        // 浏览器滚轮可能没有惯性结束事件，停下后仍使用 Material 的吸附规则。
        LaunchedEffect(filterScroll, listState.isScrollInProgress) {
            if (!listState.isScrollInProgress) {
                androidx.compose.runtime.withFrameNanos { }
                filterScroll.nestedScrollConnection.onPostFling(Velocity.Zero, Velocity.Zero)
            }
        }
    }
    LaunchedEffect(viewModel, cashLedgerReloadRevision) {
        if (cashLedgerReloadRevision == 0) viewModel.initialize()
        else viewModel.reloadAfterImport()
    }
    LaunchedEffect(viewModel, importPendingFilters) {
        importPendingFilters?.let {
            viewModel.updateFilters(it)
            onImportPendingFiltersApplied()
        }
    }
    LaunchedEffect(state.filters, state.listRevision, cashLedgerReloadRevision) {
        filterScroll?.state?.heightOffset = 0f
        listState.scrollToItem(0)
    }

    val connection = LocalSessionConnection.current
    val foreground = rememberPageVisible()
    LaunchedEffect(viewModel, foreground, connection.checking) {
        viewModel.setPolling(foreground && !connection.checking)
    }
    DisposableEffect(viewModel) { onDispose { viewModel.setPolling(false) } }
    val canWrite = session.workspaces.firstOrNull { it.id == session.activeWorkspaceId }?.role?.canWrite == true
    val canContinueWrite by rememberUpdatedState(canWrite && connection.canSubmit)
    val openCreate: () -> Unit = { if (canWrite) creationTask.open(state.accounts, localDateTimeForInput()) }
    val openImport: () -> Unit = { if (canWrite) onNavigate(AppPage.CASH_IMPORT) }
    val referencesError = state.referencesErrorCode?.let { ledgerErrorText(it) }
    val appendError = (pagedRows.loadState.append as? LoadState.Error)?.error?.let { ledgerErrorText(ledgerPagingErrorCode(it)) }
    val prependError = (pagedRows.loadState.prepend as? LoadState.Error)?.error?.let { ledgerErrorText(ledgerPagingErrorCode(it)) }
    val retryableReadFailure = state.listLoadErrorCode == "network_unavailable"
    val retainList = retryableReadFailure && state.page != null && pagedRows.itemCount > 0
    val refreshError = state.listLoadErrorCode?.let { ledgerErrorText(it) }
    val fullRefreshError = refreshError.takeUnless { retainList }
    val reviewError = state.actionReviewErrorCode?.let { ledgerErrorText(it) }
    val classifyFailure = state.classificationFailure
    val deleteFailure = state.deleteFailure
    val deleteProjectionError = deleteFailure?.let { ledgerErrorText(it.code) }
    val snackbar = remember(session.activeWorkspaceId) { SnackbarHostState() }
    var notice by remember(session.activeWorkspaceId) { mutableStateOf<String?>(null) }
    val listProgressLabel = localizedText("copy_fcabadb2a7")
    var batchCategoryDialogOpen by remember { mutableStateOf(false) }
    var batchCategoryDraft by remember(batchCategoryDialogOpen) { mutableStateOf(state.selectedCategory) }
    val deleteDialog = state.deleteProjectionImpact != null
    val shortFailure = when {
        !deleteDialog && deleteFailure?.short == true -> deleteFailure
        !batchCategoryDialogOpen && classifyFailure?.short == true -> classifyFailure
        else -> null
    }
    val shortError = when {
        shortFailure == null -> null
        shortFailure === deleteFailure -> localizedText("ledger_action_failed", localizedText("ledger_delete_error_title"), ledgerErrorText(shortFailure.code))
        shortFailure === classifyFailure -> localizedText("ledger_action_failed", localizedText("ledger_category_error_title"), ledgerErrorText(shortFailure.code))
        else -> ledgerErrorText(shortFailure.code)
    }
    LaunchedEffect(shortFailure, shortError) {
        if (shortFailure != null && !shortError.isNullOrBlank()) {
            notice = shortError
            viewModel.consumeActionNotice(shortFailure)
        }
    }
    val pageNoticeVisible = !batchCategoryDialogOpen && !deleteDialog && !showCurrentDetail && !creationState.visible
    LaunchedEffect(notice, pageNoticeVisible) {
        val message = notice?.takeIf { pageNoticeVisible } ?: return@LaunchedEffect
        try {
            snackbar.showSnackbar(message)
        } finally {
            if (notice == message) notice = null
        }
    }
    val selectionMode = !state.displayingPreviousRows && state.selectedIds.isNotEmpty()
    val listReady = state.page != null && fullRefreshError == null
    val fullRefreshPending = !listReady && fullRefreshError == null
    val pageLoadError = (refreshError.takeIf { retainList } ?: prependError).takeIf { listReady }
    val isPullRefreshing = state.refreshingFacts || (state.displayingPreviousRows &&
        (refreshError == null || pagedRows.loadState.refresh is LoadState.Loading))
    val pullRefreshThresholdPx = with(LocalDensity.current) { 80.dp.toPx() }
    val requestListRefresh = {
        if (listReady && !selectionMode && !state.refreshingFacts) {
            viewModel.refresh()
        }
    }
    val canPullRefresh by rememberUpdatedState(listReady && !selectionMode && !state.refreshingFacts)
    val currentListRefresh by rememberUpdatedState(requestListRefresh)
    val compact = sizeClass == WindowSizeClass.COMPACT
    val selectionTitle: (@Composable () -> Unit)? = if (!selectionMode) null else {
        {
            Text(
                localizedText("ledger_selection_count", state.selectedIds.size.toString()),
                modifier = Modifier.testTag(SemanticIds.ledgerSelectedCount),
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
    scaffold(selectionTitle, {
        if (selectionMode) {
            CashSelectionActions(
                showActions = canWrite && !state.needsActionReview,
                canSubmit = connection.canSubmit && !state.refreshingFacts && !state.loadingDeleteImpact &&
                    !state.classifyBusy && !state.deleteProjectionBusy,
                onSetCategory = { batchCategoryDialogOpen = true },
                onDelete = { viewModel.requestDeleteSelection(canWrite && connection.canSubmit) },
                onCancel = viewModel::clearSelection,
            )
        } else {
            CashLedgerActions(compact, canWrite, canPullRefresh, requestListRefresh, openImport, openCreate)
        }
    }) {
        Box(Modifier.fillMaxSize()) {
            val shortWindow = LocalWindowInfo.current.containerDpSize.height < 440.dp
            val gutter = when {
                shortWindow -> Space.Token1
                compact -> Space.Token2
                else -> Space.Token3
            }
            Column(
                modifier = Modifier.fillMaxSize().padding(top = if (compact) 0.dp else gutter)
                    .padding(horizontal = if (compact || shortWindow) gutter else Space.Token4)
                    .testTag(SemanticIds.ledgerScreen),
                verticalArrangement = Arrangement.spacedBy(gutter),
            ) {
                if (!batchCategoryDialogOpen && !deleteDialog && (state.classifyBusy || state.deleteProjectionBusy)) TaskProgressIndicator()
                if (!batchCategoryDialogOpen && !state.refreshingFacts && classifyFailure != null && !classifyFailure.short) {
                    ActionFailureStatus(classifyFailure, localizedText("ledger_action_failed", localizedText("ledger_category_error_title"), ledgerErrorText(classifyFailure.code)),
                        canRefresh = connection.canSubmit && !state.refreshingFacts, onRefresh = viewModel::reviewActionResult, refreshError = reviewError)
                }
                if (!deleteDialog && !state.refreshingFacts && deleteFailure != null && !deleteFailure.short) {
                    ActionFailureStatus(deleteFailure, localizedText("ledger_action_failed", localizedText("ledger_delete_error_title"), ledgerErrorText(deleteFailure.code)),
                        canRefresh = connection.canSubmit && !state.refreshingFacts, onRefresh = viewModel::reviewActionResult, refreshError = reviewError)
                }
                if (referencesError != null) StateMessage(referencesError, isError = true) {
                    TextButton(onClick = viewModel::loadReferences) { Text(localizedText("copy_e2d53a6d3a")) }
                }
                val filterModifier = if (filterScroll == null) Modifier else {
                    val focusManager = LocalFocusManager.current
                    var filtersFocused by remember { mutableStateOf(false) }
                    if (filtersFocused && filterScroll.state.heightOffset < 0f) {
                        LaunchedEffect(filterScroll) {
                            if (filtersFocused && filterScroll.state.heightOffset < 0f) focusManager.clearFocus()
                        }
                    }
                    Modifier.onFocusChanged {
                        filtersFocused = it.hasFocus
                        if (it.hasFocus) filterScroll.state.heightOffset = 0f
                    }.focusGroup().clipToBounds().layout { measurable, constraints ->
                        val panel = measurable.measure(constraints)
                        val bar = filterScroll.state
                        bar.heightOffsetLimit = -panel.height.toFloat()
                        val offset = bar.heightOffset.roundToInt().coerceIn(-panel.height, 0)
                        layout(panel.width, panel.height + offset) {
                            panel.placeRelative(0, offset)
                        }
                    }.padding(top = gutter)
                }
                Surface(
                    modifier = filterModifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(
                        horizontal = when {
                            shortWindow -> Space.Token1
                            sizeClass == WindowSizeClass.WIDE -> Space.Token4
                            else -> Space.Token2
                        },
                        vertical = if (shortWindow) Space.Token1 else Space.Token2,
                    )) {
                        CashFilterPanel(
                            shortWindow = shortWindow,
                            value = state.filters,
                            pendingItemCount = state.page?.pendingItemCount ?: 0L,
                            sizeClass = sizeClass,
                            onChange = viewModel::updateFilters,
                            accounts = state.accounts,
                            categories = state.categories,
                            currencies = state.filterOptions.currencies,
                            typeOptions = state.filterOptions.economicTypes,
                            onInvalidAmount = viewModel::reportInvalidAmountFilter,
                        )
                    }
                }
                val summariesByMonth = if (listReady) state.page?.monthlySummaries.orEmpty().associateBy(CashMonthlySummary::month) else emptyMap()
                val monthPositions = if (listReady) state.page?.monthPositions.orEmpty() else emptyList()
                val totalCount = if (listReady) state.page?.totalCount ?: pagedRows.itemCount else 0
                val appendReachedEnd = listReady && (pagedRows.loadState.append as? LoadState.NotLoading)?.endOfPaginationReached == true
                Column(Modifier.fillMaxWidth().weight(1f)) {
                    if (pageLoadError != null && pagedRows.itemCount > 0) {
                        StateMessage(pageLoadError, isError = true) {
                            TextButton(onClick = { pagedRows.retry() }, modifier = Modifier.testTag(SemanticIds.ledgerRetry)) {
                                Text(localizedText("copy_e2d53a6d3a"))
                            }
                        }
                    }
                    PullToRefreshBox(
                        isRefreshing = isPullRefreshing,
                        onRefresh = requestListRefresh,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        enabled = listReady && !selectionMode,
                    ) {
                        CashWaterfallViewport(
                            listState = listState,
                            totalCount = if (listReady) totalCount else 0,
                            monthAt = { ordinal -> if (ordinal in 0 until pagedRows.itemCount) pagedRows.peek(ordinal)?.let { localMonthKey(it.occurredAt) } else null },
                            monthPositions = monthPositions,
                            isOrdinalLoaded = { ordinal -> ordinal in 0 until pagedRows.itemCount && pagedRows.peek(ordinal) != null },
                            summaryForMonth = { summariesByMonth[it] },
                            showTotals = true,
                            sizeClass = sizeClass,
                            showSelection = true,
                            auxiliaryColumn = CashLedgerAuxiliaryColumn.TYPE,
                            modifier = Modifier.fillMaxSize()
                                .then(if (filterScroll == null) Modifier else Modifier.nestedScroll(filterScroll.nestedScrollConnection))
                                .pointerInput(listState, filterScroll) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(
                                            requireUnconsumed = false,
                                            pass = PointerEventPass.Initial,
                                        )
                                        val startedAtTop = canPullRefresh && !listState.canScrollBackward
                                        // 先扣除展开筛选区的距离，再判断是否达到刷新阈值。
                                        var dragDistance = filterScroll?.state?.heightOffset ?: 0f
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            dragDistance += change.positionChangeIgnoreConsumed().y
                                        }
                                        if (startedAtTop && canPullRefresh && !listState.canScrollBackward &&
                                            (filterScroll?.state?.heightOffset ?: 0f) == 0f && dragDistance >= pullRefreshThresholdPx
                                        ) {
                                            currentListRefresh()
                                        }
                                    }
                                },
                        ) { headerLayout ->
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize()
                                    .testTag(SemanticIds.ledgerList),
                                verticalArrangement = Arrangement.spacedBy(0.dp),
                            ) {
                                when {
                                    fullRefreshError != null ->
                                        item(key = "cash-ledger-refresh-error") {
                                            StateMessage(fullRefreshError, isError = true) {
                                                TextButton(
                                                    onClick = {
                                                        if (retryableReadFailure) pagedRows.retry() else viewModel.refresh()
                                                    },
                                                    modifier = Modifier.testTag(SemanticIds.ledgerRetry),
                                                ) {
                                                    Text(localizedText("copy_e2d53a6d3a"))
                                                }
                                            }
                                        }
                                    !listReady ->
                                        items(count = 5, key = { index -> "cash-ledger-loading-$index" }) {
                                            CashProjectionPlaceholderRow(sizeClass)
                                        }
                                    pagedRows.itemCount == 0 && pagedRows.loadState.refresh is LoadState.Loading ->
                                        items(count = 5, key = { index -> "cash-ledger-filtering-$index" }) {
                                            CashProjectionPlaceholderRow(sizeClass)
                                        }
                                    pagedRows.itemCount == 0 ->
                                        item(key = "cash-ledger-empty") {
                                            val filtersActive = state.filters.hasActiveFilters
                                            StateMessage(
                                                localizedText(when {
                                                    state.filters.hasImportScope -> "ledger_import_pending_empty"
                                                    filtersActive -> "copy_8eb3d2788b"
                                                    else -> "ledger_empty_no_records"
                                                }),
                                                modifier = Modifier.testTag(SemanticIds.ledgerEmpty),
                                            ) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    if (filtersActive) {
                                                        FilledTonalButton(onClick = viewModel::clearFilters,
                                                            modifier = Modifier.testTag(SemanticIds.ledgerEmptyClear)) {
                                                            Text(localizedText("ledger_clear_filters"))
                                                        }
                                                    } else if (canWrite) {
                                                        Button(onClick = openCreate,
                                                            modifier = Modifier.testTag(SemanticIds.ledgerEmptyCreate)) {
                                                            Text(localizedText("copy_1f62e3f53f"))
                                                        }
                                                        OutlinedButton(onClick = openImport,
                                                            modifier = Modifier.testTag(SemanticIds.ledgerEmptyImport)) {
                                                            Text(localizedText("copy_aee4e0d769"))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                }
                                if (listReady) {
                                    items(
                                        count = pagedRows.itemCount,
                                        key = pagedRows.itemKey { it.projectionId },
                                    ) { index ->
                                        val row = pagedRows[index]
                                        if (row != null) {
                                            val month = localMonthKey(row.occurredAt)
                                            val previousMonth = if (index == 0) null else pagedRows.peek(index - 1)?.let { localMonthKey(it.occurredAt) }
                                            val nextMonth = if (index == pagedRows.itemCount - 1) null else pagedRows.peek(index + 1)?.let { localMonthKey(it.occurredAt) }
                                            val monthStart = month != previousMonth
                                            val monthEnd = if (nextMonth != null) {
                                                month != nextMonth
                                            } else {
                                                index == pagedRows.itemCount - 1 && (appendReachedEnd || pagedRows.loadState.append is LoadState.Loading || appendError != null)
                                            }
                                            CashWaterfallItem(
                                                month = month,
                                                first = monthStart,
                                                last = monthEnd,
                                                gapBefore = monthStart && index > 0,
                                                summary = summariesByMonth[month],
                                                showTotals = true,
                                                sizeClass = sizeClass,
                                                showSelection = true,
                                                auxiliaryColumn = CashLedgerAuxiliaryColumn.TYPE,
                                                headerLayout = headerLayout,
                                            ) {
                                                Column(Modifier.fillMaxWidth().testTag("${SemanticIds.ledgerTable}-$month")) {
                                                    CashProjectionRow(
                                                        item = row,
                                                        options = state.options,
                                                        checked = selectionMode && row.projectionId in state.selectedIds,
                                                        canWrite = canWrite && !state.displayingPreviousRows,
                                                        sizeClass = sizeClass,
                                                        selectionMode = selectionMode,
                                                        lastInMonth = monthEnd,
                                                        onChecked = { viewModel.toggleSelection(row.projectionId, it) },
                                                        onOpen = {
                                                            if (!currentState.unresolved) {
                                                                openedProjection = row
                                                                currentTask.open(row.transactionId)
                                                            }
                                                            showCurrentDetail = true
                                                        },
                                                    )
                                                }
                                            }
                                        } else {
                                            CashProjectionPlaceholderRow(sizeClass)
                                        }
                                    }
                                    if (pagedRows.loadState.append is LoadState.Loading) {
                                        item(key = "cash-ledger-append-loading") {
                                            Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                                CircularProgressIndicator(Modifier.semantics { contentDescription = listProgressLabel })
                                            }
                                        }
                                    }
                                    if (appendError != null) {
                                        item(key = "cash-ledger-append-error") {
                                            StateMessage(
                                                appendError,
                                                isError = true,
                                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                                            ) {
                                                TextButton(onClick = { pagedRows.retry() }, modifier = Modifier.testTag("${SemanticIds.ledgerRetry}-append")) {
                                                    Text(localizedText("copy_e2d53a6d3a"))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            SnackbarHost(
                snackbar, Modifier.align(Alignment.BottomCenter).testTag("cash-ledger.snackbar"),
            )
        }
    }

    if (showCurrentDetail) CashLedgerTaskOverlay(modal = true) {
        val ref = currentState.record?.projectionRef
        var currentEvidence by remember(currentTask, ref, currentState.savedRevision, currentState.readRevision) { mutableStateOf<CashSourceEvidence?>(null) }
        var sourceError by remember(currentTask, ref, currentState.savedRevision, currentState.readRevision) { mutableStateOf<String?>(null) }
        var sourceRetry by remember(currentTask) { mutableStateOf(0) }
        val currentProjection = currentEvidence?.projection ?: openedProjection?.takeIf {
            ref != null && it.projectionId == ref.projectionId && it.projectionVersion == ref.projectionVersion
        }
        LaunchedEffect(currentTask, ref, currentState.savedRevision, currentState.readRevision, sourceRetry) {
            if (ref == null) return@LaunchedEffect
            sourceError = null
            try {
                val evidence = maintenanceRepository.sources(ref.projectionId)
                if (evidence.projectionVersion != ref.projectionVersion || evidence.projection.projectionId != ref.projectionId ||
                    evidence.projection.memberCount > 1 && evidence.members.distinctBy { it.transactionId }.size != evidence.projection.memberCount) {
                    throw DomainFailure("record_changed", 409, FailureCategory.RECOVERABLE)
                }
                currentEvidence = evidence
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                sourceError = when (val code = (failure as? DomainFailure)?.code) {
                    "projection_not_found" -> "record_changed"
                    null -> "request_failed"
                    else -> code
                }
            }
        }
        CashCurrentRecordPanel(currentState, currentProjection, sizeClass, currentEvidence, sourceError,
            onLoadSources = {
                if (sourceError == "record_changed") {
                    currentState.transactionId?.let(currentTask::open)
                } else {
                    sourceRetry++
                }
            },
            onRetry = { currentState.transactionId?.let(currentTask::open) },
            onResolve = if (canWrite) ({ currentTask.continueSave { canContinueWrite } }) else null,
            onClose = { if (currentTask.close() || !canWrite && !currentTask.state.value.busy) showCurrentDetail = false },
            readTaskState = { currentTask.state.value },
            onResolveIssue = if (canWrite) currentTask::resolveIssue else null,
            onSaveDraft = if (canWrite) ({ patch, finalize ->
                if (finalize) currentState.record?.let { currentTask.prepare(CashMaintenanceRequest("finalize_draft", it.transactionId, it.rowRevision, patch)) }
                else currentTask.saveDraft(patch)
            }) else null,
            onSaveEntry = if (canWrite) ({ request -> currentTask.prepare(request) }) else null,
            onCancelEntry = currentTask::cancelEdit,
            onBeginRelations = if (canWrite) currentTask::beginRelations else null,
            onSearchAssociations = currentTask::associationTargets,
            onAddAssociation = currentTask::addRelation,
            onRelationCommonFields = currentTask::resolveRelationCommonFields,
            onSaveRelationChoices = currentTask::saveRelationChoices,
            onConfirmPlan = { if (connection.canSubmit) currentTask.confirmPlan() },
            onCancelPlan = currentTask::dismissPlan,
            onResolveMemberIssue = if (canWrite) currentTask::resolveMemberIssue else null,
            onOpenMember = currentTask::open,
            accounts = state.accounts,
            categories = state.categories,
            options = state.options,
        )
    }

    PlatformModalEscapeHandler(
        enabled = isWebPlatform && batchCategoryDialogOpen,
        onEscape = { batchCategoryDialogOpen = false },
    )
    if (batchCategoryDialogOpen) {
        FinanceAlertDialog(
            modifier = Modifier.testTag(SemanticIds.ledgerCategoryDialog),
            onDismissRequest = { batchCategoryDialogOpen = false },
            title = { Text(localizedText("ledger_category_dialog_title")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.Token3)) {
                    SessionConnectionNotice()
                    val selectedCount = state.selectedIds.size
                    when {
                        batchCategoryDraft == UNCATEGORIZED_SELECTION -> Text(
                            localizedText("ledger_category_dialog_summary_clear", selectedCount.toString()),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        batchCategoryDraft.isNotEmpty() -> {
                            val selectedCategory = state.categories.firstOrNull { it.id == batchCategoryDraft }
                            val target = if (selectedCategory != null) cashCategoryDisplayPath(selectedCategory) else batchCategoryDraft
                            Text(
                                localizedText("ledger_category_dialog_summary", selectedCount.toString(), target),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        else -> Text(
                            localizedText("ledger_category_dialog_summary_select", selectedCount.toString()),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    ChoicePicker(
                        label = localizedText("ledger_category_label"),
                        value = batchCategoryDraft,
                        options = listOf("" to localizedText("copy_3759bf861f"), UNCATEGORIZED_SELECTION to localizedText("copy_f11956caf6")) + state.categories.map { it.id to cashCategoryDisplayPath(it) },
                        onSelected = { batchCategoryDraft = it },
                        enabled = canWrite && selectionMode && !state.classifyBusy,
                        semanticId = SemanticIds.ledgerCategoryPicker,
                    )
                    Text(
                        localizedText("ledger_category_dialog_note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        batchCategoryDialogOpen = false
                        viewModel.setSelectedCategory(batchCategoryDraft)
                        viewModel.classifySelection(canWrite && connection.canSubmit)
                    },
                    enabled = canWrite && connection.canSubmit && selectionMode && !state.classifyBusy && batchCategoryDraft.isNotEmpty(),
                    modifier = Modifier.testTag(SemanticIds.ledgerCategoryApply),
                ) { Text(localizedText("ledger_category_apply")) }
            },
            dismissButton = {
                TextButton(
                    onClick = { batchCategoryDialogOpen = false },
                    modifier = Modifier.testTag(SemanticIds.ledgerCategoryCancel),
                ) { Text(localizedText("ledger_category_cancel")) }
            },
        )
    }

    if (creationState.visible && accountFormOpen) {
        val pending = accountState.pendingCreation
        val hasPending = accountState.pendingKeys.isNotEmpty()
        fun closeAccountForm() {
            accountFormOpen = false
            accountFormDirty = false
            discardAccountForm = false
            if (hasPending) {
                accountTask.resolvePending()
                viewModel.refresh()
            }
        }
        CashImportAccountForm(
            loading = !accountState.ready && accountState.errorCode == null && accountState.internalFailure == null,
            busy = accountState.busy, sizeClass = sizeClass, canWrite = canWrite,
            errorCode = accountState.errorCode, snackbar = snackbar, retrySave = hasPending,
            initialName = pending?.name.orEmpty(), initialType = pending?.type ?: "cash", initialCurrencies = pending?.currencies.orEmpty(),
            onDirty = { accountFormDirty = it },
            onClose = {
                if (!accountState.busy) {
                    if (!hasPending && accountFormDirty) discardAccountForm = true else closeAccountForm()
                }
            },
            onSave = { name, type, currencies ->
                if (canWrite && connection.canSubmit) accountTask.create(name, type, currencies)
            },
            readOriginalResult = if (hasPending && pending == null) accountTask::resolvePending else null,
        )
        if (discardAccountForm) ConfirmationDialog(
            title = localizedText("ledger_record_discard_title"),
            message = localizedText("cash_booking_discard_account_changes"),
            confirmLabel = localizedText("ledger_record_discard_confirm"),
            onConfirm = { closeAccountForm() },
            onDismiss = { discardAccountForm = false },
        )
    } else if (creationState.visible) CashLedgerTaskOverlay {
        CashCreationPanel(creationState, state.accounts, state.categories, state.options, sizeClass, canWrite,
            onChange = creationTask::update, onClose = { if (creationTask.close() && creationState.unknown) viewModel.reload() },
            onSave = { if (canWrite && connection.canSubmit) creationTask.save(state.accounts, getLocalTimeZoneId()) },
            onCreateAccount = if (accountState.pendingKeys.isNotEmpty() || state.accountsReady &&
                state.accounts.count { it.active } < (if (creationState.draft?.mode == CashCreationMode.TRANSFER) 2 else 1)) {
                { accountFormOpen = true }
            } else null)
    }

    state.deleteProjectionImpact?.let { impact ->
        ConfirmationDialog(
            title = localizedText("copy_77fe08d5f9"),
            message = localizedText("copy_599187ecd0", impact.projectionCount, impact.transactionCount, impact.relationGroupCount),
            confirmLabel = localizedText("copy_3755f56f2f"),
            onConfirm = { viewModel.confirmDeleteSelection(canWrite && connection.canSubmit) },
            onDismiss = viewModel::dismissDeleteSelection,
            error = deleteProjectionError.takeUnless { deleteFailure?.short == false },
            busy = state.deleteProjectionBusy || state.refreshingFacts,
            destructive = true,
            confirmEnabled = canWrite && connection.canSubmit && selectionMode && !state.needsActionReview && deleteFailure?.short != false,
            semanticId = "ledger.delete-projection",
            supportingContent = {
                SessionConnectionNotice()
                if (!state.refreshingFacts && deleteFailure?.short == false) {
                    ActionFailureStatus(deleteFailure, deleteProjectionError.orEmpty(),
                        canRefresh = connection.canSubmit && !state.refreshingFacts, onRefresh = viewModel::reviewActionResult, refreshError = reviewError)
                }
            },
        )
    }
}

private enum class CashLedgerColumn(val weight: Float) {
    SELECTION(0.05f), DATE(0.135f), ACCOUNT(0.14f), TRANSACTION(0.215f),
    CATEGORY(0.13f), TYPE(0.13f), AMOUNT(0.13f),
}

private fun cashLedgerCellPadding(sizeClass: WindowSizeClass) =
    if (sizeClass == WindowSizeClass.REGULAR) Space.Token1 else Space.Token2

@Composable
internal fun CashProjectionPlaceholderRow(sizeClass: WindowSizeClass, showSelection: Boolean = true) {
    val cellPadding = cashLedgerCellPadding(sizeClass)
    if (sizeClass == WindowSizeClass.COMPACT) {
        Surface(
            modifier = Modifier.fillMaxWidth()
                .padding(bottom = Space.Token2)
                .testTag(SemanticIds.ledgerLoadingSkeletonCard),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Token4, vertical = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CashLedgerSkeletonLines(Modifier.weight(1f), firstFraction = 0.74f, secondFraction = 0.34f, prominent = true)
                Spacer(Modifier.width(16.dp))
                Spacer(
                    Modifier.width(64.dp)
                        .height(18.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small),
                )
            }
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Space.Token4, vertical = Space.Token2)
                    .testTag(SemanticIds.ledgerLoadingSkeletonTableRow),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showSelection) Box(Modifier.weight(CashLedgerColumn.SELECTION.weight), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Spacer(Modifier.size(18.dp).background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small))
                    }
                }
                CashLedgerSkeletonLines(Modifier.weight(CashLedgerColumn.DATE.weight).padding(horizontal = cellPadding), 0.82f, 0.54f)
                CashLedgerSkeletonLines(Modifier.weight(CashLedgerColumn.ACCOUNT.weight).padding(horizontal = cellPadding), 0.76f, 0.48f)
                CashLedgerSkeletonLines(Modifier.weight(CashLedgerColumn.TRANSACTION.weight).padding(horizontal = cellPadding), 0.78f, 0.6f, prominent = true)
                CashLedgerSkeletonLines(Modifier.weight(CashLedgerColumn.CATEGORY.weight).padding(horizontal = cellPadding), 0.74f)
                CashLedgerSkeletonLines(Modifier.weight(CashLedgerColumn.TYPE.weight).padding(horizontal = cellPadding), 0.7f, 0.5f)
                Box(Modifier.weight(CashLedgerColumn.AMOUNT.weight).padding(horizontal = cellPadding), contentAlignment = Alignment.CenterEnd) {
                    Spacer(Modifier.fillMaxWidth(0.76f).height(18.dp).background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small))
                }
            }
            HorizontalDivider(Modifier.testTag("${SemanticIds.ledgerTableRowDivider}-skeleton"))
        }
    }
}

@Composable
private fun CashLedgerSkeletonLines(
    modifier: Modifier,
    firstFraction: Float,
    secondFraction: Float? = null,
    prominent: Boolean = false,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(
            Modifier.fillMaxWidth(firstFraction)
                .height(if (prominent) 16.dp else 13.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small),
        )
        if (secondFraction != null) {
            Spacer(
                Modifier.fillMaxWidth(secondFraction)
                    .height(11.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small),
            )
        }
    }
}

@Composable
internal fun CashLedgerGroupSurface(first: Boolean, last: Boolean, gapBefore: Boolean = false, content: @Composable () -> Unit) {
    val baseShape = MaterialTheme.shapes.medium
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = if (gapBefore) Space.Token3 else 0.dp),
        shape = RoundedCornerShape(
            topStart = if (first) baseShape.topStart else CornerSize(0.dp),
            topEnd = if (first) baseShape.topEnd else CornerSize(0.dp),
            bottomEnd = if (last) baseShape.bottomEnd else CornerSize(0.dp),
            bottomStart = if (last) baseShape.bottomStart else CornerSize(0.dp),
        ),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        content = content,
    )
}

internal enum class CashLedgerAuxiliaryColumn { TYPE, SOURCE }

@Composable
internal fun CashLedgerTableHeader(
    modifier: Modifier, showSelection: Boolean, auxiliaryColumn: CashLedgerAuxiliaryColumn,
    sizeClass: WindowSizeClass, short: Boolean,
) {
    val verticalPadding = if (short) Space.Token1 else 10.dp
    val cellPadding = cashLedgerCellPadding(sizeClass)
    Row(
        modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.045f))
            .then(modifier).testTag(SemanticIds.ledgerTableHeader),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showSelection) Spacer(Modifier.weight(CashLedgerColumn.SELECTION.weight))
        @Composable
        fun heading(key: String, column: CashLedgerColumn, tag: String) {
            FinanceTableCell(
                localizedText(key),
                weight = column.weight,
                header = true,
                modifier = Modifier.testTag(tag),
                textAlign = if (column == CashLedgerColumn.AMOUNT) TextAlign.End else TextAlign.Start,
                horizontalPadding = cellPadding,
                verticalPadding = verticalPadding,
            )
        }
        heading("ledger_column_occurred_at", CashLedgerColumn.DATE, SemanticIds.ledgerColumnDate)
        heading("copy_c3d92b20c8", CashLedgerColumn.ACCOUNT, SemanticIds.ledgerColumnAccount)
        heading("ledger_column_transaction_info", CashLedgerColumn.TRANSACTION, SemanticIds.ledgerColumnTransactionInfo)
        heading("copy_435c5259e4", CashLedgerColumn.CATEGORY, SemanticIds.ledgerColumnCategory)
        val type = if (auxiliaryColumn == CashLedgerAuxiliaryColumn.SOURCE) "cash_detail_source" else if (sizeClass == WindowSizeClass.REGULAR) "ledger_column_type_short" else "copy_e81089915c"
        heading(type, CashLedgerColumn.TYPE, SemanticIds.ledgerColumnEconomicType)
        heading("copy_34943c40c9", CashLedgerColumn.AMOUNT, SemanticIds.ledgerColumnAmount)
    }
    HorizontalDivider()
}

@Composable
internal fun CashProjectionMonthHeader(group: CashProjectionMonthGroup, compact: Boolean, modifier: Modifier = Modifier) {
    val summaries = group.summary?.currencies.orEmpty()
    BoxWithConstraints(modifier.fillMaxWidth().testTag(SemanticIds.ledgerSummary)) {
        val short = maxHeight / LocalDensity.current.fontScale < if (compact) 110.dp else 82.dp
        val title: @Composable () -> Unit = {
            Text(localMonthLabel(group.month), fontWeight = FontWeight.SemiBold,
                style = if (short) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
        }
        val totals: @Composable (Modifier) -> Unit = { tableModifier ->
            val single = summaries.singleOrNull()
            if (single != null) {
                SingleCurrencySummary(single, short, tableModifier)
            } else {
                val spacing = if (short) 0.dp else 2.dp
                Column(tableModifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
                    CashSummaryLine(localizedText("copy_a81ab5e100"), localizedText("ledger_quick_income"),
                        localizedText("ledger_quick_expense"), short, header = true)
                    BoxWithConstraints {
                        val rowHeight = with(LocalDensity.current) { MaterialTheme.typography.bodySmall.lineHeight.toDp() }
                        val limit = if (short) rowHeight * (maxHeight / rowHeight).toInt().coerceAtLeast(1) else maxHeight
                        Column(Modifier.heightIn(max = limit).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(spacing)) {
                            summaries.forEach { summary ->
                                CashSummaryLine(summary.currency, displaySignedSummaryAmount("income", summary.income),
                                    displaySignedSummaryAmount("expense", summary.expense), short)
                            }
                        }
                    }
                }
            }
        }
        if (summaries.isEmpty()) {
            title()
        } else if (compact) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (short) 0.dp else Space.Token1)) {
                title()
                totals(Modifier.align(Alignment.End).widthIn(max = 360.dp).fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.Token3), verticalAlignment = Alignment.CenterVertically) {
                title()
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    totals(Modifier.widthIn(max = 336.dp).fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun SingleCurrencySummary(summary: CashMonthlyCurrencySummary, short: Boolean, modifier: Modifier) {
    val label = MaterialTheme.typography.labelMedium
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val amount = if (short) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    FlowRow(
        modifier.verticalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Space.Token3, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(summary.currency, style = label, color = muted)
        ProvideTextStyle(amount.copy(fontWeight = FontWeight.Medium)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.Token1), verticalAlignment = Alignment.CenterVertically) {
                Text(localizedText("ledger_quick_income"), style = label, color = muted)
                FinanceAmount(displaySignedSummaryAmount("income", summary.income), negative = false)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.Token1), verticalAlignment = Alignment.CenterVertically) {
                Text(localizedText("ledger_quick_expense"), style = label, color = muted)
                FinanceAmount(displaySignedSummaryAmount("expense", summary.expense), negative = true)
            }
        }
    }
}

@Composable
private fun CashSummaryLine(currency: String, income: String, expense: String, short: Boolean, header: Boolean = false) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val label = MaterialTheme.typography.labelMedium
    val amountStyle = if (short) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.Token2), verticalAlignment = Alignment.CenterVertically) {
        Text(currency, Modifier.weight(0.72f), textAlign = TextAlign.End, style = label, color = muted)
        val amountColumn = Modifier.weight(1f)
        if (header) {
            Text(income, amountColumn, textAlign = TextAlign.End, style = label, color = muted)
            Text(expense, amountColumn, textAlign = TextAlign.End, style = label, color = muted)
        } else {
            ProvideTextStyle(amountStyle.copy(fontWeight = FontWeight.Medium)) {
                FinanceAmount(income, amountColumn, negative = false, textAlign = TextAlign.End)
                FinanceAmount(expense, amountColumn, negative = true, textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
internal fun ledgerErrorText(code: String): String = if (code == "action_facts_refreshed") localizedText(code) else userError(
    DomainFailure(
        code = code,
        status = 0,
        category = if (code == "unknown_error") FailureCategory.UNKNOWN else FailureCategory.RECOVERABLE,
    ),
)

private fun ledgerPagingErrorCode(cause: Throwable): String = when (cause) {
    is DomainFailure -> if (cause.category == FailureCategory.RECOVERABLE) cause.code else "unknown_error"
    else -> "unknown_error"
}

@Composable
internal fun CashQuickFilter(
    label: String,
    selected: Boolean,
    tag: String,
    compactLabel: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilterChip(
        enabled = enabled,
        selected = selected,
        onClick = onClick,
        modifier = modifier.testTag(tag),
        label = {
            Text(
                label,
                style = if (compactLabel) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
        },
        horizontalArrangement = Arrangement.Center,
        contentPadding = PaddingValues(horizontal = if (compactLabel) Space.Token1 else 6.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        border = null,
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CashFilterPanel(
    shortWindow: Boolean,
    value: CashFilters,
    pendingItemCount: Long,
    sizeClass: WindowSizeClass,
    onChange: (CashFilters) -> Unit,
    accounts: List<Account>,
    categories: List<CashCategory>,
    currencies: List<String>,
    typeOptions: List<CashEconomicTypeFilterOption>,
    onInvalidAmount: () -> Unit,
) {
    val compact = sizeClass == WindowSizeClass.COMPACT
    var detailedVisible by remember { mutableStateOf(false) }
    val detailedFiltersLabel = localizedText("copy_dcce9a144a")
    val triggerFocus = remember { FocusRequester() }
    val selectedType = value.quickType
    val orderedTypes = cashQuickEconomicTypes(typeOptions)
    var draft by remember { mutableStateOf(value) }
    var restoreTriggerFocus by remember { mutableStateOf(false) }
    LaunchedEffect(restoreTriggerFocus, detailedVisible) {
        if (restoreTriggerFocus && !detailedVisible) {
            androidx.compose.runtime.withFrameNanos { }
            triggerFocus.requestFocus()
            restoreTriggerFocus = false
        }
    }
    val closeDetailedFilters: () -> Unit = {
        detailedVisible = false
        restoreTriggerFocus = isWebPlatform
    }
    val openDetailedFilters: () -> Unit = { draft = value; detailedVisible = true }
    val applyDetailedFilters: (LedgerStatus) -> Unit = { onChange(draft.withLedgerStatus(it)); closeDetailedFilters() }

    val search: @Composable (Modifier, Dp) -> Unit = { modifier, availableWidth ->
        val label = localizedText("ledger_search_counterparty")
        val hint = if (availableWidth < 224.dp) localizedText("ledger_search_short") else label
        LedgerSearchField(value.counterparty.orEmpty(), { onChange(value.copy(counterparty = it.ifBlank { null })) },
            label, hint, modifier, availableWidth, SemanticIds.ledgerSearch)
    }
    val quickFilters: @Composable (Modifier, Boolean) -> Unit = { modifier, compactLabel ->
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(if (sizeClass == WindowSizeClass.WIDE) Space.Token1 else 0.dp),
            ) {
                Row(Modifier.width(IntrinsicSize.Max), verticalAlignment = Alignment.CenterVertically) {
                    if (pendingItemCount > 0 || value.confirmationStatus == "pending") {
                        CashQuickFilter(
                            label = when {
                                value.hasImportScope -> localizedText("ledger_import_pending")
                                pendingItemCount > 0 -> localizedText("cash_pending_count", pendingItemCount.toString())
                                else -> localizedText("cash_confirmation_pending")
                            },
                            selected = value.confirmationStatus == "pending",
                            tag = "ledger.filter.pending",
                            compactLabel = compactLabel,
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            onChange(value.withConfirmationStatus("pending".takeUnless { value.confirmationStatus == it }))
                        }
                        VerticalDivider(Modifier.padding(horizontal = Space.Token1).height(18.dp).testTag("ledger.filter.pending-divider"))
                    }
                    CashQuickFilter(localizedText("ledger_quick_all_types"), selectedType.isEmpty(), "${SemanticIds.ledgerQuickType}-all", compactLabel) {
                        onChange(value.withQuickType(""))
                    }
                }
                orderedTypes.forEach { economicType ->
                    CashQuickFilter(cashEconomicTypeQuickFilterLabel(economicType), selectedType == economicType,
                        "${SemanticIds.ledgerQuickType}-$economicType", compactLabel) {
                        onChange(value.withQuickType(economicType))
                    }
                }
            }
            TextButton(
                onClick = openDetailedFilters,
                modifier = Modifier.focusRequester(triggerFocus).testTag(SemanticIds.ledgerMoreFilters),
                contentPadding = PaddingValues(horizontal = Space.Token1),
            ) {
                Text(detailedFiltersLabel)
                Icon(painterResource(Res.drawable.ic_keyboard_arrow_down), null, Modifier.size(18.dp))
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().testTag(SemanticIds.ledgerFilters)) {
        val scale = LocalDensity.current.fontScale
        val scaledWidth = maxWidth / scale
        val tight = shortWindow && scaledWidth < 480.dp
        if (scaledWidth >= 480.dp || (shortWindow && scaledWidth >= 340.dp)) {
            val searchWidth = when {
                tight -> minOf(160.dp * scale, maxWidth - 248.dp * scale)
                scaledWidth < 600.dp -> minOf(160.dp * scale, maxWidth - 356.dp * scale)
                else -> minOf(384.dp, maxWidth * 0.36f)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (scaledWidth < 600.dp) Space.Token1 else Space.Token4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                search(Modifier.width(searchWidth), searchWidth / scale)
                quickFilters(Modifier.weight(1f), tight)
            }
        } else {
            Column {
                search(Modifier.fillMaxWidth(), scaledWidth)
                quickFilters(Modifier.fillMaxWidth(), tight)
            }
        }
    }

    if (detailedVisible) {
        AdaptiveTaskDialog(compact, detailedFiltersLabel, closeDetailedFilters) {
            CashDetailedFilters(
                value = draft,
                sizeClass = sizeClass,
                onChange = { draft = it },
                accounts = accounts,
                categories = categories,
                currencies = currencies,
                typeOptions = typeOptions,
                onReset = { draft = CashFilters() },
                onClose = closeDetailedFilters,
                onApply = applyDetailedFilters,
                onInvalidAmount = onInvalidAmount,
                modifier = if (compact) Modifier.heightIn(max = 700.dp) else Modifier,
            )
        }
    }
}

@Composable
private fun cashEconomicTypeQuickFilterLabel(value: String): String = when (value) {
    "expense" -> localizedText("ledger_quick_expense")
    "income" -> localizedText("ledger_quick_income")
    "internal_transfer" -> localizedText("ledger_quick_transfer")
    else -> economicTypeLabel(value)
}

@Composable
private fun CashFilterGroup(
    title: String,
    semanticId: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag(semanticId),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CashHideZeroAmountSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier,
) {
    ListItem(
        headlineContent = { Text(localizedText("ledger_hide_zero_amount")) },
        modifier = modifier
            .toggleable(
                value = checked,
                onValueChange = onCheckedChange,
                role = Role.Switch,
            )
            .padding(vertical = 8.dp)
            .testTag("ledger.filter.hide-zero-amount"),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = null,
            )
        },
    )
}

@Composable
private fun CashDetailedFilters(
    value: CashFilters,
    sizeClass: WindowSizeClass,
    onChange: (CashFilters) -> Unit,
    accounts: List<Account>,
    categories: List<CashCategory>,
    currencies: List<String>,
    typeOptions: List<CashEconomicTypeFilterOption>,
    onReset: () -> Unit,
    onClose: () -> Unit,
    onApply: (LedgerStatus) -> Unit,
    onInvalidAmount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val compact = sizeClass == WindowSizeClass.COMPACT
    var selectedStatus by remember { mutableStateOf(value.ledgerStatus) }
    var activeDatePicker by remember { mutableStateOf<String?>(null) }
    val accountFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        ChoicePicker(localizedText("copy_c3d92b20c8"), value.accountId.orEmpty(), listOf("" to localizedText("copy_c5e5d57837")) + accounts.map { it.id.toString() to it.name }, { onChange(value.copy(accountId = it.ifEmpty { null })) }, modifier = fieldModifier, semanticId = SemanticIds.ledgerFilterAccount)
    }
    val categoryFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        ChoicePicker(localizedText("copy_435c5259e4"), value.categoryId.orEmpty(), listOf("" to localizedText("copy_a8e369c4b6"), "__uncategorized__" to localizedText("copy_f11956caf6")) + categories.map { it.id to cashCategoryDisplayPath(it) }, {
            onChange(value.copy(categoryId = if (it.isEmpty() || it == "__uncategorized__") null else it, uncategorized = if (it == "__uncategorized__") "true" else null))
        }, modifier = fieldModifier, semanticId = SemanticIds.ledgerFilterCategory)
    }
    val currenciesWithCurrent = (listOfNotNull(value.currency) + currencies).distinct()
    val currencyFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        ChoicePicker(localizedText("copy_a81ab5e100"), value.currency.orEmpty(), listOf("" to localizedText("copy_7f566e2869")) + currenciesWithCurrent.map { it to it }, { onChange(value.copy(currency = it.ifEmpty { null })) }, modifier = fieldModifier, semanticId = SemanticIds.ledgerFilterCurrency)
    }
    val normalizedEconomicType = value.economicType
    val businessLabels = typeOptions.firstOrNull { it.economicType == normalizedEconomicType }?.businessLabels.orEmpty()
    val businessLabelFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        ChoicePicker(
            localizedText("copy_82fa0e654c"),
            value.businessLabel.orEmpty(),
            listOf("" to localizedText("copy_778fc8f994")) + businessLabels.map { it to cashBusinessLabel(it) },
            { onChange(value.copy(businessLabel = it.ifEmpty { null })) },
            modifier = fieldModifier,
            semanticId = SemanticIds.ledgerFilterBusinessLabel,
        )
    }
    val compositionFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        ChoicePicker(
            localizedText("copy_cc498b84ff"),
            value.composition.orEmpty(),
            listOf("" to localizedText("copy_778fc8f994"), "single" to localizedText("copy_4a70b7e986"), "payment_mirror" to localizedText("copy_2b6feb78fe"), "refund_offset" to localizedText("copy_b441aa2b9b"), "combined" to localizedText("copy_e5847fcd94")),
            { onChange(value.copy(composition = it.ifEmpty { null })) },
            modifier = fieldModifier,
            semanticId = SemanticIds.ledgerFilterComposition,
        )
    }
    val minFocus = remember { FocusRequester() }
    val maxFocus = remember { FocusRequester() }
    val minView = remember { BringIntoViewRequester() }
    val maxView = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val invalidMin = value.amountMin != null && !isFilterAmount(value.amountMin)
    val invalidMax = value.amountMax != null && !isFilterAmount(value.amountMax)
    val amountMinFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        val invalid = invalidMin
        OutlinedTextField(
            value = value.amountMin.orEmpty(),
            onValueChange = { onChange(value.copy(amountMin = it.ifBlank { null })) },
            modifier = fieldModifier.bringIntoViewRequester(minView).focusRequester(minFocus)
                .onFocusLost(onFocusLost = { if (invalid) onInvalidAmount() })
                .testTag(SemanticIds.ledgerFilterAmountMinimum)
                .accessibleTextFieldLabel(localizedText("copy_d1e673ac4e")),
            label = { Text(localizedText("copy_d1e673ac4e")) },
            isError = invalid,
            supportingText = invalidAmountSupportingText(invalid),
            singleLine = true,
        )
    }
    val amountMaxFilter: @Composable (Modifier) -> Unit = { fieldModifier ->
        val invalid = invalidMax
        OutlinedTextField(
            value = value.amountMax.orEmpty(),
            onValueChange = { onChange(value.copy(amountMax = it.ifBlank { null })) },
            modifier = fieldModifier.bringIntoViewRequester(maxView).focusRequester(maxFocus)
                .onFocusLost(onFocusLost = { if (invalid) onInvalidAmount() })
                .testTag(SemanticIds.ledgerFilterAmountMaximum)
                .accessibleTextFieldLabel(localizedText("copy_e84edb075b")),
            label = { Text(localizedText("copy_e84edb075b")) },
            isError = invalid,
            supportingText = invalidAmountSupportingText(invalid),
            singleLine = true,
        )
    }
    ModalScaffold(
        modifier = modifier.fillMaxWidth()
            .then(if (compact) Modifier.fillMaxHeight() else Modifier.wrapContentHeight())
            .testTag(SemanticIds.ledgerFilterDetails),
        contentFill = false,
        header = {
            if (compact) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)
                        .testTag("ledger.filter.header"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        localizedText("copy_dcce9a144a"),
                        modifier = Modifier.testTag("ledger.filter.title"),
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            } else {
                ModalHeader(
                    variant = ModalHeaderVariant.BasicDialog,
                    onClose = onClose,
                    headerTestTag = "ledger.filter.header",
                    closeTestTag = "ledger.filter.close",
                ) {
                    Text(
                        localizedText("copy_dcce9a144a"),
                        modifier = Modifier.testTag("ledger.filter.title"),
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            }
        },
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth().padding(
                    start = if (compact) 20.dp else 24.dp,
                    top = if (compact) 8.dp else 0.dp,
                    end = if (compact) 20.dp else 24.dp,
                    bottom = if (compact) 8.dp else 24.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!compact) Spacer(Modifier.weight(1f))
                TextButton(onClick = { selectedStatus = LedgerStatus.All; onReset() }, modifier = Modifier.testTag("ledger.filter.reset")) {
                    Text(localizedText("copy_7b15e5e8e7"))
                }
                Spacer(if (compact) Modifier.weight(1f) else Modifier.width(Space.Token2))
                Button(onClick = {
                    if (invalidMin || invalidMax) {
                        (if (invalidMin) minFocus else maxFocus).requestFocus()
                        scope.launch { (if (invalidMin) minView else maxView).bringIntoView() }
                    } else onApply(selectedStatus)
                },
                    colors = if (invalidMin || invalidMax) ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) else ButtonDefaults.buttonColors(),
                    modifier = Modifier.testTag("ledger.filter.apply")) { Text(localizedText("ledger_category_apply")) }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = if (compact) 20.dp else 24.dp,
                    top = 16.dp,
                    end = if (compact) 20.dp else 24.dp,
                    bottom = if (compact) 16.dp else 24.dp,
                ).testTag("ledger.filter.content"),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            CashFilterGroup(localizedText("ledger_column_type_short"), "ledger.filter.type") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.Token1)) {
                    for (type in listOf("") + cashQuickEconomicTypes(typeOptions)) {
                        val label = if (type.isEmpty()) localizedText("ledger_quick_all") else cashEconomicTypeQuickFilterLabel(type)
                        CashQuickFilter(label, value.quickType == type, "ledger.filter.type-${type.ifEmpty { "all" }}", false) {
                            onChange(value.withQuickType(type))
                        }
                    }
                }
            }
            CashFilterGroup(localizedText("ledger_status"), "ledger.filter.state") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.Token1)) {
                    for (status in LedgerStatus.entries) {
                        CashQuickFilter(localizedText(status.label), selectedStatus == status, "ledger.filter.state-$status", false) {
                            selectedStatus = status
                        }
                    }
                }
            }
            CashFilterGroup(
                title = localizedText("ledger_filter_group_time"),
                semanticId = SemanticIds.ledgerFilterGroupTime,
            ) {
                if (compact || activeDatePicker != null) {
                    DatePickerInput(value.dateFrom.orEmpty(), { onChange(value.copy(dateFrom = it.ifBlank { null })) }, localizedText("copy_1f29196891"), semanticId = SemanticIds.ledgerFilterDateFrom, inlinePicker = true, inlinePickerActive = activeDatePicker == "from", onInlinePickerActiveChange = { activeDatePicker = if (it) "from" else null })
                    DatePickerInput(value.dateTo.orEmpty(), { onChange(value.copy(dateTo = it.ifBlank { null })) }, localizedText("copy_f4b9b2b5de"), semanticId = SemanticIds.ledgerFilterDateTo, inlinePicker = true, inlinePickerActive = activeDatePicker == "to", onInlinePickerActiveChange = { activeDatePicker = if (it) "to" else null })
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        DatePickerInput(value.dateFrom.orEmpty(), { onChange(value.copy(dateFrom = it.ifBlank { null })) }, localizedText("copy_1f29196891"), modifier = Modifier.weight(1f), semanticId = SemanticIds.ledgerFilterDateFrom, inlinePicker = true, inlinePickerActive = activeDatePicker == "from", onInlinePickerActiveChange = { activeDatePicker = if (it) "from" else null })
                        DatePickerInput(value.dateTo.orEmpty(), { onChange(value.copy(dateTo = it.ifBlank { null })) }, localizedText("copy_f4b9b2b5de"), modifier = Modifier.weight(1f), semanticId = SemanticIds.ledgerFilterDateTo, inlinePicker = true, inlinePickerActive = activeDatePicker == "to", onInlinePickerActiveChange = { activeDatePicker = if (it) "to" else null })
                    }
                }
            }
            CashFilterGroup(
                title = localizedText("ledger_filter_group_amount"),
                semanticId = SemanticIds.ledgerFilterGroupAmount,
            ) {
                if (compact) {
                    currencyFilter(Modifier.fillMaxWidth())
                    amountMinFilter(Modifier.fillMaxWidth())
                    amountMaxFilter(Modifier.fillMaxWidth())
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        currencyFilter(Modifier.weight(1f))
                        amountMinFilter(Modifier.weight(1f))
                        amountMaxFilter(Modifier.weight(1f))
                    }
                }
                val onHideZeroAmountChange: (Boolean) -> Unit = {
                    onChange(value.copy(hideZeroAmount = it))
                }
                CashHideZeroAmountSwitch(
                    checked = value.hideZeroAmount,
                    onCheckedChange = onHideZeroAmountChange,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            CashFilterGroup(
                title = localizedText("ledger_filter_group_category"),
                semanticId = SemanticIds.ledgerFilterGroupCategory,
            ) {
                categoryFilter(Modifier.fillMaxWidth())
            }
            CashFilterGroup(
                title = localizedText("ledger_filter_group_account"),
                semanticId = SemanticIds.ledgerFilterGroupAccount,
            ) {
                accountFilter(Modifier.fillMaxWidth())
            }
            CashFilterGroup(
                title = localizedText("ledger_filter_group_other"),
                semanticId = SemanticIds.ledgerFilterGroupOther,
            ) {
                if (!compact && businessLabels.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        businessLabelFilter(Modifier.weight(1f))
                        compositionFilter(Modifier.weight(1f))
                    }
                } else {
                    if (businessLabels.isNotEmpty()) businessLabelFilter(Modifier.fillMaxWidth())
                    compositionFilter(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
internal fun CashProjectionRow(
    item: CashProjection, options: LedgerOptions, checked: Boolean, canWrite: Boolean, sizeClass: WindowSizeClass,
    selectionMode: Boolean, lastInMonth: Boolean, onChecked: (Boolean) -> Unit, onOpen: () -> Unit, showOpenAction: Boolean = true,
    statusTags: List<CashLedgerRowStatusTag> = cashAttentionTags(item.state, item.confirmationStatus, item.attentionCodes),
) {
    val typeLabel = cashRecordTypeAndSubtypeLabel(item.recordType, item.recordSubtype, options)
        ?: cashProjectionEconomicTypeLabel(item)
    val businessLabel = item.businessLabel?.let { cashBusinessLabel(it) }
        ?.takeUnless { it in typeLabel.split("－") }
    val source = if (item.confirmationStatus == "pending") {
        (listOfNotNull(item.sourceType) + item.sourceTypes).filter(String::isNotBlank)
            .distinct().map { cashEvidenceSourceTypeLabel(it) }.distinct().joinToString(" / ").ifBlank { null }
    } else null
    CashLedgerRow(CashLedgerRowContent(item.projectionId, item.occurredAt, item.counterparty, item.note,
        cashProjectionAccountLabel(item), cashCategoryDisplayPath(item.category), typeLabel,
        source, item.confirmationStatus, cashProjectionAmountLabel(item), item.amount?.startsWith("-") == true,
        statusTags = statusTags,
        showConfirmationStatus = false, businessLabel = businessLabel, amountUnknown = item.amount == null),
        checked, canWrite, sizeClass, selectionMode, lastInMonth, onChecked, onOpen, showOpenAction = showOpenAction)
}

internal data class CashLedgerRowContent(
    val id: String, val occurredAt: String?, val counterparty: String, val note: String,
    val accountLabel: String, val categoryLabel: String, val economicLabel: String?, val sourceLabel: String?,
    val confirmationStatus: String, val amountLabel: String, val negative: Boolean,
    val statusTags: List<CashLedgerRowStatusTag> = emptyList(), val showConfirmationStatus: Boolean = false,
    val attentionSummary: String? = null,
    val auxiliaryColumn: CashLedgerAuxiliaryColumn = CashLedgerAuxiliaryColumn.TYPE,
    val businessLabel: String? = null,
    val amountUnknown: Boolean = false,
    val relationLabels: List<String> = emptyList(),
)

internal enum class CashLedgerRowStatusTag(val testKey: String, val labelId: String) {
    DRAFT("draft", "cash_import_draft_tag"),
    DUPLICATE("duplicate", "import_group_duplicate"),
    SKIPPED("skip", "import_group_skip"),
    NEEDS_REVIEW("needs-review", "cash_information_needs_review"),
    RELATION_PENDING("relation-pending", "cash_pair_suggestion"),
    IMPORT_RELATION_PENDING("relation-pending", "cash_detail_suggestion"),
    SOURCE_UPDATE("source-update", "cash_source_update_needs_review"),
    SOURCE_IDENTITY("source-identity", "cash_source_identity_needs_review"),
}

internal fun cashAttentionTags(
    state: String, confirmationStatus: String, codes: List<String>, importPreview: Boolean = false,
): List<CashLedgerRowStatusTag> = buildList {
    if (state == "draft") add(CashLedgerRowStatusTag.DRAFT)
    if ("relation_pending" in codes) {
        add(if (importPreview) CashLedgerRowStatusTag.IMPORT_RELATION_PENDING else CashLedgerRowStatusTag.RELATION_PENDING)
    }
    if ("source_update_pending" in codes) add(CashLedgerRowStatusTag.SOURCE_UPDATE)
    if ("source_identity_ambiguous" in codes) add(CashLedgerRowStatusTag.SOURCE_IDENTITY)
    if (confirmationStatus == "pending" && isEmpty()) add(CashLedgerRowStatusTag.NEEDS_REVIEW)
}

internal val FinanceColorRoles.ledgerStatusText: Color
    get() = foreground.copy(alpha = 0.16f).compositeOver(warning)

private val CashLedgerRowContent.hasDraftReason: Boolean
    get() = attentionSummary != null && CashLedgerRowStatusTag.DRAFT in statusTags

@Composable
private fun CashRowNote(item: CashLedgerRowContent) {
    if (item.note.isNotBlank()) {
        Text(
            item.note, Modifier.testTag("ledger.note-${item.id}"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
    item.attentionSummary?.let { summary ->
        val modifier = Modifier.testTag("ledger.attention-${item.id}")
        if (item.hasDraftReason) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CashLedgerRowStatusTags(item, listOf(CashLedgerRowStatusTag.DRAFT))
                Text(summary, modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium,
                    color = LocalFinanceColorRoles.current.ledgerStatusText, fontWeight = FontWeight.Bold)
            }
        } else {
            Text(summary, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CashRowField(icon: DrawableResource, label: String) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(painterResource(icon), null, Modifier.size(14.dp), tint = color)
        Text(label, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CompactCashFields(item: CashLedgerRowContent, fieldLabels: Boolean) {
    val confirmation = if (item.showConfirmationStatus) localizedText(
        if (item.confirmationStatus == "pending") "cash_confirmation_pending" else "cash_confirmation_confirmed",
    ) else null
    val type = listOfNotNull(item.economicLabel, item.businessLabel, item.sourceLabel, confirmation).joinToString(" · ")
    val style = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    if (fieldLabels) {
        CashLedgerRowStatusTags(item)
        Text("${localizedText("ledger_column_occurred_at")}：${localDateTimeDisplayLabel(item.occurredAt)}", style = style, color = muted)
        Text("${localizedText("copy_c3d92b20c8")}：${item.accountLabel}", style = style)
        Text("${localizedText("copy_435c5259e4")}：${item.categoryLabel}", style = style)
        if (type.isNotBlank()) Text("${localizedText("copy_e81089915c")}：$type", style = style, color = muted)
        return
    }
    val date = localDateTimeDisplayParts(item.occurredAt)
    val time = if (date == null) localizedText("display_not_provided")
        else localizedText("display_month_day", date.date.month, date.date.day) + " " + date.time
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        FlowRow(
            Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            CashLedgerRowStatusTags(item)
            CashRowField(Res.drawable.ic_account_balance_wallet, item.accountLabel)
            CashRowField(Res.drawable.ic_label, item.categoryLabel)
            if (type.isNotBlank()) CashRowField(Res.drawable.ic_description, type)
        }
        Text(time, style = style.withTabularNumbers(), textAlign = TextAlign.End, color = muted)
    }
}

internal fun Modifier.ledgerSelectionMark(selected: Boolean, accent: Color): Modifier =
    if (selected) drawBehind {
        drawRect(accent, size = Size(Space.Token1.toPx(), size.height))
    } else this

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CashLedgerRow(
    item: CashLedgerRowContent, checked: Boolean, canWrite: Boolean, sizeClass: WindowSizeClass,
    selectionMode: Boolean, lastInMonth: Boolean, onChecked: (Boolean) -> Unit, onOpen: () -> Unit,
    showSelection: Boolean = true,
    singleSelection: Boolean = false,
    showOpenAction: Boolean = true,
    fieldLabels: Boolean = false,
) {
    val selectionLabel = listOfNotNull(
        localDateTimeDisplayLabel(item.occurredAt),
        item.counterparty.takeIf(String::isNotBlank) ?: item.note.takeIf(String::isNotBlank),
        item.amountLabel,
    ).joinToString(" ")
    val colors = LocalFinanceColorRoles.current
    val dark = colors.surface.luminance() < 0.5f
    val warning = item.statusTags.isNotEmpty()
    val recordBackground = when {
        warning -> colors.warningSurface
        checked && !dark -> MaterialTheme.colorScheme.primaryContainer
        else -> null
    }
    val amountColor = financeAmountColor(item.negative)
    val readableAmount = if (dark && warning) colors.foreground.copy(alpha = 0.22f).compositeOver(amountColor) else amountColor
    val recordModifier = Modifier.testTag("${SemanticIds.ledgerRecord}-${item.id}")
        .then(recordBackground?.let { Modifier.background(it) } ?: Modifier)
        .ledgerSelectionMark(checked, colors.accent)
    if (sizeClass == WindowSizeClass.COMPACT) {
        Column(
            modifier = recordModifier.fillMaxWidth().then(when {
                singleSelection && selectionMode -> Modifier.selectable(
                    selected = checked, enabled = canWrite, role = Role.RadioButton, onClick = { onChecked(true) },
                )
                !showOpenAction && !selectionMode -> Modifier
                else -> Modifier.combinedClickable(
                    enabled = (selectionMode && canWrite) || showOpenAction,
                    onClick = { if (selectionMode) onChecked(!checked) else onOpen() },
                    onLongClick = if (canWrite && !selectionMode) ({ onChecked(true) }) else null,
                )
            }),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = if (selectionMode && showSelection) 0.dp else 12.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selectionMode && showSelection) {
                    if (singleSelection && canWrite) RadioButton(
                        selected = checked,
                        onClick = { onChecked(true) },
                        enabled = canWrite,
                        modifier = Modifier.testTag("ledger.record-radio-${item.id}").semantics { contentDescription = selectionLabel },
                    ) else if (!singleSelection) Checkbox(
                        checked = checked,
                        onCheckedChange = onChecked,
                        enabled = canWrite,
                        modifier = Modifier.testTag("${SemanticIds.ledgerRecordCheckbox}-${item.id}")
                            .semantics { contentDescription = selectionLabel },
                    )
                }
                Column(
                    Modifier.weight(1f).padding(vertical = 10.dp).testTag(SemanticIds.ledgerOpenRecord),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        if (item.relationLabels.isNotEmpty()) RelationLabels(item.relationLabels, Modifier.widthIn(max = 104.dp))
                        Text(item.counterparty.ifBlank { "—" }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (item.amountUnknown) {
                            Text(item.amountLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            ProvideTextStyle(MaterialTheme.typography.titleMedium) {
                                FinanceAmount(item.amountLabel, Modifier.widthIn(max = 176.dp), color = readableAmount, textAlign = TextAlign.End)
                            }
                        }
                    }
                    CashRowNote(item)
                    CompactCashFields(item, fieldLabels)
                }
            }
            if (!lastInMonth) HorizontalDivider(Modifier.padding(start = Space.Token4))
        }
    } else {
        val cellPadding = cashLedgerCellPadding(sizeClass)
        Column(recordModifier.fillMaxWidth().clickable(
            enabled = showOpenAction,
            onClickLabel = localizedText("copy_faea8c1db9"),
            onClick = onOpen,
        )) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 52.dp)
                    .testTag("${SemanticIds.ledgerTableRowContent}-${item.id}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showSelection) Box(Modifier.weight(CashLedgerColumn.SELECTION.weight), contentAlignment = Alignment.Center) {
                    if (singleSelection && canWrite) RadioButton(
                        selected = checked,
                        onClick = { onChecked(true) },
                        enabled = canWrite,
                        modifier = Modifier.testTag("ledger.record-radio-${item.id}").semantics { contentDescription = selectionLabel },
                    ) else if (!singleSelection) Checkbox(
                        checked = checked,
                        onCheckedChange = onChecked,
                        enabled = canWrite,
                        modifier = Modifier.testTag("${SemanticIds.ledgerRecordCheckbox}-${item.id}")
                            .semantics { contentDescription = selectionLabel },
                    )
                }
                if (sizeClass == WindowSizeClass.REGULAR) {
                    val dateParts = localDateTimeDisplayParts(item.occurredAt)
                    Column(Modifier.weight(CashLedgerColumn.DATE.weight).padding(horizontal = cellPadding, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (dateParts == null) Text(localizedText("display_not_provided"), style = MaterialTheme.typography.bodySmall)
                        else {
                            Text(localizedText("display_month_day", dateParts.date.month, dateParts.date.day),
                                style = MaterialTheme.typography.bodySmall)
                            Text(dateParts.time, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else FinanceTableCell(localDateTimeDisplayLabel(item.occurredAt), weight = CashLedgerColumn.DATE.weight, horizontalPadding = cellPadding)
                FinanceTableCell(item.accountLabel, weight = CashLedgerColumn.ACCOUNT.weight, horizontalPadding = cellPadding)
                Column(
                    Modifier.weight(CashLedgerColumn.TRANSACTION.weight).padding(horizontal = cellPadding, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(item.counterparty.ifBlank { "—" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        if (item.attentionSummary == null) CashLedgerRowStatusTags(item)
                    }
                    CashRowNote(item)
                    if (item.attentionSummary != null) CashLedgerRowStatusTags(item)
                }
                FinanceTableCell(item.categoryLabel, weight = CashLedgerColumn.CATEGORY.weight, horizontalPadding = cellPadding)
                Column(
                    Modifier.weight(CashLedgerColumn.TYPE.weight).padding(horizontal = cellPadding, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    item.economicLabel?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    item.businessLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (item.showConfirmationStatus) Text(localizedText(
                        if (item.confirmationStatus == "pending") "cash_confirmation_pending" else "cash_confirmation_confirmed",
                    ), style = MaterialTheme.typography.labelSmall,
                        color = if (item.confirmationStatus == "pending") LocalFinanceColorRoles.current.warning else MaterialTheme.colorScheme.onSurfaceVariant)
                    item.sourceLabel?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (item.amountUnknown) Text(
                    item.amountLabel,
                    modifier = Modifier.weight(CashLedgerColumn.AMOUNT.weight).padding(horizontal = cellPadding),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End,
                )
                else ProvideTextStyle(if (sizeClass == WindowSizeClass.REGULAR) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge) {
                    FinanceAmount(
                        item.amountLabel,
                        modifier = Modifier.weight(CashLedgerColumn.AMOUNT.weight).padding(horizontal = cellPadding),
                        color = readableAmount,
                        textAlign = TextAlign.End,
                    )
                }
            }
            if (!lastInMonth) HorizontalDivider(Modifier.testTag("${SemanticIds.ledgerTableRowDivider}-${item.id}"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CashLedgerRowStatusTags(
    item: CashLedgerRowContent,
    tags: List<CashLedgerRowStatusTag> = if (item.hasDraftReason) item.statusTags - CashLedgerRowStatusTag.DRAFT else item.statusTags,
) {
    if (tags.isEmpty()) return
    val colorRoles = LocalFinanceColorRoles.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.Token1), verticalArrangement = Arrangement.spacedBy(Space.Token1)) {
        tags.forEach { tag ->
            Surface(
                modifier = Modifier.testTag("ledger.status-tag-${item.id}-${tag.testKey}"),
                color = colorRoles.warning.copy(alpha = 0.12f),
                contentColor = colorRoles.ledgerStatusText,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(localizedText(tag.labelId), Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private val CashFilters.quickType: String
    get() = economicType.orEmpty().ifEmpty { if (businessLabel.isNullOrEmpty()) "" else "internal_transfer" }

private fun CashFilters.withQuickType(type: String) =
    copy(economicType = type.ifEmpty { null }, businessLabel = null)

internal enum class LedgerStatus(val label: String) {
    All("ledger_quick_all"), Normal("ledger_status_confirmed"), Draft("ledger_status_draft"), Suggestion("cash_detail_suggestion")
}

internal val CashFilters.ledgerStatus: LedgerStatus
    get() = when {
        state == "draft" -> LedgerStatus.Draft
        state == "relation_pending" -> LedgerStatus.Suggestion
        confirmationStatus == "confirmed" -> LedgerStatus.Normal
        else -> LedgerStatus.All
    }

internal fun CashFilters.withLedgerStatus(status: LedgerStatus): CashFilters {
    val confirmation = when {
        status == LedgerStatus.Normal -> "confirmed"
        confirmationStatus == "pending" -> "pending"
        else -> null
    }
    return withConfirmationStatus(confirmation).copy(state = when (status) {
        LedgerStatus.Draft -> "draft"
        LedgerStatus.Suggestion -> "relation_pending"
        else -> null
    })
}

@Composable
internal fun LedgerSearchField(query: String, onQuery: (String) -> Unit, label: String, hint: String,
    modifier: Modifier, availableWidth: Dp, tag: String) {
    val fill = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.075f)
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        modifier = modifier.accessibleTextFieldLabel(label).testTag(tag),
        placeholder = { Text(hint, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = if (availableWidth < 116.dp) null else {
            { Icon(painterResource(Res.drawable.ic_search), null, Modifier.size(20.dp)) }
        },
        shape = RoundedCornerShape(50),
        colors = OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor = fill, focusedContainerColor = fill, unfocusedBorderColor = Color.Transparent,
        ),
        singleLine = true,
    )
}
