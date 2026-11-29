package com.finance.tracker.client

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private const val ROWS_PER_GROUP = 64

internal class DetachedLedgerRowBuilder<T>(rowSerializer: KSerializer<T>) {
    private val serializer = ListSerializer(rowSerializer)
    private val pending = mutableListOf<T>()
    private val groups = mutableListOf<DetachedLedgerGroup<T>>()

    fun add(row: T) {
        pending.add(row)
        if (pending.size == ROWS_PER_GROUP) flush()
    }

    fun append(staged: List<DetachedLedgerGroup<T>>) {
        flush()
        groups.addAll(staged)
    }

    fun finishGroups(): List<DetachedLedgerGroup<T>> {
        flush()
        return groups
    }

    fun finish(): DetachedLedgerRows<T> = DetachedLedgerRows(finishGroups())

    private fun flush() {
        if (pending.isEmpty()) return
        val count = pending.size
        val bytes = try {
            val text = Json.encodeToString(serializer, pending)
            val encoded = text.encodeToByteArray(throwOnInvalidSequence = true)
            encoded.takeIf { encoded.decodeToString(throwOnInvalidSequence = true) == text }
        }
        catch (_: IllegalArgumentException) { null }
        catch (_: kotlin.text.CharacterCodingException) { null }
        val deferred = if (bytes == null) pending.toList() else null
        groups += DetachedLedgerGroup(count, bytes, deferred, serializer)
        pending.clear()
    }
}

internal class DetachedLedgerGroup<T>(
    val count: Int,
    private val bytes: ByteArray?,
    private val deferred: List<T>?,
    private val serializer: KSerializer<List<T>>,
) {
    var expansions: Int = 0
        private set
    val packedBytes: Int get() = bytes?.size ?: 0
    val rows: List<T> by lazy {
        expansions++
        deferred ?: Json.decodeFromString(serializer, checkNotNull(bytes).decodeToString(throwOnInvalidSequence = true))
    }

    fun initialText(): String = bytes?.decodeToString(throwOnInvalidSequence = true)
        ?: Json.encodeToString(serializer, checkNotNull(deferred))
}

internal class DetachedLedgerRows<T>(private val groups: List<DetachedLedgerGroup<T>>) : AbstractList<T>() {
    private val ends = IntArray(groups.size)
    override val size: Int

    init {
        var count = 0
        for ((index, group) in groups.withIndex()) {
            count += group.count
            ends[index] = count
        }
        size = count
    }

    override fun get(index: Int): T {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        var low = 0
        var high = ends.lastIndex
        while (low < high) {
            val mid = low + (high - low) / 2
            if (index < ends[mid]) high = mid else low = mid + 1
        }
        val start = if (low == 0) 0 else ends[low - 1]
        return groups[low].rows[index - start]
    }

    fun initialText(): Sequence<String> = sequence {
        yield("[")
        for ((index, group) in groups.withIndex()) {
            if (index != 0) yield(",")
            val text = group.initialText()
            yield(text.substring(1, text.length - 1))
        }
        yield("]")
    }

    fun statistics(): List<Int> {
        check(groups.all { it.expansions in 0..1 })
        return listOf(groups.size, groups.count { it.expansions > 0 }, groups.sumOf { it.packedBytes },
            groups.count { it.packedBytes == 0 }, groups.maxOfOrNull { it.count } ?: 0,
            groups.filter { it.expansions > 0 }.sumOf { it.count })
    }
}

/** Diagnostic-only one-shot entry, reachable from the same fetch's original Node cache writer. */
fun takeDiagnosticInitialLedgerRows(ledger: ClientStoredLedger): ((List<*>) -> Sequence<String>?)? {
    if (!ledger.diagnosticInitialPackedSave || ledger.diagnosticPackedSaveTaken) return null
    ledger.diagnosticPackedSaveTaken = true
    return { rows ->
        check(ledger.diagnosticInitialPackedSave)
        (rows as? DetachedLedgerRows<*>)?.let { packed ->
            sequence {
                for (part in packed.initialText()) {
                    check(ledger.diagnosticInitialPackedSave)
                    yield(part)
                }
            }
        }
    }
}

/** Diagnostic-only ownership counts; no data or authentication material. */
fun diagnosticLedgerRowStatistics(rows: List<*>): List<Int> =
    (rows as? DetachedLedgerRows<*>)?.statistics().orEmpty()
