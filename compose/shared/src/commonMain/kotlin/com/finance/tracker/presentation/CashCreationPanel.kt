package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

internal val cashCreationCurrencyWidth = 112.dp

@Composable
internal fun CashCreationPanel(state: CashCreationState, accounts: List<Account>, categories: List<CashCategory>,
    options: LedgerOptions, sizeClass: WindowSizeClass, canWrite: Boolean,
    onChange: (CashCreationDraft) -> Unit, onClose: () -> Unit, onSave: () -> Unit, onCreateAccount: (() -> Unit)?) {
    val connection = LocalSessionConnection.current
    val draft = state.draft ?: return
    var confirmDiscard by remember { mutableStateOf(false) }
    val formScroll = rememberScrollState()
    var saveAttempt by remember { mutableIntStateOf(0) }
    var dismissedErrorFields by remember(draft.mode) { mutableStateOf(emptySet<String>()) }
    var localFieldErrors by remember(draft.mode) { mutableStateOf<List<CashFormError>>(emptyList()) }
    val allFieldErrors = (localFieldErrors + state.fieldErrors).distinctBy { it.field }
    LaunchedEffect(allFieldErrors, saveAttempt) { dismissedErrorFields = emptySet() }
    LaunchedEffect(draft.mode) { dismissedErrorFields = emptySet(); localFieldErrors = emptyList() }
    LaunchedEffect(state.savedRevision) { localFieldErrors = emptyList() }
    val fieldErrors = allFieldErrors
        .filterNot { it.field in dismissedErrorFields }
        .associate { it.field to localizedText(it.messageKey) }
    LaunchedEffect(state.errorCode, saveAttempt) {
        if (state.errorCode != null) formScroll.animateScrollTo(0)
    }
    val requestClose = { if (!state.busy) { if (state.dirty && !state.unknown) confirmDiscard = true else onClose() } }
    val locked = !canWrite || state.busy || state.unknown
    val canSave = canWrite && connection.canSubmit && !state.busy
    CashRecordModalPanel(sizeClass, localizedText("copy_1f62e3f53f"), compactFullScreen = true,
        semanticStateKey = "cash-creation", onDismiss = requestClose, onBack = requestClose,
        footer = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (sizeClass == WindowSizeClass.COMPACT) Arrangement.End else Arrangement.Start) {
                if (sizeClass == WindowSizeClass.COMPACT) {
                TextButton(onClick = requestClose, enabled = !state.busy, modifier = Modifier.testTag("cash.create.cancel")) {
                    Text(localizedText(if (state.unknown) "cash_action_back" else "copy_4d0b4688c7"))
                }
                }
                if (!state.unknown || state.canResumeSave) {
                PlatformControlAccessibility("cash.create.save", ControlAccessibilityState.Button(canSave))
                Button(onClick = {
                    if (canSave) {
                        val preflight = if (state.canResumeSave) {
                            emptyList()
                        } else if (draft.mode == CashCreationMode.TRANSFER) {
                            validateCashTransferCreation(draft.transfer, accounts, getLocalTimeZoneId())
                        } else {
                            validateCashOrdinaryCreation(draft.ordinary, accounts, getLocalTimeZoneId())
                        }
                        saveAttempt++
                        dismissedErrorFields = emptySet()
                        if (preflight.isNotEmpty()) {
                            localFieldErrors = preflight
                        } else {
                            localFieldErrors = emptyList()
                            onSave()
                        }
                    }
                }, enabled = canSave, modifier = Modifier.testTag("cash.create.save")) {
                    Text(localizedText("copy_fadf24dbc5"))
                }
                }
                if (sizeClass != WindowSizeClass.COMPACT) {
                TextButton(onClick = requestClose, enabled = !state.busy, modifier = Modifier.testTag("cash.create.cancel")) {
                    Text(localizedText(if (state.unknown) "cash_action_back" else "copy_4d0b4688c7"))
                }
                }
            }
        }) {
        Column(Modifier.fillMaxSize()) {
            if (state.busy) TaskProgressIndicator(Modifier.testTag("cash.create.progress"))
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(formScroll).padding(top = if (sizeClass == WindowSizeClass.COMPACT) 0.dp else 24.dp, bottom = 16.dp).testTag("cash.create.form"),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SessionConnectionNotice()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((mode, label) in listOf(CashCreationMode.ORDINARY to "cash_ordinary_booking", CashCreationMode.TRANSFER to "ledger_quick_transfer")) {
                        FilterChip(selected = draft.mode == mode, onClick = { onChange(draft.copy(mode = mode)) }, enabled = !locked,
                            border = financeInteractiveBorder(enabled = !locked, selected = draft.mode == mode),
                            label = { Text(localizedText(label)) }, modifier = Modifier.testTag("cash.create.mode-${mode.name.lowercase()}"))
                    }
                }
                if (!state.busy && state.unknown) StateMessage(localizedText(if (state.canResumeSave) "cash_continue_pending_save" else "cash_create_unknown"),
                    isError = true, modifier = Modifier.testTag("cash.create.unknown"))
                else state.errorCode?.let { code ->
                    StateMessage(when (code) {
                        "invalid_datetime" -> localizedText("cash_invalid_local_time")
                        "invalid_amount" -> localizedText("cash_create_invalid_amount")
                        "cash_amount_out_of_range" -> localizedText("cash_create_amount_out_of_range")
                        "invalid_currency" -> localizedText("cash_invalid_currency")
                        "invalid_account" -> localizedText("cash_invalid_account")
                        "account_changed" -> localizedText("cash_create_choose_account_again")
                        else -> ledgerErrorText(code)
                    }, isError = true, modifier = Modifier.testTag("cash.create.error"))
                }
                if (!locked && onCreateAccount != null) {
                    FilledTonalButton(onClick = onCreateAccount, enabled = connection.canSubmit,
                        modifier = Modifier.testTag("cash.create.new-account")) {
                        Text(localizedText("cash_import_create_account"))
                    }
                }
                if (draft.mode == CashCreationMode.ORDINARY) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((value, label) in listOf("consumption" to "ledger_quick_expense", "income" to "ledger_quick_income")) {
                            FilterChip(selected = draft.ordinary.values["record_type"] == value, onClick = {
                                dismissedErrorFields = dismissedErrorFields + "record_type"
                                onChange(draft.copy(ordinary = CashOrdinaryInput(draft.ordinary.values + ("record_type" to value) + ("record_subtype" to ""))))
                            }, enabled = !locked, border = financeInteractiveBorder(enabled = !locked,
                                selected = draft.ordinary.values["record_type"] == value),
                            label = { Text(localizedText(label)) }, modifier = Modifier.testTag("cash.create.direction-$value"))
                        }
                    }
                    fieldErrors["record_type"]?.let { error ->
                        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("cash.create.record-type.error"))
                    }
                    val summary = fieldErrors.values.distinct()
                    if (summary.isNotEmpty()) {
                        Text(summary.joinToString("；"), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("cash.create.field-errors"))
                    }
                    CashRecordFieldInputs(draft.ordinary.values, cashOrdinaryFields.filter { it !in setOf("record_type", "record_subtype") }, accounts, categories, options, sizeClass,
                        locked, "cash.create", fieldErrors = fieldErrors, errorRevision = saveAttempt) { field, value ->
                        if (allFieldErrors.any { it.field == field || it.field == "components" && field == "cash_granularity" }) {
                            dismissedErrorFields = dismissedErrorFields + field
                        }
                        if (field == "account_id" && allFieldErrors.any { it.field == "currency" }) {
                            dismissedErrorFields = dismissedErrorFields + "currency"
                        }
                        val values = draft.ordinary.values + (field to value)
                        val currency = if (field == "account_id") accounts.firstOrNull { it.id.toString() == value }?.currencies?.firstOrNull() else null
                        onChange(draft.copy(ordinary = CashOrdinaryInput(if (currency == null) values else values + ("currency" to currency))))
                    }
                } else CashTransferCreationFields(draft.transfer, accounts, sizeClass, locked,
                    transferError = state.fieldErrors.filter { it.field == "transfer" && it.field !in dismissedErrorFields }
                        .map { localizedText(it.messageKey) }.distinct().joinToString("；").takeIf { it.isNotEmpty() }) {
                    if (it.copy(note = draft.transfer.note) != draft.transfer) {
                        dismissedErrorFields = dismissedErrorFields + "transfer"
                    }
                    onChange(draft.copy(transfer = it))
                }
            }
        }
    }
    if (confirmDiscard) FinanceAlertDialog(onDismissRequest = { confirmDiscard = false }, title = { Text(localizedText("ledger_record_discard_title")) },
        confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text(localizedText("ledger_record_discard_confirm")) } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(localizedText("ledger_record_discard_continue")) } })
}

