package com.finance.tracker.cli

import com.finance.tracker.business.contracts.LedgerCashComponentFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryMemberFactDto
import com.finance.tracker.business.contracts.LedgerFactsDto
import com.finance.tracker.business.contracts.LedgerChangesDto
import com.finance.tracker.business.contracts.LedgerCashTransactionFactDto
import com.finance.tracker.business.contracts.LedgerSectionChangesDto
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import com.finance.tracker.client.ClientOperationFailure
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

internal const val BINDING_ORDER_INDEX = "binding_index"
internal val ledgerDeltaSections = setOf(
    LedgerSnapshotSection.CASH_TRANSACTIONS.wireName, LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS.wireName,
    LedgerSnapshotSection.CASH_ENTRIES.wireName, LedgerSnapshotSection.CASH_ENTRY_MEMBERS.wireName,
)
private val ledgerChangeJson = Json { ignoreUnknownKeys = true }

@Serializable
internal data class PendingLedgerIndex(val stamp: String, val orderedKeys: Map<String, List<String>>)

internal fun buildPendingLedgerKeys(facts: LedgerFactsDto): Map<String, List<String>> = mapOf(
    LedgerSnapshotSection.CASH_TRANSACTIONS.wireName to facts.cashTransactions.map { it.id },
    LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS.wireName to facts.cashTransactionComponents.map { it.id },
    LedgerSnapshotSection.CASH_ENTRIES.wireName to facts.cashEntries.map { it.id },
    LedgerSnapshotSection.CASH_ENTRY_MEMBERS.wireName to facts.cashEntryMembers.map { it.transactionId },
)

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

internal fun ledgerSectionChanges(section: LedgerSnapshotSection, oldText: String, patch: LedgerSectionChangesDto): Sequence<String> =
    when (section) {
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
    oldText: String, patch: LedgerSectionChangesDto, numeric: Boolean, crossinline key: (T) -> String,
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
    return result.map { value -> value ?: unchanged.next() }.also { check(!unchanged.hasNext()) }
}

internal inline fun <reified T : Any> mergeVerifiedLedgerRows(old: List<T>, patch: LedgerSectionChangesDto, numeric: Boolean,
    crossinline key: (T) -> String): List<T> {
    val prepared = validateLedgerPatch<T>(old.map(key), patch, numeric, key)
    val unchanged = old.asSequence().filter { key(it) !in prepared.touched }.iterator()
    val replacements = prepared.replacements.toMap()
    return List(prepared.finalSize) { position -> replacements[position] ?: unchanged.next() }
        .also { check(!unchanged.hasNext()) }
}

internal class ValidatedLedgerPatch<T>(
    val touched: Set<String>, val replacements: List<Pair<Int, T>>, val finalSize: Int,
)

internal inline fun <reified T : Any> validateLedgerPatch(oldKeys: List<String>, patch: LedgerSectionChangesDto, numeric: Boolean,
    crossinline key: (T) -> String): ValidatedLedgerPatch<T> {
    val current = oldKeys.toHashSet()
    if (current.size != oldKeys.size || current.any { !validLedgerKey(it, numeric) })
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
    val finalSize = oldKeys.size - touched.count(current::contains) + replacements.size
    val positions = mutableSetOf<Int>()
    if (replacements.any { (position, _) -> position !in 0 until finalSize || !positions.add(position) })
        throw ClientOperationFailure("protocol_error")
    return ValidatedLedgerPatch(touched, replacements, finalSize)
}

internal fun ledgerPendingSections(delta: LedgerChangesDto): Map<String, LedgerSectionChangesDto> {
    val sections = checkNotNull(delta.changes)
    val bySection = sections.associateBy { it.section }
    if (bySection.size != sections.size || bySection.keys.any { it !in ledgerDeltaSections } ||
        sections.sumOf { it.rows.size + it.deleted.size } > 512)
        throw ClientOperationFailure("protocol_error")
    return bySection
}

internal fun verifyPendingLedgerChanges(keys: Map<String, List<String>>, delta: LedgerChangesDto) {
    if (keys.keys != ledgerDeltaSections) throw ClientOperationFailure("local_state_unreadable")
    for ((section, patch) in ledgerPendingSections(delta)) {
        val ids = keys.getValue(section)
        when (section) {
            LedgerSnapshotSection.CASH_TRANSACTIONS.wireName ->
                validateLedgerPatch<LedgerCashTransactionFactDto>(ids, patch, true) { it.id }
            LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS.wireName ->
                validateLedgerPatch<LedgerCashComponentFactDto>(ids, patch, true) { it.id }
            LedgerSnapshotSection.CASH_ENTRIES.wireName ->
                validateLedgerPatch<LedgerCashEntryFactDto>(ids, patch, false) { it.id }
            LedgerSnapshotSection.CASH_ENTRY_MEMBERS.wireName ->
                validateLedgerPatch<LedgerCashEntryMemberFactDto>(ids, patch, true) { it.transactionId }
        }
    }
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
