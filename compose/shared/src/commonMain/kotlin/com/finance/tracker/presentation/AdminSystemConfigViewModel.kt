package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.domain.AssistantConnectionTest
import com.finance.tracker.domain.SystemConfigRepository
import com.finance.tracker.domain.SystemSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal object AssistantSettingKeys {
    const val PROTOCOL = "assistant.protocol"
    const val ADDRESS = "assistant.address"
    const val ADDRESS_FULL = "assistant.address_full"
    const val MODEL = "assistant.model"
    const val API_KEY = "assistant.api_key"
    const val CONTEXT_WINDOW = "assistant.context_window_tokens"
    const val MAX_OUTPUT = "assistant.max_output_tokens"
    const val HEADROOM = "assistant.context_headroom_tokens"
    const val ROUND_SIGNING_KEY = "assistant.round_signing_key"
}

internal val assistantProtocols = listOf("openai", "anthropic", "gemini")

private val modelShape = Regex("[A-Za-z0-9._:/-]{1,200}")

data class SystemConfigField(
    val key: String,
    val type: String,
    val value: String = "",
    val secretConfigured: Boolean = false,
    val secretDecryptable: Boolean = false,
    val revision: Long = 0,
    val updatedBy: String = "",
    val updatedAtMs: Long = 0,
    val saving: Boolean = false,
    val errorCode: String? = null,
) {
    val secret: Boolean get() = type == "secret"
}

data class AdminSystemConfigUiState(
    val loading: Boolean = true,
    val errorCode: String? = null,
    val secretWritable: Boolean = false,
    val fields: Map<String, SystemConfigField> = emptyMap(),
    val secretDrafts: Map<String, String> = emptyMap(),
    val conflictKey: String? = null,
    val modelOptions: List<String> = emptyList(),
    val loadingModelOptions: Boolean = false,
    val modelOptionsError: String? = null,
    val testing: Boolean = false,
    val testResult: AssistantConnectionTest? = null,
) {
    fun field(key: String): SystemConfigField? = fields[key]
    fun secretDraft(key: String): String = secretDrafts[key].orEmpty()
    val protocol: String get() = field(AssistantSettingKeys.PROTOCOL)?.value?.takeIf { it.isNotEmpty() } ?: "openai"
    val fullAddress: Boolean get() = field(AssistantSettingKeys.ADDRESS_FULL)?.value == "true"
    fun value(key: String): String = field(key)?.value.orEmpty()

    /** 任一密钥存在但已无法解密：需要重新填写，助手当前不可用。 */
    val hasUndecryptableSecret: Boolean
        get() = fields.values.any { it.secret && it.secretConfigured && !it.secretDecryptable }
}

/**
 * 逐字段回写：文本 700ms 防抖、失焦立即写，开关与枚举立即写，密钥只在失焦写。
 * 写入前按服务端同一规则做本地校验，非法值不发请求；版本冲突时保留本地输入。
 */
