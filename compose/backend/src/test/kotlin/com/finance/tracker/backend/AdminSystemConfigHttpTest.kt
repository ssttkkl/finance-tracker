package com.finance.tracker.backend

import com.finance.tracker.business.contracts.SystemSettingsDto
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 运维配置接口：鉴权、逐项回写、版本冲突、密钥不回显。 */
internal class AdminSystemConfigHttpTest {

    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val cipher = requireNotNull(SecretCipher.create("admin-config-test-secret-0123456789ab"))
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun onlySystemAdminsReachThePanel() {
        withServer { client, database, adminToken, memberToken ->
            val anonymous = client.get("/api/v1/admin/system-settings").status
            assertEquals(HttpStatusCode.Unauthorized, anonymous)

            val forbidden = client.get("/api/v1/admin/system-settings") { bearerAuth(memberToken) }
            assertEquals(HttpStatusCode.Forbidden, forbidden.status)

            val ok = client.get("/api/v1/admin/system-settings") { bearerAuth(adminToken) }
            assertEquals(HttpStatusCode.OK, ok.status)
        }
    }

    @Test
    fun snapshotListsEveryAssistantSettingWithMaskedSecrets() {
        withServer { client, _, adminToken, _ ->
            val body = json.parseToJsonElement(
                client.get("/api/v1/admin/system-settings") { bearerAuth(adminToken) }.bodyAsText(),
            ).jsonObject
            assertEquals("assistant", body.getValue("group").jsonPrimitive.content)
            assertTrue(body.getValue("secret_writable").jsonPrimitive.content.toBoolean())
            val settings = body.getValue("settings").toString()
            assertTrue(settings.contains("assistant.protocol"))
            assertTrue(settings.contains("assistant.api_key"))
            val dto = json.decodeFromString<SystemSettingsDto>(body.toString())
            val apiKey = dto.settings.first { it.key == "assistant.api_key" }
            assertFalse(apiKey.secretConfigured)
            assertEquals(null, apiKey.value)
            assertEquals(0, apiKey.revision)
            assertEquals("openai", dto.settings.first { it.key == "assistant.protocol" }.value)
        }
    }

    @Test
    fun writesOneSettingAndRejectsStaleRevision() {
        withServer { client, _, adminToken, _ ->
            val created = client.put("/api/v1/admin/system-settings/assistant.address") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"https://api.openai.com/v1","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.OK, created.status)
            val createdBody = json.parseToJsonElement(created.bodyAsText()).jsonObject
            assertEquals("1", createdBody.getValue("revision").jsonPrimitive.content)
            assertEquals("https://api.openai.com/v1", createdBody.getValue("value").jsonPrimitive.content)

            val conflict = client.put("/api/v1/admin/system-settings/assistant.address") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"https://attacker.example","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            assertTrue(conflict.bodyAsText().contains("system_setting_conflict"))

            val reloaded = json.parseToJsonElement(
                client.get("/api/v1/admin/system-settings") { bearerAuth(adminToken) }.bodyAsText(),
            ).toString()
            assertTrue(reloaded.contains("https://api.openai.com/v1"))
            assertFalse(reloaded.contains("https://attacker.example"))
        }
    }

    @Test
    fun rejectsInvalidValuesAndUnknownKeys() {
        withServer { client, _, adminToken, _ ->
            val badProtocol = client.put("/api/v1/admin/system-settings/assistant.protocol") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"carrier-pigeon","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badProtocol.status)

            val badAddress = client.put("/api/v1/admin/system-settings/assistant.address") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"http://insecure.example","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badAddress.status)

            val unknown = client.put("/api/v1/admin/system-settings/assistant.nope") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"x","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknown.status)
            assertTrue(unknown.bodyAsText().contains("system_setting_unknown"))
        }
    }

