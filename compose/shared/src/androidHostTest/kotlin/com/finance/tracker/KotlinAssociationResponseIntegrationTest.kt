package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.domain.CashAssociationSearch
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinAssociationResponseIntegrationTest {
    @Test fun actualAssociationPageUsesCurrentRepositoryAndKeepsReadOnlyFields() = runTest {
        for (backend in RustResponseFixtures.databases) {
            verifyCapture(RustResponseFixtures(backend).load("association-response"))
        }
    }

    private suspend fun verifyCapture(capture: JsonObject) {
        val workspace = capture.getValue("workspace").jsonPrimitive.content
        var calls = 0
        val engine = MockEngine { request ->
            assertEquals(workspace, request.headers["x-ft-workspace-id"])
            calls++; assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/v1/cash-records/1101/association-targets", request.url.encodedPath)
            assertEquals("原始账单备注", request.url.parameters["query"]); assertEquals("100.00", request.url.parameters["amount"])
            assertNotNull(request.url.parameters["timezone_name"])
            respond(capture.getValue("body").toString(), HttpStatusCode.fromValue(capture.getValue("status").jsonPrimitive.int), headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
        try {
            val result = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace)).associationTargets("1101", CashAssociationSearch(query = "原始账单备注", amount = "100.00"))
            val expected = capture.getValue("body").jsonObject.getValue("items").jsonArray.single().jsonObject
            val record = result.items.single()
            assertEquals("1102", record.transactionId); assertEquals(expected.getValue("row_revision").jsonPrimitive.long, record.rowRevision)
            assertEquals(expected.getValue("fields").toStructuredValue(), record.fields)
            assertEquals(emptyList(), record.editableFields); assertEquals(emptyList(), record.issues); assertEquals(emptyList(), record.relations)
            assertNull(record.entry); assertNull(record.projectionRef); assertNull(result.nextCursor); assertEquals(1, calls)
        } finally { client.close() }
    }
}
