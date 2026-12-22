package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.data.mapping.toStructuredObject
import com.finance.tracker.domain.CashCreationMode
import com.finance.tracker.domain.CashCreationRequest
import com.finance.tracker.domain.DomainFailure
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinManualCashResponseIntegrationTest {
    @Test fun singleRecordCommandsPreserveAmountsAndNeverRetryRejections() = runTest {
        verifyCreationCommands(CashCreationMode.ORDINARY, "ordinary-commands", "/api/v1/cash-records/commands",
            "12345678901234567890.123456789012345678", 5)
    }
}

internal suspend fun verifyCreationCommands(mode: CashCreationMode, fixture: String, endpoint: String, precise: String, minimum: Int) {
    for (database in RustResponseFixtures.databases) {
        val sample = RustResponseFixtures(database).load(fixture)
        val workspace = sample.getValue("workspace").jsonPrimitive.content
        val principal = "synthetic@example.invalid"
        var success = 0
        var rejected = 0
        var accountChanged = 0
        var exact = false
        for (row in sample.getValue("responses").jsonArray) {
            val source = row.jsonObject
            val input = source.getValue("request").jsonObject
            val ids = source.getValue("account_ids").jsonArray.map { it.jsonPrimitive.content }
            val key = source.getValue("key").jsonPrimitive.content
            val status = source.getValue("status").jsonPrimitive.int
            val response = source.getValue("body").jsonObject
            val calls = mutableListOf<HttpMethod>()
            val journal = MemoryCreationJournal()
            var beforeResponse: CashCreationRecovery? = null
            val engine = MockEngine { call ->
                assertEquals(workspace, call.headers["x-ft-workspace-id"])
                calls += call.method
                if (call.method == HttpMethod.Post) {
                    beforeResponse = assertNotNull(journal.read())
                    assertEquals(endpoint, call.url.encodedPath)
                    assertEquals(key, call.headers["Idempotency-Key"])
                    assertEquals(ids.joinToString(","), call.headers["X-FT-Account-IDs"])
                    assertEquals(input, Json.parseToJsonElement((call.body as TextContent).text).jsonObject)
                } else {
                    assertEquals(HttpMethod.Get, call.method)
                    assertEquals("/api/v1/cash-mutations/receipts/by-key", call.url.encodedPath)
                    assertEquals(key, call.url.parameters["key"])
                }
                respond(response.toString(), HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val fixed = client.boundTo(ApiCredentialSnapshot("synthetic", "https://api.example.invalid", workspace), workspace, principal)
                val operations = object : CashBusinessOperations {
                    override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T {
                        assertTrue(write)
                        return action(fixed)
                    }
                }
                val repository = KtorCashCreationRepository(operations) { journal }
                val request = newCashRequest(mode, input.toStructuredObject(), key, ids)
                suspend fun send() = repository.save(request, workspace, principal)
                suspend fun resume() {
                    assertTrue(journal.swap(journal.read(), assertNotNull(beforeResponse)))
                    repository.save(CashCreationRequest.Pending(key, request.draft), workspace, principal)
                }
                if (status == 200 && response["status"] == JsonPrimitive("success")) {
                    send()
                    assertEquals(listOf(HttpMethod.Post), calls)
                    resume()
                    success++
                    exact = exact || input["amount"] == JsonPrimitive(precise)
                } else {
                    val failure = assertFailsWith<DomainFailure> { send() }
                    assertEquals(listOf(HttpMethod.Post), calls)
                    assertEquals("not_committed", failure.commitState)
                    if (status == 200) {
                        assertEquals("account_changed", failure.code)
                        assertEquals(409, failure.status)
                        assertEquals(failure.code, assertFailsWith<DomainFailure> { resume() }.code)
                        accountChanged++
                    } else {
                        assertEquals(status, failure.status)
                        assertEquals(response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content, failure.code)
                        rejected++
                    }
                }
                assertEquals(if (status == 200) listOf(HttpMethod.Post, HttpMethod.Get) else listOf(HttpMethod.Post), calls)
            } finally { client.close() }
        }
        assertTrue(success >= minimum)
        assertTrue(rejected >= 10)
        assertTrue(accountChanged > 0)
        assertTrue(exact)
    }
}
