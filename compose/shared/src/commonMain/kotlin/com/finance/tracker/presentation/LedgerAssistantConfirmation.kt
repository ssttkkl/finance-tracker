package com.finance.tracker.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import com.finance.tracker.core.ControlAccessibilityState
import com.finance.tracker.core.PlatformControlAccessibility
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.core.localMinuteForInstant
import com.finance.tracker.core.getLocalTimeZoneId
import com.finance.tracker.data.LedgerAssistantDraft
import com.finance.tracker.data.assistantOrdinaryFields
import com.finance.tracker.data.assistantTransferFields
import com.finance.tracker.data.validateAssistantCounterpartyAccount
import com.finance.tracker.domain.Account
import com.finance.tracker.domain.CashCategory
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput
import com.finance.tracker.domain.LedgerOptions
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val recordTypes = listOf(
    "consumption" to "ledger_quick_expense",
    "income" to "ledger_quick_income",
    "transfer" to "cash_create_internal_transfer",
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AssistantDraftCard(
    draft: LedgerAssistantDraft,
    accounts: List<Account>,
    categories: List<CashCategory>,
    options: LedgerOptions,
    sizeClass: WindowSizeClass,
    busy: Boolean,
    submitting: Boolean,
    canEdit: Boolean,
    canConfirm: Boolean,
    onEdit: (JsonObject, () -> Boolean) -> Unit,
    onConfirm: (JsonObject, () -> Boolean) -> Unit,
    onCancel: (() -> Boolean) -> Unit,
    onRecover: (() -> Unit)?,
) {
    val locked = busy || draft.cancelled || draft.expired || draft.command != null || !canEdit
    LedgerAssistantConfirmationSurface(
        Modifier.fillMaxWidth().testTag("assistant.draft"),
        data = remember(draft.localId) { draft.fields },
        identity = draft.localId,
        actions = mapOf("edit" to onEdit, "confirm" to onConfirm, "cancel" to { _, mounted -> onCancel(mounted) }),
        enabled = !locked,
    ) { card ->
        val zone = draft.timeZoneId ?: getLocalTimeZoneId()
        val originalTimestamp = remember(draft.localId) { (card.data["occurred_at"] as? JsonPrimitive)?.content.orEmpty() }
        val originalLocalTime = remember(draft.localId, zone) { localMinuteForInstant(originalTimestamp, zone).orEmpty() }
        val ordinaryFields = remember { cashOrdinaryFields.filter { it !in setOf("record_type", "record_subtype") } }
        var values by remember(draft.localId) {
            mutableStateOf((cashOrdinaryFields + assistantTransferFields).associateWith { field ->
                val value = (card.data[field] as? JsonPrimitive)?.content.orEmpty()
                when (field) {
                    "amount" -> value.removePrefix("-")
                    "occurred_at" -> originalLocalTime
                    else -> value
                }
            })
        }
        var checkAttempt by remember(draft.localId) { mutableIntStateOf(0) }
        val type = values["record_type"].orEmpty()
        val transfer = type == "transfer"
        fun value(key: String) = values[key].orEmpty()
        fun currentTransferInput() = CashTransferInput(
            fromAccountId = value("from_account_id"), toAccountId = value("to_account_id"),
            amount = value("amount"), fromCurrency = value("from_currency"), toCurrency = value("to_currency"),
            toAmount = value("to_amount"), occurredAt = value("occurred_at"), note = value("note"),
        )
        val transferInput = currentTransferInput()
        fun validate() = if (value("record_type") == "transfer") validateCashTransferCreation(currentTransferInput(), accounts, zone)
            else {
                val ordinary = validateCashOrdinaryCreation(CashOrdinaryInput(values), accounts, zone)
                val format = value("counterparty_account_attrs").takeIf(String::isNotBlank)?.split(',').orEmpty()
                val specifiedAccount = value("counterparty_account")
                if (validateAssistantCounterpartyAccount(specifiedAccount, format)) ordinary else ordinary +
                    CashFormError(if (specifiedAccount.isBlank()) "counterparty_account" else "counterparty_account_attrs", "assistant_check_fields")
            }
        val visibleErrors = if (checkAttempt == 0) emptyMap() else validate().associate { it.field to localizedText(it.messageKey) }
        val compact = sizeClass == WindowSizeClass.COMPACT
        fun payload(confirm: Boolean): JsonObject = buildJsonObject {
            val applicable = if (value("record_type") == "transfer") assistantTransferFields else assistantOrdinaryFields
            values.forEach { (field, value) ->
                if (!confirm || field !in assistantTransferFields + assistantOrdinaryFields || field in applicable) {
                    if (confirm && field == "to_amount" && value("from_currency") == value("to_currency")) return@forEach
                    val serialized = when {
                        confirm && field in setOf("amount", "to_amount") -> value.removePrefix("+")
                        field != "occurred_at" -> value
                        value == originalLocalTime -> originalTimestamp
                        else -> cashInstantForLocalDateTime(value, zone).orEmpty()
                    }
                    put(field, serialized)
                }
            }
        }
        fun edit(changes: Map<String, String>) {
            if (locked) return
            values = values + changes
            card.dispatch("edit", payload(confirm = false))
        }
        Column(
            Modifier.padding(if (compact) 16.dp else 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(localizedText(when (type) {
                "consumption" -> "assistant_review_expense"
                "income" -> "assistant_review_income"
                "transfer" -> "assistant_review_transfer"
                else -> "assistant_review_transaction"
            }), style = MaterialTheme.typography.titleMedium)
            val focus = remember { List(recordTypes.size) { FocusRequester() } }
            val right = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
            Row(Modifier.fillMaxWidth().selectableGroup().testTag("assistant.draft.type-group"),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                recordTypes.forEachIndexed { index, (value, label) ->
                    val tag = if (canEdit) "assistant.draft.type-$value" else "assistant.draft.type-$value.${draft.localId}"
                    PlatformControlAccessibility(tag, ControlAccessibilityState.Radio(type == value, enabled = !locked))
                    TonalToggleButton(
                        checked = type == value,
                        onCheckedChange = { checked ->
                            if (checked && type != value) {
                                checkAttempt = 0
                                edit(mapOf("record_type" to value, "record_subtype" to ""))
                            }
                        },
                        enabled = !locked,
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            recordTypes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        modifier = Modifier.weight(1f).testTag(tag).semantics { role = Role.RadioButton }
                            .focusRequester(focus[index]).onPreviewKeyEvent { event ->
                                if (locked || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                val step = when (event.key) {
                                    Key.DirectionRight -> right
                                    Key.DirectionLeft -> -right
                                    Key.DirectionDown -> 1
                                    Key.DirectionUp -> -1
                                    else -> return@onPreviewKeyEvent false
                                }
                                focus[(index + step + focus.size) % focus.size].requestFocus()
                                true
                            },
                    ) { Text(localizedText(label), textAlign = TextAlign.Center) }
                }
            }
            if (transfer) {
                CashTransferCreationFields(transferInput, accounts, sizeClass, locked,
                    transferError = visibleErrors["transfer"], assistantTimeZone = zone,
                ) {
                    edit(mapOf(
                        "from_account_id" to it.fromAccountId, "to_account_id" to it.toAccountId,
                        "amount" to it.amount, "from_currency" to it.fromCurrency, "to_currency" to it.toCurrency,
                        "to_amount" to it.toAmount, "occurred_at" to it.occurredAt, "note" to it.note,
                    ))
                }
            } else {
                CashRecordFieldInputs(
                    values, ordinaryFields, accounts, categories, options, sizeClass, locked, "assistant.draft",
                    fieldErrors = visibleErrors, errorRevision = checkAttempt, creationTimeZone = zone,
                ) { field, selected ->
                    val defaultCurrency = if (field == "account_id" && value("currency").isBlank()) {
                        accounts.singleOrNull { it.id.toString() == selected }?.currencies?.singleOrNull()
                    } else null
                    edit(if (defaultCurrency == null) mapOf(field to selected) else mapOf(field to selected, "currency" to defaultCurrency))
                }
            }
            val stateText = when {
                draft.command?.receipt != null -> "assistant_record_written"
                submitting -> "assistant_record_submitting"
                draft.command != null -> "assistant_save_unknown"
                !canEdit && !draft.cancelled && !draft.expired -> "assistant_read_only"
                else -> null
            }
            stateText?.let {
                Text(localizedText(it), Modifier.testTag("assistant.draft.status").semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (compact) Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)
                else Arrangement.spacedBy(8.dp)) {
                val cancel: @Composable () -> Unit = {
                    TextButton(onClick = { card.dispatch("cancel") }, enabled = !locked, modifier = Modifier.testTag("assistant.draft.cancel")) {
                        Text(localizedText("assistant_cancel"))
                    }
                }
                if (compact) cancel()
                Button(onClick = {
                    if (validate().isEmpty()) card.dispatch("confirm", payload(confirm = true)) else checkAttempt++
                }, enabled = !locked && canConfirm, modifier = Modifier.testTag("assistant.draft.confirm")) {
                    Text(localizedText(when {
                        draft.expired -> "assistant_record_expired"
                        draft.cancelled -> "assistant_cancelled"
                        else -> "assistant_confirm"
                    }))
                }
                if (!compact) cancel()
            }
            if (onRecover != null && !busy) {
                TextButton(onClick = onRecover, enabled = canConfirm) { Text(localizedText("assistant_retry")) }
            }
        }
    }
}
