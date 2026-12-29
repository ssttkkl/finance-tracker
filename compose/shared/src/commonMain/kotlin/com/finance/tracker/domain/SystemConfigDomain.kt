package com.finance.tracker.domain

/** 一项实例级系统配置；密钥项只报告是否已配置，永不携带明文。 */
data class SystemSetting(
    val key: String,
    val type: String,
    val value: String?,
    val secretConfigured: Boolean,
    /** 密文能否用当前加密密钥解开；false 时要求重新填写。 */
    val secretDecryptable: Boolean,
    val revision: Long,
    val updatedBy: String,
    val updatedAtMs: Long,
)

data class SystemSettings(
    val group: String,
    val settings: List<SystemSetting>,
    val secretWritable: Boolean,
) {
    fun setting(key: String): SystemSetting? = settings.firstOrNull { it.key == key }
}

/** 「测试连接」结果；失败时 message 是上游原文。 */
data class AssistantConnectionTest(
    val ok: Boolean,
    val protocol: String,
    val model: String,
    val endpoint: String,
    val latencyMs: Long,
    val status: Int?,
    val message: String,
)

data class AssistantModelCandidates(val models: List<String>, val message: String)

interface SystemConfigRepository {
    suspend fun settings(): SystemSettings
    suspend fun updateValue(key: String, value: String, expectedRevision: Long): SystemSetting
    suspend fun updateSecret(key: String, secret: String, expectedRevision: Long): SystemSetting
    suspend fun clearSecret(key: String, expectedRevision: Long): SystemSetting
    suspend fun testConnection(): AssistantConnectionTest
    suspend fun modelCandidates(): AssistantModelCandidates
}
