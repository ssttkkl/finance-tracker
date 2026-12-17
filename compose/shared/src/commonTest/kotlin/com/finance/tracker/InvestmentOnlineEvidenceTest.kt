package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class InvestmentOnlineEvidenceTest {
    private fun reply(eventId: String, version: Long = 1) = """{
        "data_version": $version,
        "event": {
          "event_id":"$eventId", "record_id":"order:01/02", "source_type":"fixture",
          "occurred_at":"2026-04-15T02:00:00Z", "currency":"USD", "note":"",
          "account":{"id":1,"name":"投资","type":"security","active":false},
          "record_type":"trade","record_subtype":"security",
          "from_asset":{"ticker":"USD","amount":"12345678901234567890.123456789012345678"},
          "to_asset":{"ticker":"ABC","amount":"1.000000000000000000"},
          "commission":{"asset":"USD","amount":"0.010000000000000000"},"relations":[]
        }, "relations":[], "source_snapshot":null
    }"""

    @Test
    fun detailBindsWorkspaceAndRejectsUnrelatedData() = runTest {
        val identity = "fixture:order:01/02"
        val replies = listOf(
            reply(identity), reply("fixture:other"), reply(identity, -1),
            reply(identity).replace(""""record_id":"order:01/02"""", """"record_id":"other""""),
            reply(identity).replace(""","active":false""", ""),
        )
        var calls = 0
        val engine = MockEngine { request ->
            assertEquals("/api/v1/evidence/investment-events/fixture%3Aorder%3A01%2F02", request.url.encodedPath)
            assertEquals("ws", request.headers["x-ft-workspace-id"])
            respond(replies[calls++], HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val origin = "https://api.example.invalid"
        val api = FinanceApiClient({ origin }, CategoryTokenStore(), engine)
        val scoped = api.boundTo(ApiCredentialSnapshot("synthetic-admin", origin, "ws"), "ws")
        try {
            val detail = KtorFinanceRepository(scoped).fetchInvestmentEvidence(identity)
            assertEquals("12345678901234567890.123456789012345678", detail.event.fromAsset.amount)
            assertFalse(detail.event.account.active)
            repeat(3) { assertFailsWith<ApiFailure> { scoped.fetchInvestmentEvidence(identity) } }
            assertFailsWith<com.finance.tracker.client.ClientOperationFailure> { scoped.fetchInvestmentEvidence(identity) }
            assertEquals(5, calls)
        } finally { api.close() }
    }

    @Test
    fun investmentReadsUseTheSelectedWorkspaceAndDiscardSupersededResults() = runTest {
        val headers = mutableListOf<Pair<String?, String?>>()
        var current = true
        var superseded = false
        val engine = MockEngine { request ->
            current = !superseded
            headers += request.headers["x-ft-workspace-id"] to request.headers[HttpHeaders.Authorization]
            val body = when (request.url.encodedPath) {
                "/api/v1/accounts" -> {
                    assertEquals("investment", request.url.parameters["view"])
                    """{"items":[]}"""
                }
                "/api/v1/investment-events" -> """{"data_version":2,"items":[],"filters":{},"page_size":50,"next_cursor":null}"""
                else -> fail(request.url.encodedPath)
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val origin = "https://api.example.invalid"
        val client = FinanceApiClient({ origin }, CategoryTokenStore(), engine)
        val operations = object : CashBusinessOperations {
            override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient, suspend (String?) -> Unit) -> T): T {
                assertFalse(write)
                current = true
                val scoped = client.boundTo(ApiCredentialSnapshot("synthetic-admin", origin), "ws") {
                    if (!current) throw kotlinx.coroutines.CancellationException("ledger_session_operation_superseded")
                }
                return action(scoped) { fail("投资读取不应下载账本快照") }
            }
        }
        try {
            val repository = KtorFinanceRepository(client, operations)
            val filters = com.finance.tracker.domain.InvestmentFilters()
            assertTrue(repository.fetchInvestmentAccounts().isEmpty())
            assertEquals(2L, repository.fetchInvestmentPage(filters, null).dataVersion)
            assertEquals(List(2) { "ws" to "Bearer synthetic-admin" }, headers.toList())
            superseded = true
            assertFailsWith<kotlinx.coroutines.CancellationException> { repository.fetchInvestmentAccounts() }
            assertFailsWith<kotlinx.coroutines.CancellationException> { repository.fetchInvestmentPage(filters, null) }
        } finally { client.close() }
    }

    @Test
    fun onlyCurrentInvestmentReadsMayClearTheSameToken() = runTest {
        for (accounts in listOf(true, false)) {
            for (late in listOf(true, false)) {
                var current = true
                var token: String? = "shared"
                val store = object : com.finance.tracker.core.TokenStore {
                    override suspend fun get() = token
                    override suspend fun set(value: String) { token = value }
                    override suspend fun clear() { token = null }
                }
                val engine = MockEngine {
                    current = !late
                    respond("""{"error":{"code":"auth_session_invalid"}}""", HttpStatusCode.Unauthorized,
                        headersOf(HttpHeaders.ContentType, "application/json"))
                }
                val origin = "https://api.example.invalid"
                val client = FinanceApiClient({ origin }, store, engine)
                val api = client.boundTo(ApiCredentialSnapshot("shared", origin), "ws") {
                    if (!current) throw kotlinx.coroutines.CancellationException("ledger_session_operation_superseded")
                }
                suspend fun read() {
                    if (accounts) api.fetchInvestmentAccounts() else api.fetchInvestmentPage(InvestmentFiltersDto())
                }
                try {
                    if (late) {
                        assertFailsWith<kotlinx.coroutines.CancellationException> { read() }
                        assertEquals("shared", token)
                    } else {
                        assertEquals(401, assertFailsWith<ApiFailure> { read() }.status)
                        assertNull(token)
                    }
                } finally { client.close() }
            }
        }
    }
}
