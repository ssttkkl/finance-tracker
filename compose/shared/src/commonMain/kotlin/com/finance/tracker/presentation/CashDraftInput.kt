package com.finance.tracker.presentation

import com.finance.tracker.core.formatLocalDateTime
import com.finance.tracker.domain.*

internal val cashDraftScalarFields = listOf("amount", "currency", "occurred_at", "cash_granularity", "account_id", "record_type", "record_subtype", "category_id", "counterparty", "counterparty_account", "counterparty_account_attrs", "note")

internal data class CashDraftEdit(
    val dirty: Boolean = false,
    val patch: StructuredObject? = StructuredObject(emptyMap()),
    val missingFields: List<String> = emptyList(),
    val errorCode: String? = null,
    val fieldErrors: List<CashFormError> = emptyList(),
) {
    val hasChanges: Boolean get() = dirty || patch?.fields?.isNotEmpty() == true
}

internal fun cashDraftEdit(
    record: CashCurrentRecord, values: Map<String, String>, changes: Map<String, String>,
    allocationChanges: List<CashDraftAllocation>?, accounts: List<Account>, zone: String, dirty: Boolean,
): CashDraftEdit {
    val parts = allocationChanges ?: record.knownDraftAllocations()
    val missing = draftMissingFields(values, parts, changes.keys)
    val errors = buildList {
        addAll(validateCashScalarChanges(changes, zone))
        validateCashAllocation(parts.orEmpty())?.let(::add)
    }
    if (errors.isNotEmpty()) return CashDraftEdit(dirty, null, missing, fieldErrors = errors)
    val patch = try {
        cashDraftPatch(record, changes, zone, allocationChanges).also { validateCashDraftFinancialPatch(record, it, accounts) }
    } catch (failure: DomainFailure) {
        val field = cashFieldErrorKeyFor(failure.code, split = values["cash_granularity"] == "aggregate")
        return CashDraftEdit(dirty, null, missing, failure.code, listOfNotNull(field?.let { CashFormError(it.field, it.messageKey) }))
    }
    return CashDraftEdit(dirty, patch, missing)
}

private val linkedPaymentFields = setOf("account_id", "amount", "currency")

// 只提示表单缺项。金额、币种、账户资格和能否转正式仍走保存校验。
internal fun draftMissingFields(
    values: Map<String, String>, parts: List<CashDraftAllocation>?, changed: Set<String> = emptySet(),
): List<String> = buildList {
    val split = values["cash_granularity"] == "aggregate"
    val type = if (values["record_type"].isNullOrBlank()) "record_type" else "record_subtype"
    for (field in listOf("amount", "currency", "occurred_at", type)) {
        if (values[field]?.isBlank() == true) add(field)
    }
    if (split) {
        // 未返回分摊明细时，不能据此断定各项都为空。
        if (parts == null) return@buildList
        if (parts.isEmpty() || parts.any { it.accountId.isBlank() }) add("account_id")
        if (parts.isEmpty() || parts.any { it.amount.isBlank() }) add("components")
        if ("currency" !in this && parts.any { it.currency.isBlank() }) add("currency")
    } else {
        if (values["account_id"]?.isBlank() == true) add("account_id")
        if (values["cash_granularity"] != "atomic" || parts == null) return@buildList
        // 单笔只同步修改过的主字段。没有支付项时，任一联动字段的修改会用主字段新建支付项。
        if (parts.isEmpty()) {
            if (!values["account_id"].isNullOrBlank() && changed.none { it in linkedPaymentFields }) add("components.account_id")
        } else {
            fun checkPart(field: String, value: String) {
                if (field !in changed && value.isBlank() && !values[field].isNullOrBlank()) add("components.$field")
            }
            val part = parts.singleOrNull() ?: return@buildList
            checkPart("account_id", part.accountId)
            checkPart("amount", part.amount)
            checkPart("currency", part.currency)
        }
    }
}

internal data class CashDraftAllocation(val componentId: String?, val ordinal: Int, val accountId: String, val amount: String, val currency: String)
internal data class CashDraftAllocationInput(val parts: List<CashDraftAllocation>, val singleChosen: Boolean = false) {
    fun switchMode() = copy(singleChosen = false)
    fun changeParts(value: List<CashDraftAllocation>) = copy(parts = value, singleChosen = false)
    fun chooseSingle() = copy(singleChosen = true)
    fun patchParts(split: Boolean, values: Map<String, String>, initial: List<CashDraftAllocation>): List<CashDraftAllocation>? =
        when {
            split -> parts
            singleChosen -> cashDraftSingleAllocation(values, initial)
            else -> initial
        }.takeIf { it != initial }
}

