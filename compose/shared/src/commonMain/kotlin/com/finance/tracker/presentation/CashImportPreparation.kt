package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_add
import com.finance.tracker.resources.ic_arrow_forward
import com.finance.tracker.resources.ic_close
import org.jetbrains.compose.resources.painterResource

internal val CashImportHorizontalContentInset = 24.dp
private const val CashImportCreateAccountOption = "__create_cash_account__"

internal data class CashImportPendingFile(
    val clientFileRef: String,
    val displayName: String,
    val startingRevision: Long?,
    val parseSucceeded: Boolean? = null,
)

internal fun canAddCashImportFiles(
    state: ImportTaskUiState, pendingFiles: List<CashImportPendingFile>, canWrite: Boolean,
): Boolean = canWrite && state.canAddFiles &&
    (state.context?.files.orEmpty().map { it.clientFileRef } + pendingFiles.map { it.clientFileRef }).toSet().size < 20

internal val ImportLocalFileFailure.needsNewFile: Boolean
    get() = code in setOf("import_payload_invalid", "import_file_unsupported_type", "import_file_size_unavailable",
        "import_file_too_large", "import_file_read_failed")

private fun ImportContextFile.needsNewFile(failure: ImportLocalFileFailure?): Boolean =
    failure?.needsNewFile ?: (status != "password_required" && issues.any { it.nextAction == "reselect_file" })

internal fun ImportContextFile.retrySource(files: Map<String, FileSource>, failure: ImportLocalFileFailure? = null): FileSource? =
    if (needsNewFile(failure)) null else files[clientFileRef]

internal fun mergedImportAccount(members: List<ImportSourceAccount>): ImportSourceAccount =
    members.first().copy(currencies = members.flatMap { it.currencies }.distinct(), rowCount = members.sumOf { it.rowCount })

internal fun cashImportFileStepNotice(state: ImportTaskUiState): String? = when {
    state.context?.files.orEmpty().any { it.status == "password_required" } -> "cash_import_enter_password"
    state.localFileFailures.isNotEmpty() || state.context?.files.orEmpty().any { it.status == "failed" } -> "cash_import_fix_failed_files"
    else -> null
}

