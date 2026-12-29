package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinCategoryDeletionResponseIntegrationTest {
    @Test fun deleteUsesBothRevisionsAndTheUsageCountReturnedByRust() = runTest {
        for (database in RustResponseFixtures.databases) {
            val sample = RustResponseFixtures(database).load("category-delete")
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val impact = apiJson.decodeFromJsonElement<CashCategoryDeleteImpactDto>(sample.getValue("impact"))
            val expected = apiJson.decodeFromJsonElement<CashCategoryDeleteResultDto>(sample.getValue("body"))
            val path = "/api/v1/cash-categories/${expected.categoryId}"
            val calls = mutableListOf<HttpMethod>()
            val engine = MockEngine { call ->
                assertEquals(workspace, call.headers["x-ft-workspace-id"])
                calls += call.method
                val body = if (call.method == HttpMethod.Get) {
                    assertEquals("$path/deletion-impact", call.url.encodedPath)
                    sample.getValue("impact")
                } else {
                    assertEquals(HttpMethod.Delete, call.method)
                    assertEquals(path, call.url.encodedPath)
                    assertEquals(sample.getValue("request"), Json.parseToJsonElement((call.body as TextContent).text))
                    sample.getValue("body")
                }
                respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val api = client.forCapturedWorkspace(workspace)
                val actual = api.fetchCashCategoryDeletionImpact(expected.categoryId)
                assertEquals(impact, actual)
                assertEquals(2, actual.directUsageCount)
                assertEquals(0, actual.childCount)
                assertEquals(expected, api.deleteCashCategory(actual.categoryId, actual))
                assertEquals(listOf(HttpMethod.Get, HttpMethod.Delete), calls)
                assertEquals(actual.revision + 1, expected.revision)
                assertEquals(actual.directUsageCount, expected.clearedTransactionCount)
            } finally { client.close() }
        }
    }
}
