package com.finance.tracker.presentation

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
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
    val visibleFieldErrors = allFieldErrors.filterNot { it.field in dismissedErrorFields }
    val fieldErrors = visibleFieldErrors.associate { it.field to it.message() }
    // 能归属到输入框的错误只在字段下方显示；顶部横幅只留无法归属的表单级错误。
    val splitAllocation = draft.mode == CashCreationMode.ORDINARY && draft.ordinary.values["cash_granularity"] == "aggregate"
    val formLevelError = state.errorCode?.takeIf {
        cashFieldErrorKeyFor(it, transfer = draft.mode == CashCreationMode.TRANSFER, split = splitAllocation) == null
    }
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
                val ordinaryType = draft.ordinary.values["record_type"]
                val selectedType = if (draft.mode == CashCreationMode.TRANSFER) "transfer" else ordinaryType
                val choices = listOf(
                    "consumption" to "ledger_quick_expense",
                    "income" to "ledger_quick_income",
                    "transfer" to "cash_create_internal_transfer",
                )
                CashTypeButtons(choices.map { it.first to localizedText(it.second) }, selectedType, locked,
                    "cash.create.type-group", { if (it == "transfer") "cash.create.mode-transfer" else "cash.create.direction-$it" }) { value ->
                    if (value == "transfer") onChange(draft.copy(mode = CashCreationMode.TRANSFER))
                    else {
                        dismissedErrorFields = dismissedErrorFields + "record_type"
                        val ordinary = if (ordinaryType == value) draft.ordinary else CashOrdinaryInput(
                            draft.ordinary.values + ("record_type" to value) + ("record_subtype" to ""),
                        )
                        onChange(draft.copy(mode = CashCreationMode.ORDINARY, ordinary = ordinary))
                    }
                }
                if (!state.busy && state.unknown) StateMessage(localizedText(if (state.canResumeSave) "cash_continue_pending_save" else "cash_create_unknown"),
                    isError = true, modifier = Modifier.testTag("cash.create.unknown"))
                else formLevelError?.let { code ->
                    StateMessage(when (code) {
                        "cash_amount_required" -> localizedText("cash_amount_required")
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
                    fieldErrors["record_type"]?.let { error ->
                        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("cash.create.record-type.error"))
                    }
                    CashRecordFieldInputs(draft.ordinary.values, cashOrdinaryFields.filter { it !in setOf("record_type", "record_subtype") }, accounts, categories, options, sizeClass,
                        locked, "cash.create", fieldErrors = fieldErrors, errorRevision = saveAttempt,
                        forCreation = true) { field, value ->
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
                    transferError = fieldErrors["transfer"]?.takeIf { visibleFieldErrors.firstOrNull()?.transferAmountField == null },
                    amountError = visibleFieldErrors.firstOrNull()?.takeIf { it.transferAmountField != null },
                    saveAttempt = saveAttempt) {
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
    busy: Boolean, transferError: String? = null, assistantTimeZone: String? = null,
    amountError: CashFormError? = null, saveAttempt: Int = 0,
    semanticPrefix: String = "cash.create", onChange: (CashTransferInput) -> Unit) {
    val assistantForm = assistantTimeZone != null
    val choices = accounts.filter { it.active }.map { it.id.toString() to it.name } + ("" to localizedText("display_not_provided"))
    val amountFocus = remember { FocusRequester() }
    val amountView = remember { BringIntoViewRequester() }
    LaunchedEffect(amountError, saveAttempt) {
        if (amountError != null) {
            amountFocus.requestFocus()
            amountView.bringIntoView()
        }
    }
    @Composable
    fun Amount(field: String, value: String, modifier: Modifier, update: (String) -> Unit) {
        val error = amountError?.takeIf { it.transferAmountField == field }?.message()
        val label = localizedText(if (field == "from-amount") "cash_from_amount" else "cash_to_amount")
        OutlinedTextField(value, update,
            label = { Text(label) },
            enabled = !busy, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            isError = error != null,
            supportingText = error?.let { { Text(it, Modifier.testTag("$semanticPrefix.$field.error")) } },
            modifier = modifier.testTag("$semanticPrefix.$field").accessibleTextFieldLabel(listOfNotNull(label, error).joinToString(" ")).then(
                if (error == null) Modifier else Modifier.focusRequester(amountFocus).bringIntoViewRequester(amountView)
            ))
    }
    val transferRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(transferError) { if (transferError != null) transferRequester.bringIntoView() }
    Text(localizedText("cash_transfer_out"), style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.bringIntoViewRequester(transferRequester))
    transferError?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("$semanticPrefix.transfer.error"))
    }
    ChoicePicker(localizedText("cash_from_account"), input.fromAccountId, choices, { value ->
        val currency = if (assistantForm && input.fromCurrency.isNotBlank()) input.fromCurrency
            else accounts.firstOrNull { it.id.toString() == value }?.currencies?.firstOrNull().orEmpty()
        onChange(input.copy(fromAccountId = value, fromCurrency = currency))
    }, enabled = !busy, semanticId = "$semanticPrefix.from-account")
    CashMoneyFields(cashCreationCurrencyWidth,
        amount = { Amount("from-amount", input.amount, it) { onChange(input.copy(amount = it)) } },
        currency = { CashTransferCurrency(input.fromCurrency, input.fromAccountId, accounts, busy, "$semanticPrefix.from-currency", it) { onChange(input.copy(fromCurrency = it)) } },
    )
    Spacer(Modifier.height(8.dp))
    Text(localizedText("cash_transfer_in"), style = MaterialTheme.typography.titleSmall)
    ChoicePicker(localizedText("cash_to_account"), input.toAccountId, choices, { value ->
        val currency = if (assistantForm && input.toCurrency.isNotBlank()) input.toCurrency
            else accounts.firstOrNull { it.id.toString() == value }?.currencies?.firstOrNull().orEmpty()
        onChange(input.copy(toAccountId = value, toCurrency = currency))
    }, enabled = !busy, semanticId = "$semanticPrefix.to-account")
    val linked = input.fromCurrency == input.toCurrency
    @Composable
    fun Incoming(modifier: Modifier) {
        if (linked) {
            OutlinedTextField(input.amount, {}, modifier = modifier.testTag("$semanticPrefix.linked-amount"),
                readOnly = true, label = { Text(localizedText("cash_to_amount")) },
                supportingText = { Text(localizedText("cash_linked_same_amount")) })
        } else Amount("to-amount", input.toAmount, modifier) { onChange(input.copy(toAmount = it)) }
    }
    CashMoneyFields(cashCreationCurrencyWidth,
        amount = { Incoming(it) },
        currency = { CashTransferCurrency(input.toCurrency, input.toAccountId, accounts, busy, "$semanticPrefix.to-currency", it) { onChange(input.copy(toCurrency = it)) } },
    )
    Spacer(Modifier.height(8.dp))
    Text(localizedText("cash_booking_information"), style = MaterialTheme.typography.titleSmall)
    val timeTag = if (assistantForm) "$semanticPrefix.occurred_at" else "$semanticPrefix.transfer-time"
    CashCreationDateTimeField(input.occurredAt, { onChange(input.copy(occurredAt = it)) }, sizeClass,
        enabled = !busy, semanticId = timeTag, zone = assistantTimeZone)
    val noteLabel = localizedText("cash_optional_field_label", localizedText("copy_e0361480e3"))
    OutlinedTextField(input.note, { onChange(input.copy(note = it)) }, label = { Text(noteLabel) },
        enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$semanticPrefix.transfer-note")
            .semantics { contentDescription = noteLabel })

}

