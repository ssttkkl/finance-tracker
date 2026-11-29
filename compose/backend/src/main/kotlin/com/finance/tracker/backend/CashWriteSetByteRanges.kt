package com.finance.tracker.backend

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val frozenChangesOrder = listOf(
    "transactions", "deleted_transactions", "relations", "relation_groups", "issues", "resolved_issues",
    "issue_resolutions", "entries", "entry_dependencies", "source_bindings", "source_empty_pages",
    "statement_account_mappings", "entry_split_choices",
)
private val digestChangesOrder = frozenChangesOrder.sorted()
private const val maximumHeaderBytes = 512
private const val maximumRowBytes = 256 * 1024

internal class CashWriteSetByteRangeTimings {
    var prescanNanos = 0L
    var rescanNanos = 0L
    var utf8Nanos = 0L
    var rowDomNanos = 0L
    var digestNanos = 0L
    var rows = 0
    var maximumRowBytes = 0
}

internal fun cashWriteSetByteRanges(
    bytes: ByteArray,
    timings: CashWriteSetByteRangeTimings? = null,
    digest: CashWriteSetCanonicalDigest = CashWriteSetCanonicalDigest(CashImportProtocol.MAX_PLAN_INPUT_BYTES),
): CashImportWriteSetUpload? {
    val scan = FrozenWriteSetBoundaries(bytes)
    val layout = try {
        byteRangePhase(timings != null, { timings?.prescanNanos = it }) { scan.layout() }
    } catch (_: ByteRangeMismatch) { return null }
    val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    fun value(start: Int, end: Int, depth: Int): kotlinx.serialization.json.JsonElement {
        val text = byteRangePhase(timings != null, { timings?.utf8Nanos = timings?.utf8Nanos?.plus(it) ?: 0L }) {
            decoder.decode(ByteBuffer.wrap(bytes, start, end - start))
        }
        return byteRangePhase(timings != null, { timings?.rowDomNanos = timings?.rowDomNanos?.plus(it) ?: 0L }) {
            exactCashWriteSetJson(text, depth)
        }
    }

    return try {
        val base = value(layout.base.start, layout.base.end, 1) as? JsonPrimitive ?: return null
        val rules = value(layout.rules.start, layout.rules.end, 1) as? JsonPrimitive ?: return null
        if (!base.isString || !rules.isString) return null
        fun emit(write: () -> Unit) = byteRangePhase(timings != null, {
            timings?.digestNanos = timings?.digestNanos?.plus(it) ?: 0L
        }, write)
        emit {
            digest.append("{")
            digest.quoted("base_ledger_seq"); digest.append(":"); digest.quoted(base.content)
            digest.append(","); digest.quoted("changes"); digest.append(":{")
        }
        digestChangesOrder.forEachIndexed { index, name ->
            val array = layout.arrays.getValue(name)
            emit {
                if (index > 0) digest.append(",")
                digest.quoted(name); digest.append(":[")
            }
            scan.seek(array.start + 1)
            repeat(array.rows) { ordinal ->
                if (ordinal > 0) scan.requireLiteral(",")
                val start = scan.offset
                byteRangePhase(timings != null, { timings?.rescanNanos = timings?.rescanNanos?.plus(it) ?: 0L }) {
                    scan.row()
                }
                val row = value(start, scan.offset, 3) as? JsonObject ?: return null
                emit {
                    if (ordinal > 0) digest.append(",")
                    appendCanonicalCashWriteSetValue(row, digest, depth = 3)
                }
            }
            scan.requireLiteral("]")
            check(scan.offset == array.end)
            emit { digest.append("]") }
            if (timings != null) {
                timings.rows += array.rows
                timings.maximumRowBytes = maxOf(timings.maximumRowBytes, array.maximumWidth)
            }
        }
        emit {
            digest.append("},"); digest.quoted("rules_version"); digest.append(":"); digest.quoted(rules.content)
            digest.append("}")
        }
        val hash = byteRangePhase(timings != null, {
            timings?.digestNanos = timings?.digestNanos?.plus(it) ?: 0L
        }) { digest.finish() }
        CashImportWriteSetUpload(bytes, hash, base.content, rules.content)
    } catch (_: ByteRangeMismatch) {
        null
    } catch (_: CharacterCodingException) {
        null
    } catch (_: CategoryFailure) {
        null
    } catch (_: CashWriteSetSubmissionFailure) {
        null
    }
}

