package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinAccountResponseIntegrationTest {
    @Test fun rustAccountResponsesDecodeThroughTheExistingComposeCommands() = runTest {
        for (database in RustResponseFixtures.databases) {
            val captured = RustResponseFixtures(database).load("account-commands")
            val workspace = captured.getValue("workspace").jsonPrimitive.content
            val seen = mutableListOf<String>()
            for (item in captured.getValue("responses").jsonArray) {
                val source = item.jsonObject
                val method = source.getValue("method").jsonPrimitive.content
                val body = source.getValue("body")
                val expected = Json.decodeFromJsonElement<ImportAccountDto>(body)
                val input = source["request"]?.jsonObject
                val key = source["key"]?.jsonPrimitive?.content
                val engine = MockEngine { request ->
                    assertEquals(workspace, request.headers["x-ft-workspace-id"])
                    assertEquals(method, request.method.value)
                    val path = if (method == "POST") "/api/v1/accounts" else "/api/v1/accounts/by-id/${expected.accountId}"
                    assertEquals(path, request.url.encodedPath)
                    assertEquals(key, request.headers["Idempotency-Key"])
                    if (method == "GET") assertEquals("cash", request.url.parameters["view"])
                    else assertEquals(requireNotNull(input), Json.parseToJsonElement((request.body as TextContent).text).jsonObject)
                    seen += method
                    respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
                try {
                    val api = client.forCapturedWorkspace(workspace)
                    val actual = when (method) {
                        "POST" -> api.createImportAccount(expected.name, expected.type, expected.currencies, requireNotNull(key))
                        "PATCH" -> api.updateImportAccount(expected.accountId, expected.accountRevision - 1,
                            requireNotNull(input).getValue("patch").jsonObject, requireNotNull(key))
                        "DELETE" -> api.deleteImportAccount(expected.accountId, expected.accountRevision - 1, requireNotNull(key))
                        "GET" -> api.readImportAccount(expected.accountId)
                        else -> error(method)
                    }
                    assertEquals(expected, actual)
                    if (method == "GET") {
                        assertNull(actual.receiptId)
                        assertNull(actual.committed)
                    } else {
                        assertNotNull(actual.receiptId)
                        assertEquals(true, actual.committed)
                    }
                } finally { client.close() }
            }
            assertEquals(listOf("POST", "GET", "PATCH", "DELETE"), seen)
        }
    }

    @Test fun cashAndInvestmentViewsReachTheirComposeConsumers() = runTest {
        for (database in RustResponseFixtures.databases) for (view in listOf("cash", "investment")) {
            val captured = RustResponseFixtures(database).load("accounts-$view")
            val workspace = captured.getValue("workspace").jsonPrimitive.content
            val body = captured.getValue("body").jsonObject
            val expected = body.getValue("items").jsonArray
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                assertEquals("/api/v1/accounts", request.url.encodedPath)
                assertEquals(view, request.url.parameters["view"])
                respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val api = client.forCapturedWorkspace(workspace)
                val accounts = if (view == "cash") api.fetchCashAccounts() else api.fetchInvestmentAccounts()
                assertTrue(accounts.isNotEmpty())
                assertEquals(Json.decodeFromJsonElement<List<AccountDto>>(expected), accounts)
                if (view == "cash") assertEquals(accounts.map { it.id.toString() }, api.listCashImportAccounts().map { it.id })
            } finally { client.close() }
        }
    }
}
