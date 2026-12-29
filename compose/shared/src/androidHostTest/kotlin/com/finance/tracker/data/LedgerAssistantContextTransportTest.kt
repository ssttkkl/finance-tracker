package com.finance.tracker.data

import com.finance.tracker.core.TokenStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LedgerAssistantContextTransportTest {
    private val tokenStore = object : TokenStore {
        override suspend fun get(): String? = null
        override suspend fun set(value: String) = Unit
        override suspend fun clear() = Unit
    }

    @Test
    fun unsupportedOrMissingPolicyNeverSendsHistory() = runTest {
        for (body in listOf(
            null,
            """{"version":1,"maxHistoryBytes":491520,"skillCapability":"assistant-skills-v2"}""",
            """{"version":1,"maxHistoryBytes":491520}""",
            """{"version":1,"skillCapability":"assistant-skills-v3"}""",
            """{"maxHistoryBytes":491520,"skillCapability":"assistant-skills-v3"}""",
        )) {
            val methods = mutableListOf<HttpMethod>()
            val engine = MockEngine { request ->
                methods += request.method
                if (body == null) respond("{}", io.ktor.http.HttpStatusCode.NotFound)
                else respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val api = FinanceApiClient({ "https://fixture.example.invalid" }, tokenStore, engine)
            try {
                val credentials = ApiCredentialSnapshot("fixture-token", "https://fixture.example.invalid")
                val scoped = api.boundTo(credentials, "workspace-1")
                val executor = LedgerAssistantPromptExecutor(
                    scoped, credentials, scoped.requireCurrentRequest, conversationContext = LedgerAssistantContext(),
                ) {}
                kotlin.test.assertFails {
                    runLedgerAssistantAgent(executor, "chat", null, LedgerAssistantContinuation("private")) { _, _, _ ->
                        error("No tools expected")
                    }
                }
                assertEquals(listOf(HttpMethod.Get), methods)
            } finally { api.close() }
        }
    }

    @Test
    fun scopedCompactionAndOverflowRetryDoNotReplayTheCompletedTool() = runTest {
        val steps = mutableListOf<String>()
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        var normalRequests = 0
        val engine = MockEngine { request ->
            assertEquals(listOf("workspace-1"), request.headers.getAll("X-FT-Workspace-ID"))
            assertEquals("Bearer fixture-token", request.headers[HttpHeaders.Authorization])
            if (request.method == HttpMethod.Get) {
                steps += "policy"
                return@MockEngine respond("""{"version":1,"maxHistoryBytes":491520,"skillCapability":"assistant-skills-v3"}""", headers = json)
            }
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertEquals(JsonPrimitive(1), body["context_version"])
            assertEquals(JsonPrimitive("assistant-skills-v3"), body.getValue("capabilities").jsonArray.single())
            val history = body.getValue("messages").jsonArray
            if (body["purpose"] == JsonPrimitive("compaction")) {
                steps += "compaction"
                assertEquals(JsonPrimitive("Earlier question"), history.first().jsonObject["content"])
                assertEquals(2, history.size)
                return@MockEngine respond("""{"summary":"The earlier question was answered."}""", headers = json)
            }
            steps += "inference"
            when (++normalRequests) {
                1 -> respond("""{"role":"assistant","content":"${"Previous answer. ".repeat(100)}"}""", headers = json)
                2 -> respond(
                    """{"role":"assistant","tool_calls":[{"id":"read-once","type":"function","function":{"name":"read_skill","arguments":"{\"skill_id\":\"ft-api\"}"}}]}""",
                    headers = json,
                )
                3 -> {
                    assertEquals(JsonPrimitive("read-once"), history.last().jsonObject["tool_call_id"])
                    respond(
                        "data: {\"type\":\"error\",\"value\":\"assistant_provider_context_overflow\"}\n\n",
                        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                }
                4 -> {
                    assertTrue("<compacted-summary>" in history.first().jsonObject.toString())
                    assertEquals(JsonPrimitive("Current question"), history[1].jsonObject["content"])
                    assertEquals(JsonPrimitive("read-once"), history.last().jsonObject["tool_call_id"])
                    respond("""{"role":"assistant","content":"Finished"}""", headers = json)
                }
                else -> error("Unexpected additional model request")
            }
        }
        val api = FinanceApiClient({ "https://fixture.example.invalid" }, tokenStore, engine)
        try {
            val credentials = ApiCredentialSnapshot("fixture-token", "https://fixture.example.invalid")
            val scoped = api.boundTo(credentials, "workspace-1")
            fun executor() = LedgerAssistantPromptExecutor(
                scoped, credentials, scoped.requireCurrentRequest,
                conversationContext = LedgerAssistantContext(),
            ) { }
            val earlier = runLedgerAssistantAgent(executor(), "device-chat", null, LedgerAssistantContinuation("Earlier question")) { _, _, _ ->
                error("No tool expected in the earlier round")
            }
            var reads = 0
            val current = runLedgerAssistantAgent(
                executor(), "device-chat", earlier.checkpoint, LedgerAssistantContinuation("Current question"),
            ) { _, tool, _ ->
                assertEquals("read_skill", tool)
                reads++
                LedgerAssistantSkillOutcome(buildJsonObject { put("skill_id", "ft-api") })
            }
            assertEquals(1, reads)
            assertEquals("Finished", current.messages.last().reply)
            assertEquals(listOf("policy", "inference", "policy", "inference", "inference", "compaction", "inference"), steps)
        } finally {
            api.close()
        }
    }
}
