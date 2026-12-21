package com.finance.tracker

import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.FileReadLimitExceeded
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.writeString
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CashImportContextApiTest {
    @Test fun alreadyCommittedErrorKeepsSafeResultReferenceWithoutPrivateText() = runTest {
        val client = FinanceApiClient({ "https://api.example.test" }, ContextTokenStore(), MockEngine {
            respond("""{"error":{"code":"session_committed","message":"private financial text"},"receipt_id":"receipt-one"}""", HttpStatusCode.Conflict, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val failure = assertFailsWith<ApiFailure> { client.readCashMutationReceipt("receipt-one") }
        assertEquals("session_committed", failure.code)
        assertEquals(409, failure.status)
        assertEquals("receipt-one", failure.receiptId)
        assertFalse("private" in failure.toString())
        client.close()
    }

    @Test fun malformedRecoveryReferencesAreNotRetained() = runTest {
        for (reference in listOf("123", "null", "\"private/path\"", "\"" + "a".repeat(37) + "\"")) {
            val client = FinanceApiClient({ "https://api.example.test" }, ContextTokenStore(), MockEngine {
                respond("{\"error\":{\"code\":\"session_committed\"},\"receipt_id\":" + reference + "}",
                    HttpStatusCode.Conflict, headersOf(HttpHeaders.ContentType, "application/json"))
            })
            val failure = assertFailsWith<ApiFailure> { client.readCashMutationReceipt("receipt-one") }
            assertNull(failure.receiptId)
            client.close()
        }
    }

    @Test fun boundedSourceReadsOnlyLimitAndOneProbeByteAndAlwaysCloses() {
        val input = Buffer().apply { writeString("abcdefgh") }
        var consumed = 0L
        var closed = false
        val source = object : RawSource {
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long = input.readAtMostTo(sink, byteCount).also { if (it > 0) consumed += it }
            override fun close() { closed = true }
        }
        assertFailsWith<FileReadLimitExceeded> { readBoundedImportSource(source, 4) }
        assertEquals(5L, consumed)
        assertEquals(3L, input.size)
        assertTrue(closed)
        closed = false
        val throwing = object : RawSource {
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long = error("private read failure")
            override fun close() { closed = true }
        }
        assertFailsWith<IllegalStateException> { readBoundedImportSource(throwing, 4) }
        assertTrue(closed)
        assertContentEquals("1234".encodeToByteArray(), readBoundedImportSource(Buffer().apply { writeString("1234") }, 4))
    }

    @Test fun invalidReadLimitStillClosesAnAlreadyOpenedSource() {
        var closed = false
        val source = object : RawSource {
            override fun readAtMostTo(sink: Buffer, byteCount: Long): Long = fail("Invalid limit must not read")
            override fun close() { closed = true }
        }
        assertFailsWith<IllegalArgumentException> { readBoundedImportSource(source, -1) }
        assertTrue(closed)
    }

}
private class ContextTokenStore : TokenStore {
    override suspend fun get(): String? = "synthetic-token"
    override suspend fun set(value: String) = Unit
    override suspend fun clear() = Unit
}