@Composable
private fun ImportFileError(failure: ImportLocalFileFailure) {
    Text(cashImportTaskErrorText(failure.code), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    failure.diagnostic?.let { CashImportDiagnostic(it) }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun CashImportPreparation(state: ImportTaskUiState, accountState: ImportAccountUiState, canWrite: Boolean,
    fileNames: Map<String, String>, pendingFiles: List<CashImportPendingFile>, removingClientFileRefs: Set<String>,
    onPendingFinished: (String) -> Unit, onRemovePending: (String) -> Unit,
    onPick: (String?) -> Unit, onRetry: (ImportContextFile, String) -> Unit,
    onRetryLocal: (ImportLocalFileFailure) -> Unit, onRemoveLocal: (String) -> Unit,
    onRemove: (String) -> Unit, onSelectAccount: (String, String?) -> Unit,
    onMergeSameNameAcrossChannels: (Boolean) -> Unit,
    onCreateAccount: (ImportSourceAccount) -> Unit, mappingStep: Boolean, showAccountFeedback: Boolean,
    previewTooLarge: Boolean = false, modifier: Modifier = Modifier) {
    val busy = !state.canEdit || accountState.busy
    // 上传进行中只阻塞编辑：文件移除（服务端已上传或本地失败项）仍可用，服务端移除排队到上传结束执行。
    val removeEnabled = canWrite && !accountState.busy && state.canRemoveFiles
    val addEnabled = canAddCashImportFiles(state, pendingFiles, canWrite)
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(24.dp)) {
        if (!mappingStep) {
            val pendingRefs = pendingFiles.mapTo(mutableSetOf()) { it.clientFileRef }
            val files = state.context?.files.orEmpty().filterNot { it.clientFileRef in pendingRefs || it.clientFileRef in removingClientFileRefs }
            val failures = state.localFileFailures.filterNot { it.clientFileRef in removingClientFileRefs || it.clientFileRef in pendingRefs ||
                files.any { file -> file.clientFileRef == it.clientFileRef } }
            Column(Modifier.fillMaxWidth().testTag("cash.import.files-step"), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
                    CashImportPreparationHeading(localizedText("cash_import_files_heading")) {
                        val addFile: @Composable RowScope.() -> Unit = {
                            Icon(painterResource(Res.drawable.ic_add), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text(localizedText("copy_7c3a726882"))
                        }
                        // 同一动作在有无文件时保持同一强调等级，避免控件看起来被替换。
                        FilledTonalButton(onClick = { onPick(null) }, enabled = addEnabled,
                            modifier = Modifier.testTag("cash.import.add-files"), content = addFile)
                    }
                    val formats = if (com.finance.tracker.app.isComposeDemoModeBuildEnabled()) {
                        localizedText("cash_import_demo_help")
                    } else {
                        localizedText("cash_import_supported") + "\n" + localizedText("cash_import_formats")
                    }
                    Text(formats, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (previewTooLarge) {
                        Text(
                            localizedText("cash_import_content_too_large"),
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                                .testTag("cash.import.preview-too-large"),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    files.forEach { file ->
                        key(file.fileRef) {
                            val failure = state.localFileFailures.firstOrNull { it.clientFileRef == file.clientFileRef }
                            val needsNewFile = file.needsNewFile(failure)
                            val needsPassword = file.status == "password_required" && !needsNewFile
                            var password by remember { mutableStateOf("") }
                            var passwordMissing by remember { mutableStateOf(false) }
                            val passwordFocus = remember { FocusRequester() }
                            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp).testTag("cash.import.file-${file.fileRef}"),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val attemptedName = failure?.let { fileNames[it.clientFileRef] }
                                    val name = attemptedName ?: file.displayName ?: cashImportSourceChannelLabel(file.sourceType.orEmpty())
                                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                    RemoveCashImportFileButton(name, enabled = removeEnabled,
                                        tag = "cash.import.remove-file-${file.fileRef}", onClick = { onRemove(file.fileRef) })
                                }
                                val statusLabel = when (file.status) {
                                    "ready" -> null
                                    "partial" -> "cash_import_file_partial"
                                    "password_required" -> "cash_import_file_password"
                                    else -> "cash_import_file_failed"
                                }
                                if (failure != null) {
                                    ImportFileError(failure)
                                } else {
                                    statusLabel?.let { Text(localizedText(it), color = if (file.status in setOf("password_required", "failed")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall) }
                                    file.issues.distinctBy { it.code }
                                        .filterNot { needsPassword && it.code == "password_required" }
                                        .forEach { Text(it.message, style = MaterialTheme.typography.bodySmall) }
                                    file.diagnostic?.let { CashImportDiagnostic(it) }
                                }
                                if (needsPassword) OutlinedTextField(password, { password = it; passwordMissing = false }, label = { Text(localizedText("cash_import_password")) },
                                    visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !busy,
                                    isError = passwordMissing, supportingText = if (passwordMissing) ({ Text(localizedText("cash_import_enter_password")) }) else null,
                                    modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().focusRequester(passwordFocus).testTag("cash.import.password-${file.fileRef}"))
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
                                    if (file.canRetry || file.status == "failed") TextButton(onClick = {
                                        if (needsPassword && password.isEmpty()) {
                                            passwordMissing = true; passwordFocus.requestFocus()
                                        } else { onRetry(file, password); password = "" }
                                    }, enabled = !busy,
                                        modifier = Modifier.testTag("cash.import.retry-${file.fileRef}")) {
                                        if (needsPassword) {
                                            Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null,
                                                modifier = Modifier.size(ButtonDefaults.IconSize))
                                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                            Text(localizedText("cash_import_password_submit"))
                                        } else Text(localizedText(if (needsNewFile) "cash_import_choose_again" else "copy_e2d53a6d3a"))
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                pendingFiles.forEach { file ->
                    key(file.clientFileRef) { CashImportPendingFileRow(file, onPendingFinished, onRemovePending) }
                }
                if (failures.isNotEmpty()) {
                    Column(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
                        failures.forEach { failure ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp).testTag("cash.import.local-file-${failure.clientFileRef}"),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                fileNames[failure.clientFileRef]?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                                ImportFileError(failure)
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                    itemVerticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { onRetryLocal(failure) }, enabled = !busy && state.canAddFiles,
                                        modifier = Modifier.testTag("cash.import.retry-local-${failure.clientFileRef}")) {
                                        Text(localizedText(if (failure.needsNewFile) "cash_import_choose_again" else "copy_e2d53a6d3a"))
                                    }
                                    RemoveCashImportFileButton(fileNames[failure.clientFileRef].orEmpty(), enabled = removeEnabled,
                                        tag = "cash.import.remove-local-${failure.clientFileRef}", onClick = { onRemoveLocal(failure.clientFileRef) })
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
        if (mappingStep) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("cash.import.mapping-step")) {
                CashImportPreparationHeading(localizedText("cash_import_accounts_heading")) {}
                val sourceAccounts = state.context?.sourceAccounts.orEmpty()
                val multipleChannels = sourceAccounts.map(ImportSourceAccount::sourceType).distinct().size > 1
                if (multipleChannels) {
                    val mergeSameNameLabel = localizedText("cash_import_merge_same_name")
                    val mergeSameNameStateLabel = localizedText(if (state.mergeSameNameAcrossChannels)
                        "cash_import_merge_same_name_on" else "cash_import_merge_same_name_off")
                    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("cash.import.merge-same-name")
                        .toggleable(value = state.mergeSameNameAcrossChannels, enabled = !busy, role = Role.Switch,
                            onValueChange = onMergeSameNameAcrossChannels)
                        .semantics { contentDescription = "$mergeSameNameLabel，$mergeSameNameStateLabel" },
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(mergeSameNameLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(state.mergeSameNameAcrossChannels, onCheckedChange = null, enabled = !busy)
                    }
                }
                if (multipleChannels && state.mergeSameNameAcrossChannels) {
                    val entries = importAccountsByName(sourceAccounts)
                    entries.forEachIndexed { index, members ->
                        val group = mergedImportAccount(members)
                        val target = state.choices.accountSelections
                            .firstOrNull { it.sourceAccountRef == group.sourceAccountRef }?.target
                        val memberLabels = mutableListOf<String>()
                        for (member in members) {
                            val channel = cashImportSourceChannelLabel(member.sourceType)
                            val account = member.sessionLabel?.takeIf { it.isNotBlank() && it != member.displayName }
                            memberLabels += if (account == null) channel else "$channel（$account）"
                        }
                        CashImportSourceAccountEntry(
                            testRef = group.sourceAccountRef,
                            title = group.displayName,
                            matchName = group.displayName,
                            suggestedAccountId = members.mapNotNull { it.suggestion?.accountId }.distinct().singleOrNull(),
                            memberLabels = memberLabels,
                            rowCount = group.rowCount,
                            currencies = group.currencies,
                            targetAccountId = target?.accountId,
                            accountState = accountState,
                            busy = busy,
                            onSelect = { selected -> onSelectAccount(group.sourceAccountRef, selected) },
                            onCreate = { onCreateAccount(group) },
                        )
                        if (index != entries.lastIndex) HorizontalDivider()
                    }
                } else sourceAccounts.groupBy { group ->
                    group.sessionGroupRef?.takeIf { group.sessionLabel != null }?.let { "account::${group.sourceType}::$it" }
                        ?: "channel::${group.sourceType}"
                }.values.forEach { groups ->
                    val firstGroup = groups.first()
                    val hasAccountHeader = multipleChannels && firstGroup.sessionGroupRef != null && firstGroup.sessionLabel != null
                    val heading = if (hasAccountHeader) {
                        firstGroup.sessionLabel.orEmpty()
                    } else cashImportSourceChannelLabel(firstGroup.sourceType)
                    val sectionModifier = Modifier.fillMaxWidth().then(
                        if (hasAccountHeader) Modifier.testTag("cash.import.account-session-group-${firstGroup.sessionGroupRef}") else Modifier)
                    Column(sectionModifier) {
                        if (multipleChannels) Text(heading, Modifier.padding(top = 20.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (hasAccountHeader) Text(cashImportAccountGroupChannelLabel(firstGroup.sourceType), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        groups.forEachIndexed { index, group ->
                            val target = state.choices.accountSelections.firstOrNull { it.sourceAccountRef == group.sourceAccountRef }?.target
                            val accountName = group.sessionLabel?.takeIf {
                                !hasAccountHeader && it.isNotBlank() && it != group.displayName
                            }?.let { "$it · ${group.displayName}" } ?: group.displayName
                            CashImportSourceAccountEntry(
                                testRef = group.sourceAccountRef,
                                title = accountName,
                                matchName = group.displayName,
                                suggestedAccountId = group.suggestion?.accountId,
                                memberLabels = emptyList(),
                                rowCount = group.rowCount,
                                currencies = group.currencies,
                                targetAccountId = target?.accountId,
                                accountState = accountState,
                                busy = busy,
                                onSelect = { selected -> onSelectAccount(group.sourceAccountRef, selected) },
                                onCreate = { onCreateAccount(group) },
                            )
                            if (!hasAccountHeader || index == groups.lastIndex) HorizontalDivider()
                        }
                    }
                }
            }
        }
        val showPendingAccounts = showAccountFeedback && !accountState.busy && accountState.pendingKeys.isNotEmpty()
        if (showPendingAccounts) {
            FinanceNoticeBanner(
                message = localizedText("cash_import_account_save_incomplete"),
                tone = NoticeTone.WARNING,
                modifier = Modifier.widthIn(max = 720.dp),
                liveRegion = true,
            )
        }
        if (showAccountFeedback) accountState.errorCode?.takeUnless { showPendingAccounts && it == "account_result_unknown" }?.let {
            FinanceNoticeBanner(
                message = cashImportTaskErrorText(it),
                tone = NoticeTone.ERROR,
                modifier = Modifier.widthIn(max = 720.dp),
                liveRegion = true,
            )
        }
    }
}

@Composable
internal fun cashImportSourceChannelLabel(sourceType: String): String = when (sourceType.lowercase()) {
    "alipay" -> localizedText("cash_source_alipay")
    "wechat", "wechatpay", "wechat_pay" -> localizedText("cash_source_wechat")
    "bank" -> localizedText("cash_source_bank")
    "icbc" -> localizedText("cash_source_icbc")
    "icbc_asia" -> localizedText("cash_source_icbc_asia")
    "icbc_credit" -> localizedText("cash_source_icbc_credit")
    "icbc_debit" -> localizedText("cash_import_channel_icbc_debit")
    "ccb_debit" -> localizedText("cash_import_channel_ccb_debit")
    else -> localizedText("cash_source_imported")
}

@Composable
private fun cashImportAccountGroupChannelLabel(sourceType: String): String = when (sourceType.lowercase()) {
    "wechat", "wechatpay", "wechat_pay" -> localizedText("cash_import_account_group_wechat")
    else -> cashImportSourceChannelLabel(sourceType)
}

/** 单个来源账户或合并后的同名账户：标题是账户名，detail 只放来源补充信息，分组标题由调用方单独渲染。 */
@Composable
private fun CashImportSourceAccountEntry(
    testRef: String,
    title: String,
    matchName: String,
    suggestedAccountId: String?,
    memberLabels: List<String>,
    rowCount: Int,
    currencies: List<String>,
    targetAccountId: String?,
    accountState: ImportAccountUiState,
    busy: Boolean,
    onSelect: (String?) -> Unit,
    onCreate: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("cash.import.account-group-$testRef"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (memberLabels.size > 1) {
            Text(localizedText("cash_import_shared_target", memberLabels.joinToString(" / ")),
                style = MaterialTheme.typography.bodyMedium)
        } else if (memberLabels.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            memberLabels.forEach { label ->
                Text(label, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        Text(localizedText("cash_import_source_rows", rowCount.toString(), currencies.joinToString(" / ")),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val missingCurrencies = targetAccountId?.let { id ->
            accountState.accounts.firstOrNull { it.id == id }?.currencies?.let { owned ->
                currencies.filterNot { it in owned }
            }
        }.orEmpty()
        if (missingCurrencies.isNotEmpty()) {
            FinanceNoticeBanner(
                message = localizedText("cash_import_currency_will_add", missingCurrencies.joinToString(" / ")),
                tone = NoticeTone.WARNING,
                compact = true,
            )
        }
        val eligibleAccounts = accountState.accounts.filter {
            (it.active && it.type in setOf("cash", "loan", "lend")) || it.id == targetAccountId
        }
        val suggestedIds = remember(matchName, accountState.accounts, suggestedAccountId, targetAccountId) {
            importAccountSuggestions(matchName, eligibleAccounts, suggestedAccountId)
        }
        val suggestedSet = suggestedIds.toSet()
        val accountsById = eligibleAccounts.associateBy { it.id }
        val orderedAccounts = suggestedIds.mapNotNull(accountsById::get) +
            eligibleAccounts.filterNot { it.id in suggestedSet }
        val hasSuggestions = suggestedIds.isNotEmpty()
        val accountOptions = listOf(CashImportCreateAccountOption to localizedText("cash_import_create_account_option")) +
            orderedAccounts.map { it.id to it.name } +
            ("" to localizedText("cash_import_no_account"))
        val suggestedLabel = localizedText("cash_import_suggested_group")
        val sectionOf: ((String) -> ChoiceSection?)? = if (hasSuggestions) { id ->
            when {
                id.isEmpty() -> ChoiceSection("none")
                id == CashImportCreateAccountOption -> ChoiceSection("create")
                id in suggestedSet -> ChoiceSection("suggested", suggestedLabel)
                else -> ChoiceSection("other")
            }
        } else null
        val targetLabel = localizedText("cash_import_target_account")
        val accessibleLabel = (listOf(title) + memberLabels).joinToString("，") + "，$targetLabel"
        ChoicePicker(targetLabel, targetAccountId.orEmpty(), accountOptions,
            { selected ->
                if (selected == CashImportCreateAccountOption) onCreate()
                else onSelect(selected.takeIf(String::isNotEmpty))
            }, enabled = !busy && accountState.ready,
            semanticId = "cash.import.account-$testRef", accessibleLabel = accessibleLabel, sectionOf = sectionOf)
    }
}

@Composable
private fun CashImportPendingFileRow(file: CashImportPendingFile, onFinished: (String) -> Unit, onRemove: (String) -> Unit) {
    val progressLabel = localizedText("cash_import_file_parsing_named", file.displayName)
    LaunchedEffect(file.clientFileRef, file.parseSucceeded) {
        if (file.parseSucceeded != null) onFinished(file.clientFileRef)
    }
    Box(Modifier.widthIn(max = 720.dp).fillMaxWidth()
        .testTag("cash.import.file-uploading-${file.clientFileRef}"), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.displayName, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                RemoveCashImportFileButton(file.displayName, enabled = true,
                    tag = "cash.import.remove-pending-${file.clientFileRef}", onClick = { onRemove(file.clientFileRef) })
            }
            // 上传/解析没有可测量的完成比例，用覆盖整行的不定进度表示进行中。
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics {
                contentDescription = progressLabel
            }.testTag("cash.import.file-loading-${file.clientFileRef}"))
        }
    }
    HorizontalDivider(Modifier.widthIn(max = 720.dp).fillMaxWidth())
}

@Composable
private fun RemoveCashImportFileButton(displayName: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val accessibleLabel = localizedText("cash_import_remove_file_named", displayName)
    TextButton(onClick = onClick, enabled = enabled,
        // 移除文件是破坏性操作，用错误色与普通文字动作区分；禁用态保持中性。
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        modifier = Modifier.testTag(tag).semantics { contentDescription = accessibleLabel }) {
        Icon(painterResource(Res.drawable.ic_close), contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(localizedText("cash_import_remove_file"))
    }
}

@Composable
private fun CashImportPreparationHeading(title: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        action()
    }
    HorizontalDivider()
}

@Composable
internal fun cashImportTaskErrorText(code: String): String = when (code) {
    "import_file_unsupported_type" -> localizedText("copy_e473077a21")
    "import_file_too_large" -> localizedText("copy_05e60942e2")
    "import_file_size_unavailable" -> localizedText("copy_6087e12a0f")
    "import_file_too_many" -> localizedText("copy_2ea314ef4c")
    "import_file_read_failed" -> localizedText("copy_7265b90625")
    "import_file_picker_failed" -> localizedText("copy_cb28b5a6f2")
    "ledger_version_mismatch", "plan_changed", "session_changed", "entry_changed", "record_changed", "relation_context_changed", "rules_version_changed" -> localizedText("cash_import_changed")
    "import_batch_already_committed" -> localizedText("cash_import_committed_elsewhere")
    "import_batch_expired", "import_batch_not_found", "plan_expired", "session_expired" -> localizedText("cash_import_expired")
    "plan_input_invalid" -> localizedText("cash_import_input_invalid")
    "import_payload_invalid" -> localizedText("cash_import_payload_invalid")
    "import_session_draft_too_large" -> localizedText("cash_import_content_too_large")
    "import_session_capacity_exceeded" -> localizedText("copy_8d856685b1")
    "category_unavailable" -> localizedText("cash_import_category_unavailable")
    "account_name_unavailable" -> localizedText("cash_import_account_name_unavailable")
    "account_in_use" -> localizedText("cash_import_account_in_use")
    "import_account_currency_required" -> localizedText("cash_import_currency_changed")
    "account_changed" -> localizedText("cash_import_account_changed")
    "account_directory_refresh_failed" -> localizedText("cash_import_account_directory_refresh_failed")
    "import_session_storage_unavailable", "import_internal_error", "import_service_unavailable" -> localizedText("cash_import_service_failed")
    "import_upload_paused" -> localizedText("cash_import_upload_paused")
    "import_recovery_unavailable" -> localizedText("cash_import_recovery_unavailable")
    "network_unavailable" -> localizedText("copy_e0a1c9fd69")
    "unknown_error", "internal_error", "plan_build_failed", "cash_import_worker_failed", "cash_import_file_worker_failed", "account_result_invalid" -> localizedText("cash_import_system_error")
    "workspace_forbidden" -> localizedText("copy_dd9a4bdee0")
    else -> localizedText("copy_8d856685b1")
}

internal fun cashImportRecoverableCode(code: String?): Boolean =
    code in setOf("network_unavailable", "import_unavailable", "account_unavailable", "request_failed")

@Composable
internal fun cashRelationErrorText(code: String): String? =
    if (code == "insufficient_evidence") null else cashImportTaskErrorText(code)
