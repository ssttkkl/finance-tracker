package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlin.time.Instant

/** Normalize financial input for persistence; references, permissions and final graph still require validation. */
fun normalizeCashWriteSetFinancialValues(changes: CashWriteSetDto): CashWriteSetDto =
    normalizeCashWriteSetFinancialValues(changes, retainCanonicalRows = false)

private fun normalizeCashWriteSetFinancialValues(changes: CashWriteSetDto, retainCanonicalRows: Boolean): CashWriteSetDto {
    val transactions = changes.transactions.mapFinancialRows(retainCanonicalRows) { index, row ->
        normalizeWriteTransaction(row, "transactions[$index]", retainCanonicalRows)
    }
    val relations = changes.relations.mapFinancialRows(retainCanonicalRows) { index, edge ->
        val amount = requireNotNull(normalizeWriteAmount(edge.appliedAmount, "relations[$index].applied_amount"))
        if (retainCanonicalRows && amount == edge.appliedAmount) edge else edge.copy(appliedAmount = amount)
    }
    if (retainCanonicalRows && transactions === changes.transactions && relations === changes.relations) return changes
    return changes.copy(transactions = transactions, relations = relations)
}

private inline fun <T : Any> List<T>.mapFinancialRows(retainCanonicalRows: Boolean, normalize: (Int, T) -> T): List<T> {
    if (!retainCanonicalRows) return mapIndexed(normalize)
    var changed: MutableList<T>? = null
    for ((index, original) in withIndex()) {
        val normalized = normalize(index, original)
        if (changed == null && normalized !== original) {
            changed = ArrayList<T>(size).apply { addAll(this@mapFinancialRows.subList(0, index)) }
        }
        changed?.add(normalized)
    }
    return changed ?: this
}

/** Financial validation for one synchronous local entry build with exclusively owned input rows.
 * The builder leaves financial fields and collection contents in place. Each stage still validates its references.
 */
internal class CashWriteSetFinancialValidation {
    private class Checked(input: CashWriteSetDto, normalized: CashWriteSetDto) {
        val transactions = input.transactions
        val relations = input.relations
        val normalizedTransactions = normalized.transactions
        val normalizedRelations = normalized.relations
    }

    private var checked: Checked? = null

    fun normalize(changes: CashWriteSetDto): CashWriteSetDto {
        val previous = checked
        if (previous == null) {
            val normalized = normalizeCashWriteSetFinancialValues(changes, retainCanonicalRows = true)
            checked = Checked(changes, normalized)
            return normalized
        }
        if (changes.relations !== previous.relations || changes.transactions.size != previous.transactions.size)
            return normalizeCashWriteSetFinancialValues(changes)

        // Entry coalescing may replace entry edits, but preserves the financial values and components of each input row.
        val transactions = if (changes.transactions === previous.transactions) previous.normalizedTransactions else {
            val inputs = previous.transactions.iterator()
            val outputs = previous.normalizedTransactions.iterator()
            changes.transactions.mapFinancialRows(retainCanonicalRows = true) { _, row ->
                val original = inputs.next()
                val validated = outputs.next()
                if (row.values !== original.values || row.components !== original.components)
                    return normalizeCashWriteSetFinancialValues(changes)
                when {
                    row === original -> validated
                    row.values === validated.values && row.components === validated.components -> row
                    else -> row.copy(values = validated.values, components = validated.components)
                }
            }
        }
        if (transactions === changes.transactions && previous.normalizedRelations === changes.relations) return changes
        return changes.copy(transactions = transactions, relations = previous.normalizedRelations)
    }
}

private fun normalizeWriteAmount(value: String?, path: String): String? =
    (normalizeWriteField("amount", value, path) as CashAmount?)?.let { localCashStoredDecimalText(it.toString()) }

private fun normalizeWriteField(field: String, value: Any?, path: String): Any? = try {
    LocalCashRecordValues.normalize(field, value)
} catch (_: InvalidCashValue) {
    throw CashPolicyError("invalid_field", listOf(path))
}

private fun normalizeWriteTransaction(row: CashTransactionWriteDto, path: String, retainCanonicalRows: Boolean): CashTransactionWriteDto {
    val value = row.values
    fun field(name: String, raw: Any?) = normalizeWriteField(name, raw, "$path.values.$name")
    val amount = normalizeWriteAmount(value.amount, "$path.values.amount")
    val currency = field("currency", value.currency) as String?
    val occurredAt = (field("occurred_at", value.occurredAt) as Instant?)?.let(::formatPythonCashTimestamp)
    field("account_id", value.accountId)
    field("cash_granularity", value.cashGranularity)
    val components = row.components.mapFinancialRows(retainCanonicalRows) { index, part ->
        val componentPath = "$path.components[$index]"
        normalizeWriteField("account_id", part.accountId, "$componentPath.account_id")
        normalizeWriteField("currency", part.currency, "$componentPath.currency")
        if (!Regex("0|[1-9][0-9]*").matches(part.ordinal) || part.ordinal.toLongOrNull()?.let { it <= Int.MAX_VALUE } != true) {
            throw CashPolicyError("invalid_field", listOf("$componentPath.ordinal"))
        }
        val componentAmount = normalizeWriteAmount(part.amount, "$componentPath.amount")
        if (retainCanonicalRows && componentAmount == part.amount) part else part.copy(amount = componentAmount)
    }
    val record = mapOf(
        "state" to value.state, "record_origin" to value.recordOrigin,
        "record_type" to value.recordType, "record_subtype" to value.recordSubtype,
        "amount" to amount, "currency" to currency, "occurred_at" to occurredAt,
        "account_id" to value.accountId, "cash_granularity" to value.cashGranularity,
        "components" to components.map { part -> mapOf(
            "account_id" to part.accountId, "amount" to part.amount, "currency" to part.currency,
            "ordinal" to SourceJsonInteger(part.ordinal.toInt()),
        ) },
    )
    try {
        if (value.state == "posted") LocalCashRecordValues.validateForPosting(record)
        else {
            LocalCashRecordValues.prepare(record, emptyMap<String, Any?>(), emptySet())
            LocalCashRecordValues.validateConsistency(record)
        }
    } catch (failure: CashPolicyError) {
        throw CashPolicyError(failure.code, failure.fields.map { if (it == "components") "$path.components" else "$path.values.$it" })
    }
    val unchanged = retainCanonicalRows && amount == value.amount && currency == value.currency && occurredAt == value.occurredAt
    if (unchanged && components === row.components) return row
    val values = if (unchanged) value else value.copy(amount = amount, currency = currency, occurredAt = occurredAt)
    return row.copy(values = values, components = components)
}
