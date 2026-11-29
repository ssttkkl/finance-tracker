package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashProjectionTransaction
import com.finance.tracker.business.contracts.LedgerCashTransactionFactDto
import com.finance.tracker.business.contracts.ScalarCashProjectionTransaction
import kotlin.text.CharacterCodingException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val CASH_TRANSACTION_GROUP_ROWS = 64
private val transactionListSerializer = ListSerializer(LedgerCashTransactionFactDto.serializer())

/** Isolated first-read probe. The owning CLI call is the only reader of this complete temporary view. */
class DiagnosticCashTransactions(private val retainComplete: Boolean) {
    private val pending = mutableListOf<LedgerCashTransactionFactDto>()
    private val groups = mutableListOf<CanonicalGroup>()
    private val retained = mutableListOf<LedgerCashTransactionFactDto>()
    private val scalar = mutableListOf<CashProjectionTransaction>()
    private var completed: List<LedgerCashTransactionFactDto>? = null
    private var publishing = false
    private var consumed = false

    internal val appendOnly = object : AbstractMutableList<LedgerCashTransactionFactDto>() {
        override val size get() = scalar.size
        override fun add(index: Int, element: LedgerCashTransactionFactDto) {
            check(index == size && completed == null)
            scalar += ScalarCashProjectionTransaction(element)
            if (retainComplete) retained += element
            pending += element
            if (pending.size == CASH_TRANSACTION_GROUP_ROWS) flush()
        }

        override fun get(index: Int): LedgerCashTransactionFactDto = error("append-only transaction input")
        override fun removeAt(index: Int): LedgerCashTransactionFactDto = error("append-only transaction input")
        override fun set(index: Int, element: LedgerCashTransactionFactDto): LedgerCashTransactionFactDto =
            error("append-only transaction input")
    }

    internal fun finish(): List<LedgerCashTransactionFactDto> {
        check(completed == null)
        flush()
        return (if (retainComplete) retained else object : AbstractList<LedgerCashTransactionFactDto>() {
            override val size get() = scalar.size
            override fun get(index: Int): LedgerCashTransactionFactDto {
                if (index !in indices) throw IndexOutOfBoundsException(index.toString())
                return groups[index / CASH_TRANSACTION_GROUP_ROWS].rows()[index % CASH_TRANSACTION_GROUP_ROWS]
            }
        }).also { completed = it }
    }

    fun projectionRows(rows: List<LedgerCashTransactionFactDto>): List<CashProjectionTransaction>? =
        scalar.takeIf { completed === rows }

    fun publishOnce(
        rows: List<LedgerCashTransactionFactDto>,
        publish: (Sequence<String>?) -> Boolean,
    ): Boolean {
        if (completed !== rows) return publish(null)
        check(!consumed)
        consumed = true
        publishing = true
        try {
            return publish(sequence {
                check(publishing)
                yield("[")
                for ((index, group) in groups.withIndex()) {
                    check(publishing)
                    if (index > 0) yield(",")
                    val text = group.text()
                    yield(text.substring(1, text.length - 1))
                }
                yield("]")
            })
        } finally {
            publishing = false
        }
    }

    fun packedStats(): List<Int> =
        listOf(scalar.size, retained.size, groups.size, groups.sumOf { it.packedBytes }, groups.sumOf { it.deferredRows },
            groups.sumOf { it.expandedRows })

    private fun flush() {
        if (pending.isEmpty()) return
        val bytes = if (pending.isSafeForEarlyEncoding()) try {
            val text = Json.encodeToString(transactionListSerializer, pending)
            text.encodeToByteArray(throwOnInvalidSequence = true)
                .takeIf { it.decodeToString(throwOnInvalidSequence = true) == text }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        } else null
        groups += CanonicalGroup(bytes, if (bytes == null) pending.toList() else null)
        pending.clear()
    }
}

private class CanonicalGroup(private val bytes: ByteArray?, private val fallback: List<LedgerCashTransactionFactDto>?) {
    private var expanded: List<LedgerCashTransactionFactDto>? = null
    val packedBytes get() = bytes?.size ?: 0
    val deferredRows get() = fallback?.size ?: 0
    val expandedRows get() = expanded?.size ?: 0

    fun text(): String = bytes?.decodeToString(throwOnInvalidSequence = true)
        ?: Json.encodeToString(transactionListSerializer, checkNotNull(fallback))

    fun rows(): List<LedgerCashTransactionFactDto> = fallback ?: expanded
        ?: Json.decodeFromString(transactionListSerializer, text()).also { expanded = it }
}

/** Substantial and deep rows keep their original objects until the normal writer consumes their group. */
private fun List<LedgerCashTransactionFactDto>.isSafeForEarlyEncoding(): Boolean {
    var remaining = 256 * 1024
    fun consume(count: Int): Boolean {
        if (count >= remaining) return false
        remaining -= count
        return true
    }
    fun walk(element: JsonElement, depth: Int): Boolean {
        if (depth > 32 || !consume(8)) return false
        return when (element) {
            is JsonObject -> element.all { (key, value) -> consume(key.length) && walk(value, depth + 1) }
            is JsonArray -> element.all { walk(it, depth + 1) }
            is JsonPrimitive -> consume(element.content.length)
        }
    }
    return all { row ->
        listOf(row.id, row.accountId, row.state, row.recordOrigin, row.manualTransferId, row.rowRevision, row.cashGranularity,
            row.sourceType, row.recordId, row.sourceFingerprint, row.occurredAt, row.amount, row.currency, row.counterparty,
            row.counterpartyAccount, row.note, row.categoryId, row.recordType, row.recordSubtype, row.createdAt, row.deletedAt,
            row.deletedBy, row.deleteReason).all { consume(it?.length ?: 0) } &&
            walk(row.sourcePayload, 0) && walk(row.relationMetadata, 0) && walk(row.manualOverrides, 0) &&
            walk(row.counterpartyAccountAttrs, 0)
    }
}
