package com.finance.tracker.backend

import com.finance.tracker.business.contracts.SystemSettingDto
import com.finance.tracker.business.contracts.SystemSettingUpdateDto
import com.finance.tracker.business.contracts.SystemSettingsDto
import java.net.URI
import java.time.Instant

/** 账本助手连接与容量参数；键名是稳定标识，不能随意改名。 */
internal enum class AssistantSetting(val key: String, val type: SystemSettingType, val fallback: String? = null) {
    PROTOCOL("assistant.protocol", SystemSettingType.ENUM, "openai"),
    ADDRESS("assistant.address", SystemSettingType.TEXT),
    ADDRESS_FULL("assistant.address_full", SystemSettingType.BOOLEAN, "false"),
    MODEL("assistant.model", SystemSettingType.TEXT),
    API_KEY("assistant.api_key", SystemSettingType.SECRET),
    CONTEXT_WINDOW("assistant.context_window_tokens", SystemSettingType.INTEGER),
    MAX_OUTPUT("assistant.max_output_tokens", SystemSettingType.INTEGER),
    HEADROOM("assistant.context_headroom_tokens", SystemSettingType.INTEGER),
    ROUND_SIGNING_KEY("assistant.round_signing_key", SystemSettingType.SECRET),
    ;

    companion object {
        const val GROUP = "assistant"
        val protocols = setOf("openai", "anthropic", "gemini")
        fun of(key: String): AssistantSetting? = entries.firstOrNull { it.key == key }
    }
}

/** 推理实际使用的连接参数；任何必需项缺失都会让整个配置不可用。 */
internal data class AssistantConnection(
    val protocol: String,
    val address: String,
    val fullAddress: Boolean,
    val model: String,
    val apiKey: String,
    val contextWindowTokens: Int?,
    val maxOutputTokens: Int?,
    val headroomTokens: Int?,
    val roundSigningKey: String?,
)

/**
 * 实例级系统配置的读写。密钥项永不回显；加密能力缺失时密钥项不可写，
 * 其余设置项保持可读写。写入按设置项与版本进行，版本不一致返回冲突。
 */