    @Test
    fun rejectsUnusableAddressModelAndSecretsAtWriteTime() {
        withServer { client, _, adminToken, _ ->
            val spacedAddress = client.put("/api/v1/admin/system-settings/assistant.address") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"https://exa mple.com","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, spacedAddress.status)

            val badModel = client.put("/api/v1/admin/system-settings/assistant.model") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"bad model!","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badModel.status)

            val newlineSecret = client.put("/api/v1/admin/system-settings/assistant.api_key") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"secret":"sk-live\nInjected: 1","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, newlineSecret.status)

            val shortRoundKey = client.put("/api/v1/admin/system-settings/assistant.round_signing_key") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"secret":"too-short","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, shortRoundKey.status)

            val window = client.put("/api/v1/admin/system-settings/assistant.context_window_tokens") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"8192","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.OK, window.status)

            val badOutput = client.put("/api/v1/admin/system-settings/assistant.max_output_tokens") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"999999","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badOutput.status)
        }
    }

    @Test
    fun storesAndClearsSecretWithoutEchoingIt() {
        withServer { client, _, adminToken, _ ->
            val stored = client.put("/api/v1/admin/system-settings/assistant.api_key") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"secret":"sk-live-top-secret","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.OK, stored.status)
            assertFalse(stored.bodyAsText().contains("sk-live-top-secret"))

            val snapshot = client.get("/api/v1/admin/system-settings") { bearerAuth(adminToken) }.bodyAsText()
            assertFalse(snapshot.contains("sk-live-top-secret"))
            val dto = json.decodeFromString<SystemSettingsDto>(snapshot)
            assertEquals(true, dto.settings.first { it.key == "assistant.api_key" }.secretConfigured)

            val cleared = client.put("/api/v1/admin/system-settings/assistant.api_key") {
                bearerAuth(adminToken)
                contentType(ContentType.Application.Json)
                setBody("""{"secret_action":"clear","expected_revision":1}""")
            }
            assertEquals(HttpStatusCode.OK, cleared.status)
            val afterClear = json.decodeFromString<SystemSettingsDto>(
                client.get("/api/v1/admin/system-settings") { bearerAuth(adminToken) }.bodyAsText(),
            )
            assertEquals(false, afterClear.settings.first { it.key == "assistant.api_key" }.secretConfigured)
        }
    }

    @Test
    fun missingEncryptionKeyKeepsPlainSettingsWritable() {
        val directory = Files.createTempDirectory("ft-admin-config-nocipher-")
        val database = Database("jdbc:sqlite:${directory.resolve("admin_config_test.db")}").also { it.bootstrapSchema() }
        val authentication = AuthenticationService(database, now = { now })
        val admin = authentication.register("ops@example.com", "admin-password")
        testApplication {
            application {
                financeModule(
                    database, runCashImportWorker = false,
                    systemAdmins = setOf("ops@example.com"),
                    systemConfig = SystemConfigService(database, cipher = null, now = { now }),
                )
            }
            val snapshot = json.decodeFromString<SystemSettingsDto>(
                client.get("/api/v1/admin/system-settings") { bearerAuth(admin.accessToken) }.bodyAsText(),
            )
            assertFalse(snapshot.secretWritable)

            val secretAttempt = client.put("/api/v1/admin/system-settings/assistant.api_key") {
                bearerAuth(admin.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"secret":"sk-live","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.BadRequest, secretAttempt.status)
            assertTrue(secretAttempt.bodyAsText().contains("system_setting_secret_unavailable"))

            val plainWrite = client.put("/api/v1/admin/system-settings/assistant.model") {
                bearerAuth(admin.accessToken)
                contentType(ContentType.Application.Json)
                setBody("""{"value":"gpt-4.1","expected_revision":0}""")
            }
            assertEquals(HttpStatusCode.OK, plainWrite.status)
        }
    }

    private fun withServer(block: suspend (HttpClient, Database, String, String) -> Unit) {
        val directory = Files.createTempDirectory("ft-admin-config-")
        val database = Database("jdbc:sqlite:${directory.resolve("admin_config_test.db")}").also { it.bootstrapSchema() }
        val authentication = AuthenticationService(database, now = { now })
        val admin = authentication.register("ops@example.com", "admin-password")
        val member = authentication.register("member@example.com", "member-password")
        testApplication {
            application {
                financeModule(
                    database, runCashImportWorker = false,
                    systemAdmins = setOf("ops@example.com"),
                    systemConfig = SystemConfigService(database, cipher, now = { now }),
                )
            }
            block(client, database, admin.accessToken, member.accessToken)
        }
    }
}
