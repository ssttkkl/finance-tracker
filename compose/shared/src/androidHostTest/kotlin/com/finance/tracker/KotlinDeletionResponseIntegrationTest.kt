package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinDeletionResponseIntegrationTest {
    @Test fun actualDeletionResponsesUseExistingRepositoryAndDomainMapping() = runTest {
        for (backend in RustResponseFixtures.databases) {
            val fixtures = RustResponseFixtures(backend)
            val impact = fixtures.load("deletion-impact")
            val deletion = fixtures.load("deletion-commit")
            val workspace = impact.getValue("workspace").jsonPrimitive.content
            val ids = impact.getValue("ids").jsonArray.map { it.jsonPrimitive.content }
            val version = impact.getValue("version").jsonPrimitive.long
            for (key in listOf("workspace", "ids", "version")) assertEquals(impact[key], deletion[key])
            val remaining = fixtures.load("remaining-impact")
            assertEquals(impact["workspace"], remaining["workspace"])
            assertNotEquals(impact["ids"], remaining["ids"])
            assertEquals(version + 1, remaining.getValue("version").jsonPrimitive.long)
            var calls = 0
            val engine = MockEngine { request ->
                val capture = listOf(impact, deletion, remaining)[calls++]
                val preview = capture !== deletion
                assertEquals(if (preview) HttpMethod.Post else HttpMethod.Delete, request.method)
                val path = "/api/v1/cash-projections" + if (preview) "/delete-impact" else ""
                assertEquals(path, request.url.encodedPath)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                assertEquals(capture["ids"], body["projection_ids"])
                assertEquals(capture["version"], body["projection_version"])
                if (preview) assertFalse("confirmed" in body) else assertEquals(JsonPrimitive(true), body["confirmed"])
                respond(capture.getValue("body").toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val repository = KtorFinanceRepository(client.forCapturedWorkspace(workspace))
                val preview = repository.fetchCashProjectionDeleteImpact(ids, version)
                assertEquals(1, preview.projectionCount)
                assertEquals(2, preview.transactionCount)
                assertEquals(1, preview.relationGroupCount)
                val result = repository.deleteCashProjections(ids, version)
                assertTrue(result.deleted)
                assertEquals(preview.projectionCount, result.projectionCount)
                assertEquals(preview.transactionCount, result.transactionCount)
                assertEquals(preview.relationGroupCount, result.relationGroupCount)
                assertEquals(version + 1, result.projectionVersion)
                val nextIds = remaining.getValue("ids").jsonArray.map { it.jsonPrimitive.content }
                val next = repository.fetchCashProjectionDeleteImpact(nextIds, result.projectionVersion)
                assertEquals(preview, next)
                assertEquals(3, calls)
            } finally { client.close() }
        }
    }
}