@Composable
internal fun CashTransferCreationFields(input: CashTransferInput, accounts: List<Account>, sizeClass: WindowSizeClass,
    busy: Boolean, transferError: String? = null, assistantTimeZone: String? = null, onChange: (CashTransferInput) -> Unit) {
    val assistantForm = assistantTimeZone != null
    val semanticPrefix = if (assistantForm) "assistant.draft" else "cash.create"
    val choices = listOf("" to localizedText("display_not_provided")) + accounts.filter { it.active }.map { it.id.toString() to it.name }
    val transferRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(transferError) { if (transferError != null) transferRequester.bringIntoView() }
    Text(localizedText("cash_transfer_out"), style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.bringIntoViewRequester(transferRequester))
    ChoicePicker(localizedText("cash_from_account"), input.fromAccountId, choices, { value ->
        val currency = if (assistantForm && input.fromCurrency.isNotBlank()) input.fromCurrency
            else accounts.firstOrNull { it.id.toString() == value }?.currencies?.firstOrNull().orEmpty()
        onChange(input.copy(fromAccountId = value, fromCurrency = currency))
    }, enabled = !busy, semanticId = "$semanticPrefix.from-account")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(input.amount, { onChange(input.copy(amount = it)) }, label = { Text(localizedText("cash_from_amount")) },
            enabled = !busy, singleLine = true, modifier = Modifier.weight(if (sizeClass == WindowSizeClass.COMPACT && !assistantForm) 2f else 1f).testTag("$semanticPrefix.from-amount"))
        CashTransferCurrency(input.fromCurrency, input.fromAccountId, accounts, busy, "$semanticPrefix.from-currency", if (assistantForm) Modifier.width(cashCreationCurrencyWidth) else Modifier.weight(1f)) { onChange(input.copy(fromCurrency = it)) }
    }
    Spacer(Modifier.height(8.dp))
    Text(localizedText("cash_transfer_in"), style = MaterialTheme.typography.titleSmall)
    ChoicePicker(localizedText("cash_to_account"), input.toAccountId, choices, { value ->
        val currency = if (assistantForm && input.toCurrency.isNotBlank()) input.toCurrency
            else accounts.firstOrNull { it.id.toString() == value }?.currencies?.firstOrNull().orEmpty()
        onChange(input.copy(toAccountId = value, toCurrency = currency))
    }, enabled = !busy, semanticId = "$semanticPrefix.to-account")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (input.fromCurrency != input.toCurrency) OutlinedTextField(input.toAmount, { onChange(input.copy(toAmount = it)) },
            label = { Text(localizedText("cash_to_amount")) }, enabled = !busy, singleLine = true,
            modifier = Modifier.weight(if (sizeClass == WindowSizeClass.COMPACT && !assistantForm) 2f else 1f).testTag("$semanticPrefix.to-amount"))
        CashTransferCurrency(input.toCurrency, input.toAccountId, accounts, busy, "$semanticPrefix.to-currency", if (assistantForm) Modifier.width(cashCreationCurrencyWidth) else Modifier.weight(1f)) { onChange(input.copy(toCurrency = it)) }
    }
    Spacer(Modifier.height(8.dp))
    Text(localizedText("cash_booking_information"), style = MaterialTheme.typography.titleSmall)
    if (assistantTimeZone != null) {
        CashCreationDateTimeField(input.occurredAt, { onChange(input.copy(occurredAt = it)) }, sizeClass, !busy, "$semanticPrefix.occurred_at", assistantTimeZone)
    } else {
        DateTimePickerInput(input.occurredAt, { onChange(input.copy(occurredAt = it)) }, localizedText("copy_51f85a78ca"), sizeClass,
            enabled = !busy, modifier = Modifier.testTag("$semanticPrefix.transfer-time"))
    }
    val noteLabel = localizedText("copy_e0361480e3")
    OutlinedTextField(input.note, { onChange(input.copy(note = it)) },
        label = { Text(if (assistantForm) localizedText("cash_optional_field_label", noteLabel) else noteLabel) },
        enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$semanticPrefix.transfer-note"))
    transferError?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("$semanticPrefix.transfer.error"))
    }
}

@Composable
private fun CashTransferCurrency(value: String, accountId: String, accounts: List<Account>, busy: Boolean, id: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val currencies = (accounts.firstOrNull { it.id.toString() == accountId }?.currencies.orEmpty() + value).distinct()
    ChoicePicker(localizedText("copy_a81ab5e100"), value, currencies.map { it to it }, onChange, modifier = modifier, enabled = !busy, semanticId = id)
}
