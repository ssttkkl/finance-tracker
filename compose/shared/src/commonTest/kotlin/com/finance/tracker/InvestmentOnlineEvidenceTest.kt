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
}
