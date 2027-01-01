package com.finance.tracker.presentation

import com.finance.tracker.domain.*

// 历史数据的方向与类型不一致时，保留带符号原值，不推断用户意图。
internal fun manualEntryAmounts(initial: Map<String, String>, values: Map<String, String>): String? {
    if (initial["cash_granularity"] == "aggregate" || values["cash_granularity"] == "aggregate") return null
    val original = initial["amount"] ?: return null
    when (initial["record_type"]) {
        "consumption" -> if (!original.startsWith("-")) return null
        "income" -> if (original.startsWith("-")) return null
        else -> return null
    }
    if (values["record_type"] !in setOf("consumption", "income")) return null
    return values["amount"].orEmpty().removePrefix("-").removePrefix("+")
}

internal fun updateManualEntryAmount(
    initial: Map<String, String>, next: Map<String, String>, changed: String,
): Map<String, String> {
    if (changed !in setOf("amount", "record_type", "cash_granularity")) return next
    val amount = manualEntryAmounts(initial, next) ?: return next
    val signed = when {
        amount.isBlank() -> ""
        next["record_type"] == "consumption" -> "-$amount"
        else -> amount
    }
    return next + ("amount" to signed)
}

internal val cashPublicEntryFields = setOf("category_id", "note", "counterparty", "counterparty_account", "counterparty_account_attrs")

internal fun cashEntryEditableFields(record: CashCurrentRecord): List<String> {
    if (record.state != "posted") return emptyList()
    val entry = record.entry ?: return emptyList()
    val supported = if (record.recordOrigin == "manual") cashDraftScalarFields.toSet() + "components" else cashPublicEntryFields
    return entry.editableFields.filter { it in supported }
}
internal fun CashCurrentRecord.currentFields(): StructuredObject =
    StructuredObject(fields.fields + entry?.fields?.fields.orEmpty())

internal fun cashEntryInitialValues(record: CashCurrentRecord): Map<String, String> = cashDraftInitialValues(
    record.copy(fields = record.currentFields(), editableFields = cashEntryEditableFields(record)))

internal fun cashEntryRequest(record: CashCurrentRecord, changes: Map<String, String>, timeZoneId: String,
    allocations: List<CashDraftAllocation>? = null): CashMaintenanceRequest {
    val editable = cashEntryEditableFields(record)
    val entry = record.entry
    if (entry == null || editable.isEmpty()) throw DomainFailure("field_not_editable", 0, FailureCategory.RECOVERABLE)
    val patch = cashRecordFieldPatch(editable, changes, timeZoneId, allocations)
    return CashMaintenanceRequest("edit_entry", record.transactionId, record.rowRevision, patch,
        entryId = entry.entryId, expectedEntryRevision = entry.revision)
}
