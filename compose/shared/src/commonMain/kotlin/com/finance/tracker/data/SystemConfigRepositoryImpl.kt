package com.finance.tracker.data

import com.finance.tracker.business.contracts.AssistantConnectionTestDto
import com.finance.tracker.business.contracts.AssistantModelsDto
import com.finance.tracker.business.contracts.SystemSettingDto
import com.finance.tracker.business.contracts.SystemSettingUpdateDto
import com.finance.tracker.business.contracts.SystemSettingsDto
import com.finance.tracker.domain.AssistantConnectionTest
import com.finance.tracker.domain.AssistantModelCandidates
import com.finance.tracker.domain.SystemConfigRepository
import com.finance.tracker.domain.SystemSetting
import com.finance.tracker.domain.SystemSettings
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException

internal const val ADMIN_SYSTEM_SETTINGS_PATH = "/api/v1/admin/system-settings"
internal const val ADMIN_ASSISTANT_TEST_PATH = "/api/v1/admin/assistant/test"
internal const val ADMIN_ASSISTANT_MODELS_PATH = "/api/v1/admin/assistant/models"

internal suspend fun FinanceApiClient.fetchSystemSettings(): SystemSettingsDto =
    request(HttpMethod.Get, "$ADMIN_SYSTEM_SETTINGS_PATH?group=assistant")

internal suspend fun FinanceApiClient.updateSystemSetting(
    key: String,
    value: String? = null,
    secret: String? = null,
    secretAction: String? = null,
    expectedRevision: Long,
): SystemSettingDto = request(
    HttpMethod.Put,
    "$ADMIN_SYSTEM_SETTINGS_PATH/$key",
    body = SystemSettingUpdateDto(value = value, secret = secret, secretAction = secretAction, expectedRevision = expectedRevision),
)

internal suspend fun FinanceApiClient.testAssistantConnection(): AssistantConnectionTestDto =
    request(HttpMethod.Post, ADMIN_ASSISTANT_TEST_PATH, requireResponseBody = true)

internal suspend fun FinanceApiClient.fetchAssistantModels(): AssistantModelsDto =
    request(HttpMethod.Get, ADMIN_ASSISTANT_MODELS_PATH, requireResponseBody = true)

/** 运维面板的读写入口；与推理链路共用同一份配置表。 */
class KtorSystemConfigRepository(private val apiClient: FinanceApiClient) : SystemConfigRepository {
    override suspend fun settings(): SystemSettings = guarded { apiClient.fetchSystemSettings().toDomain() }

    override suspend fun updateValue(key: String, value: String, expectedRevision: Long): SystemSetting = guarded {
        apiClient.updateSystemSetting(key, value = value, expectedRevision = expectedRevision).toDomain()
    }

    override suspend fun updateSecret(key: String, secret: String, expectedRevision: Long): SystemSetting = guarded {
        apiClient.updateSystemSetting(key, secret = secret, expectedRevision = expectedRevision).toDomain()
    }

    override suspend fun clearSecret(key: String, expectedRevision: Long): SystemSetting = guarded {
        apiClient.updateSystemSetting(key, secretAction = "clear", expectedRevision = expectedRevision).toDomain()
    }

    override suspend fun testConnection(): AssistantConnectionTest = guarded {
        val result = apiClient.testAssistantConnection()
        AssistantConnectionTest(
            ok = result.ok,
            protocol = result.protocol,
            model = result.model,
            endpoint = result.endpoint,
            latencyMs = result.latencyMs,
            status = result.status,
            message = result.message,
        )
    }

    override suspend fun modelCandidates(): AssistantModelCandidates = guarded {
        val result = apiClient.fetchAssistantModels()
        AssistantModelCandidates(result.models, result.message)
    }

    private suspend fun <T> guarded(operation: suspend () -> T): T = try {
        operation()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        throw cause.toDomainFailure()
    }
}

/** 演示图无后端，给出一份未配置的只读快照。 */
class DemoSystemConfigRepository : SystemConfigRepository {
    private val stored = mutableMapOf<String, SystemSetting>()

    override suspend fun settings(): SystemSettings = SystemSettings(
        group = "assistant",
        settings = assistantSettingKeys.map { (key, type) ->
            stored[key] ?: SystemSetting(key, type, defaultFor(key), type == "secret" && key in stored, type == "secret" && key in stored, 0, "", 0)
        },
        secretWritable = true,
    )

    override suspend fun updateValue(key: String, value: String, expectedRevision: Long): SystemSetting =
        store(key, value, secretConfigured = false)

    override suspend fun updateSecret(key: String, secret: String, expectedRevision: Long): SystemSetting =
        store(key, value = null, secretConfigured = true)

    override suspend fun clearSecret(key: String, expectedRevision: Long): SystemSetting =
        store(key, value = null, secretConfigured = false)

    override suspend fun testConnection(): AssistantConnectionTest = AssistantConnectionTest(
        ok = false, protocol = "openai", model = "", endpoint = "",
        latencyMs = 0, status = null, message = "demo_mode",
    )

    override suspend fun modelCandidates(): AssistantModelCandidates = AssistantModelCandidates(emptyList(), "demo_mode")

    private fun store(key: String, value: String?, secretConfigured: Boolean): SystemSetting {
        val next = SystemSetting(
            key, assistantSettingKeys.toMap()[key] ?: "text", value, secretConfigured, secretConfigured,
            1, "demo@example.invalid", 0,
        )
        stored[key] = next
        return next
    }

    private fun defaultFor(key: String): String? = when (key) {
        "assistant.protocol" -> "openai"
        "assistant.address_full" -> "false"
        else -> null
    }

    private companion object {
        val assistantSettingKeys = listOf(
            "assistant.protocol" to "enum",
            "assistant.address" to "text",
            "assistant.address_full" to "boolean",
            "assistant.model" to "text",
            "assistant.api_key" to "secret",
            "assistant.context_window_tokens" to "integer",
            "assistant.max_output_tokens" to "integer",
            "assistant.context_headroom_tokens" to "integer",
            "assistant.round_signing_key" to "secret",
        )
    }
}

internal fun SystemSettingsDto.toDomain(): SystemSettings = SystemSettings(
    group = group,
    settings = settings.map { it.toDomain() },
    secretWritable = secretWritable,
)

internal fun SystemSettingDto.toDomain(): SystemSetting = SystemSetting(
    key = key,
    type = type,
    value = value,
    secretConfigured = secretConfigured,
    secretDecryptable = secretDecryptable,
    revision = revision,
    updatedBy = updatedBy,
    updatedAtMs = updatedAtMs,
)
