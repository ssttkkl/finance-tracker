package com.finance.tracker.backend

import java.nio.ByteBuffer
import java.nio.CharBuffer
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

internal fun cashWriteSetByteRanges(bytes: ByteArray): CashImportWriteSetUpload? {
    val scan = FrozenWriteSetBoundaries(bytes)
    return try {
        val layout = scan.layout()
        val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        var scratch: CharBuffer? = null
        fun value(start: Int, end: Int, depth: Int): kotlinx.serialization.json.JsonElement {
            val length = end - start
            val previous = scratch
            val characters = if (previous != null && length <= previous.capacity()) {
                previous
            } else {
                if (length > maximumRowBytes) throw ByteRangeMismatch
                // UTF-8 produces at most one UTF-16 unit per input byte.
                val capacity = maxOf(length, (previous?.capacity() ?: 0) * 2).coerceAtMost(maximumRowBytes)
                CharBuffer.allocate(capacity).also { scratch = it }
            }
            characters.clear()
            decoder.reset()
            val decoded = decoder.decode(ByteBuffer.wrap(bytes, start, length), characters, true)
            if (!decoded.isUnderflow) decoded.throwException()
            val flushed = decoder.flush(characters)
            if (!flushed.isUnderflow) flushed.throwException()
            characters.flip()
            return exactCashWriteSetJson(characters, depth)
        }

        val base = value(layout.base.start, layout.base.end, 1) as? JsonPrimitive ?: return null
        val rules = value(layout.rules.start, layout.rules.end, 1) as? JsonPrimitive ?: return null
        if (!base.isString || !rules.isString) return null

        val digest = CashWriteSetCanonicalDigest(CashImportProtocol.MAX_PLAN_INPUT_BYTES)
        digest.append("{")
        digest.quoted("base_ledger_seq")
        digest.append(":")
        digest.quoted(base.content)
        digest.append(",")
        digest.quoted("changes")
        digest.append(":{")
        digestChangesOrder.forEachIndexed { index, name ->
            val array = layout.arrays.getValue(name)
            if (index > 0) digest.append(",")
            digest.quoted(name)
            digest.append(":[")
            scan.seek(array.start + 1)
            repeat(array.rows) { ordinal ->
                if (ordinal > 0) {
                    scan.requireLiteral(",")
                    digest.append(",")
                }
                val start = scan.offset
                scan.row()
                val row = value(start, scan.offset, 3) as? JsonObject ?: return null
                appendCanonicalCashWriteSetValue(row, digest, depth = 3)
            }
            scan.requireLiteral("]")
            if (scan.offset != array.end) return null
            digest.append("]")
        }
        digest.append("},")
        digest.quoted("rules_version")
        digest.append(":")
        digest.quoted(rules.content)
        digest.append("}")
        CashImportWriteSetUpload(bytes, digest.finish(), base.content, rules.content)
    } catch (_: ByteRangeMismatch) {
        null
    } catch (_: CharacterCodingException) {
        null
    } catch (_: CategoryFailure) {
        null
    } catch (_: CashWriteSetSubmissionFailure) {
        // Re-run the original parse before reporting a canonical error. A later syntax error may win.
        null
    }
}

private data class ByteSlice(val start: Int, val end: Int)
private data class FrozenArray(val start: Int, val end: Int, val rows: Int)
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
            if (peek() != ']'.code) {
                do {
                    if (rows > 0) requireLiteral(",")
                    row()
                    rows++
                } while (peek() == ','.code)
            }
            requireLiteral("]")
            arrays[name] = FrozenArray(start, offset, rows)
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
