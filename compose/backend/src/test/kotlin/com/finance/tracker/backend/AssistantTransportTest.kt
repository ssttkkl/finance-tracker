package com.finance.tracker.backend

import com.finance.tracker.business.contracts.SystemSettingUpdateDto
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 系统配置驱动的推理：三协议等价、逐字段回写即时生效、未配置时维持既有降级。 */
internal class AssistantTransportTest {

    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val cipher = requireNotNull(SecretCipher.create("assistant-transport-secret-0123456789"))

    private class FakeHttp(private val status: Int = 200, private val body: String = "", private val contentType: String = "application/json") : AssistantHttp {
        val requests = mutableListOf<AssistantHttpRequest>()
        override fun send(request: AssistantHttpRequest): AssistantHttpResponse {
            requests.add(request)
            return AssistantHttpResponse(status, contentType, body.byteInputStream())
        }
    }

    private fun SystemConfigService.write(key: AssistantSetting, value: String) {
        val revision = snapshot().settings.first { it.key == key.key }.revision
        update(key.key, SystemSettingUpdateDto(value = value, expectedRevision = revision), "ops@example.com")
    }

    private fun SystemConfigService.writeSecret(key: AssistantSetting, secret: String) {
        val revision = snapshot().settings.first { it.key == key.key }.revision
        update(key.key, SystemSettingUpdateDto(secret = secret, expectedRevision = revision), "ops@example.com")
    }

    private fun withDatabase(block: (Database) -> Unit) {
        val directory = Files.createTempDirectory("ft-assistant-transport-")
        val database = Database("jdbc:sqlite:${directory.resolve("transport_test.db")}").also { it.bootstrapSchema() }
        block(database)
    }

    private fun readSomething(): JsonArray = buildJsonArray {
        add(buildJsonObject { put("role", "user"); put("content", "最近三笔") })
    }

    private fun openAiAnswer(text: String = "OK") =
        """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$text"}}]}"""

