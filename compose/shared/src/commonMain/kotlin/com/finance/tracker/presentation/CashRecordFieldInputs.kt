package com.finance.tracker.presentation

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

internal fun cashMoneyFieldsFit(width: Dp, currencyWidth: Dp, fontScale: Float): Boolean =
    width >= 144.dp * fontScale + 8.dp + currencyWidth

@Composable
internal fun CashMoneyFields(
    currencyWidth: Dp?,
    amount: @Composable (Modifier) -> Unit,
    currency: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val pickerWidth = (currencyWidth ?: 128.dp) * scale
        if (cashMoneyFieldsFit(maxWidth, pickerWidth, scale)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                amount(Modifier.weight(1f))
                currency(if (currencyWidth == null) Modifier.weight(1f) else Modifier.width(pickerWidth))
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                amount(Modifier.fillMaxWidth())
                currency(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun CashRecordFieldInputs(values: Map<String, String>, editableFields: List<String>, accounts: List<Account>,
    categories: List<CashCategory>, options: LedgerOptions, sizeClass: WindowSizeClass, busy: Boolean,
    semanticPrefix: String, bookingContent: (@Composable () -> Unit)? = null,
    fieldErrors: Map<String, String> = emptyMap(), errorRevision: Int = 0,
    forCreation: Boolean = false, unsignedAmount: Boolean = false, creationTimeZone: String? = null,
    openingField: String? = null, selectSingleSubtype: Boolean = false,
    firstErrorField: String? = fieldErrors.keys.firstOrNull(),
    fieldHints: Map<String, String> = emptyMap(),
    onChange: (String, String) -> Unit) {
    val creationForm = forCreation || creationTimeZone != null
    val split = values["cash_granularity"] == "aggregate"
    val firstErrorRequester = remember { BringIntoViewRequester() }
    val firstErrorFocus = remember { FocusRequester() }
    LaunchedEffect(firstErrorField, errorRevision) {
        if (firstErrorField == null) return@LaunchedEffect
        firstErrorRequester.bringIntoView()
        if (firstErrorField in setOf("amount", "counterparty", "counterparty_account", "note")) {
            runCatching { firstErrorFocus.requestFocus() }
        }
    }
    val unavailable = localizedText("copy_d041bb6737")
    fun optionsWithCurrent(value: String, options: List<Pair<String, String>>) =
        if (value.isEmpty() || options.any { it.first == value }) options else options + (value to unavailable)
    val selectedAccount = accounts.firstOrNull { it.id.toString() == values["account_id"] }
    val selectedType = options.recordTypes.firstOrNull { it.value == values["record_type"] }
    val noSubtype = selectSingleSubtype && values["record_subtype"] == "not_applicable" &&
        selectedType?.subtypes?.singleOrNull()?.value == "not_applicable"
    val visible = editableFields.filter { it in values && it in cashDraftScalarFields &&
        !(it == "account_id" && split) && !(it == "record_subtype" && noSubtype) }.toSet()
    @Composable
    fun Field(field: String, modifier: Modifier = Modifier) {
        val fieldLabel = cashFieldLabel(field)?.let { localizedText(it) } ?: return
        val assistantAccountType = creationTimeZone != null && field == "counterparty_account_attrs"
        val optional = assistantAccountType || (creationForm && field in setOf("category_id", "note", "counterparty", "counterparty_account"))
        val baseLabel = when {
            assistantAccountType -> localizedText("assistant_account_record_type")
            unsignedAmount && field == "amount" -> localizedText(if (values["record_type"] == "consumption") "cash_expense_amount" else "cash_income_amount")
            else -> fieldLabel
        }
        val label = if (optional) localizedText("cash_optional_field_label", baseLabel) else baseLabel
        val value = values[field].orEmpty()
        val fieldError = fieldErrors[field]
        val localAmountInvalid = field == "amount" && value.isNotEmpty() && !isExactDecimalString(value)
        val first = field == firstErrorField
        val focusModifier = if (first && field in setOf("amount", "counterparty", "counterparty_account", "note")) {
            Modifier.focusRequester(firstErrorFocus)
        } else Modifier
        val errorModifier = if (fieldError == null) Modifier else Modifier.semantics { error(fieldError) }
        Column(if (first) modifier.bringIntoViewRequester(firstErrorRequester) else modifier) {
            when (field) {
                "cash_granularity" -> ChoicePicker(label, value, listOf("atomic" to localizedText("cash_allocation_single"), "aggregate" to localizedText("cash_allocation_split")),
                    { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.cash_granularity", errorMessage = fieldError)
                "occurred_at" -> if (creationForm) {
                    CashCreationDateTimeField(value, { onChange(field, it) }, sizeClass, enabled = !busy,
                        semanticId = "$semanticPrefix.occurred_at", zone = creationTimeZone, errorMessage = fieldError)
                } else {
                    DateTimePickerInput(value, { onChange(field, it) }, label, sizeClass,
                        enabled = !busy, allowEmpty = true, modifier = Modifier.fillMaxWidth(), semanticId = "$semanticPrefix.occurred_at", errorMessage = fieldError)
                }
                "account_id" -> ChoicePicker(label, value, optionsWithCurrent(value, accounts.filter { it.active || it.id.toString() == value }.map { it.id.toString() to it.name } + ("" to localizedText("display_not_provided"))),
                    { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.account_id", errorMessage = fieldError)
                "currency" -> ChoicePicker(label, value, (selectedAccount?.currencies.orEmpty().ifEmpty { accounts.flatMap { it.currencies.orEmpty() } } + value + "").distinct()
                    .map { it to it.ifEmpty { localizedText("display_not_provided") } }, { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.currency", errorMessage = fieldError)
                "category_id" -> ChoicePicker(label, value, optionsWithCurrent(value, listOf("" to localizedText("copy_f11956caf6")) + categories.map { it.id to cashCategoryDisplayPath(it) }),
                    { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.category_id",
                    accessibleLabel = label.takeIf { optional }, errorMessage = fieldError)
                "record_type" -> ChoicePicker(label, value, optionsWithCurrent(value, listOf("" to localizedText("display_not_provided")) + options.recordTypes.map { it.value to cashRecordTypeLabel(it.value, options) }),
                    { next ->
                        onChange(field, next)
                        if (next != value && "record_subtype" in values) {
                            onChange("record_subtype", if (selectSingleSubtype) options.draftSubtype(next, values["record_subtype"]) else "")
                        }
                    }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.record_type", errorMessage = fieldError)
                "record_subtype" -> ChoicePicker(label, value, optionsWithCurrent(value, listOf("" to localizedText("display_not_provided")) + selectedType?.subtypes.orEmpty().map { it.value to it.label }),
                    { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, semanticId = "$semanticPrefix.record_subtype", errorMessage = fieldError)
                "counterparty_account_attrs" -> {
                    val choices = mutableListOf("" to localizedText("display_not_provided"))
                    for (attribute in listOf("full", "tail", "masked")) choices += attribute to localizedText(cashAccountAttributeLabelKey(attribute)!!)
                    if (value.isNotEmpty() && choices.none { it.first == value }) {
                        val labels = mutableListOf<String>()
                        value.split(',').mapNotNull(::cashAccountAttributeLabelKey).forEach { labels += localizedText(it) }
                        choices += value to labels.joinToString("、").ifEmpty { localizedText("display_not_provided") }
                    }
                    ChoicePicker(label, value, choices, { onChange(field, it) }, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                        semanticId = "$semanticPrefix.counterparty_account_attrs", accessibleLabel = label, errorMessage = fieldError)
                }
                else -> {
                    val labelModifier = when {
                        field == "amount" -> Modifier.accessibleTextFieldLabel(listOfNotNull(label,
                            fieldError ?: if (localAmountInvalid) localizedText("copy_d9ea7affdf") else null).joinToString(" "))
                        LocalWebFormMenus.current -> Modifier.webFormLabel(label,
                            fieldError ?: if (localAmountInvalid) localizedText("copy_d9ea7affdf") else null)
                        optional -> Modifier.accessibleTextFieldLabel(label)
                        else -> Modifier
                    }
                    OutlinedTextField(value, {
                        if (!unsignedAmount || field != "amount" || it.none { ch -> ch == '-' || ch == '+' }) onChange(field, it)
                    }, label = { Text(label) }, enabled = !busy,
                        singleLine = field != "note",
                        keyboardOptions = if ((creationForm || unsignedAmount) && field == "amount") KeyboardOptions(keyboardType = KeyboardType.Decimal)
                            else KeyboardOptions.Default,
                        isError = fieldError != null || localAmountInvalid,
                        supportingText = when {
                            fieldError != null -> ({ Text(fieldError, modifier = Modifier.testTag("$semanticPrefix.$field.error-text")) })
                            localAmountInvalid -> ({ Text(localizedText("copy_d9ea7affdf"), modifier = Modifier.testTag("$semanticPrefix.$field.error-text")) })
                            else -> null
                        },
                        modifier = Modifier.fillMaxWidth().then(focusModifier).testTag("$semanticPrefix.$field").then(labelModifier).then(errorModifier))
                }
            }
            if (fieldError == null && !localAmountInvalid) fieldHints[field]?.let { CashDraftFieldHint(it, "$semanticPrefix.$field") }
        }
    }
    @Composable
    fun BookingContent() {
        Column(if (firstErrorField == "components") Modifier.bringIntoViewRequester(firstErrorRequester) else Modifier) {
            bookingContent?.invoke()
            if ("components" !in fieldErrors) fieldHints["components"]?.let { CashDraftFieldHint(it, "$semanticPrefix.components") }
            fieldErrors["components"]?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("$semanticPrefix.components.error"),
                )
            }
        }
    }
    val groups = listOf(
        "cash_booking_information" to listOf("amount", "currency", "account_id", "occurred_at", "record_type", "record_subtype", "cash_granularity", "category_id", "note"),
        "cash_counterparty_information" to listOf("counterparty", "counterparty_account", "counterparty_account_attrs"),
    ).map { (title, fields) -> title to fields.filter { it in visible } }.filter { it.second.isNotEmpty() || it.first == "cash_booking_information" && bookingContent != null }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        val allocationFirst = split && openingField == "components"
        if (allocationFirst) BookingContent()
        groups.forEach { (title, fields) ->
            Column(Modifier.fillMaxWidth().testTag("$semanticPrefix.group-$title"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (groups.size > 1) Text(localizedText(title), style = MaterialTheme.typography.titleSmall)
                val repairSingle = title == "cash_booking_information" && !split && openingField == "components"
                val first = when (openingField) {
                    "components" -> if (repairSingle) listOf("account_id") else emptyList()
                    "record_type", "record_subtype" -> listOf("record_type", "record_subtype")
                    "account_id", "occurred_at" -> listOf(openingField)
                    else -> emptyList()
                }.filter { it in fields }
                first.forEach { Field(it) }
                val moneyPair = "amount" in fields && "currency" in fields
                if (moneyPair) CashMoneyFields(
                    currencyWidth = when {
                        creationForm -> cashCreationCurrencyWidth
                        sizeClass == WindowSizeClass.COMPACT -> 128.dp
                        else -> null
                    },
                    amount = { Field("amount", it) },
                    currency = { Field("currency", it) },
                )
                if (repairSingle) BookingContent()
                (fields - first.toSet()).filterNot { moneyPair && it in setOf("amount", "currency") }.forEach { Field(it) }
                if (title == "cash_booking_information" && openingField != "components") BookingContent()
            }
        }
    }
}