@Composable
private fun CashTransferCurrency(value: String, accountId: String, accounts: List<Account>, busy: Boolean, id: String, modifier: Modifier, onChange: (String) -> Unit) {
    val currencies = (accounts.firstOrNull { it.id.toString() == accountId }?.currencies.orEmpty() + value).distinct()
    ChoicePicker(localizedText("copy_a81ab5e100"), value, currencies.map { it to it }, onChange,
        modifier = modifier, enabled = !busy, semanticId = id)
}

@Composable
internal fun CashTypeButtons(
    choices: List<Pair<String, String>>, selectedType: String?, locked: Boolean,
    groupTag: String, tagFor: (String) -> String, onSelect: (String) -> Unit,
) {
    val choiceFocus = remember(choices.size) { List(choices.size) { FocusRequester() } }
    val rightStep = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)
            .selectableGroup().testTag(groupTag),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        choices.forEachIndexed { index, (value, label) ->
            val selected = selectedType == value
            val tag = tagFor(value)
            PlatformControlAccessibility(tag, ControlAccessibilityState.Radio(selected, enabled = !locked))
            TonalToggleButton(
                checked = selected,
                onCheckedChange = { if (it) onSelect(value) },
                enabled = !locked,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag(tag)
                    .semantics { role = Role.RadioButton }
                    .focusRequester(choiceFocus[index])
                    .onPreviewKeyEvent { event ->
                        if (locked || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val step = when (event.key) {
                            Key.DirectionRight -> rightStep
                            Key.DirectionLeft -> -rightStep
                            Key.DirectionDown -> 1
                            Key.DirectionUp -> -1
                            else -> return@onPreviewKeyEvent false
                        }
                        val target = (index + step + choices.size) % choices.size
                        choiceFocus[target].requestFocus()
                        true
                    },
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    choices.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
            ) { Text(label, textAlign = TextAlign.Center) }
        }
    }
}