    @Test
    fun protocolAndModelChangesApplyToTheNextCallWithoutRestart() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "openai")
            config.write(AssistantSetting.ADDRESS, "https://api.openai.com/v1")
            config.write(AssistantSetting.MODEL, "gpt-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-openai")
            val http = FakeHttp(body = openAiAnswer())
            val inference = ConfiguredLedgerAssistantInference(config, http)

            assertTrue(inference.available)
            val first = runBlocking { inference.complete(readSomething(), LocalDate.parse("2026-12-08")) }
            assertEquals("OK", (first["content"] as? JsonPrimitive)?.content)
            assertEquals("https://api.openai.com/v1/chat/completions", http.requests.single().url.toString())
            assertEquals("Bearer sk-openai", http.requests.single().headers["Authorization"])
            assertTrue(http.requests.single().body.contains("\"model\":\"gpt-5\""))

            config.write(AssistantSetting.PROTOCOL, "anthropic")
            config.write(AssistantSetting.MODEL, "claude-sonnet-4-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-ant")
            val anthropicHttp = FakeHttp(
                body = """{"stop_reason":"end_turn","content":[{"type":"text","text":"OK"}]}""",
            )
            val anthropic = ConfiguredLedgerAssistantInference(config, anthropicHttp)
            runBlocking { anthropic.complete(readSomething(), null) }
            assertEquals("https://api.openai.com/v1/messages", anthropicHttp.requests.single().url.toString())
            assertEquals("sk-ant", anthropicHttp.requests.single().headers["x-api-key"])
            assertEquals("2023-06-01", anthropicHttp.requests.single().headers["anthropic-version"])
            assertTrue(anthropicHttp.requests.single().body.contains("claude-sonnet-4-5"))
        }
    }

    @Test
    fun geminiUsesGenerateContentForBufferedCallsAndEventStreamForStreaming() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "gemini")
            config.write(AssistantSetting.ADDRESS, "https://generativelanguage.googleapis.com/v1beta")
            config.write(AssistantSetting.MODEL, "gemini-2.5-pro")
            config.writeSecret(AssistantSetting.API_KEY, "gm-key")

            val buffered = FakeHttp(
                body = """{"candidates":[{"content":{"parts":[{"text":"OK"}]},"finishReason":"STOP"}]}""",
            )
            runBlocking { ConfiguredLedgerAssistantInference(config, buffered).complete(readSomething(), null) }
            assertEquals(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent",
                buffered.requests.single().url.toString(),
            )
            assertEquals("gm-key", buffered.requests.single().headers["x-goog-api-key"])
            assertTrue(buffered.requests.single().body.contains("systemInstruction"))

            val streamBody = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"OK\"}]},\"finishReason\":\"STOP\"}]}\n\n"
            val streaming = FakeHttp(body = streamBody, contentType = "text/event-stream")
            val frames = mutableListOf<JsonObject>()
            runBlocking {
                ConfiguredLedgerAssistantInference(config, streaming)
                    .stream(readSomething(), null) { frames.add(it) }
            }
            assertTrue(streaming.requests.single().url.toString().endsWith(":streamGenerateContent?alt=sse"))
            assertEquals(listOf("text", "complete"), frames.map { it["type"]!!.jsonPrimitive.content })
        }
    }

    @Test
    fun unreadableSecretAndMissingSettingsDegradeToUnavailable() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "openai")
            config.write(AssistantSetting.ADDRESS, "https://api.openai.com/v1")
            config.write(AssistantSetting.MODEL, "gpt-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-openai")

            val otherCipher = requireNotNull(SecretCipher.create("a-different-deployment-secret-0123456789"))
            val rotated = SystemConfigService(database, otherCipher, now = { now })
            assertFalse(ConfiguredLedgerAssistantInference(rotated, FakeHttp(body = openAiAnswer())).available)
            assertFailsWith<LedgerAssistantUnavailable> {
                runBlocking { ConfiguredLedgerAssistantInference(rotated, FakeHttp(body = openAiAnswer())).complete(readSomething(), null) }
            }

            val empty = SystemConfigService(database, cipher, now = { now })
            empty.update(AssistantSetting.API_KEY.key, SystemSettingUpdateDto(secretAction = "clear",
                expectedRevision = empty.snapshot().settings.first { it.key == AssistantSetting.API_KEY.key }.revision), "ops@example.com")
            assertFalse(ConfiguredLedgerAssistantInference(empty, FakeHttp(body = openAiAnswer())).available)
        }
    }

    @Test
    fun jsonFallbackStillValidatesToolCalls() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "openai")
            config.write(AssistantSetting.ADDRESS, "https://api.openai.com/v1")
            config.write(AssistantSetting.MODEL, "gpt-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-openai")
            val gatewayIgnoresStream = FakeHttp(
                body = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"",
                    "tool_calls":[{"id":"call_1","type":"function","function":{"name":"drop_database","arguments":"{}"}}]}}]}""",
            )
            val frames = mutableListOf<JsonObject>()
            assertFailsWith<LedgerAssistantUnavailable> {
                runBlocking {
                    ConfiguredLedgerAssistantInference(config, gatewayIgnoresStream)
                        .stream(readSomething(), null) { frames.add(it) }
                }
            }
            assertTrue(frames.isEmpty())
        }
    }

    @Test
    fun geminiJsonFallbackIsParsedWithTheGeminiShape() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "gemini")
            config.write(AssistantSetting.ADDRESS, "https://generativelanguage.googleapis.com/v1beta")
            config.write(AssistantSetting.MODEL, "gemini-2.5-pro")
            config.writeSecret(AssistantSetting.API_KEY, "gm-key")
            val gatewayIgnoresStream = FakeHttp(
                body = """{"candidates":[{"content":{"parts":[{"text":"OK"}]},"finishReason":"STOP"}]}""",
            )
            val frames = mutableListOf<JsonObject>()
            runBlocking {
                ConfiguredLedgerAssistantInference(config, gatewayIgnoresStream)
                    .stream(readSomething(), null) { frames.add(it) }
            }
            assertEquals(listOf("text", "complete"), frames.map { it["type"]!!.jsonPrimitive.content })
        }
    }

    @Test
    fun upstreamErrorsKeepTheExistingMapping() {
        withDatabase { database ->
            val config = SystemConfigService(database, cipher, now = { now })
            config.write(AssistantSetting.PROTOCOL, "openai")
            config.write(AssistantSetting.ADDRESS, "https://api.openai.com/v1")
            config.write(AssistantSetting.MODEL, "gpt-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-openai")

            val overflow = FakeHttp(status = 400, body = """{"error":{"code":"context_length_exceeded","message":"Too long"}}""")
            assertFailsWith<LedgerAssistantProviderOverflow> {
                runBlocking { ConfiguredLedgerAssistantInference(config, overflow).complete(readSomething(), null) }
            }
            val unauthorized = FakeHttp(status = 401, body = """{"error":{"message":"bad key"}}""")
            assertFailsWith<LedgerAssistantUnavailable> {
                runBlocking { ConfiguredLedgerAssistantInference(config, unauthorized).complete(readSomething(), null) }
            }
        }
    }

    @Test
    fun unconfiguredInstanceKeepsTheExistingUnavailableContract() {
        val directory = Files.createTempDirectory("ft-assistant-unconfigured-")
        val database = Database("jdbc:sqlite:${directory.resolve("unconfigured.db")}").also { it.bootstrapSchema() }
        val token = AuthenticationService(database, now = { now }).register(
            "assistant-unconfigured@example.invalid", "synthetic password for ledger assistant",
        ).accessToken
        val workspace = checkNotNull(WorkspaceService(database, now = { now }).create(token, "Unconfigured").activeWorkspaceId)
        val config = SystemConfigService(database, cipher, now = { now })
        val http = FakeHttp(body = openAiAnswer())

        testApplication {
            application {
                financeModule(
                    database, clock = { now }, runCashImportWorker = false,
                    assistantInference = ConfiguredLedgerAssistantInference(config, http),
                    systemConfig = config,
                )
            }
            val policy = client.get(LEDGER_ASSISTANT_INFERENCE_PATH) {
                bearerAuth(token)
                header("X-FT-Workspace-ID", workspace)
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, policy.status)
            assertTrue(policy.bodyAsText().contains("assistant_unavailable"))

            val inference = client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                bearerAuth(token)
                header("X-FT-Workspace-ID", workspace)
                setBody("""[{"role":"user","content":"最近三笔"}]""")
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, inference.status)
            assertTrue(inference.bodyAsText().contains("assistant_unavailable"))
            assertTrue(http.requests.isEmpty())

            config.write(AssistantSetting.PROTOCOL, "openai")
            config.write(AssistantSetting.ADDRESS, "https://api.openai.com/v1")
            config.write(AssistantSetting.MODEL, "gpt-5")
            config.writeSecret(AssistantSetting.API_KEY, "sk-openai")

            assertEquals(HttpStatusCode.OK, client.get(LEDGER_ASSISTANT_INFERENCE_PATH) {
                bearerAuth(token)
                header("X-FT-Workspace-ID", workspace)
            }.status)
            val configured = client.post(LEDGER_ASSISTANT_INFERENCE_PATH) {
                bearerAuth(token)
                header("X-FT-Workspace-ID", workspace)
                setBody("""[{"role":"user","content":"最近三笔"}]""")
            }
            assertEquals(HttpStatusCode.OK, configured.status)
            val answered = parseAssistantJson(configured.bodyAsText().toByteArray()) as JsonObject
            assertEquals("OK", (answered["content"] as JsonPrimitive).content)
            assertEquals(1, http.requests.size)
        }
    }
}
