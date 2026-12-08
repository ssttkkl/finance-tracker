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

data class SystemConfigField(
    val key: String,
    val type: String,
    val value: String = "",
    val secretConfigured: Boolean = false,
    val revision: Long = 0,
    val updatedBy: String = "",
    val updatedAtMs: Long = 0,
    val saving: Boolean = false,
    val errorCode: String? = null,
) {
    val saved: Boolean get() = revision > 0 && updatedBy.isNotEmpty()
}

data class AdminSystemConfigUiState(
    val loading: Boolean = true,
    val errorCode: String? = null,
    val secretWritable: Boolean = false,
    val fields: Map<String, SystemConfigField> = emptyMap(),
    val secretDraft: String = "",
    val conflictKey: String? = null,
    val modelOptions: List<String> = emptyList(),
    val loadingModelOptions: Boolean = false,
    val modelOptionsError: String? = null,
    val testing: Boolean = false,
    val testResult: AssistantConnectionTest? = null,
) {
    fun field(key: String): SystemConfigField? = fields[key]
    val protocol: String get() = field(AssistantSettingKeys.PROTOCOL)?.value?.takeIf { it.isNotEmpty() } ?: "openai"
    val fullAddress: Boolean get() = field(AssistantSettingKeys.ADDRESS_FULL)?.value == "true"
    val apiKeyConfigured: Boolean get() = field(AssistantSettingKeys.API_KEY)?.secretConfigured == true
    fun value(key: String): String = field(key)?.value.orEmpty()
}

/**
 * 逐字段回写：文本 700ms 防抖、失焦立即写，开关与枚举立即写，密钥只在失焦写。
 * 写入成功后服务端返回最新版本与最后修改人，页面据此显示状态。
 */
class AdminSystemConfigViewModel(
    private val repository: SystemConfigRepository,
    private val debounceMillis: Long = 700,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AdminSystemConfigUiState())
    val state: StateFlow<AdminSystemConfigUiState> = mutableState.asStateFlow()
    private val pendingWrites = mutableMapOf<String, Job>()
    private var loadRequestId = 0

    fun load() {
        val requestId = ++loadRequestId
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(loading = true, errorCode = null)
            try {
                val settings = repository.settings()
                if (requestId != loadRequestId) return@launch
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    secretWritable = settings.secretWritable,
                    fields = settings.settings.associate { it.key to it.toField() },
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

    /** 枚举、开关与协议切换：立即回写。 */
    fun onChoiceChanged(key: String, value: String) = onTextChanged(key, value, immediate = true)

    /** 密钥字段只在失焦时回写，避免每次按键都发请求。 */
    fun onSecretChanged(value: String) {
        mutableState.value = mutableState.value.copy(secretDraft = value, conflictKey = null)
    }

    fun commitSecret() {
        val draft = mutableState.value.secretDraft
        if (draft.isEmpty()) return
        val key = AssistantSettingKeys.API_KEY
        val field = mutableState.value.field(key) ?: return
        viewModelScope.launch {
            try {
                val updated = repository.updateSecret(key, draft, field.revision)
                mutableState.value = mutableState.value.copy(
                    secretDraft = "",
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
                    secretDraft = "",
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
                    modelOptionsError = candidates.message.takeIf { candidates.models.isEmpty() },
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
        if (key == AssistantSettingKeys.API_KEY || field.type == "secret") return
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
                mutableState.value = mutableState.value.copy(
                    conflictKey = key.takeIf { code == "system_setting_conflict" },
                    fields = mutableState.value.fields + (key to field.copy(saving = false, errorCode = code)),
                )
                if (code == "system_setting_conflict") load()
            }
        }
    }

    private fun SystemSetting.toField(): SystemConfigField = SystemConfigField(
        key = key,
        type = type,
        value = value.orEmpty(),
        secretConfigured = secretConfigured,
        revision = revision,
        updatedBy = updatedBy,
        updatedAtMs = updatedAtMs,
    )
}

private fun errorCodeOf(cause: Throwable): String = (cause as? com.finance.tracker.domain.DomainFailure)?.code ?: "request_failed"
