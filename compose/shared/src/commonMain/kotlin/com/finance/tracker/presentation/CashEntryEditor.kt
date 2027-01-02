package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

@Composable
internal fun CashEntryEditor(record: CashCurrentRecord, savedRevision: Int, accounts: List<Account>, categories: List<CashCategory>,
    options: LedgerOptions, sizeClass: WindowSizeClass, busy: Boolean, onInput: (Boolean) -> Unit,
    onCancel: () -> Unit, onSave: (CashMaintenanceRequest) -> Unit, transferMembers: List<CashCurrentRecord> = emptyList(), modifier: Modifier = Modifier,
    summary: @Composable () -> Unit = {}, confirmation: @Composable () -> Unit = {}, actions: (@Composable () -> Unit)? = null,
    serverErrorCode: String? = null) {
    val connection = LocalSessionConnection.current
    val initial = remember(record.transactionId, record.rowRevision, record.entry?.revision, savedRevision) { cashEntryInitialValues(record) }
    var values by remember(initial, savedRevision) { mutableStateOf(initial) }
    val initialAllocations = remember(record.transactionId, record.rowRevision, savedRevision) { cashDraftInitialAllocations(record) }
    var allocationInput by remember(initialAllocations, savedRevision) { mutableStateOf(CashDraftAllocationInput(initialAllocations)) }
    var error by remember(initial, savedRevision) { mutableStateOf<String?>(null) }
    var errorRevision by remember(initial, savedRevision) { mutableIntStateOf(0) }
    var noteDecision by remember(initial, savedRevision) { mutableStateOf(false) }
    var confirmedEmptyNote by remember(initial, savedRevision) { mutableStateOf(false) }
    var restoreNote by remember(initial, savedRevision) { mutableStateOf<Boolean?>(null) }
    val editable = cashEntryEditableFields(record)
    val pair = cashTransferEntryMembers(record, transferMembers)
    val magnitude = if (record.recordOrigin == "manual" && "amount" in editable) manualEntryAmounts(initial, values) else null
    val split = values["cash_granularity"] == "aggregate"
    var fieldErrors by remember(initial, savedRevision) { mutableStateOf<List<CashFormError>>(emptyList()) }
    var dismissedServerError by remember(serverErrorCode, initial, savedRevision) { mutableStateOf(false) }
    val effectiveError = error ?: serverErrorCode.takeUnless { dismissedServerError }
    val serverField = serverErrorCode?.takeUnless { dismissedServerError }?.let { cashFieldErrorKeyFor(it, pair != null, split) }
    val effectiveErrors = (fieldErrors + listOfNotNull(serverField?.let { CashFormError(it.field, it.messageKey) }))
        .distinctBy { it.field }
    val fieldErrorMessages = effectiveErrors.filterNot { split && it.allocationOrdinal != null }
        .associate { it.field to it.message() }
    val transferError = effectiveErrors.filter { it.field == "transfer" }
        .map { it.message() }.distinct().joinToString("；").takeIf { it.isNotEmpty() }
    fun clearFieldError(field: String) {
        fieldErrors = fieldErrors.filterNot { it.field == field || it.field == "components" && field == "cash_granularity" }
        if (serverField?.field == field || serverField?.field == "components" && field == "cash_granularity") {
            dismissedServerError = true
        }
    }
    val initialOutgoing = remember(pair) { pair?.outgoing?.let(::cashTransferEntryValues).orEmpty() }
    val initialIncoming = remember(pair) { pair?.incoming?.let(::cashTransferEntryValues).orEmpty() }
    var outgoing by remember(initialOutgoing, savedRevision) { mutableStateOf(initialOutgoing) }
    var incoming by remember(initialIncoming, savedRevision) { mutableStateOf(initialIncoming) }
    val effectiveIncoming = if (pair == null) incoming else cashTransferIncomingValues(outgoing, incoming, initialOutgoing, initialIncoming)
    val changes = values.filter { (field, value) -> initial[field] != value }.toMutableMap().apply {
        if (split && initial["account_id"].orEmpty().isNotEmpty()) put("account_id", "")
        else if (split) remove("account_id")
    }
    val parts = allocationInput.patchParts(split, values, initialAllocations)
    val dirty = changes.isNotEmpty() || parts != null || pair != null && (outgoing != initialOutgoing || effectiveIncoming != initialIncoming)
    val zone = getLocalTimeZoneId()
    fun save(nextChanges: Map<String, String>, restore: Boolean = false) {
        val preflight = if (pair != null) {
            validateCashTransferSides(outgoing, effectiveIncoming, zone)
        } else buildList {
            addAll(validateCashScalarChanges(nextChanges, zone))
            validateCashAllocation(if (split) allocationInput.parts else parts ?: initialAllocations)?.let(::add)
        }
        if (preflight.isNotEmpty()) {
            fieldErrors = preflight
            error = null
            errorRevision++
            dismissedServerError = false
            return
        }
        val request = try {
            if (pair != null) cashTransferEntryRequest(record, transferMembers, nextChanges, outgoing, incoming, zone)
            else cashEntryRequest(record, nextChanges, zone, parts)
        } catch (failure: DomainFailure) {
            val mapped = cashFieldErrorKeyFor(failure.code, pair != null, split)
            fieldErrors = mapped?.let { listOf(CashFormError(it.field, it.messageKey)) }.orEmpty()
            error = failure.code.takeIf { mapped == null }
            errorRevision++
            dismissedServerError = false
            return
        }
        if (!connection.canSubmit) return
        onSave(if (restore) request.copy(restoreNoteToken = record.entry?.originalNoteToken) else request)
    }
    LaunchedEffect(dirty) { onInput(dirty) }
    val formScroll = rememberScrollState()
    val reviewScroll = rememberScrollState()
    Column(modifier.fillMaxSize().testTag("cash.entry.editor")) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(if (actions == null) formScroll else reviewScroll).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SessionConnectionNotice()
            if (actions != null) {
                Column(Modifier.fillMaxWidth().testTag("cash.entry.review")) { confirmation() }
            } else {
                summary()
                if (record.recordOrigin != "manual" && editable.isNotEmpty()) {
                    val labels = editable.mapNotNull(::cashFieldLabel).distinct().map { localizedText(it) }
                    Text(localizedText("cash_editable_fields", labels.joinToString(localizedText("cash_field_separator"))),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (pair != null) CashTransferEntryFields(outgoing, incoming, accounts, sizeClass, busy,
                    transferError = transferError,
                    onOutgoing = { outgoing = it; clearFieldError("transfer") },
                    onIncoming = { incoming = it; clearFieldError("transfer") })
                CashRecordFieldInputs(if (magnitude == null) values else values + ("amount" to magnitude), editable, accounts, categories, options, sizeClass, busy, "cash.entry",
                    unsignedAmount = magnitude != null,
                    fieldErrors = if (pair == null) fieldErrorMessages else emptyMap(),
                    errorRevision = errorRevision,
                    bookingContent = if ("components" in editable) ({
                    CashDraftAllocationEditor(split, if (split) allocationInput.parts else parts ?: initialAllocations,
                        accounts, busy, focusAmount = effectiveErrors.firstOrNull()?.allocationOrdinal, errorRevision = errorRevision,
                        singleNeedsRepair = !allocationInput.singleChosen && !cashDraftSingleAllocationMatches(initial, initialAllocations), semanticPrefix = "cash.entry",
                        onChange = { allocationInput = allocationInput.changeParts(it); clearFieldError("components") },
                        onUseSingle = { allocationInput = allocationInput.chooseSingle(); clearFieldError("components") })
                }) else null) { field, value ->
                    if (field == "cash_granularity") allocationInput = allocationInput.switchMode()
                    if (field == "note") confirmedEmptyNote = false
                    clearFieldError(field)
                    val next = values + (field to value)
                    values = if (record.recordOrigin == "manual" && "amount" in editable)
                        updateManualEntryAmount(initial, next, field) else next
                }
                if (effectiveErrors.isEmpty() || effectiveErrors.any { it.field == "components" } && "components" !in editable) effectiveError?.let { Text(when (it) {
                    "invalid_datetime" -> localizedText("cash_invalid_local_time")
                    "invalid_amount" -> localizedText(if (pair == null) "copy_d9ea7affdf" else "cash_create_invalid_amount")
                    "invalid_currency" -> localizedText("cash_invalid_currency")
                    else -> ledgerErrorText(it)
                }, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("cash.entry.error")) }
            }
        }
        HorizontalDivider()
        val sideSheet = sizeClass != WindowSizeClass.COMPACT
        if (sideSheet) Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth().height(if (sideSheet) 72.dp else 56.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = if (sideSheet) Arrangement.Start else Arrangement.End) {
            if (actions != null) actions() else {
                if (!sideSheet) {
                TextButton(onClick = onCancel, enabled = !busy, modifier = Modifier.testTag("cash.entry.cancel")) { Text(localizedText("copy_4d0b4688c7")) }
                }
                PlatformControlAccessibility("cash.entry.save", ControlAccessibilityState.Button(connection.canSubmit && !busy && dirty))
                Button(onClick = {
                    if (changes["note"] == "" && initial["note"].orEmpty().isNotEmpty() && !confirmedEmptyNote) { restoreNote = null; noteDecision = true }
                    else save(changes)
                }, enabled = connection.canSubmit && !busy && dirty, modifier = Modifier.testTag("cash.entry.save")) { Text(localizedText("copy_fadf24dbc5")) }
                if (sideSheet) {
                TextButton(onClick = onCancel, enabled = !busy, modifier = Modifier.testTag("cash.entry.cancel")) { Text(localizedText("copy_4d0b4688c7")) }
                }
            }
        }
        if (sideSheet) Spacer(Modifier.height(24.dp))
    }
    if (noteDecision) {
        PlatformControlAccessibility("cash.entry.restore-note", ControlAccessibilityState.Radio(restoreNote == true))
        PlatformControlAccessibility("cash.entry.keep-note-empty", ControlAccessibilityState.Radio(restoreNote == false))
        PlatformControlAccessibility("cash.entry.note-confirm", ControlAccessibilityState.Button(connection.canSubmit && restoreNote != null))
        FinanceAlertDialog(
        onDismissRequest = { noteDecision = false },
        title = { Text(localizedText("cash_entry_clear_note_title")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                Text(localizedText("cash_entry_clear_note_body"))
                Text(localizedText("cash_entry_original_note"), style = MaterialTheme.typography.labelLarge)
                Text(record.entry?.originalNote?.takeIf { it.isNotEmpty() } ?: localizedText("cash_entry_original_note_empty"))
                Row(Modifier.fillMaxWidth().testTag("cash.entry.restore-note").selectable(
                    selected = restoreNote == true, role = Role.RadioButton, onClick = { restoreNote = true }),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected = restoreNote == true, onClick = null)
                    Text(localizedText("cash_entry_restore_note"))
                }
                Row(Modifier.fillMaxWidth().testTag("cash.entry.keep-note-empty").selectable(
                    selected = restoreNote == false, role = Role.RadioButton, onClick = { restoreNote = false }),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected = restoreNote == false, onClick = null)
                    Text(localizedText("cash_entry_keep_note_empty"))
                }
            }
        },
        confirmButton = { TextButton(onClick = {
            noteDecision = false
            if (restoreNote == true) {
                val original = record.entry?.originalNote.orEmpty()
                values = values + ("note" to original)
                save(changes + ("note" to original), restore = true)
            } else { confirmedEmptyNote = true; save(changes) }
        }, enabled = connection.canSubmit && restoreNote != null, modifier = Modifier.testTag("cash.entry.note-confirm")) { Text(localizedText("copy_fadf24dbc5")) } },
        dismissButton = { TextButton(onClick = {
            noteDecision = false
        }) { Text(localizedText("copy_4d0b4688c7")) } },
        modifier = Modifier.testTag("cash.entry.note-decision"),
    )
    }
}
