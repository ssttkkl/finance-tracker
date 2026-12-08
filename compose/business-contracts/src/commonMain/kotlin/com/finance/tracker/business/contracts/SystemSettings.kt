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