internal class SystemConfigService(
    private val database: Database,
    private val cipher: SecretCipher? = defaultSecretCipher,
    private val now: () -> Instant = Instant::now,
) {
    val secretWritable: Boolean get() = cipher != null

    fun snapshot(): SystemSettingsDto = database.read { connection ->
        val stored = SystemSettingsRepository(connection, database.sqlite).readAll()
        val settings = AssistantSetting.entries.map { setting ->
            val row = stored[setting.key]
            val secretConfigured = row?.secretConfigured == true
            SystemSettingDto(
                key = setting.key,
                type = setting.type.stored,
                value = if (setting.type == SystemSettingType.SECRET) null else row?.value ?: setting.fallback,
                secretConfigured = secretConfigured,
                secretDecryptable = secretConfigured && row?.fingerprint != null && row.fingerprint == cipher?.fingerprint,
                revision = row?.revision ?: 0,
                updatedBy = row?.updatedBy.orEmpty(),
                updatedAtMs = row?.updatedAt?.toEpochMilli() ?: 0,
            )
        }
        SystemSettingsDto(AssistantSetting.GROUP, settings, secretWritable)
    }

    fun update(key: String, request: SystemSettingUpdateDto, updatedBy: String): SystemSettingDto {
        val setting = AssistantSetting.of(key) ?: throw SystemSettingInvalid("system_setting_unknown")
        database.write { connection ->
            val repository = SystemSettingsRepository(connection, database.sqlite)
            val secret = request.secret
            when {
                request.secretAction == "clear" -> {
                    requireType(setting, SystemSettingType.SECRET)
                    repository.clearSecret(setting.key, request.expectedRevision)
                    null
                }
                secret != null -> {
                    requireType(setting, SystemSettingType.SECRET)
                    val active = cipher ?: throw SystemSettingInvalid("system_setting_secret_unavailable")
                    repository.put(
                        key = setting.key, type = SystemSettingType.SECRET, value = null,
                        secret = active.encrypt(normalizeSecret(setting, secret)), expectedRevision = request.expectedRevision,
                        updatedBy = updatedBy, now = now(),
                    )
                }
                else -> {
                    if (setting.type == SystemSettingType.SECRET) throw SystemSettingInvalid("system_setting_value_invalid")
                    val value = normalize(setting, request.value)
                    validateCrossField(setting, value, repository.readAll())
                    repository.put(
                        key = setting.key, type = setting.type, value = value, secret = null,
                        expectedRevision = request.expectedRevision, updatedBy = updatedBy, now = now(),
                    )
                }
            }
        }
        return snapshot().settings.first { it.key == key }
    }

    /** 读取当前连接；未配置、缺少密钥或密钥无法解密时返回 null，由调用方按暂不可用降级。 */
    fun assistantConnection(): AssistantConnection? = database.read { connection ->
        val repository = SystemSettingsRepository(connection, database.sqlite)
        val stored = repository.readAll()
        fun text(setting: AssistantSetting): String? = stored[setting.key]?.value ?: setting.fallback
        val protocol = text(AssistantSetting.PROTOCOL) ?: return@read null
        val address = text(AssistantSetting.ADDRESS)?.trim()?.takeIf { it.isNotEmpty() } ?: return@read null
        val model = text(AssistantSetting.MODEL)?.trim()?.takeIf { it.isNotEmpty() } ?: return@read null
        val apiKey = repository.secretValue(AssistantSetting.API_KEY.key, cipher) ?: return@read null
        AssistantConnection(
            protocol = protocol,
            address = address,
            fullAddress = text(AssistantSetting.ADDRESS_FULL) == "true",
            model = model,
            apiKey = apiKey,
            contextWindowTokens = text(AssistantSetting.CONTEXT_WINDOW)?.toIntOrNull(),
            maxOutputTokens = text(AssistantSetting.MAX_OUTPUT)?.toIntOrNull(),
            headroomTokens = text(AssistantSetting.HEADROOM)?.toIntOrNull(),
            roundSigningKey = repository.secretValue(AssistantSetting.ROUND_SIGNING_KEY.key, cipher),
        )
    }

    private fun requireType(setting: AssistantSetting, type: SystemSettingType) {
        if (setting.type != type) throw SystemSettingInvalid("system_setting_value_invalid")
    }

    private fun normalize(setting: AssistantSetting, value: String?): String? {
        val trimmed = value?.trim()
        return when (setting) {
            AssistantSetting.PROTOCOL ->
                trimmed?.takeIf { it in AssistantSetting.protocols } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.ADDRESS ->
                trimmed?.takeIf { it.length <= 2048 && it.none(Char::isWhitespace) && httpsUri(it) != null }
                    ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.MODEL ->
                trimmed?.takeIf { MODEL_SHAPE.matches(it) } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.ADDRESS_FULL ->
                trimmed?.takeIf { it == "true" || it == "false" } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.CONTEXT_WINDOW ->
                trimmed?.takeIf { (it.toIntOrNull() ?: 0) >= 8192 } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.MAX_OUTPUT ->
                trimmed?.takeIf { (it.toIntOrNull() ?: 0) >= 1 } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            AssistantSetting.HEADROOM ->
                trimmed?.takeIf { (it.toIntOrNull() ?: -1) >= 0 } ?: throw SystemSettingInvalid("system_setting_value_invalid")
            else -> trimmed
        }
    }

    /** 凭据只接受可打印 ASCII；回合签名密钥另有 32 至 256 字符的长度约束。 */
    private fun normalizeSecret(setting: AssistantSetting, secret: String): String {
        val trimmed = secret.trim()
        val limit = if (setting == AssistantSetting.ROUND_SIGNING_KEY) 256 else 1024
        val valid = trimmed.isNotEmpty() && trimmed.length <= limit && trimmed.all { it.code in 33..126 } &&
            (setting != AssistantSetting.ROUND_SIGNING_KEY || trimmed.length >= 32)
        if (!valid) throw SystemSettingInvalid("system_setting_value_invalid")
        return trimmed
    }

    /** 上下文窗口与回复上限必须同时可用，否则压缩永远不会触发。 */
    private fun validateCrossField(
        setting: AssistantSetting,
        value: String?,
        stored: Map<String, SystemSetting>,
    ) {
        if (setting != AssistantSetting.CONTEXT_WINDOW && setting != AssistantSetting.MAX_OUTPUT) return
        fun current(target: AssistantSetting): Int? =
            (if (target == setting) value else stored[target.key]?.value ?: target.fallback)?.toIntOrNull()
        val window = current(AssistantSetting.CONTEXT_WINDOW)
        val maxOutput = current(AssistantSetting.MAX_OUTPUT)
        if (window != null && maxOutput != null && maxOutput >= window) {
            throw SystemSettingInvalid("system_setting_value_invalid")
        }
    }

    private fun httpsUri(value: String): URI? = runCatching { URI(value) }.getOrNull()
        ?.takeIf { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null && it.fragment == null }

    private companion object {
        val MODEL_SHAPE = Regex("[A-Za-z0-9._:/-]{1,200}")
        // 缺失时返回 null（服务照常启动）；长度不足按配置错误在构造期抛出。
        val defaultSecretCipher: SecretCipher? = SecretCipher.create(System.getenv("FT_CONFIG_SECRET"))
    }
}
