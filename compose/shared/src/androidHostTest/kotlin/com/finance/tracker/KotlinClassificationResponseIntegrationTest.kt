package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinClassificationResponseIntegrationTest {
    @Test fun batchClassificationAndClearingPreserveRequestAndResponseVersions() = runTest {
        for (database in RustResponseFixtures.databases) {
            val sample = RustResponseFixtures(database).load("classifications")
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val results = mutableListOf<CashClassificationResultDto>()
            for (raw in sample.getValue("responses").jsonArray) {
                val source = raw.jsonObject
                val request = source.getValue("request").jsonObject
                val ids = request.getValue("projection_ids").jsonArray.map { it.jsonPrimitive.content }
                val version = request.getValue("projection_version").jsonPrimitive.long
                val category = request.getValue("category_id").jsonPrimitive.contentOrNull
                val body = source.getValue("body")
                val engine = MockEngine { call ->
                    assertEquals(HttpMethod.Put, call.method)
                    assertEquals(workspace, call.headers["x-ft-workspace-id"])
                    assertEquals("/api/v1/cash-projections/categories", call.url.encodedPath)
                    assertEquals(request, Json.parseToJsonElement((call.body as TextContent).text).jsonObject)
                    respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
                try {
                    val api = client.forCapturedWorkspace(workspace)
                    val actual = api.classifyCashProjections(ids, version, category)
                    assertEquals(Json.decodeFromJsonElement<CashClassificationResultDto>(body), actual)
                    val domain = actual.toDomain()
                    assertEquals(actual.projectionVersion, domain.projectionVersion)
                    assertEquals(actual.categoryId, domain.categoryId)
                    assertEquals(actual.projectionCount, domain.projectionCount)
                    assertEquals(actual.updatedTransactionCount, domain.updatedTransactionCount)
                    results += actual
                } finally { client.close() }
            }
            assertEquals(5, results.size)
            assertNotNull(results.first().categoryId)
            assertEquals(2, results.first().projectionCount)
            assertEquals(3, results.first().updatedTransactionCount)
            assertEquals(results[0], results[1])
            assertTrue(results.drop(2).all { it.categoryId == null && it == results.last() })
        }
    }
}
