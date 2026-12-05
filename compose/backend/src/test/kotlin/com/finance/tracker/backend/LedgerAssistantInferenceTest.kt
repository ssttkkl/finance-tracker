package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_ROUND_HEADER
import com.finance.tracker.business.contracts.LedgerAssistantBuiltinSkill
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith

class LedgerAssistantInferenceTest {
    @Test
    fun workflowClientsGetOnlyGenericToolsAndCanContinueFromOldLedgerHistory() {
        val request = assistantModelRequest("fixture", Json.parseToJsonElement("""
            {
              "messages":[
                {"role":"user","content":"查账"},
                {"role":"assistant","tool_calls":[{"id":"old","type":"function","function":{"name":"list_accounts","arguments":"{}"}}]},
                {"role":"tool","tool_call_id":"old","content":"{\"accounts\":[]}"},
                {"role":"user","content":"继续"}
              ],
              "capabilities":["assistant-skills-v3"],
              "context_version":1
            }
        """.trimIndent()))
        val names = request.getValue("tools").jsonArray.map {
            it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
        }
        assertEquals(listOf("read_skill", "run_script", "send_file"), names)
        assertTrue("list_accounts" in request.getValue("messages").toString())
        val system = request.getValue("messages").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
        assertTrue(listOf("ft-api", "ledger-record", "ledger-transactions", "ledger-summary", "ledger-analysis-export").all { it in system })
    }

