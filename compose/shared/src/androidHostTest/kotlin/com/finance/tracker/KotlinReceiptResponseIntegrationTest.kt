package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinReceiptResponseIntegrationTest {
    @Test fun rustReceiptsAndResultPagesUseExistingComposeApiConsumers() = runTest {
        for (database in RustResponseFixtures.databases) {
            val sample = RustResponseFixtures(database).load("receipt-pages")
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val key = sample.getValue("key").jsonPrimitive.content
            val expected = Json.decodeFromJsonElement<CashMutationReceiptDto>(sample.getValue("receipt"))
            val root = "/api/v1/cash-mutations/receipts"
            val id = expected.receiptId
            val pages = sample.getValue("pages").jsonArray.map { it.jsonObject }
            var large = false
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                val url = request.url
                val body = when (url.encodedPath) {
                    "$root/by-key" -> {
                        assertEquals(key, url.parameters["key"])
                        sample.getValue("receipt")
                    }
                    "$root/$id" -> sample.getValue(if (large) "large" else "receipt")
                    else -> {
                        assertEquals("1", url.parameters["limit"])
                        pages.single {
                            val kind = it.getValue("kind").jsonPrimitive.content
                            url.encodedPath == "$root/$id/$kind" &&
                                url.parameters["after"] == it.getValue("after").jsonPrimitive.content
                        }.getValue("page")
                    }
                }
                respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
                .forCapturedWorkspace(workspace)
            try {
                assertEquals(expected, client.readCashMutationReceipt(id))
                assertEquals(expected, client.readCashMutationReceiptByKey(key))
                large = true
                assertEquals(2147483648L, client.readCashMutationReceipt(id).summary["merged_draft"])
                for (kind in CashMutationResultKind.entries) {
                    var after: String? = "0"
                    val expectedPages = pages.filter { it.getValue("kind").jsonPrimitive.content == kind.path }
                    assertEquals(if (kind == CashMutationResultKind.ROW) 3 else 2, expectedPages.size)
                    for (entry in expectedPages) {
                        val page = client.readCashMutationResults(id, kind, assertNotNull(after), 1)
                        assertEquals(Json.decodeFromJsonElement<CashMutationResultPageDto>(entry.getValue("page")), page)
                        if (kind == CashMutationResultKind.RELATION) {
                            val relationId = if (after == "0") "9007199254740993" else "9007199254740994"
                            assertEquals(relationId, page.items.single().relationId)
                        }
                        after = page.nextAfter
                    }
                    assertNull(after)
                }
            } finally {
                client.close()
            }
        }
    }
}
