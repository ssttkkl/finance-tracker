package com.finance.tracker.backend

import com.finance.tracker.business.contracts.ReadPageChunk
import com.finance.tracker.business.contracts.ReadPagePosition
import com.finance.tracker.business.contracts.CashImportReceiptReadPage
import com.finance.tracker.business.contracts.LedgerSnapshotReadPage
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

class CompatibleReadPageProtocolTest {
    @Test
    fun streamedGzipPreservesExactEnvelopeBytesAndNegotiation() {
        val position = ReadPagePosition("transactions", 0)
        val text = "原值😀\n\t\uD800尾\uDC00".repeat(500)
        val row = Json.parseToJsonElement("""{"id":9007199254740993,"amount":1e0,"zero":-0}""") as JsonObject
        val items = sequenceOf(JsonObject(row + ("text" to JsonPrimitive(text))))
        val chunk = boundedReadPageChunk(position, listOf(position.section), 1, items, 32_768)
        val header = LedgerSnapshotReadPage("workspace", "42", "rules", "1", chunk.headerChunk())
        val chunks = listOf(chunk, chunk)
        val raw = encodedReadPageBytes(header, chunks)
        val size = raw.size
        for (preferences in listOf(0.0 to 1.0, 1.0 to 1.0, 1.0 to 0.0, 0.4 to 1.0)) {
            val encoding = ReadPageEncoding(preferences.first, preferences.second)
            val baseline = encoding.encode(raw, size, "cursor")
            val actual = encoding.encodeSnapshotPage(header, chunks, size, "cursor")
            assertEquals(baseline.gzip, actual.gzip)
            assertEquals(baseline.chunkPositions, actual.chunkPositions)
            assertContentEquals(baseline.body, actual.body)
            if (actual.gzip) assertContentEquals(raw, GZIPInputStream(actual.body.inputStream()).use { it.readBytes() })
            assertFailsWith<IllegalStateException> { encoding.encodeSnapshotPage(header, chunks, size - 1, null) }
        }
    }

    @Test
    fun streamedGzipPreservesAnOversizedRowFragmentAndItsCursor() {
        val position = ReadPagePosition("transactions", 0)
        val row = JsonPrimitive("账😀\uD800".repeat(600))
        val chunk = boundedReadPageChunk(position, listOf(position.section), 1, sequenceOf(row), 4_096)
        assertNotNull(chunk.fragment)
        assertNotNull(chunk.next)
        val header = LedgerSnapshotReadPage("workspace", "42", "rules", "1", chunk.headerChunk())
        val raw = encodedReadPageBytes(header, listOf(chunk))
        val encoding = ReadPageEncoding(1.0, 0.0)
        val baseline = encoding.encode(raw, raw.size)
        val streamed = encoding.encodeSnapshotPage(header, listOf(chunk), raw.size, null)
        assertContentEquals(baseline.body, streamed.body)
        assertContentEquals(raw, GZIPInputStream(streamed.body.inputStream()).use { it.readBytes() })
        assertFailsWith<IllegalStateException> { encoding.encodeSnapshotPage(header, listOf(chunk), raw.size - 1, null) }
    }

    @Test
    fun acceptedRowsCaptureTheExactResponseBeforeAdvancingTheCursor() {
        val position = ReadPagePosition("transactions", 0)
        val original = Json.parseToJsonElement("""{"amount":1e0,"id":9007199254740993,"large":18446744073709551619,"zero":-0,"text":"原值😀\n\t","extras":[null,false]}""")
        val fields = (original as JsonObject).toMutableMap()
        val candidate = JsonObject(fields)
        val candidates = sequence {
            yield(candidate)
            fields["text"] = JsonPrimitive("advanced")
            yield(original)
        }
        val actual = boundedReadPageChunk(position, listOf(position.section), 2, candidates, 8_192)
        val legacy = ReadPageChunk(position, 2, listOf(original, original), null, null)
        assertEquals(compatibleReadPageJson.encodeToString(legacy), compatibleReadPageJson.encodeToString(actual))
        assertEquals(compatibleReadPageJson.encodeToString(legacy).encodeToByteArray().size, actual.encodedSize())
        val expected = CashImportReceiptReadPage("workspace", "receipt", "42", legacy, listOf(legacy))
        val header = expected.copy(chunk = actual.headerChunk(), moreChunks = emptyList())
        assertEquals(compatibleReadPageJson.encodeToString(expected), encodedReadPageBytes(header, listOf(actual, actual)).decodeToString())
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun invalidRawTokensCannotReachTheResponse() {
        val position = ReadPagePosition("transactions", 0)
        val value = JsonUnquotedLiteral("false,[]")
        assertFailsWith<IllegalArgumentException> {
            boundedReadPageChunk(position, listOf(position.section), 1, sequenceOf(value), 4_096)
        }
        assertFailsWith<IllegalArgumentException> {
            boundedReadPageChunk(position.copy(fragmentOffset = Int.MAX_VALUE),
                listOf(position.section), 1, sequenceOf(value), 4_096)
        }
        assertFailsWith<IllegalArgumentException> {
            boundedReadPageChunk(position, listOf(position.section), 2,
                sequenceOf(JsonPrimitive("first"), value), 4_096, rowWindow = 1)
        }
    }

    @Test
    fun aRowFitsOnlyWhenTheOriginalUtf8BudgetHasOneByteLeft() {
        val position = ReadPagePosition("transactions", 0)
        val row = JsonObject(mapOf("text" to JsonPrimitive("账😀\\\uD800".repeat(200))))
        val bytes = row.toString().encodeToByteArray()
        val exact = boundedReadPageChunk(position, listOf(position.section), 1, sequenceOf(row), 2_048 + bytes.size)
        assertNotNull(exact.fragment)
        val fitting = boundedReadPageChunk(position, listOf(position.section), 1, sequenceOf(row), 2_049 + bytes.size)
        assertEquals(null, fitting.fragment)
        assertEquals(1, fitting.items.size)
        val followed = boundedReadPageChunk(position, listOf(position.section), 2,
            sequenceOf(JsonPrimitive("first"), row), 2_049 + bytes.size)
        assertEquals(null, followed.fragment)
        assertEquals(1, followed.items.size)
        assertEquals(position.copy(offset = 1), followed.next)
        assertFailsWith<ReadPageFailure> {
            boundedReadPageChunk(position.copy(fragmentOffset = Int.MAX_VALUE),
                listOf(position.section), 1, sequenceOf(row), 4_096)
        }
    }

    @Test
    fun fragmentOffsetsStillReferToTheOriginalUtf8Record() {
        val section = "transactions"
        val row = JsonObject(mapOf("text" to JsonPrimitive("账😀\uD800".repeat(1_000))))
        val oldBytes = row.toString().encodeToByteArray()
        val decoded = mutableListOf<Byte>()
        var next: ReadPagePosition? = ReadPagePosition(section, 0)
        while (next != null) {
            val chunk = boundedReadPageChunk(next, listOf(section), 1, sequenceOf(row), 4_096)
            val fragment = assertNotNull(chunk.fragment)
            assertEquals(oldBytes.size, fragment.totalBytes)
            val end = chunk.next?.fragmentOffset ?: oldBytes.size
            assertEquals(Base64.getEncoder().encodeToString(oldBytes.copyOfRange(next.fragmentOffset, end)), fragment.base64)
            decoded += Base64.getDecoder().decode(fragment.base64).toList()
            next = chunk.next
        }
        assertContentEquals(oldBytes, decoded.toByteArray())
    }
}
