package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashSourceCoverage
import com.finance.tracker.business.contracts.CashStatementDocument
import com.finance.tracker.business.contracts.RawCashRow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XlsWorkerResponseTest {
    @Test
    fun matchesOldBytesAndChecksTheExactByteLimitBeforeWriting() {
        for (description in listOf("建行 \"\\\n\r\t\u0000 💸", "\uD800|\uDC00", "中".repeat(25_000))) {
            val document = document(mapOf("description" to description))
            val legacy = buildJsonObject { put("document", Json.encodeToJsonElement(document)) }
                .toString().encodeToByteArray()
            for (limit in listOf(legacy.size, legacy.size + 1)) {
                assertContentEquals(legacy, body(frame { prepareXlsWorkerResponse(limit) { document }(it) }))
            }
            val output = ByteArrayOutputStream()
            assertFailsWith<IllegalArgumentException> {
                prepareXlsWorkerResponse(legacy.size - 1) { document }(DataOutputStream(output))
            }
            assertEquals(0, output.size())
        }
    }

    @Test
    fun discardsSuccessBytesWhenSerializationFailsAndKeepsTheExistingErrorMapping() {
        val payload = object : Map<String, String> by emptyMap() {
            override val size = 1
            override val entries: Set<Map.Entry<String, String>>
                get() = error("private payload")
        }
        val largePrefix = "private prefix".repeat(10_000)
        val partial = document(mapOf("description" to largePrefix)).copy(
            rows = listOf(RawCashRow(1, mapOf("description" to largePrefix)), RawCashRow(2, payload)),
            observedCount = 2,
        )
        for (limit in listOf(PDF_RESPONSE_LIMIT, 64 * 1024)) {
            val failed = body(frame { prepareXlsWorkerResponse(limit) { partial }(it) }).decodeToString()
            assertTrue(failed.startsWith("{\"internal_failure\":"))
            assertFalse(failed.contains("private payload"))
            assertFalse(failed.contains("private prefix"))
            assertFalse(failed.contains("\"document\":"))
        }
        val invalid = frame { prepareXlsWorkerResponse { throw java.io.IOException("private input") }(it) }
        assertEquals("{\"error\":\"statement_unreadable\"}", body(invalid).decodeToString())
    }

    private fun document(payload: Map<String, String>) = CashStatementDocument(
        "ccb_debit", "table", "parser", listOf(RawCashRow(1, payload)),
        null, null, CashSourceCoverage(null, null, false, "evidence", emptyMap(), "version"),
        null, 1,
    )

    private fun frame(write: (DataOutputStream) -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        write(DataOutputStream(output))
        return output.toByteArray()
    }

    private fun body(frame: ByteArray): ByteArray = DataInputStream(ByteArrayInputStream(frame)).use {
        val size = it.readInt()
        it.readNBytes(size).also { body ->
            assertEquals(size, body.size)
            assertEquals(-1, it.read())
        }
    }
}