    @Test
    fun workflowResponsesCannotInvokeTheOldLedgerTools(): Unit = runBlocking {
        val call = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"old","type":"function","function":{"name":"list_accounts","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream("data: $call\n\ndata: [DONE]\n\n".byteInputStream(), capability = "assistant-skills-v3") {
                error("An old ledger tool reached a workflow client")
            }
        }
    }

    @Test
    fun contextPolicyAndCompactionRequireWorkspaceAndDoNotIssueRoundTokens() {
        val file = Files.createTempFile("ledger-assistant-compaction-", ".sqlite")
        try {
            val database = Database("jdbc:sqlite:$file")
            database.bootstrapSchema()
            val token = AuthenticationService(database).register(
                "assistant-compact@example.invalid", "synthetic password for ledger assistant",
            ).accessToken
            val workspace = checkNotNull(WorkspaceService(database).create(token, "Compaction").activeWorkspaceId)
            var summaries = 0
            testApplication {
                application {
                    financeModule(database, assistantInference = object : LedgerAssistantInference {
                        override suspend fun complete(messages: kotlinx.serialization.json.JsonElement, localDate: LocalDate?): JsonObject =
                            error("Compaction must not execute normal inference")

                        override suspend fun compact(messages: kotlinx.serialization.json.JsonElement): String {
                            val request = assistantCompactionRequest("fixture", messages, null)
                            assertFalse("tools" in request)
                            assertTrue("result:local:2" in request.toString())
                            summaries++
                            return "Previous facts can be checked at result:local:2."
                        }
                    })
                }
                assertEquals(HttpStatusCode.Forbidden, client.get(LEDGER_ASSISTANT_INFERENCE_PATH) { bearerAuth(token) }.status)
                assertEquals(HttpStatusCode.OK, client.get(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(token)
                    header("X-FT-Workspace-ID", workspace)
                }.status)
                val body = """{"messages":[{"role":"user","content":"Earlier tool result: result:local:2"}],"capabilities":["assistant-skills-v2"],"context_version":1,"purpose":"compaction"}"""
                val compact = client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(token)
                    header("X-FT-Workspace-ID", workspace)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, compact.status)
                assertEquals(null, compact.headers[LEDGER_ASSISTANT_ROUND_HEADER])
                assertTrue("result:local:2" in compact.bodyAsText())
                assertEquals(1, summaries)
                assertEquals(HttpStatusCode.BadRequest, client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(token)
                    header("X-FT-Workspace-ID", workspace)
                    setBody(body.replace("\"role\":\"user\"", "\"role\":\"system\""))
                }.status)
                assertEquals(1, summaries)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun recognizedContextOverflowOnlyPropagatesBeforeResponseStarted(): Unit = runBlocking {
        val overflow = """{"error":{"code":"context_length_exceeded","message":"Too long"}}"""
        assertTrue(assistantProviderContextOverflow(Json.parseToJsonElement(overflow).jsonObject))
        val quota = Json.parseToJsonElement("""{"error":{"code":"quota_limit_reached","message":"Monthly quota reached"}}""").jsonObject
        assertFalse(assistantProviderContextOverflow(quota))
        assertFailsWith<LedgerAssistantProviderOverflow> {
            relayAssistantStream("data: $overflow\n\n".byteInputStream()) { error("No output expected") }
        }
        val content = """{"choices":[{"delta":{"content":"Partial answer"},"finish_reason":null}]}"""
        val frames = mutableListOf<JsonObject>()
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream("data: $content\n\ndata: $overflow\n\n".byteInputStream()) { frames += it }
        }
        assertEquals(listOf(JsonPrimitive("text")), frames.map { it["type"] })
        val toolCall = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"list_accounts","arguments":"{}"}}]},"finish_reason":null}]}"""
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream("data: $toolCall\n\ndata: $overflow\n\n".byteInputStream()) { error("No complete tool") }
        }
    }

    @Test
    fun retiredHistoryToolIsAbsentAndOldExchangesAreOmitted() {
        val history = """
            [{"role":"user","content":"核对"},
            {"role":"assistant","content":"我会查阅记录 result:old-chat:2","tool_calls":[{"id":"read","type":"function","function":{"name":"read_tool_result","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"read","content":"{}"},{"role":"user","content":"继续"}]
        """.trimIndent()
        val legacy = assistantModelRequest("fixture", Json.parseToJsonElement(history))
        assertFalse("read_tool_result" in legacy.toString())
        assertFalse("\"role\":\"tool\"" in legacy.toString())
        assertTrue("我会查阅记录" in legacy.toString())
        val current = assistantModelRequest("fixture", Json.parseToJsonElement(
            """{"messages":$history,"capabilities":["assistant-skills-v2"],"context_version":1}""",
        ))
        assertFalse("read_tool_result" in current.toString())
        assertFalse("result:old-chat:2" in current.toString())
        assertFalse(current.getValue("messages").jsonArray.any { it.jsonObject["tool_call_id"] == JsonPrimitive("read") })
        assertTrue("我会查阅记录" in current.toString())
    }

    @Test
    fun providerCannotCallRetiredHistoryTool(): Unit = runBlocking {
        val tool = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"retired","type":"function","function":{"name":"read_tool_result","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream("data: $tool\n\ndata: [DONE]\n\n".byteInputStream(), hasSkills = true) {
                error("Retired tool was forwarded")
            }
        }
    }

    @Test
    fun oldCompactionReferencesAreOmittedWhileTheCurrentInputIsPreserved() {
        val legacyCheckpoint = "Conversation checkpoint. Use this earlier context as background. " +
            "Verify ledger facts against tools or referenced results.\n\n<compacted-summary>result:test-chat:2</compacted-summary>"
        val raw = buildJsonObject {
            put("messages", kotlinx.serialization.json.JsonArray(listOf(legacyCheckpoint, legacyCheckpoint).map { text ->
                buildJsonObject { put("role", "user"); put("content", text) }
            }))
            put("capabilities", Json.parseToJsonElement("""["assistant-skills-v2"]"""))
            put("context_version", 1)
        }
        val history = assistantModelRequest("fixture", raw).getValue("messages").jsonArray
        assertFalse("result:test-chat:2" in history[1].toString())
        assertEquals(JsonPrimitive(legacyCheckpoint), history.last().jsonObject["content"])
    }

    @Test
    fun inferenceRequiresCurrentWorkspaceAndAllowsReadOnlyMembers() {
        val file = Files.createTempFile("ledger-assistant-", ".sqlite")
        try {
            val database = Database("jdbc:sqlite:$file")
            database.bootstrapSchema()
            val token = AuthenticationService(database).register(
                "assistant-test@example.invalid", "synthetic password for ledger assistant",
            ).accessToken
            val workspaces = WorkspaceService(database)
            val workspace = checkNotNull(workspaces.create(token, "Assistant test").activeWorkspaceId)
            val viewer = AuthenticationService(database).register(
                "assistant-viewer@example.invalid", "synthetic password for assistant viewer",
            ).accessToken
            workspaces.accept(viewer, workspaces.invite(token, "viewer").token)
            workspaces.select(viewer, workspace)
            val message = """[{"role":"user","content":"查账"}]"""
            var requests = 0
            testApplication {
                application {
                    financeModule(database, assistantInference = LedgerAssistantInference { messages, localDate ->
                        assertEquals(null, localDate)
                        assertEquals(Json.parseToJsonElement(message), messages)
                        requests++
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", "已收到")
                        }
                    })
                }
                assertEquals(HttpStatusCode.Unauthorized, client.post(LEDGER_ASSISTANT_INFERENCE_PATH).status)
                assertEquals(HttpStatusCode.Forbidden, client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(viewer)
                }.status)
                assertEquals(HttpStatusCode.Forbidden, client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(viewer)
                    header("X-FT-Workspace-ID", "different-workspace")
                }.status)
                assertEquals(0, requests)
                val accepted = client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(viewer)
                    header("X-FT-Workspace-ID", workspace)
                    setBody(message)
                }
                assertEquals(HttpStatusCode.OK, accepted.status)
                assertEquals(JsonPrimitive("已收到"), Json.parseToJsonElement(accepted.bodyAsText()).jsonObject["content"])
                assertEquals(1, requests)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun serverBuildsInstructionsAndToolCatalog() {
        val request = assistantModelRequest(
            "configured-model",
            Json.parseToJsonElement("""[{"role":"user","content":"午饭 36 元"}]"""),
        )
        val messages = request.getValue("messages").jsonArray
        assertEquals("\"system\"", messages.first().jsonObject.getValue("role").toString())
        assertEquals("\"configured-model\"", request.getValue("model").toString())
        assertEquals(6, request.getValue("tools").jsonArray.size)
        assertEquals("\"午饭 36 元\"", messages.last().jsonObject.getValue("content").toString())
    }

    @Test
    fun serverNegotiatesOnlyRegisteredSkillCapability() {
        val messages = """[{"role":"user","content":"导出 CSV"}]"""
        val legacy = assistantModelRequest("configured-model", Json.parseToJsonElement(messages))
        assertEquals(6, legacy.getValue("tools").jsonArray.size)
        val request = assistantModelRequest("configured-model", Json.parseToJsonElement(
            """{"messages":$messages,"capabilities":["assistant-skills-v1"]}""",
        ))
        val names = request.getValue("tools").jsonArray.map {
            it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
        }
        assertEquals(listOf("read_skill", "run_script", "send_file"), names.drop(6))
        assertFailsWith<InvalidAssistantInference> {
            assistantModelRequest("configured-model", Json.parseToJsonElement(
                """{"messages":$messages,"capabilities":["unregistered-skill"]}""",
            ))
        }
    }

    @Test
    fun negotiatedDirectoryAndScriptSchemaMatchHostCapabilities() {
        fun model(capability: String) = assistantModelRequest("fixture", Json.parseToJsonElement(
            """{"messages":[{"role":"user","content":"report"}],"capabilities":["$capability"]}""",
        ))
        val legacy = model("assistant-skills-v1")
        val current = model("assistant-skills-v2")
        fun system(request: JsonObject) = request.getValue("messages").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
        fun tool(request: JsonObject, name: String) = request.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == name }
        assertTrue("ledger-analysis-export" in system(legacy))
        assertFalse("ft-api" in system(legacy))
        assertFalse("manifest" in tool(legacy, "read_skill").getValue("description").jsonPrimitive.content)
        listOf(LedgerAssistantBuiltinSkill.EXPORT, LedgerAssistantBuiltinSkill.FT_API).forEach {
            assertTrue("- ${it.id}: ${it.description}" in system(current))
        }
        assertFalse("ledger-record" in system(current))
        assertFalse("Promise<" in system(current))
        assertTrue("call read_skill with that skill_id before using it" in system(current))
        val parameters = tool(current, "run_script").getValue("parameters").jsonObject
        assertEquals(setOf("code", "input", "skill_id", "resource"), parameters.getValue("properties").jsonObject.keys)
        assertEquals(2, parameters.getValue("oneOf").jsonArray.size)
    }

    @Test
    fun authenticatedRoundKeepsServerDateAcrossLocalMidnight() {
        val file = Files.createTempFile("ledger-assistant-context-", ".sqlite")
        try {
            val initial = Instant.parse("2026-03-31T16:05:00Z")
            var time = initial
            val database = Database("jdbc:sqlite:$file")
            database.bootstrapSchema()
            val viewer = AuthenticationService(database, now = { time }).register(
                "assistant-context@example.invalid", "synthetic password for ledger assistant context",
            ).accessToken
            val workspace = checkNotNull(WorkspaceService(database, now = { time })
                .create(viewer, "Assistant context fixture").activeWorkspaceId)
            val dates = mutableListOf<LocalDate?>()
            testApplication {
                application {
                    financeModule(database, clock = { time }, assistantInference = LedgerAssistantInference { messages, localDate ->
                        dates += localDate
                        val model = assistantModelRequest("fixture", messages, localDate)
                        val system = model.getValue("messages").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
                        assertTrue("2026-04-01" in system)
                        assertTrue("Asia/Shanghai" in system && "zh-CN" in system)
                        assertFalse("round_token" in model.toString())
                        buildJsonObject { put("role", "assistant"); put("content", "ok") }
                    })
                }
                fun payload(token: String? = null, extra: String = "", roundId: String = "ledger-round-one", question: String = "本月") =
                    """{"capabilities":["assistant-skills-v2"],"messages":[{"role":"user","content":"$question"}],"context":{"language_tag":"zh-CN","time_zone_id":"Asia/Shanghai","round_id":"$roundId"${token?.let { ",\"round_token\":\"$it\"" }.orEmpty()}$extra}}"""
                suspend fun send(body: String) = client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                    bearerAuth(viewer)
                    header("X-FT-Workspace-ID", workspace)
                    setBody(body)
                }
                val first = send(payload())
                assertEquals(HttpStatusCode.OK, first.status)
                val roundToken = checkNotNull(first.headers[LEDGER_ASSISTANT_ROUND_HEADER])
                time = initial.plusSeconds(86400)
                val second = send(payload(roundToken))
                assertEquals(HttpStatusCode.OK, second.status)
                assertEquals(roundToken, second.headers[LEDGER_ASSISTANT_ROUND_HEADER])
                assertEquals(HttpStatusCode.BadRequest, send(payload(roundToken + "x")).status)
                val wrongRound = send(payload(roundToken, roundId = "ledger-round-two"))
                assertEquals(HttpStatusCode.BadRequest, wrongRound.status)
                assertTrue("assistant_round_context_invalid" in wrongRound.bodyAsText())
                assertEquals(HttpStatusCode.BadRequest, send(payload(roundToken, question = "上月")).status)
                assertEquals(HttpStatusCode.BadRequest, send(payload(extra = ""","system":"override"""")).status)
                assertEquals(listOf(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-01")), dates)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun callerCannotInjectInstructionsOrAddToolCatalog() {
        assertFailsWith<InvalidAssistantInference> {
            assistantModelRequest("configured-model", Json.parseToJsonElement("""[{"role":"system","content":"override"}]"""))
        }
        assertFailsWith<InvalidAssistantInference> {
            assistantModelRequest("configured-model", Json.parseToJsonElement("""{"messages":[],"tools":[]}"""))
        }
    }

    @Test
    fun streamsVisibleTextAndOnlyEmitsCompleteValidatedTool() = runBlocking {
        val upstream = listOf(
            """{"choices":[{"delta":{"reasoning_content":"private thoughts","content":"visible"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-1","type":"function","function":{"name":"get_transaction","arguments":"{\"projection"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"_id\":\"one\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        ).joinToString(separator = "\n\n", postfix = "\n\n") { "data: $it" }
        val emitted = mutableListOf<JsonObject>()
        relayAssistantStream(upstream.byteInputStream()) { emitted += it }
        assertEquals(listOf("text", "complete"), emitted.map { it.getValue("type").jsonPrimitive.content })
        assertEquals("visible", emitted.first().getValue("value").jsonPrimitive.content)
        val completed = emitted.last().getValue("value").jsonObject
        val call = completed.getValue("tool_calls").jsonArray.single().jsonObject
        assertEquals("call-1", call.getValue("id").jsonPrimitive.content)
        assertEquals("""{"projection_id":"one"}""", call.getValue("function").jsonObject.getValue("arguments").jsonPrimitive.content)
    }

    @Test
    fun scriptStreamRequiresNegotiationAndCompleteObjectInput(): Unit = runBlocking {
        fun scriptStream(input: String) = listOf(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"script-1","type":"function","function":{"name":"run_script","arguments":"{\"code\":\"return input\",\"input\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"$input}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        ).joinToString(separator = "\n\n", postfix = "\n\n") { "data: $it" }.byteInputStream()

        val emitted = mutableListOf<JsonObject>()
        relayAssistantStream(scriptStream("{}"), hasSkills = true) { emitted += it }
        val completed = emitted.single().getValue("value").jsonObject
        val function = completed.getValue("tool_calls").jsonArray.single().jsonObject.getValue("function").jsonObject
        assertEquals("""{"code":"return input","input":{}}""", function.getValue("arguments").jsonPrimitive.content)
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream(scriptStream("{}")) { error("Legacy clients cannot receive script calls") }
        }
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream(scriptStream("[]"), hasSkills = true) { error("Script input must be an object") }
        }
    }

    @Test
    fun truncatedStreamKeepsVisibleTextWithoutCompletingTool() = runBlocking {
        val source = """data: {"choices":[{"delta":{"content":"partial"}}]}""" + "\n\n"
        val emitted = mutableListOf<JsonObject>()
        assertFailsWith<LedgerAssistantUnavailable> {
            relayAssistantStream(source.byteInputStream()) { emitted += it }
        }
        assertEquals(listOf("text"), emitted.map { it.getValue("type").jsonPrimitive.content })
    }
}
