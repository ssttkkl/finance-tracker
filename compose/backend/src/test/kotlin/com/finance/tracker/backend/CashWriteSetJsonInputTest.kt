package com.finance.tracker.backend

import io.ktor.utils.io.ByteReadChannel
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class CashWriteSetJsonInputTest {
    @Test
    fun canonicalDigestKeepsExactEscapesAndNumbersWithoutDependingOnObjectOrder() {
        val canonical = """{"a":[1e+02,{"界":"值\n"}],"z":9007199254740993}"""
        val reordered = """{"z":9007199254740993,"a":[1e+02,{"\u754c":"值\n"}]}"""
        val left = exactCashWriteSetJson(canonical).jsonObject
        val uploaded = CashImportProtocol.writeSetInput(reordered.encodeToByteArray())
        val right = exactCashWriteSetJson(reordered).jsonObject
        assertEquals(left, right)
        val historical = cashWriteSetRequestBody(left)
        val current = cashWriteSetRequestBody(right, canonicalTree = false)
        assertEquals(historical.digest, current.digest)
        assertEquals(com.finance.tracker.business.domain.sha256Hex(canonical), current.digest)
        assertEquals(current.digest, uploaded.requestDigest)
        assertEquals(reordered, uploaded.validatedText)
        assertEquals(right, Json.parseToJsonElement(uploaded.validatedText))
        assertFailsWith<CashImportProtocolError> {
            CashImportProtocol.writeSetInput("""{"a":1,"\u0061":2}""".encodeToByteArray())
        }
    }

    @Test fun reusedUtf8BufferKeepsCanonicalBytesAndExactLimitsAcrossChunks() {
        val tail = "界😀".repeat(12_000)
        val uncopied = JsonPrimitive(tail).toString()
        val unicode = CashWriteSetCanonicalDigest(uncopied.encodeToByteArray().size)
        unicode.quoted(tail)
        assertEquals(com.finance.tracker.business.domain.sha256Hex(uncopied), unicode.finish())
        val raw = "界😀\t\n\u0001\\\"$tail"
        val escaped = JsonPrimitive(raw).toString()
        val canonical = """{"a":[-0,1E+003,9007199254740993,$escaped],"z":false}"""
        val reordered = """{"z":false,"a":[-0,1E+003,9007199254740993,$escaped]}"""
        val uploaded = CashImportProtocol.writeSetInput(reordered.encodeToByteArray())
        val input = exactCashWriteSetJson(reordered).jsonObject
        val expected = com.finance.tracker.business.domain.sha256Hex(canonical)
        assertEquals(expected, cashWriteSetRequestBody(input).digest)
        assertEquals(expected, cashWriteSetRequestBody(input, canonicalTree = false).digest)
        assertEquals(expected, uploaded.requestDigest)
        assertEquals(reordered, uploaded.validatedText)
        assertEquals(input, Json.parseToJsonElement(uploaded.validatedText))

        val limit = canonical.encodeToByteArray().size
        fun digest(cap: Int): String {
            val writer = CashWriteSetCanonicalDigest(cap)
            writer.append("""{"a":[-0,1E+003,9007199254740993,""")
            writer.quoted(raw)
            writer.append("""],"z":false}""")
            return writer.finish()
        }
        assertEquals(expected, digest(limit))
        assertEquals("write_set_payload_invalid", assertFailsWith<CashWriteSetSubmissionFailure> { digest(limit - 1) }.code)
        for (bad in listOf("\ud800", "\udc00", "x\ud800x")) {
            val failure = assertFailsWith<CashWriteSetSubmissionFailure> {
                cashWriteSetRequestBody(buildJsonObject { put("bad", bad) }, canonicalTree = false)
            }
            assertEquals("write_set_payload_invalid", failure.code)
        }
    }

    @Test fun standardJsonNumbersRemainExactTokensWithoutHostNumericConversion() {
        val numbers = listOf("1.2300", "-0", "0.0", "1E+003", "9007199254740993", "1e9999999999", "9".repeat(4301))
        for (number in numbers) {
            val text = "{\"x\":$number}"
            val uploaded = CashImportProtocol.writeSetInput(text.encodeToByteArray())
            val parsed = exactCashWriteSetJson(CharBuffer.wrap(text)).jsonObject.getValue("x").jsonPrimitive
            assertFalse(parsed.isString); assertEquals(number, parsed.content)
            assertEquals(com.finance.tracker.business.domain.sha256Hex(text), uploaded.requestDigest)
        }
        val unicode = "{\"x\":\"界😀\"}"
        assertEquals(unicode, CashImportProtocol.writeSetInput(unicode.encodeToByteArray()).validatedText)
        assertEquals("1.23", CashImportProtocol.objectInput("{\"x\":1.2300}".encodeToByteArray()).getValue("x").jsonPrimitive.content)
        assertFailsWith<CashImportProtocolError> { CashImportProtocol.objectInput(("{\"x\":" + "9".repeat(4301) + "}").encodeToByteArray()) }
    }

    @Test fun exactParserConsumesDecodedCharactersWithoutFlatteningTheBuffer() {
        val text = "{\"rules_version\":\"rules\",\"body\":\"${"界😀".repeat(8_193)}\",\"base_ledger_seq\":\"9007199254740993\"}"
        val buffer = CharBuffer.wrap(text)
        val decoded = object : CharSequence by buffer {
            override fun toString(): String = error("Unexpected whole request copy")
        }
        assertEquals(exactCashWriteSetJson(text), exactCashWriteSetJson(decoded))
        val upload = CashImportProtocol.writeSetInput(text.encodeToByteArray())
        assertEquals("9007199254740993", upload.baseLedgerSeq)
        assertEquals("rules", upload.rulesVersion)
        assertEquals(text, upload.validatedText)
        assertFailsWith<CashImportProtocolError> {
            CashImportProtocol.writeSetInput(text.encodeToByteArray() + byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()))
        }
    }

    @Test fun requestDigestBeforeTheFirstQueueWriteMatchesTheFormerFullStringPath() {
        val text = buildString {
            append("{\"rules_version\":\"test\",\"values\":[")
            repeat(512) { row ->
                if (row > 0) append(',')
                append("{\"row\":$row,\"number\":1.020e+99,\"text\":\"")
                append("synthetic cash record 界😀".repeat(24))
                append("\"}")
            }
            append("],\"base_ledger_seq\":\"18\"}")
        }
        val bytes = text.encodeToByteArray()
        fun originalDigest(): String {
            val fullText = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            return cashWriteSetRequestBody(exactCashWriteSetJson(fullText).jsonObject, canonicalTree = false).digest
        }
        val expected = originalDigest()
        val upload = CashImportProtocol.writeSetInput(bytes)
        assertEquals(expected, upload.requestDigest)
        assertEquals(text, upload.validatedText)
        val report = System.getenv("FT_WRITE_SET_INGRESS_REPORT") ?: return
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        check(threads.isThreadAllocatedMemorySupported)
        threads.isThreadAllocatedMemoryEnabled = true
        fun measure(path: String, action: () -> String): JsonObject {
            val allocated = threads.currentThreadAllocatedBytes
            val started = System.nanoTime()
            val result = action()
            val elapsed = System.nanoTime() - started
            val bytesAllocated = threads.currentThreadAllocatedBytes - allocated
            assertEquals(expected, result)
            return buildJsonObject {
                put("path", path)
                put("bytesAllocated", bytesAllocated)
                put("elapsedNs", elapsed)
            }
        }
        fun currentDigest() = CashImportProtocol.writeSetInput(bytes).requestDigest
        repeat(3) { originalDigest(); currentDigest() }
        val samples = buildJsonArray {
            repeat(6) { pair ->
                if (pair % 2 == 0) {
                    add(measure("full-string", ::originalDigest))
                    add(measure("decoded-buffer", ::currentDigest))
                } else {
                    add(measure("decoded-buffer", ::currentDigest))
                    add(measure("full-string", ::originalDigest))
                }
            }
        }
        Files.writeString(Path.of(report), buildJsonObject {
            put("inputBytes", bytes.size)
            put("inputUtf16Units", text.length)
            put("samples", samples)
        }.toString())
    }

    @Test fun onlyStrictUtf8StandardJsonObjectsWithUniqueKeysAreAccepted() {
        for (text in listOf("[]", "null", "{}{}", "{\"x\":1,\"\\u0078\":2}", "{\"a\":{\"x\":1,\"x\":2}}", "{\"x\":NaN}",
            "{\"x\":Infinity}", "{\"x\":-Infinity}", "{\"x\":+1}", "{\"x\":.1}", "{\"x\":01}", "{\"x\":1.}", "{\"x\":1e}", "{\"x\":true,}", "\uFEFF{}")) {
            assertFailsWith<CashImportProtocolError>(text) { CashImportProtocol.writeSetInput(text.encodeToByteArray()) }
        }
        assertFailsWith<CashImportProtocolError> { CashImportProtocol.writeSetInput(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x7b, 0, 0x7d, 0)) }
    }
    @Test fun bodyReadAndStructureDepthAreBoundedBeforeContractDecoding() = runBlocking {
        fun text(depth: Int) = "{\"x\":" + "[".repeat(depth) + "0" + "]".repeat(depth) + "}"
        CashImportProtocol.writeSetInput(text(127).encodeToByteArray())
        assertFailsWith<CashImportProtocolError> { CashImportProtocol.writeSetInput(text(128).encodeToByteArray()) }
        val valid = "{\"x\":\"界\"}".encodeToByteArray()
        assertEquals("{\"x\":\"界\"}", CashImportProtocol.jsonInput(ByteReadChannel(valid), valid.size, CashImportProtocol::writeSetInput).validatedText)
        var validated = false
        assertFailsWith<CashImportProtocolError> {
            CashImportProtocol.jsonInput(ByteReadChannel(valid), valid.size - 1) { validated = true; CashImportProtocol.writeSetInput(it) }
        }
        assertFalse(validated)
    }

    @Test fun frozenByteRangesMatchCanonicalTokensAndOriginalInput() {
        val plain = frozenEmpty()
        val raw = plain.replace("\"transactions\":[]", """"transactions":[{"\uE000":-0,"\uD83D\uDE00":1e9999,"open":{"n":9007199254740993,"escaped":"\"\\","emoji":"界😀"}},{}]""")
            .replace("\"entries\":[]", """"entries":[{"values":[true,null,false,1e+02,-0.0100]}]""")
            .encodeToByteArray()
        val expected = CashImportProtocol.writeSetInputComplete(raw)
        val candidate = assertNotNull(cashWriteSetByteRanges(raw))
        val public = CashImportProtocol.writeSetInput(raw)
        for (upload in listOf(candidate, public)) {
            assertContentEquals(raw, upload.openUtf8().readBytes())
            assertEquals(expected.requestDigest, upload.requestDigest)
            assertEquals("2", upload.baseLedgerSeq)
            assertEquals("cash-rules-v1", upload.rulesVersion)
        }
    }

    @Test fun frozenByteRangesDeclineSpeculationAndKeepAbsoluteDepth() {
        val plain = frozenEmpty()
        fun input(row: String) = plain.replace("\"transactions\":[]", "\"transactions\":[" + row + "]")
        fun nested(depth: Int) = """{"x":""" + "[".repeat(depth) + "0" + "]".repeat(depth) + "}"
        assertNotNull(cashWriteSetByteRanges(input(nested(124)).encodeToByteArray()))
        assertNull(cashWriteSetByteRanges(input(nested(125)).encodeToByteArray()))
        assertFailsWith<CashImportProtocolError> { CashImportProtocol.writeSetInputComplete(input(nested(125)).encodeToByteArray()) }

        val cases = listOf(
            input("""{"x":[1 2]}"""), input("""{"a":1,"\u0061":2}"""), input("""{"a":NaN}"""),
            input("""{"a":"\uD800"}"""), input("{\"a\":\"" + "w".repeat(256 * 1024) + "\"}"),
            plain.replace("\"issues\":[]", "\"future\":[]"), " " + plain, plain + " ", plain.dropLast(1),
            plain.replace("[],\"deleted_transactions\"", "[]\"deleted_transactions\""),
        )
        for (text in cases) assertNull(cashWriteSetByteRanges(text.encodeToByteArray()))
        val laterBrokenUtf8 = input("""{"a":"\uD800"}""")
            .replace("\"entry_split_choices\":[]", """"entry_split_choices":[{"late":"Z"}]""").encodeToByteArray()
        laterBrokenUtf8[laterBrokenUtf8.lastIndexOf('Z'.code.toByte())] = 0x80.toByte()
        assertNull(cashWriteSetByteRanges(laterBrokenUtf8))
        assertFailsWith<CashImportProtocolError> { CashImportProtocol.writeSetInput(laterBrokenUtf8) }
        assertFailsWith<CashWriteSetSubmissionFailure> { CashImportProtocol.writeSetInput(input("""{"x":"\uD800"}""").encodeToByteArray()) }
    }

    @Test fun byteRangeFallbackKeepsLegacyEnvelopeAndHeaderSemantics() {
        val plain = frozenEmpty()
        val legacy = listOf(" " + plain, plain.replace("\"base_ledger_seq\":\"2\"", "\"base_ledger_seq\":2"),
            plain.replace("\"cash-rules-v1\"", "\"" + "r".repeat(513) + "\""),
            plain.replace(",\"entry_split_choices\":[]", ""))
        for (text in legacy) {
            val raw = text.encodeToByteArray()
            assertNull(cashWriteSetByteRanges(raw))
            val expected = CashImportProtocol.writeSetInputComplete(raw)
            val actual = CashImportProtocol.writeSetInput(raw)
            assertEquals(expected.requestDigest, actual.requestDigest)
            assertEquals(expected.baseLedgerSeq, actual.baseLedgerSeq)
            assertEquals(expected.rulesVersion, actual.rulesVersion)
            assertContentEquals(raw, actual.openUtf8().readBytes())
        }
    }

    @Test fun segmentedFrozenRangesKeepCrossBlockExactTokensAndOriginalReplays() = runBlocking {
        val row = """{"t":"${"x".repeat(65_490)}界😀","\uD83D\uDE00":9007199254740993,"n":-1.020e+03}"""
        val raw = frozenEmpty().replace(""""transactions":[]""", """"transactions":[$row]""").encodeToByteArray()
        assertTrue(raw.size > 65_536)
        val original = CashImportProtocol.writeSetInputComplete(raw)
        SegmentedFrozenWriteSet.read(ByteReadChannel(raw), raw.size, raw.size.toLong()).use { owner ->
            val parsed = assertNotNull(cashWriteSetByteRanges(owner))
            assertEquals(original.requestDigest, parsed.requestDigest)
            assertEquals(original.baseLedgerSeq, parsed.baseLedgerSeq)
            repeat(2) { parsed.openUtf8().use { assertContentEquals(raw, it.readBytes()) } }
        }
        assertFailsWith<CashImportProtocolError> {
            SegmentedFrozenWriteSet.read(ByteReadChannel(raw), raw.size, raw.size + 1L)
        }
        assertEquals("payload_too_large", assertFailsWith<CashImportProtocolError> {
            SegmentedFrozenWriteSet.read(ByteReadChannel(raw), raw.size - 1, raw.size.toLong())
        }.code)
        val wideRow = """{"x":"${"a".repeat(256 * 1024)}"}"""
        val wide = frozenEmpty().replace(""""entries":[]""", """"entries":[$wideRow]""").encodeToByteArray()
        SegmentedFrozenWriteSet.read(ByteReadChannel(wide), wide.size, null).use { owner ->
            assertNull(cashWriteSetByteRanges(owner))
            assertContentEquals(wide, owner.flattenAndClose())
        }
    }

    private fun frozenEmpty(): String = com.finance.tracker.business.domain.cashWriteSetJson.encodeToString(
        com.finance.tracker.business.contracts.CashWriteSetRequestDto("2", "cash-rules-v1",
            com.finance.tracker.business.contracts.CashWriteSetDto()))
}
