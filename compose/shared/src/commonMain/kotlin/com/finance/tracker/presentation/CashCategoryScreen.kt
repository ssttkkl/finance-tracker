package com.finance.tracker.presentation

import com.finance.tracker.core.*
import com.finance.tracker.domain.CashCategory
import com.finance.tracker.domain.FinanceRepository
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory

import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.focusable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_more_vert
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField

@Composable
internal fun CashCategoryScreen(
    repository: FinanceRepository,
    workspaceId: String,
    sizeClass: WindowSizeClass,
    hasWritePermission: Boolean,
    showNotice: (String) -> Unit,
    onModalVisibilityChanged: (Boolean) -> Unit,
    diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
) {
    val connection = LocalSessionConnection.current
    val canWrite = hasWritePermission && connection.canSubmit
    val viewModel: CashCategoryViewModel = viewModel(
        key = "cash-categories:$workspaceId",
        factory = viewModelFactory { initializer {
            CashCategoryViewModel(repository, diagnostics = diagnostics, refreshFactsForReview = repository::refreshCashLedgerForReview)
        } },
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.load() }

    val items = state.directory?.items.orEmpty()
    val filtered = filterCashCategoriesByAncestorPath(items, state.search)
    val parentOptions = availableCategoryParents(items, state.draft?.id)
    val pageError = state.errorCode?.let { categoryErrorText(it) }
    val editorError = state.editorErrorCode?.let { categoryErrorText(it) }
    val deleteFailure = state.deleteFailure
    val deleteError = deleteFailure?.let { categoryErrorText(it.code) }
    val busy = state.busy || state.loadingDeleteImpact || state.loading
    val deleteDialog = state.deleting != null && state.deleteImpact != null
    var orderItem by remember(workspaceId) { mutableStateOf<CashCategory?>(null) }
    val modalOpen = deleteDialog || state.draft != null || orderItem != null
    DisposableEffect(modalOpen) {
        onModalVisibilityChanged(modalOpen)
        onDispose { onModalVisibilityChanged(false) }
    }
    LaunchedEffect(deleteDialog, deleteFailure, deleteError) {
        if (!deleteDialog && deleteFailure?.short == true && !deleteError.isNullOrBlank()) {
            showNotice(deleteError)
            viewModel.consumeDeleteNotice(deleteFailure)
        }
    }

    val actionFocus = remember { mutableMapOf<String, FocusRequester>() }
    val createFocus = remember { FocusRequester() }
    val sectionFocus = remember { FocusRequester() }
    var lastEditorId by remember { mutableStateOf<String?>(null) }
    var editorWasOpen by remember { mutableStateOf(false) }
    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(state.draft != null, state.busy, windowInfo.isWindowFocused) {
        if (state.draft != null) editorWasOpen = true
        if (state.draft == null && editorWasOpen && !state.busy && windowInfo.isWindowFocused) {
            withFrameNanos { }
            val target = lastEditorId
            when {
                state.refreshRequired || state.directory == null -> sectionFocus.requestFocus()
                target == null -> createFocus.requestFocus()
                filtered.any { it.id == target } -> actionFocus[target]?.requestFocus()
                else -> sectionFocus.requestFocus()
            }
            editorWasOpen = false
        }
    }
    ManagementSectionContent(Modifier.fillMaxWidth().focusRequester(sectionFocus).focusable().testTag(SemanticIds.cashCategoriesScreen)) {
        Text(localizedText("navigation_cash_categories"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (!modalOpen && busy) TaskProgressIndicator()
        if (state.directory != null && !state.refreshRequired) InlineError(pageError)
        if (!deleteDialog && !busy && deleteFailure != null && !deleteFailure.short) {
            ActionFailureStatus(deleteFailure, deleteError.orEmpty(),
                canRefresh = connection.canSubmit && !busy, onRefresh = viewModel::verifyDeletion)
        }
        if (pageError != null && (state.directory == null || state.refreshRequired) && state.draft == null) {
            StateMessage(pageError, isError = true) {
                TextButton(onClick = viewModel::load, enabled = !busy, modifier = Modifier.testTag("cash-category.refresh")) {
                    Text(localizedText("ledger_refresh"))
                }
            }
        }
        if (state.directory != null) {
            CategoryDirectory(
                items = filtered, allItems = items, canWrite = canWrite, search = state.search,
                busy = busy || state.refreshRequired || deleteFailure?.unknown == true,
                onSearch = viewModel::setSearch,
                onCreateRoot = { if (canWrite && !busy) { lastEditorId = null; viewModel.startCreate() } },
                onEdit = { if (canWrite && !busy) { lastEditorId = it.id; viewModel.edit(it) } },
                onCreateChild = { if (canWrite && !busy) { lastEditorId = it; viewModel.startChild(it) } },
                onOrder = { orderItem = it },
                onDelete = { viewModel.requestDelete(it, canWrite) },
                actionFocus = actionFocus, createFocus = createFocus,
            )
        }
    }
    state.draft?.let { draft ->
        CategoryEditorDialog(
            draft, parentOptions, sizeClass, busy, if (state.refreshRequired) pageError else editorError,
            state.editorErrorCode in setOf("category.invalid_name", "category.duplicate_name") && !state.refreshRequired,
            state.refreshRequired, viewModel::updateDraft, { if (!busy) viewModel.cancelEditor() },
            { if (state.refreshRequired) viewModel.load() else viewModel.save(canWrite) },
        )
    }

    orderItem?.let { item ->
        val siblings = items.filter { it.parentId == item.parentId }
        val isLast = siblings.lastOrNull()?.id == item.id
        val next = siblings.getOrNull(siblings.indexOfFirst { it.id == item.id } + 1)?.id
        val choices = siblings.filterNot { it.id == item.id || it.id == next }
            .map { "before:${it.id}" to localizedText("cash_category_order_before", it.name) } +
            if (isLast) emptyList() else listOf("last" to localizedText("cash_category_order_last"))
        var position by remember(item.id) { mutableStateOf("") }
        ConfirmationDialog(
            title = localizedText("cash_category_order_title"),
            message = item.name,
            confirmLabel = localizedText("cash_category_order_apply"),
            onConfirm = {
                if (position == "last") viewModel.move(item, "last", canWrite)
                else viewModel.move(item, "before_target", canWrite, position.removePrefix("before:"))
                orderItem = null
            },
            onDismiss = { orderItem = null },
            confirmEnabled = canWrite && !busy && siblings.any { it.id == item.id } && position.isNotEmpty() && choices.any { it.first == position },
            semanticId = "cash-category.order",
            supportingContent = {
                Column(Modifier.selectableGroup().heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                    for ((value, label) in choices) {
                        Row(Modifier.fillMaxWidth().selectable(position == value, role = Role.RadioButton, onClick = { position = value })
                            .padding(vertical = 10.dp).testTag("cash-category.order-position.$value"),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = position == value, onClick = null)
                            Text(label)
                        }
                    }
                }
            },
        )
    }

    val item = state.deleting
    val impact = state.deleteImpact
    if (item != null && impact != null) {
        val impactText = when {
            impact.childCount > 0 -> localizedText("copy_8f19827d18", item.name) + "\n" + localizedText("copy_fc079766e9", impact.childCount)
            impact.directUsageCount > 0 -> localizedText("copy_8f19827d18", item.name) + "\n" + localizedText("copy_166f66a0f6", impact.directUsageCount)
            else -> localizedText("copy_8f19827d18", item.name)
        }
        ConfirmationDialog(
            title = localizedText("copy_6add292ad3"),
            message = impactText,
            confirmLabel = localizedText("copy_3755f56f2f"),
            onConfirm = { viewModel.confirmDelete(canWrite) },
            onDismiss = viewModel::dismissDelete,
            error = deleteError.takeUnless { busy || deleteFailure?.short == false },
            busy = busy,
            destructive = true,
            confirmEnabled = canWrite && deleteFailure?.short != false && canDeleteCashCategory(impact),
            semanticId = "cash-category.delete",
            supportingContent = {
                SessionConnectionNotice()
                if (!busy && deleteFailure?.short == false) {
                    ActionFailureStatus(deleteFailure, deleteError.orEmpty(),
                        canRefresh = connection.canSubmit && !busy, onRefresh = viewModel::verifyDeletion, refreshError = pageError)
                }
            },
        )
    }
}

@Composable
private fun categoryErrorText(code: String): String = when (code) {
    "action_facts_refreshed", "category_delete_changed" -> localizedText(code)
    else -> userError(DomainFailure(code, 400, FailureCategory.RECOVERABLE))
}

@Composable
private fun CategoryDirectory(
    items: List<CashCategory>,
    allItems: List<CashCategory>,
    canWrite: Boolean,
    search: String,
    busy: Boolean,
    onSearch: (String) -> Unit,
    onCreateRoot: () -> Unit,
    onEdit: (CashCategory) -> Unit,
    onCreateChild: (String) -> Unit,
    onOrder: (CashCategory) -> Unit,
    onDelete: (CashCategory) -> Unit,
    actionFocus: MutableMap<String, FocusRequester>,
    createFocus: FocusRequester,
) {
    PlatformControlAccessibility("cash-category-create", ControlAccessibilityState.Button(canWrite && !busy))
    OutlinedTextField(
        value = search, onValueChange = onSearch,
        modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().testTag(SemanticIds.cashCategorySearch)
            .accessibleTextFieldLabel(localizedText("copy_c3113f2316")),
        label = { Text(localizedText("copy_c3113f2316")) }, singleLine = true,
    )
    if (items.isEmpty()) Text(if (search.isBlank()) localizedText("copy_85d37bf07a") else localizedText("copy_01152a1690"))
    items.forEach { item ->
        androidx.compose.runtime.key(item.id) {
            PlatformControlAccessibility("cash-category.edit.${item.id}", ControlAccessibilityState.Button(canWrite && !busy))
            PlatformControlAccessibility("cash-category.more.${item.id}", ControlAccessibilityState.Button(canWrite && !busy))
            var menuOpen by remember { mutableStateOf(false) }
            val requester = actionFocus.getOrPut(item.id) { FocusRequester() }
            HorizontalDivider()
            Row(Modifier.widthIn(max = 640.dp).fillMaxWidth().testTag("cash-category.row.${item.id}"), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = (if (search.isBlank()) (item.depth - 1) * 12 else 0).dp)) {
                    Text(item.name, style = MaterialTheme.typography.bodyLarge)
                    if (search.isNotBlank() && item.path.isNotEmpty()) {
                        Text(item.path.joinToString(" / ") { it.name }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton(
                    onClick = { onEdit(item) }, enabled = canWrite && !busy,
                    modifier = Modifier.focusRequester(requester).testTag("cash-category.edit.${item.id}"),
                ) { Text(localizedText("copy_a7f814c0a4")) }
                Box {
                    IconButton(
                        onClick = { if (canWrite && !busy) menuOpen = true }, enabled = canWrite && !busy,
                        modifier = Modifier.testTag("cash-category.more.${item.id}"),
                    ) { Icon(painterResource(Res.drawable.ic_more_vert), localizedText("management_category_more")) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        Text(item.name, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(localizedText("copy_3a5fb928ac")) },
                            onClick = { menuOpen = false; onCreateChild(item.id) }, enabled = item.depth < 5,
                        )
                        DropdownMenuItem(
                            text = { Text(localizedText("cash_category_order_title")) },
                            onClick = { menuOpen = false; onOrder(item) },
                            enabled = categoryCanMove(allItems, item.id, "before") || categoryCanMove(allItems, item.id, "after"),
                            modifier = Modifier.testTag("cash-category.order.${item.id}"),
                        )
                        DropdownMenuItem(
                            text = {
                                val hasChildren = allItems.any { it.parentId == item.id }
                                Text(localizedText(if (hasChildren) "management_category_has_children" else "copy_3755f56f2f"),
                                    color = if (hasChildren) LocalContentColor.current else MaterialTheme.colorScheme.error)
                            },
                            onClick = { menuOpen = false; onDelete(item) },
                            modifier = Modifier.testTag("cash-category.remove.${item.id}"),
                            enabled = allItems.none { it.parentId == item.id },
                        )
                    }
                }
            }
        }
    }
    HorizontalDivider()
    TextButton(
        onClick = onCreateRoot, enabled = canWrite && !busy,
        modifier = Modifier.focusRequester(createFocus).testTag("cash-category-create"),
    ) { Text(localizedText("copy_1ea769ea2c")) }
}

@Composable
private fun CategoryEditorDialog(
    draft: CashCategoryDraft,
    parents: List<CashCategory>,
    sizeClass: WindowSizeClass,
    busy: Boolean,
    error: String?,
    nameInvalid: Boolean,
    refreshRequired: Boolean,
    onChange: (CashCategoryDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    val connection = LocalSessionConnection.current
    val compact = sizeClass == WindowSizeClass.COMPACT
    val bringName = remember { BringIntoViewRequester() }
    val nameFocus = remember { FocusRequester() }
    val title = localizedText(if (draft.id == null) if (draft.parentId == null) "copy_982fa4706a" else "copy_e829c71fc6" else "copy_9ad1ea5822")
    PlatformModalEscapeHandler(enabled = isWebPlatform && !busy, onEscape = onCancel)
    Dialog(
        onDismissRequest = { if (!busy) onCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !isWebPlatform && !busy, dismissOnClickOutside = !compact && !busy),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(if (compact) 0.dp else 24.dp), contentAlignment = Alignment.Center) {
            Surface(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight)
                    .then(if (compact) Modifier.fillMaxHeight() else Modifier)
                    .semantics { paneTitle = title }.testTag("cash-category.editor"),
                shape = if (compact) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
                    ModalHeader(
                        variant = if (compact) ModalHeaderVariant.FullScreenDialog else ModalHeaderVariant.BasicDialog,
                        onClose = onCancel, closeEnabled = !busy, closeTestTag = "cash-category.editor.close",
                    ) { Text(title, style = MaterialTheme.typography.titleLarge) }
                    if (compact) HorizontalDivider()
                    if (busy) TaskProgressIndicator()
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp).padding(top = if (compact) 24.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SessionConnectionNotice()
                        OutlinedTextField(
                            value = draft.name, onValueChange = { onChange(draft.copy(name = it.take(40))) },
                            isError = nameInvalid,
                            supportingText = if (nameInvalid && error != null) ({ Text(error) }) else null,
                            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(bringName).focusRequester(nameFocus).testTag(SemanticIds.cashCategoryName)
                                .accessibleTextFieldLabel(localizedText("copy_3fc303551e")),
                            label = { Text(localizedText("copy_3fc303551e")) }, singleLine = true, enabled = !busy,
                        )
                        ChoicePicker(
                            label = localizedText("copy_0cacc9c3b0"), value = draft.parentId.orEmpty(),
                            options = listOf("" to localizedText("copy_6e83bd81ca")) + parents.map { it.id to (it.path.map { pathItem -> pathItem.name } + it.name).joinToString(" / ") },
                            onSelected = { onChange(draft.copy(parentId = it.ifEmpty { null })) }, enabled = !busy,
                            semanticId = SemanticIds.cashCategoryParent,
                        )
                        OutlinedTextField(
                            value = draft.description, onValueChange = { onChange(draft.copy(description = it.take(500))) },
                            modifier = Modifier.fillMaxWidth().accessibleTextFieldLabel(localizedText("cash_category_description_optional")),
                            label = { Text(localizedText("cash_category_description_optional")) }, enabled = !busy,
                        )
                        if (!nameInvalid) InlineError(error)
                    }
                    if (compact) HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth().then(if (compact) Modifier.height(56.dp).padding(horizontal = 24.dp) else Modifier.padding(24.dp)),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onCancel, enabled = !busy, modifier = Modifier.testTag("cash-category.editor.cancel")) { Text(localizedText("copy_4d0b4688c7")) }
                        PlatformControlAccessibility(SemanticIds.cashCategorySave, ControlAccessibilityState.Button(connection.canSubmit && !busy))
                        Button(onClick = { if (connection.canSubmit) onSave() }, enabled = connection.canSubmit && !busy, modifier = Modifier.testTag(SemanticIds.cashCategorySave)) {
                            Text(localizedText(when {
                                refreshRequired -> "ledger_refresh"
                                draft.id == null -> "copy_cbd700515a"
                                else -> "copy_fadf24dbc5"
                            }))
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(nameInvalid) {
        if (nameInvalid || error == null) {
            withFrameNanos { }
            nameFocus.requestFocus()
            if (nameInvalid) bringName.bringIntoView()
        }
    }
}
