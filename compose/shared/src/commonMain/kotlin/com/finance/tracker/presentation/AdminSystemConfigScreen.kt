package com.finance.tracker.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.domain.AssistantConnectionTest
import com.finance.tracker.domain.SystemConfigRepository

/**
 * 实例级系统配置面板：一级「账本助手」→ 二级「LLM 模型配置」，
 * 页内分块「连接」与「高级」；逐字段回写，无整页保存。
 */
@Composable
internal fun AdminSystemConfigScreen(
    repository: SystemConfigRepository,
    sizeClass: WindowSizeClass,
    directoryOpen: Boolean,
    onCloseDirectory: (restoreFocus: Boolean) -> Unit,
) {
    val viewModel: AdminSystemConfigViewModel = viewModel(
        factory = viewModelFactory { initializer { AdminSystemConfigViewModel(repository) } },
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.load() }
    val snackbar = remember { SnackbarHostState() }
    val conflict = state.conflictKey
    val conflictMessage = localizedText("admin_conflict")
    LaunchedEffect(conflict) {
        if (conflict != null) snackbar.showSnackbar(conflictMessage)
    }
    val scroll = rememberScrollState()

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
            .testTag("admin-config.screen"),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            if (state.loading) {
                StateMessage(localizedText("admin_loading"))
            } else if (state.errorCode != null) {
                StateMessage(adminErrorText(state.errorCode.orEmpty()), isError = true) {
                    TextButton(onClick = viewModel::load, modifier = Modifier.testTag("admin-config.retry")) {
                        Text(localizedText("admin_retry"))
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(scroll).padding(24.dp)
                        .testTag("admin-config.content"),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Text(
                        localizedText("admin_assistant_group"),
                        Modifier.semantics { heading() }.testTag("admin-config.group.assistant"),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        localizedText("admin_llm_section"),
                        Modifier.semantics { heading() }.testTag("admin-config.section.llm"),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    AdminBlock(localizedText("admin_connection_block"), "admin-config.block.connection") {
                        AdminProtocolField(state, viewModel, sizeClass)
                        AdminTextField(state, viewModel, sizeClass, AssistantSettingKeys.ADDRESS, "admin_field_address", singleLine = true)
                        AdminFullAddressSwitch(state, viewModel, sizeClass)
                        AdminModelField(state, viewModel, sizeClass)
                        AdminSecretField(state, viewModel, sizeClass)
                        AdminTestRow(state, viewModel)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    AdminBlock(localizedText("admin_advanced_block"), "admin-config.block.advanced") {
                        AdminTextField(state, viewModel, sizeClass, AssistantSettingKeys.CONTEXT_WINDOW, "admin_field_context_window")
                        AdminTextField(state, viewModel, sizeClass, AssistantSettingKeys.MAX_OUTPUT, "admin_field_max_output")
                        AdminTextField(state, viewModel, sizeClass, AssistantSettingKeys.HEADROOM, "admin_field_headroom")
                        AdminSecretField(state, viewModel, sizeClass, AssistantSettingKeys.ROUND_SIGNING_KEY, "admin_field_round_key")
                    }
                    Spacer(Modifier.height(24.dp))
                }
                if (sizeClass != WindowSizeClass.COMPACT) {
                    AdminDirectory(
                        Modifier.width(if (sizeClass == WindowSizeClass.REGULAR) 184.dp else 208.dp)
                            .fillMaxHeight().padding(top = 24.dp, end = 16.dp)
                            .testTag("admin-config.directory"),
                    )
                }
            }
            if (!directoryOpen) SnackbarHost(
                snackbar,
                Modifier.align(androidx.compose.ui.Alignment.BottomCenter).testTag("admin-config.snackbar"),
            )
        }
    }
    if (directoryOpen && sizeClass == WindowSizeClass.COMPACT) {
        SecondaryPageContainer(
            title = localizedText("management_directory"),
            sizeClass = sizeClass,
            onClose = { onCloseDirectory(true) },
            modifier = Modifier.testTag("admin-config.directory.dialog"),
            showFooter = false,
            footer = {},
        ) {
            AdminDirectory(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun AdminDirectory(modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            localizedText("admin_assistant_group"),
            Modifier.padding(horizontal = 8.dp, vertical = 12.dp).semantics { heading() }
                .testTag("admin-config.directory.group"),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            localizedText("admin_llm_section"),
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("admin-config.directory.item"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun AdminBlock(title: String, tag: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun AdminStatusLine(field: SystemConfigField?) {
    val line = when {
        field == null -> null
        field.errorCode != null -> adminErrorText(field.errorCode)
        field.saving -> localizedText("admin_saving")
        field.updatedBy.isNotEmpty() -> localizedText(
            "admin_updated_by", field.updatedBy, localDateTimeLabelFromMillis(field.updatedAtMs),
        )
        else -> localizedText("admin_never_updated")
    }
    if (line != null) {
        Text(
            line,
            style = MaterialTheme.typography.bodySmall,
            color = if (field?.errorCode != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AdminProtocolField(state: AdminSystemConfigUiState, viewModel: AdminSystemConfigViewModel, sizeClass: WindowSizeClass) {
    ManagementSettingRow(localizedText("admin_field_protocol"), sizeClass) {
        ChoicePicker(
            label = "",
            value = state.protocol,
            options = assistantProtocols.map { it to localizedText("admin_protocol_$it") },
            onSelected = { viewModel.onChoiceChanged(AssistantSettingKeys.PROTOCOL, it) },
            semanticId = "admin.config.protocol",
        )
        AdminStatusLine(state.field(AssistantSettingKeys.PROTOCOL))
    }
}

@Composable
private fun AdminTextField(
    state: AdminSystemConfigUiState,
    viewModel: AdminSystemConfigViewModel,
    sizeClass: WindowSizeClass,
    key: String,
    labelKey: String,
    singleLine: Boolean = true,
) {
    val field = state.field(key) ?: return
    ManagementSettingRow(localizedText(labelKey), sizeClass) {
        var focused by remember(key) { mutableStateOf(false) }
        OutlinedTextField(
            value = field.value,
            onValueChange = { viewModel.onTextChanged(key, it) },
            modifier = Modifier.fillMaxWidth().testTag("admin-config.field.$key")
                .onFocusChanged { focus ->
                    if (focused && !focus.isFocused) viewModel.onTextChanged(key, field.value, immediate = true)
                    focused = focus.isFocused
                },
            singleLine = singleLine,
            enabled = !state.loading,
            isError = field.errorCode != null,
        )
        AdminStatusLine(field)
    }
}

@Composable
private fun AdminFullAddressSwitch(state: AdminSystemConfigUiState, viewModel: AdminSystemConfigViewModel, sizeClass: WindowSizeClass) {
    val field = state.field(AssistantSettingKeys.ADDRESS_FULL) ?: return
    ManagementSettingRow(localizedText("admin_address_full"), sizeClass) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(
                checked = field.value == "true",
                onCheckedChange = { viewModel.onChoiceChanged(AssistantSettingKeys.ADDRESS_FULL, if (it) "true" else "false") },
                modifier = Modifier.testTag("admin-config.field.${AssistantSettingKeys.ADDRESS_FULL}"),
            )
            Text(
                localizedText("admin_address_full_hint"),
                Modifier.align(androidx.compose.ui.Alignment.CenterVertically),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AdminStatusLine(field)
    }
}

/** 可编辑下拉：手填即可，展开时才读取候选；候选失败不阻止手填。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun AdminModelField(state: AdminSystemConfigUiState, viewModel: AdminSystemConfigViewModel, sizeClass: WindowSizeClass) {
    val field = state.field(AssistantSettingKeys.MODEL) ?: return
    ManagementSettingRow(localizedText("admin_field_model"), sizeClass) {
        var expanded by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { next ->
            expanded = next
            if (next) viewModel.loadModelOptions()
        }) {
            OutlinedTextField(
                value = field.value,
                onValueChange = { viewModel.onTextChanged(AssistantSettingKeys.MODEL, it) },
                modifier = Modifier.fillMaxWidth().menuAnchor().testTag("admin-config.field.${AssistantSettingKeys.MODEL}"),
                singleLine = true,
                enabled = !state.loading,
                isError = field.errorCode != null,
                trailingIcon = {
                    TextButton(
                        onClick = { expanded = !expanded; if (expanded) viewModel.loadModelOptions() },
                        modifier = Modifier.testTag("admin-config.models.trigger"),
                    ) { Text(localizedText("admin_models_fetch")) }
                },
            )
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (state.loadingModelOptions) {
                    DropdownMenuItem(text = { Text(localizedText("admin_models_loading")) }, onClick = {}, enabled = false)
                } else if (state.modelOptions.isEmpty()) {
                    DropdownMenuItem(
                        text = { Text(localizedText("admin_models_failed")) },
                        onClick = { expanded = false },
                        enabled = false,
                    )
                } else {
                    state.modelOptions.forEach { candidate ->
                        DropdownMenuItem(
                            text = { Text(candidate) },
                            onClick = {
                                expanded = false
                                viewModel.onTextChanged(AssistantSettingKeys.MODEL, candidate, immediate = true)
                            },
                            modifier = Modifier.testTag("admin-config.models.item.$candidate"),
                        )
                    }
                }
            }
        }
        AdminStatusLine(field)
    }
}

@Composable
private fun AdminSecretField(
    state: AdminSystemConfigUiState,
    viewModel: AdminSystemConfigViewModel,
    sizeClass: WindowSizeClass,
    key: String = AssistantSettingKeys.API_KEY,
    labelKey: String = "admin_field_api_key",
) {
    val field = state.field(key) ?: return
    ManagementSettingRow(localizedText(labelKey), sizeClass) {
        val status = if (field.secretConfigured) localizedText("admin_secret_configured") else localizedText("admin_secret_missing")
        if (key == AssistantSettingKeys.API_KEY) {
            var focused by remember { mutableStateOf(false) }
            var draft by remember { mutableStateOf("") }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it; viewModel.onSecretChanged(it) },
                modifier = Modifier.fillMaxWidth().testTag("admin-config.field.$key")
                    .onFocusChanged { focus ->
                        if (focused && !focus.isFocused) {
                            viewModel.commitSecret()
                            draft = ""
                        }
                        focused = focus.isFocused
                    },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                enabled = state.secretWritable && !state.loading,
                placeholder = { Text(status) },
                keyboardActions = KeyboardActions(onDone = { viewModel.commitSecret(); draft = "" }),
            )
            if (!state.secretWritable) {
                Text(
                    localizedText("admin_secret_disabled"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { viewModel.clearSecret(key) },
                enabled = field.secretConfigured && state.secretWritable && !state.loading,
                modifier = Modifier.testTag("admin-config.secret.clear.$key"),
            ) { Text(localizedText("admin_secret_clear")) }
        }
        AdminStatusLine(field)
    }
}

@Composable
private fun AdminTestRow(state: AdminSystemConfigUiState, viewModel: AdminSystemConfigViewModel) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = viewModel::testConnection,
            enabled = !state.testing && !state.loading,
            modifier = Modifier.testTag("admin-config.test"),
        ) {
            Text(if (state.testing) localizedText("admin_testing") else localizedText("admin_test"))
        }
        val result = state.testResult
        if (result != null) Text(connectionTestText(result), color = if (result.ok)
            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun connectionTestText(result: AssistantConnectionTest): String = if (result.ok) {
    localizedText("admin_test_ok", result.model, result.latencyMs, result.message.take(200))
} else {
    localizedText("admin_test_failed", result.status ?: 0, result.message.take(300))
}

@Composable
private fun adminErrorText(code: String): String = localizedText(
    when (code) {
        "assistant_models_requires_base_address" -> "admin_error_models_full_address"
        "system_setting_conflict" -> "admin_conflict"
        "system_setting_secret_unavailable" -> "admin_secret_disabled"
        "system_setting_value_invalid", "system_setting_invalid" -> "admin_error_invalid"
        "system_setting_assistant_unavailable" -> "admin_error_incomplete"
        else -> "admin_error_generic"
    },
)
