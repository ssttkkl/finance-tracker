package com.finance.tracker.backend

import com.finance.tracker.business.contracts.AssistantConnectionTestDto
import com.finance.tracker.business.contracts.AssistantModelsDto
import com.finance.tracker.business.contracts.SystemSettingUpdateDto
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** 「测试连接」与「获取模型列表」两个运维自检动作。 */
internal class AdminAssistantSelfCheckHttpTest {

    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val cipher = requireNotNull(SecretCipher.create("admin-self-check-secret-0123456789ab"))
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeHttp(private val status: Int, private val body: String) : AssistantHttp {
        val requests = mutableListOf<AssistantHttpRequest>()
        override fun post(request: AssistantHttpRequest): AssistantHttpResponse {
            requests.add(request)
            return AssistantHttpResponse(status, "application/json", body.byteInputStream())
        }
    }

    private fun SystemConfigService.configure(protocol: String = "openai", address: String = "https://api.openai.com/v1") {
        fun put(key: AssistantSetting, value: String) = update(
            key.key,
            SystemSettingUpdateDto(value = value, expectedRevision = snapshot().settings.first { it.key == key.key }.revision),
            "ops@example.com",
        )
        put(AssistantSetting.PROTOCOL, protocol)
        put(AssistantSetting.ADDRESS, address)
        put(AssistantSetting.MODEL, "gpt-5")
        update(
            AssistantSetting.API_KEY.key,
            SystemSettingUpdateDto(secret = "sk-probe", expectedRevision = snapshot().settings.first { it.key == AssistantSetting.API_KEY.key }.revision),
            "ops@example.com",
        )
    }

    private fun withServer(
        http: FakeHttp,
        block: suspend (HttpClient, SystemConfigService, String, String) -> Unit,
    ) {
        val directory = Files.createTempDirectory("ft-admin-self-check-")
        val database = Database("jdbc:sqlite:${directory.resolve("self_check.db")}").also { it.bootstrapSchema() }
        val authentication = AuthenticationService(database, now = { now })
        val admin = authentication.register("ops@example.com", "admin-password")
        val member = authentication.register("member@example.com", "member-password")
        val config = SystemConfigService(database, cipher, now = { now })
        testApplication {
            application {
                financeModule(
                    database, runCashImportWorker = false,
                    systemAdmins = setOf("ops@example.com"),
                    systemConfig = config,
                    assistantSelfCheck = AssistantSelfCheck(http),
                )
            }
            block(client, config, admin.accessToken, member.accessToken)
        }
    }

    @Test
    fun onlySystemAdminsMayProbe() {
        withServer(FakeHttp(200, """{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")) { client, _, adminToken, memberToken ->
            assertEquals(HttpStatusCode.Unauthorized, client.post(ADMIN_ASSISTANT_TEST_PATH).status)
            assertEquals(HttpStatusCode.Forbidden, client.post(ADMIN_ASSISTANT_TEST_PATH) { bearerAuth(memberToken) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.get(ADMIN_ASSISTANT_MODELS_PATH) { bearerAuth(memberToken) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post(ADMIN_ASSISTANT_TEST_PATH) { bearerAuth(adminToken) }.status)
        }
    }

    @Test
    fun unconfiguredConnectionReportsUnavailableWithoutCallingUpstream() {
        val http = FakeHttp(200, """{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        withServer(http) { client, _, adminToken, _ ->
            val response = client.post(ADMIN_ASSISTANT_TEST_PATH) { bearerAuth(adminToken) }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("system_setting_assistant_unavailable"))
            assertEquals(HttpStatusCode.BadRequest, client.get(ADMIN_ASSISTANT_MODELS_PATH) { bearerAuth(adminToken) }.status)
            assertTrue(http.requests.isEmpty())
        }
    }

    @Test
    fun probeSendsOneRealRequestAndReportsTheReply() {
        val http = FakeHttp(200, """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}""")
        withServer(http) { client, config, adminToken, _ ->
            config.configure()
            val result = json.decodeFromString<AssistantConnectionTestDto>(
                client.post(ADMIN_ASSISTANT_TEST_PATH) { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertTrue(result.ok)
            assertEquals("openai", result.protocol)
            assertEquals("gpt-5", result.model)
            assertEquals("https://api.openai.com/v1/chat/completions", result.endpoint)
            assertEquals("OK", result.message)
            assertEquals(200, result.status)
            assertTrue(result.latencyMs >= 0)
            assertTrue(http.requests.single().body.contains("Reply OK"))
            assertFalse(http.requests.single().body.contains("assistant.api_key"))
        }
    }

    @Test
    fun probeKeepsTheUpstreamErrorMessage() {
        val http = FakeHttp(401, """{"error":{"message":"Incorrect API key provided","code":"invalid_api_key"}}""")
        withServer(http) { client, config, adminToken, _ ->
            config.configure()
            val result = json.decodeFromString<AssistantConnectionTestDto>(
                client.post(ADMIN_ASSISTANT_TEST_PATH) { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertFalse(result.ok)
            assertEquals(401, result.status)
            assertTrue(result.message.contains("Incorrect API key provided"))
        }
    }

    @Test
    fun modelListIsReadFromTheUpstreamCatalogue() {
        val http = FakeHttp(200, """{"data":[{"id":"gpt-5"},{"id":"gpt-4.1"},{"id":"gpt-5"}]}""")
        withServer(http) { client, config, adminToken, _ ->
            config.configure()
            val models = json.decodeFromString<AssistantModelsDto>(
                client.get(ADMIN_ASSISTANT_MODELS_PATH) { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertEquals(listOf("gpt-4.1", "gpt-5"), models.models)
            assertEquals("GET", http.requests.single().method)
            assertEquals("https://api.openai.com/v1/models", http.requests.single().url.toString())
        }
    }

    @Test
    fun geminiModelNamesAreStrippedOfTheirPrefix() {
        val http = FakeHttp(200, """{"models":[{"name":"models/gemini-2.5-pro"},{"name":"models/gemini-2.5-flash"}]}""")
        withServer(http) { client, config, adminToken, _ ->
            config.configure(protocol = "gemini", address = "https://generativelanguage.googleapis.com/v1beta")
            val models = json.decodeFromString<AssistantModelsDto>(
                client.get(ADMIN_ASSISTANT_MODELS_PATH) { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), models.models)
            assertTrue(http.requests.single().url.toString().endsWith("/models?pageSize=1000"))
        }
    }

    @Test
    fun fullAddressModeCannotListModels() {
        val http = FakeHttp(200, """{"data":[]}""")
        withServer(http) { client, config, adminToken, _ ->
            config.configure()
            config.update(
                AssistantSetting.ADDRESS_FULL.key,
                SystemSettingUpdateDto(value = "true", expectedRevision = config.snapshot().settings
                    .first { it.key == AssistantSetting.ADDRESS_FULL.key }.revision),
                "ops@example.com",
            )
            val models = json.decodeFromString<AssistantModelsDto>(
                client.get(ADMIN_ASSISTANT_MODELS_PATH) { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertTrue(models.models.isEmpty())
            assertEquals("assistant_models_requires_base_address", models.message)
            assertTrue(http.requests.isEmpty())
        }
    }
}
