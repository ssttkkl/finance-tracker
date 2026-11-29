package com.finance.tracker.backend

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CashWriteSetUtf8ViewTest {
    private fun original(bytes: ByteArray) = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes))

    @Test fun characterWindowsAndNestedSlicesKeepAbsolutePositions() {
        val prefixUnits = listOf(0, 1, 14, 15, 16, 17, 18, 31, 255, 256, 257, 258)
        val inputs = listOf("") + prefixUnits.map { "x".repeat(it) + "🦔𐀀界\r\n下一行\n🍋\r后" }
        for (text in inputs) for (window in listOf(2, 17, 257)) {
            val bytes = text.encodeToByteArray()
            val view = CashWriteSetUtf8View(bytes, window)
            assertEquals(text.length, view.length)
            for (index in 0..text.length) {
                if (index < text.length) assertEquals(text[index], view[index])
                val prior = text.substring(0, index)
                val last = prior.lastIndexOf('\n') + 1
                assertEquals(CashWriteSetUtf8View.Position(
                    1 + prior.count { it == '\n' }, 1 + text.codePointCount(last, index), text.codePointCount(0, index),
                ), view.position(index))
                val end = minOf(index + 7, text.length)
                val inside = minOf(index + 4, end)
                assertEquals(text.substring(index, inside), view.subSequence(index, end).subSequence(0, inside - index).toString())
            }
            assertFailsWith<IndexOutOfBoundsException> { view[-1] }
            assertFailsWith<IndexOutOfBoundsException> { view[view.length] }
            assertFailsWith<IllegalStateException> { view.toString() }
        }
    }

    @Test fun completeUtf8ValidationPrecedesJsonAndMatchesReport() {
        val earlierDuplicate = "{\"a\":0,\"\\u0061\":1,\"tail\":\"".encodeToByteArray()
        for (tail in listOf(
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0xa6.toByte()),
            byteArrayOf(0x80.toByte()),
        )) {
            val bytes = earlierDuplicate + tail
            val expectedFailure = assertFailsWith<CharacterCodingException> { original(bytes) }
            val failure = assertFailsWith<CharacterCodingException> { CashWriteSetUtf8View(bytes, 17) }
            assertEquals(expectedFailure.javaClass, failure.javaClass)
            assertEquals(expectedFailure.message, failure.message)
        }
    }

    @Test fun exactGrammarKeepsLongTokensAndBoundsLateFailureReads() {
        val cases = listOf(
            Triple("empty", "", true),
            Triple("disordered", "{\"🦔\":-0,\"a\":1e9999,\"b\":9007199254740993,\"\\u2e80\":[\"a\\n\\u0061\",null,true]}", false),
            Triple("duplicate", "{\"🦔\":1,\"\\ud83e\\udd94\":2}", true),
            Triple("max-depth", "[".repeat(129) + "0" + "]".repeat(129), true),
            Triple("matched-number", "{\"a\":-" + "1234".repeat(65536) + "e-00000123}", false),
            Triple("long-unescaped", "{\"🦔\":\"" + "🦔文界".repeat(32768) + "\"}", false),
            Triple("late-escape", "{\"str\":\"" + "ab文".repeat(32768) + "\\u005c\r\n\"}", true),
            Triple("escaped-value", "{\"str\":\"" + "ab文".repeat(32768) + "\\u005c\\r\\n\"}", false),
            Triple("late-number-miss", "{\"s\":\"" + "🦔字".repeat(32768) + "\",\r\n\"a\":+}", true),
            Triple("late-unclosed-string", "{\"x\":\"" + "🦔字".repeat(32768) + "\\", true),
            Triple("late-extra", "\r\n".repeat(65536) + "{\"s\":\"🦔字\"} {", true),
        )
        val rows = mutableListOf<String>()
        for ((name, text, invalid) in cases) {
            val bytes = text.encodeToByteArray()
            val reads = CashWriteSetUtf8View.Reads()
            val view = CashWriteSetUtf8View(bytes, 257, reads)
            if (invalid) {
                val expected = assertFailsWith<CategoryFailure> { exactCashWriteSetJson(original(bytes)) }
                val found = assertFailsWith<CategoryFailure> { exactCashWriteSetJson(view) }
                assertEquals(expected.code, found.code, name)
            } else {
                assertEquals(exactCashWriteSetJson(original(bytes)), exactCashWriteSetJson(view), name)
            }
            assertEquals(bytes.size.toLong(), reads.validationBytes)
            assertTrue(reads.pageBytes <= 3L * bytes.size + 257 * 3, name)
            rows += "$name,${bytes.size},${reads.validationBytes},${reads.pageCount},${reads.pageBytes},${reads.leafCount},${reads.longestLeaf}"
        }
        System.getenv("FT_PERF_UTF8_GOLD_REPORT")?.let {
            Files.writeString(Path.of(it), "case,input_bytes,validation_bytes,loaded_pages,loaded_bytes,leaf_count,longest_leaf_units\n" +
                rows.joinToString("\n") + "\n")
        }
    }
}
