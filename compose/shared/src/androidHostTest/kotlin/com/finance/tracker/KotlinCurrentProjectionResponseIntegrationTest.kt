package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinCurrentProjectionResponseIntegrationTest {
    @Test fun actualRustCurrentGroupsUseSharedMembersAndTheExistingRepository() = runTest {
        for (backend in RustResponseFixtures.databases) {
            val fixtures = RustResponseFixtures(backend)
            val states = mutableSetOf<String>()
            for (name in listOf("confirmed-members", "pending-members", "merged-members")) {
                val sample = fixtures.load(name)
                val workspace = sample.getValue("workspace").jsonPrimitive.content
                val id = sample.getValue("projection").jsonPrimitive.content
                val detail = sample.getValue("body").jsonObject
                val members = detail.getValue("members").jsonArray
                val engine = MockEngine { request ->
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals("/api/v1/cash-ledger/members", request.url.encodedPath)
                    assertEquals(workspace, request.headers["x-ft-workspace-id"])
                    val sent = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals(buildJsonObject { put("projection_id", id) }, sent)
                    respond(detail.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
                try {
                    val actual = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace)).currentGroup(id)
                    assertEquals(detail.getValue("projection_version").jsonPrimitive.long, actual.projectionVersion)
                    assertEquals(if (name == "merged-members") 2 else 1, actual.members.size)
                    assertEquals(members.size, actual.members.size)
                    for ((index, member) in actual.members.withIndex()) {
                        val expected = members[index].jsonObject
                        assertEquals(expected.getValue("transaction_id").jsonPrimitive.content, member.transactionId)
                        assertEquals(expected.getValue("row_revision").jsonPrimitive.long, member.rowRevision)
                        assertEquals(expected.getValue("confirmation_status").jsonPrimitive.content, member.confirmationStatus)
                        states += member.confirmationStatus
                    }
                    if (name == "confirmed-members") {
                        assertEquals(Long.MAX_VALUE, actual.projectionVersion)
                        assertEquals(Long.MAX_VALUE, actual.members.single().rowRevision)
                    }
                } finally { client.close() }
            }
            assertEquals(setOf("pending", "confirmed"), states)
        }
    }
}