internal fun CashCurrentRecord.knownDraftAllocations(): List<CashDraftAllocation>? =
    if (fields.fields["components"] is StructuredArray) cashRecordInitialAllocations(fields) else null

internal fun cashDraftInitialAllocations(record: CashCurrentRecord): List<CashDraftAllocation> = record.knownDraftAllocations().orEmpty()

internal fun cashRecordInitialAllocations(fields: StructuredObject): List<CashDraftAllocation> =
    (fields.fields["components"] as? StructuredArray)?.values.orEmpty().mapIndexed { index, value ->
        val fields = (value as? StructuredObject)?.fields.orEmpty()
        CashDraftAllocation(fields["component_id"].cashText(), fields["ordinal"].cashText()?.toIntOrNull() ?: index,
            fields["account_id"].cashText().orEmpty(), fields["amount"].cashText().orEmpty(), fields["currency"].cashText().orEmpty())
    }

internal fun cashDraftSingleAllocation(values: Map<String, String>, existing: List<CashDraftAllocation>): List<CashDraftAllocation> =
    listOf(CashDraftAllocation(existing.firstOrNull()?.componentId, existing.firstOrNull()?.ordinal ?: 0,
        values["account_id"].orEmpty(), values["amount"].orEmpty(), values["currency"].orEmpty()))

internal fun cashDraftSingleAllocationMatches(values: Map<String, String>, allocations: List<CashDraftAllocation>): Boolean {
    val part = allocations.singleOrNull() ?: return false
    return part.accountId == values["account_id"].orEmpty() && part.currency == values["currency"].orEmpty() &&
        (part.amount == values["amount"].orEmpty() || displayDecimalCompare(part.amount, values["amount"]) == 0)
}

internal fun LedgerOptions.draftSubtype(type: String?, current: String? = null): String {
    val choices = recordTypes.firstOrNull { it.value == type }?.subtypes.orEmpty()
    return current?.takeIf { value -> choices.any { it.value == value } } ?: choices.singleOrNull()?.value.orEmpty()
}

internal fun Map<String, String>.withDraftSubtype(options: LedgerOptions): Map<String, String> {
    if (get("record_subtype") != "") return this
    val subtype = options.draftSubtype(get("record_type"))
    return if (subtype.isBlank()) this else this + ("record_subtype" to subtype)
}

internal fun cashDraftInitialValues(record: CashCurrentRecord): Map<String, String> = cashRecordInitialValues(record.fields, record.editableFields)

internal fun cashRecordInitialValues(fields: StructuredObject, editableFields: List<String>): Map<String, String> = cashDraftScalarFields.filter { it in editableFields }.associateWith { field ->
    val value = fields.fields[field]
    when (field) {
        "occurred_at" -> value.cashText()?.let { formatLocalDateTime(it).replace(' ', 'T') }.orEmpty()
        "counterparty_account_attrs" -> (value as? StructuredArray)?.values.orEmpty().mapNotNull { it.cashText() }.joinToString(",")
        else -> value.cashText().orEmpty()
    }
}

internal fun cashDraftPatch(record: CashCurrentRecord, changes: Map<String, String>, timeZoneId: String, allocations: List<CashDraftAllocation>? = null): StructuredObject {
    if (record.state != "draft") throw DomainFailure("draft_required", 0, FailureCategory.RECOVERABLE)
    return cashRecordFieldPatch(record.editableFields, changes, timeZoneId, allocations)
}

internal fun validateCashDraftFinancialPatch(record: CashCurrentRecord, patch: StructuredObject, accounts: List<Account>) {
    var checked = patch
    val fields = record.fields.fields + patch.fields
    val parts = (fields["components"] as? StructuredArray)?.values.orEmpty()
    val linked = patch.fields.keys.intersect(linkedPaymentFields)
    if (linked.isNotEmpty() && "components" !in patch.fields && fields["cash_granularity"].cashText() != "aggregate" && parts.size <= 1) {
        val part = (parts.singleOrNull() as? StructuredObject)?.fields.orEmpty()
        val effective = part + linked.associateWith { fields[it] ?: StructuredNull }
        checked = StructuredObject(patch.fields + ("components" to StructuredArray(listOf(StructuredObject(effective)))))
    }
    validateCashImportFinancialPatch(record.fields, checked, accounts)
}

