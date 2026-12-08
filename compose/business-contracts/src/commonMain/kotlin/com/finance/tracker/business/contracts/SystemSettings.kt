package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 一项系统配置。密钥项永不返回明文，只报告是否已配置。 */
@Serializable
data class SystemSettingDto(
    val key: String,
    val type: String,
    val value: String? = null,
    @SerialName("secret_configured") val secretConfigured: Boolean = false,
    /** 已存密文能否用当前加密密钥解开；false 时应要求重新填写。 */
    @SerialName("secret_decryptable") val secretDecryptable: Boolean = false,
    val revision: Long,
    @SerialName("updated_by") val updatedBy: String,
    @SerialName("updated_at_ms") val updatedAtMs: Long,
)

@Serializable
data class SystemSettingsDto(
    val group: String,
    val settings: List<SystemSettingDto> = emptyList(),
    /** 部署侧是否提供加密能力；false 时密钥项只读。 */
    @SerialName("secret_writable") val secretWritable: Boolean = false,
)

/** 单项写入：明文项用 value，密钥项用 secret 或 secretAction=clear。 */
@Serializable
data class SystemSettingUpdateDto(
    val value: String? = null,
    val secret: String? = null,
    @SerialName("secret_action") val secretAction: String? = null,
    @SerialName("expected_revision") val expectedRevision: Long,
)

/** 「测试连接」结果：失败时保留上游原文，便于管理员判断是密钥、模型还是地址问题。 */
@Serializable
data class AssistantConnectionTestDto(
    val ok: Boolean,
    val protocol: String,
    val model: String,
    val endpoint: String,
    @SerialName("latency_ms") val latencyMs: Long = 0,
    /** 上游 HTTP 状态；未发出请求时为 null。 */
    val status: Int? = null,
    /** 成功时是助手回复，失败时是上游错误原文（已截断）。 */
    val message: String = "",
)

/** 「获取模型列表」结果；auxiliary 按钮失败不影响手填模型名。 */
@Serializable
data class AssistantModelsDto(
    val models: List<String> = emptyList(),
    val message: String = "",
)