private inline fun <T> byteRangePhase(active: Boolean, record: (Long) -> Unit, block: () -> T): T {
    if (!active) return block()
    val start = System.nanoTime()
    try { return block() } finally { record(System.nanoTime() - start) }
}

private data class ByteSlice(val start: Int, val end: Int)
private data class FrozenArray(val start: Int, val end: Int, val rows: Int, val maximumWidth: Int)
private data class FrozenWriteSetLayout(val base: ByteSlice, val rules: ByteSlice, val arrays: Map<String, FrozenArray>)

private object ByteRangeMismatch : RuntimeException(null, null, false, false)

/** Locates slices for one writer shape. The ordinary parser validates the contents of every slice. */
private class FrozenWriteSetBoundaries(private val bytes: ByteArray) {
    private val closes = IntArray(129)
    var offset = 0
        private set

    fun layout(): FrozenWriteSetLayout {
        requireLiteral("{\"base_ledger_seq\":")
        val base = header()
        requireLiteral(",\"rules_version\":")
        val rules = header()
        requireLiteral(",\"changes\":{")
        val arrays = linkedMapOf<String, FrozenArray>()
        frozenChangesOrder.forEachIndexed { index, name ->
            if (index > 0) requireLiteral(",")
            requireLiteral("\"$name\":")
            val start = offset
            requireLiteral("[")
            var rows = 0
            var width = 0
            if (peek() != ']'.code) {
                do {
                    if (rows > 0) requireLiteral(",")
                    val item = offset
                    row()
                    width = maxOf(width, offset - item)
                    rows++
                } while (peek() == ','.code)
            }
            requireLiteral("]")
            arrays[name] = FrozenArray(start, offset, rows, width)
        }
        requireLiteral("}}")
        if (offset != bytes.size) throw ByteRangeMismatch
        return FrozenWriteSetLayout(base, rules, arrays)
    }

    fun seek(next: Int) { offset = next }

    private fun header(): ByteSlice {
        val start = offset
        requireLiteral("\"")
        string(start + minOf(maximumHeaderBytes, bytes.size - start))
        return ByteSlice(start, offset)
    }

    fun row() {
        val end = offset + minOf(maximumRowBytes, bytes.size - offset)
        requireLiteral("{")
        var nesting = 1
        closes[0] = '}'.code
        while (offset < end) {
            when (val byte = next(end)) {
                '"'.code -> string(end)
                '{'.code, '['.code -> {
                    if (nesting == closes.size) throw ByteRangeMismatch
                    closes[nesting++] = if (byte == '{'.code) '}'.code else ']'.code
                }
                '}'.code, ']'.code -> {
                    if (byte != closes[--nesting]) throw ByteRangeMismatch
                    if (nesting == 0) return
                }
            }
        }
        throw ByteRangeMismatch
    }

    private fun string(end: Int) {
        while (offset < end) {
            when (next(end)) {
                '"'.code -> return
                '\\'.code -> next(end)
            }
        }
        throw ByteRangeMismatch
    }

    fun requireLiteral(text: String) {
        for (character in text) if (next(bytes.size) != character.code) throw ByteRangeMismatch
    }

    private fun peek(): Int = bytes.getOrNull(offset)?.toInt() ?: throw ByteRangeMismatch
    private fun next(end: Int): Int = if (offset < end) bytes[offset++].toInt() else throw ByteRangeMismatch
}