class AdminSystemConfigViewModel(
    private val repository: SystemConfigRepository,
    private val debounceMillis: Long = 700,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AdminSystemConfigUiState())
    val state: StateFlow<AdminSystemConfigUiState> = mutableState.asStateFlow()
    private val pendingWrites = mutableMapOf<String, Job>()
    private var loadRequestId = 0

    fun load(preserved: Pair<String, String>? = null) {
        val requestId = ++loadRequestId
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(loading = true, errorCode = null)
            try {
                val settings = repository.settings()
                if (requestId != loadRequestId) return@launch
                val fields = settings.settings.associate { it.key to it.toField() }
                val merged = if (preserved == null) fields else fields + (preserved.first to
                    (fields[preserved.first] ?: mutableState.value.field(preserved.first) ?: return@launch)
                        .copy(value = preserved.second))
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    secretWritable = settings.secretWritable,
                    fields = merged,
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                if (requestId != loadRequestId) return@launch
                mutableState.value = mutableState.value.copy(loading = false, errorCode = errorCodeOf(cause))
            }
        }
    }

    /** 输入过程中的本地更新；[immediate] 为 true 时立即回写（失焦）。 */
    fun onTextChanged(key: String, value: String, immediate: Boolean = false) {
        val field = mutableState.value.field(key) ?: return
        mutableState.value = mutableState.value.copy(
            conflictKey = null,
            fields = mutableState.value.fields + (key to field.copy(value = value, errorCode = null)),
        )
        pendingWrites.remove(key)?.cancel()
        if (immediate) {
            write(key, value)
        } else {
            pendingWrites[key] = viewModelScope.launch {
                delay(debounceMillis)
                write(key, mutableState.value.fields[key]?.value ?: return@launch)
            }
        }
    }

    /** 枚举与开关：立即回写。 */
    fun onChoiceChanged(key: String, value: String) = onTextChanged(key, value, immediate = true)

    /** 密钥字段记草稿，只在失焦或显式提交时回写。 */
    fun onSecretChanged(key: String, value: String) {
        mutableState.value = mutableState.value.copy(
            secretDrafts = mutableState.value.secretDrafts + (key to value),
            conflictKey = null,
        )
    }

    fun commitSecret(key: String = AssistantSettingKeys.API_KEY) {
        val draft = mutableState.value.secretDraft(key)
        val field = mutableState.value.field(key) ?: return
        if (draft.isEmpty()) return
        viewModelScope.launch {
            try {
                val updated = repository.updateSecret(key, draft, field.revision)
                mutableState.value = mutableState.value.copy(
                    secretDrafts = mutableState.value.secretDrafts - key,
                    fields = mutableState.value.fields + (key to updated.toField()),
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                mutableState.value = mutableState.value.copy(
                    fields = mutableState.value.fields + (key to field.copy(errorCode = errorCodeOf(cause))),
                )
            }
        }
    }

    fun clearSecret(key: String) {
        val field = mutableState.value.field(key) ?: return
        viewModelScope.launch {
            try {
                val updated = repository.clearSecret(key, field.revision)
                mutableState.value = mutableState.value.copy(
                    secretDrafts = mutableState.value.secretDrafts - key,
                    fields = mutableState.value.fields + (key to updated.toField()),
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                mutableState.value = mutableState.value.copy(
                    fields = mutableState.value.fields + (key to field.copy(errorCode = errorCodeOf(cause))),
                )
            }
        }
    }

    fun testConnection() {
        if (mutableState.value.testing) return
        mutableState.value = mutableState.value.copy(testing = true, testResult = null)
        viewModelScope.launch {
            try {
                val result = repository.testConnection()
                mutableState.value = mutableState.value.copy(testing = false, testResult = result)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                mutableState.value = mutableState.value.copy(
                    testing = false,
                    testResult = AssistantConnectionTest(
                        ok = false,
                        protocol = mutableState.value.protocol,
                        model = mutableState.value.value(AssistantSettingKeys.MODEL),
                        endpoint = mutableState.value.value(AssistantSettingKeys.ADDRESS),
                        latencyMs = 0,
                        status = null,
                        message = errorCodeOf(cause),
                    ),
                )
            }
        }
    }

    fun loadModelOptions() {
        if (mutableState.value.loadingModelOptions) return
        mutableState.value = mutableState.value.copy(loadingModelOptions = true, modelOptionsError = null)
        viewModelScope.launch {
            try {
                val candidates = repository.modelCandidates()
                mutableState.value = mutableState.value.copy(
                    loadingModelOptions = false,
                    modelOptions = candidates.models,
                    modelOptionsError = candidates.message.takeIf { it.isNotEmpty() },
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                mutableState.value = mutableState.value.copy(
                    loadingModelOptions = false,
                    modelOptionsError = errorCodeOf(cause),
                )
            }
        }
    }

    private fun write(key: String, value: String) {
        val field = mutableState.value.field(key) ?: return
        if (field.secret) return
        invalidReason(key, value, mutableState.value.fields)?.let { code ->
            mutableState.value = mutableState.value.copy(
                fields = mutableState.value.fields + (key to field.copy(saving = false, errorCode = code)),
            )
            return
        }
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(
                fields = mutableState.value.fields + (key to field.copy(saving = true, errorCode = null)),
            )
            try {
                val updated = repository.updateValue(key, value, field.revision)
                mutableState.value = mutableState.value.copy(
                    fields = mutableState.value.fields + (key to updated.toField()),
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                val code = errorCodeOf(cause)
                val conflict = code == "system_setting_conflict"
                mutableState.value = mutableState.value.copy(
                    conflictKey = key.takeIf { conflict },
                    fields = mutableState.value.fields + (key to field.copy(saving = false, errorCode = code)),
                )
                // 冲突时刷新版本与最后修改人，但保留用户刚输入的值。
                if (conflict) load(preserved = key to value)
            }
        }
    }

    private fun SystemSetting.toField(): SystemConfigField = SystemConfigField(
        key = key,
        type = type,
        value = value.orEmpty(),
        secretConfigured = secretConfigured,
        secretDecryptable = secretDecryptable,
        revision = revision,
        updatedBy = updatedBy,
        updatedAtMs = updatedAtMs,
    )
}

/** 与服务端同一套规则：非法值不发请求，直接标在字段上。 */
internal fun invalidReason(
    key: String,
    value: String,
    fields: Map<String, SystemConfigField>,
): String? = when (key) {
    AssistantSettingKeys.ADDRESS ->
        "system_setting_value_invalid".takeIf { value.isBlank() || value.any(Char::isWhitespace) || !value.startsWith("https://") }
    AssistantSettingKeys.MODEL ->
        "system_setting_value_invalid".takeIf { !modelShape.matches(value) }
    AssistantSettingKeys.CONTEXT_WINDOW ->
        "system_setting_value_invalid".takeIf { (value.toIntOrNull() ?: 0) < 8192 }
    AssistantSettingKeys.MAX_OUTPUT -> {
        val output = value.toIntOrNull() ?: 0
        val window = fields[AssistantSettingKeys.CONTEXT_WINDOW]?.value?.toIntOrNull()
        "system_setting_value_invalid".takeIf { output < 1 || (window != null && output >= window) }
    }
    AssistantSettingKeys.HEADROOM ->
        "system_setting_value_invalid".takeIf { (value.toIntOrNull() ?: -1) < 0 }
    else -> null
}

private fun errorCodeOf(cause: Throwable): String =
    (cause as? com.finance.tracker.domain.DomainFailure)?.code ?: "request_failed"
