package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinCategoryResponseIntegrationTest {
    @Test fun directoryRefreshAfterRustCategoryCommands() = runTest {
        for (database in RustResponseFixtures.databases) {
            val sample = RustResponseFixtures(database).load("category-commands")
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val actions = mutableListOf<String>()
            for (value in sample.getValue("responses").jsonArray) {
                val source = value.jsonObject
                val path = source.getValue("path").jsonPrimitive.content
                val method = source.getValue("method").jsonPrimitive.content
                val request = source.getValue("request").jsonObject
                val revision = request.getValue("expected_revision").jsonPrimitive.long
                val expected = apiJson.decodeFromJsonElement<CashCategoryDirectoryItemDto>(source.getValue("body"))
                var calls = 0
                val engine = MockEngine { call ->
                    assertEquals(workspace, call.headers["x-ft-workspace-id"])
                    val result = if (++calls == 1) {
                        assertEquals(path, call.url.encodedPath)
                        assertEquals(method, call.method.value)
                        assertEquals(request, Json.parseToJsonElement((call.body as TextContent).text).jsonObject)
                        source.getValue("body")
                    } else {
                        assertEquals("/api/v1/cash-categories", call.url.encodedPath)
                        assertEquals(HttpMethod.Get, call.method)
                        source.getValue("directory")
                    }
                    respond(result.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
                try {
                    val api = client.forCapturedWorkspace(workspace)
                    val response = when {
                        path.endsWith("/reorder") -> {
                            actions += "reorder"
                            api.reorderCashCategory(expected.id, request.getValue("direction").jsonPrimitive.content,
                                revision, request.getValue("target_id").jsonPrimitive.content)
                        }
                        method == "PATCH" -> {
                            actions += "update"
                            api.updateCashCategory(expected.id, request.getValue("name").jsonPrimitive.content,
                                request.getValue("parent_id").jsonPrimitive.contentOrNull, request.getValue("description").jsonPrimitive.content, revision)
                        }
                        else -> {
                            actions += "create"
                            api.createCashCategory(request.getValue("name").jsonPrimitive.content, request.getValue("parent_id").jsonPrimitive.contentOrNull,
                                request.getValue("description").jsonPrimitive.content, revision)
                        }
                    }
                    assertEquals(expected, response)
                    val acknowledgement = response.toWriteResult()
                    val refreshed = api.fetchCashCategories().toDomain()
                    assertEquals(acknowledgement.revision, refreshed.revision)
                    assertEquals(revision + 1, refreshed.revision)
                    assertEquals(expected.name, refreshed.items.single { it.id == acknowledgement.id }.name)
                    if (method == "PATCH") assertTrue(refreshed.items.any { category ->
                        category.path.any { it.id == acknowledgement.id && it.name == expected.name }
                    })
                    assertEquals(2, calls)
                } finally { client.close() }
            }
            assertEquals(listOf("create", "update", "reorder"), actions)
        }
    }

    @Test fun emptyAndNestedDirectoriesPreserveAncestorPaths() = runTest {
        for (database in RustResponseFixtures.databases) for (case in listOf("empty", "nested")) {
            val sample = RustResponseFixtures(database).load("category-directories")
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val engine = MockEngine { call ->
                assertEquals(HttpMethod.Get, call.method)
                assertEquals(workspace, call.headers["x-ft-workspace-id"])
                assertEquals("/api/v1/cash-categories", call.url.encodedPath)
                respond(sample.getValue(case).toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val wire = client.forCapturedWorkspace(workspace).fetchCashCategories()
                val directory = wire.toDomain()
                assertEquals(wire.revision, directory.revision)
                assertEquals(wire.items.size, directory.items.size)
                assertEquals(case == "empty", directory.items.isEmpty())
                if (case == "nested") assertTrue(directory.items.any { it.path.isNotEmpty() })
                wire.items.zip(directory.items).forEach { (source, category) ->
                    assertEquals(source.path, category.path.map { it.name } + category.name)
                    assertTrue(category.path.none { it.id == category.id })
                }
            } finally { client.close() }
        }
    }
}