internal fun validateCashImportFinancialPatch(original: StructuredObject, patch: StructuredObject, accounts: List<Account>) {
    if (original.fields["cash_granularity"].cashText() != "aggregate" &&
        patch.fields.keys.none { it in setOf("amount", "currency", "account_id", "cash_granularity", "components") }) return
    fun invalid(): Nothing = throw DomainFailure("invalid_allocation", 0, FailureCategory.RECOVERABLE)
    val fields = original.fields + patch.fields
    val amount = fields["amount"].cashText()?.takeIf(::isExactDecimalString)
    val currency = fields["currency"].cashText().orEmpty()
    val accountId = fields["account_id"].cashText().orEmpty()
    val parts = cashRecordInitialAllocations(StructuredObject(fields))
    val selected = buildList {
        if ("account_id" in patch.fields || "currency" in patch.fields) add(accountId to currency)
        if ("components" in patch.fields || "currency" in patch.fields) addAll(parts.map { it.accountId to it.currency })
    }
    selected.filter { it.first.isNotEmpty() }.forEach { (id, code) ->
        val account = accounts.firstOrNull { it.id.toString() == id && it.active && it.type in setOf("cash", "loan", "lend") }
        if (account == null || code.isNotEmpty() && code !in account.currencies.orEmpty())
            throw DomainFailure("account_changed", 0, FailureCategory.RECOVERABLE)
    }
    if (parts.map { it.ordinal }.distinct().size != parts.size) invalid()
    val split = fields["cash_granularity"].cashText() == "aggregate"
    if (split && accountId.isNotEmpty()) invalid()
    if (!split && accountId.isNotEmpty() && parts.isNotEmpty() &&
        (parts.size != 1 || parts.single().accountId.isNotEmpty() && parts.single().accountId != accountId)) invalid()
    if (currency.isNotEmpty() && parts.any { it.currency.isNotEmpty() && it.currency != currency }) invalid()
    if (amount != null) {
        val sign = displayDecimalSign(amount)!!
        if (parts.any { part -> displayDecimalSign(part.amount)?.let { it != 0 && it != sign } == true }) invalid()
        if (parts.isNotEmpty()) {
            val known = parts.filter { it.amount.isNotBlank() }
            val total = known.fold("0") { sum, part -> displayDecimalAdd(sum, part.amount) ?: invalid() }
            val compared = displayDecimalCompare(displayDecimalAbs(total), displayDecimalAbs(amount)) ?: invalid()
            if (compared > 0 || known.size == parts.size && compared != 0) invalid()
        }
    }
}

internal fun cashRecordFieldPatch(editableFields: List<String>, changes: Map<String, String>, timeZoneId: String,
    allocations: List<CashDraftAllocation>? = null): StructuredObject {
    fun invalid(code: String): Nothing = throw DomainFailure(code, 0, FailureCategory.RECOVERABLE)
    if (changes.keys.any { it !in editableFields || it !in cashDraftScalarFields }) invalid("field_not_editable")
    val patch = changes.mapValues { (field, text) ->
        when (field) {
            "occurred_at" -> if (text.isEmpty()) StructuredNull else StructuredText(cashInstantForLocalDateTime(text, timeZoneId) ?: invalid("invalid_datetime"))
            "amount" -> if (text.isEmpty()) StructuredNull else {
                if (!isExactDecimalString(text)) invalid("invalid_amount")
                StructuredText(text)
            }
            "currency" -> if (text.isEmpty()) StructuredNull else { if (!Regex("[A-Z]{3}").matches(text)) invalid("invalid_currency"); StructuredText(text) }
            "cash_granularity" -> { if (text !in setOf("atomic", "aggregate")) invalid("invalid_field"); StructuredText(text) }
            "account_id", "category_id", "record_type", "record_subtype" -> text.takeIf { it.isNotEmpty() }?.let(::StructuredText) ?: StructuredNull
            "counterparty_account_attrs" -> StructuredArray(text.split(',').filter { it.isNotEmpty() }.map(::StructuredText))
            else -> StructuredText(text)
        }
    }.toMutableMap()
    if (allocations != null) {
        if ("components" !in editableFields) invalid("field_not_editable")
        patch["components"] = StructuredArray(allocations.map { part ->
            if (part.amount.isNotEmpty() && !isExactDecimalString(part.amount)) invalid("invalid_amount")
            if (part.currency.isNotEmpty() && !Regex("[A-Z]{3}").matches(part.currency)) invalid("invalid_currency")
            if (part.ordinal < 0) invalid("invalid_field")
            StructuredObject(buildMap {
                part.componentId?.let { put("component_id", StructuredText(it)) }
                put("ordinal", StructuredNumber(part.ordinal.toString()))
                put("account_id", part.accountId.takeIf { it.isNotEmpty() }?.let(::StructuredText) ?: StructuredNull)
                put("amount", part.amount.takeIf { it.isNotEmpty() }?.let(::StructuredText) ?: StructuredNull)
                put("currency", part.currency.takeIf { it.isNotEmpty() }?.let(::StructuredText) ?: StructuredNull)
            })
        })
    }
    return StructuredObject(patch)
}
