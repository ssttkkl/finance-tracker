package com.finance.tracker.cli

import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.LedgerCashComponentFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryMemberFactDto
import com.finance.tracker.business.contracts.LedgerCashTransactionFactDto
import com.finance.tracker.business.contracts.LedgerSectionChangesDto
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import com.finance.tracker.client.ClientOperationFailure
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal const val BINDING_ORDER_INDEX = "binding_index"
internal val ledgerDeltaSections = setOf(
    LedgerSnapshotSection.ACCOUNTS.wireName,
    LedgerSnapshotSection.CASH_TRANSACTIONS.wireName, LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS.wireName,
    LedgerSnapshotSection.CASH_ENTRIES.wireName, LedgerSnapshotSection.CASH_ENTRY_MEMBERS.wireName,
)
private val ledgerChangeJson = Json { ignoreUnknownKeys = true }

internal fun sourceOrderBindings(bindings: List<LedgerSourceBindingFactDto>): List<List<String>> =
    bindings.map { listOf(it.transactionId, it.sourceType, it.sourceScopeKind, it.sourceScopeKey, it.identityKind, it.identityKey) }

internal fun newLedgerSection(name: String, content: Sequence<String>): dynamic {
    val section = js("Object.create(null)")
    section.name = name
    section.cursor = {
        val parts = content.iterator()
        val next: () -> String? = { if (parts.hasNext()) parts.next() else null }
        next
    }
    return section
}

internal fun reusedLedgerSection(name: String, sourceGeneration: String): dynamic {
    val section = js("Object.create(null)")
    section.name = name
    section.sourceGeneration = sourceGeneration
    return section
}

internal fun ledgerSectionChanges(section: LedgerSnapshotSection, oldText: String, patch: LedgerSectionChangesDto,
    singleNewAccount: ((String) -> Unit)? = null): Sequence<String> =
    when (section) {
        LedgerSnapshotSection.ACCOUNTS ->
            ledgerCacheRows(mergeLedgerSection<LedgerAccountFactDto>(oldText, patch, true, singleNewAccount) { it.id })
        LedgerSnapshotSection.CASH_TRANSACTIONS ->
            ledgerCacheRows(mergeLedgerSection<LedgerCashTransactionFactDto>(oldText, patch, true) { it.id })
        LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS ->
            ledgerCacheRows(mergeLedgerSection<LedgerCashComponentFactDto>(oldText, patch, true) { it.id })
        LedgerSnapshotSection.CASH_ENTRIES ->
            ledgerCacheRows(mergeLedgerSection<LedgerCashEntryFactDto>(oldText, patch, false) { it.id })
        LedgerSnapshotSection.CASH_ENTRY_MEMBERS ->
            ledgerCacheRows(mergeLedgerSection<LedgerCashEntryMemberFactDto>(oldText, patch, true) { it.transactionId })
        else -> throw ClientOperationFailure("protocol_error")
    }

private inline fun <reified T : Any> mergeLedgerSection(
    oldText: String, patch: LedgerSectionChangesDto, numeric: Boolean,
    noinline singleNewAccount: ((String) -> Unit)? = null, crossinline key: (T) -> String,
): List<T> {
    val old = try { Json.decodeFromString<List<T>>(oldText) }
    catch (failure: SerializationException) { throw ClientOperationFailure("local_state_unreadable", cause = failure) }
    val current = old.associateBy { key(it) }
    if (current.size != old.size || current.keys.any { !validLedgerKey(it, numeric) })
        throw ClientOperationFailure("local_state_unreadable")
    val touched = mutableSetOf<String>()
    for (id in patch.deleted) if (!validLedgerKey(id, numeric) || !touched.add(id)) throw ClientOperationFailure("protocol_error")
    val replacements = patch.rows.map { row ->
        val value = try { ledgerChangeJson.decodeFromJsonElement<T>(row.value) }
        catch (failure: SerializationException) { throw ClientOperationFailure("protocol_error", cause = failure) }
        val id = key(value)
        if (!validLedgerKey(id, numeric) || !touched.add(id)) throw ClientOperationFailure("protocol_error")
        row.position to value
    }
    val unchanged = old.asSequence().filter { key(it) !in touched }.iterator()
    val finalSize = old.size - touched.count(current::containsKey) + replacements.size
    val result = MutableList<T?>(finalSize) { null }
    for ((position, value) in replacements) {
        if (position !in result.indices || result[position] != null) throw ClientOperationFailure("protocol_error")
        result[position] = value
    }
    val merged = result.map { value -> value ?: unchanged.next() }
    check(!unchanged.hasNext())
    if (singleNewAccount != null && patch.deleted.isEmpty() && replacements.size == 1) {
        val id = key(replacements.single().second)
        if (id !in current) singleNewAccount(id)
    }
    return merged
}

private fun validLedgerKey(value: String, numeric: Boolean): Boolean {
    if (numeric) return value.toLongOrNull()?.toString() == value
    // PostgreSQL varchar counts Unicode characters, while Kotlin/JS indexes UTF-16 code units.
    var characters = 0
    var expectsLowSurrogate = false
    for (character in value) {
        if (expectsLowSurrogate) {
            if (!character.isLowSurrogate()) return false
            expectsLowSurrogate = false
        } else {
            if (character == '\u0000' || character.isLowSurrogate() || ++characters > 64) return false
            expectsLowSurrogate = character.isHighSurrogate()
        }
    }
    return !expectsLowSurrogate
}
