package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinLedgerOptionsResponseIntegrationTest {
    @Test fun onlineCatalogPreservesOptionsForEveryRole() = runTest {
        for (database in RustResponseFixtures.databases) for (role in listOf("admin", "viewer", "editor")) {
            val sample = RustResponseFixtures(database).load("ledger-options-$role")
            assertEquals(role, sample.getValue("role").jsonPrimitive.content)
            val workspace = sample.getValue("workspace").jsonPrimitive.content
            val catalog = sample.getValue("catalog").jsonObject
            val expected = Json.decodeFromJsonElement<LedgerOptionsDto>(catalog.getValue("options"))
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("/api/v1/cash-ledger/catalog", request.url.encodedPath)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                respond(catalog.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val actual = KtorFinanceRepository(client.forCapturedWorkspace(workspace)).fetchLedgerOptions()
                assertEquals(expected, actual.toDto())
                assertEquals(17, actual.recordTypes.size)
                assertEquals(3, actual.relationTypes.size)
                assertEquals(listOf("ordinary_transfer", "cross_border_remittance", "internal_account_transfer"),
                    actual.recordTypes.single { it.value == "transfer_out" }.subtypes.map { it.value })
                assertEquals("", actual.recordTypes.single { it.value == "consumption" }.subtypes.single().label)
            } finally { client.close() }
        }
    }
}
