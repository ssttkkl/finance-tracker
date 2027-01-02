package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.core.ControlAccessibilityState
import com.finance.tracker.core.PlatformControlAccessibility
import com.finance.tracker.domain.*

@Composable
internal fun CashImportAccountForm(loading: Boolean, busy: Boolean, sizeClass: WindowSizeClass, canWrite: Boolean,
    errorCode: String?, snackbar: SnackbarHostState, retrySave: Boolean = false, initialName: String = "", initialType: String = "cash", initialCurrencies: List<String> = emptyList(),
    onDirty: (Boolean) -> Unit, onClose: () -> Unit,
    onSave: (String, String, List<String>) -> Unit,
    existingAccounts: List<ImportAccountListItem> = emptyList(),
    sourceCurrencies: Boolean = false,
    readOriginalResult: (() -> Unit)? = null,
) {
    val connection = LocalSessionConnection.current
    val editEnabled = canWrite && !busy && !loading && !connection.checking && !retrySave
    // 提交期间未决操作会变化，本次打开表单时的输入基准保持不变。
    val originalName = remember { initialName }
    val originalType = remember { initialType }
    val originalCurrencies = remember { initialCurrencies.joinToString(", ").ifEmpty { if (sourceCurrencies) "" else "CNY" } }
    var name by remember { mutableStateOf(originalName) }
    var type by remember { mutableStateOf(originalType) }
    var currencies by remember { mutableStateOf(originalCurrencies) }
    val dirty = name != originalName || type != originalType || currencies != originalCurrencies
    LaunchedEffect(dirty) { onDirty(dirty) }
    val codes = currencies.split(',', '，').map(String::trim).filter(String::isNotEmpty).distinct()
    val duplicate = !retrySave && name.isNotBlank() && existingAccounts.any { it.name.trim() == name.trim() }
    val nameValid = !duplicate && name.isNotBlank() && name.trim().length <= 128
    val currenciesValid = (sourceCurrencies || codes.isNotEmpty()) && codes.all { it.matches(Regex("[A-Z]{3}")) }
    val valid = nameValid && currenciesValid
    val canSave = connection.canSubmit && canWrite && !loading && !busy
    var attemptedName by remember { mutableStateOf<String?>(null) }
    val submitted = attemptedName != null
    val nameError = when {
        duplicate -> "cash_import_taken"
        !nameValid && (submitted || name.isNotEmpty()) -> "cash_import_account_name_invalid"
        !busy && errorCode == "account_name_unavailable" && attemptedName == name.trim() -> "cash_import_account_name_unavailable"
        else -> null
    }
    val nameFocus = remember { FocusRequester() }
    val currenciesFocus = remember { FocusRequester() }
    CashRecordModalPanel(sizeClass, localizedText("cash_import_create_account"), true,
        semanticStateKey = "import-account-new", onDismiss = onClose, onBack = onClose,
        canAnimateDismiss = !busy && !dirty && !retrySave,
        footer = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp,
                if (sizeClass == WindowSizeClass.COMPACT) Alignment.End else Alignment.Start)) {
                if (sizeClass == WindowSizeClass.COMPACT) {
                    TextButton(onClick = onClose, modifier = Modifier.testTag("cash.import.account-form.close")) {
                        Text(localizedText(if (retrySave) "cash_action_back" else "copy_4d0b4688c7"))
                    }
                }
                PlatformControlAccessibility("cash.import.account-form.save", ControlAccessibilityState.Button(canSave))
                Button(onClick = {
                    if (!canSave) return@Button
                    if (readOriginalResult != null) {
                        readOriginalResult()
                        return@Button
                    }
                    attemptedName = name.trim()
                    if (!nameValid) nameFocus.requestFocus()
                    else if (!currenciesValid) currenciesFocus.requestFocus()
                    else onSave(name.trim(), type, codes)
                }, enabled = canSave,
                    colors = if (valid || readOriginalResult != null) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.testTag("cash.import.account-form.save")) { Text(localizedText("copy_fadf24dbc5")) }
                if (sizeClass != WindowSizeClass.COMPACT) {
                    TextButton(onClick = onClose, modifier = Modifier.testTag("cash.import.account-form.close")) {
                        Text(localizedText(if (retrySave) "cash_action_back" else "copy_4d0b4688c7"))
                    }
                }
            }
        }) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                if (busy) TaskProgressIndicator(Modifier.testTag("cash.import.account-form.progress"))
                Column(Modifier.weight(1f).widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(top = if (sizeClass == WindowSizeClass.COMPACT) 0.dp else 24.dp, bottom = 24.dp)
                    .testTag("cash.import.account-form"),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SessionConnectionNotice()
                    if (!busy && retrySave) {
                        val extraError = errorCode?.takeUnless { it in setOf("network_unavailable", "account_result_unknown") }
                            ?.let { cashImportTaskErrorText(it) }
                        FinanceNoticeBanner(
                            message = localizedText("cash_continue_pending_save"),
                            tone = NoticeTone.ERROR,
                            secondaryMessage = extraError,
                            compact = true,
                            liveRegion = true,
                        )
                    } else errorCode?.takeUnless { it == "account_name_unavailable" }?.let { InlineError(cashImportTaskErrorText(it)) }
                    if (readOriginalResult == null) {
                        val nameLabel = localizedText("cash_import_account_name")
                        val nameMessage = nameError?.let { localizedText(it) }
                        OutlinedTextField(name, { name = it }, label = { Text(nameLabel) }, singleLine = true,
                            isError = nameMessage != null,
                            supportingText = { if (nameMessage != null) Text(nameMessage) },
                            enabled = editEnabled, modifier = Modifier.fillMaxWidth().focusRequester(nameFocus)
                                .webFormLabel(nameLabel, nameMessage).testTag("cash.import.account-form.name"))
                        ChoicePicker(localizedText("cash_import_account_type"), type,
                            listOf("cash", "loan", "lend").map { it to localizedText(when (it) { "cash" -> "copy_ca5bd21330"; "loan" -> "copy_099f8b5c68"; else -> "copy_4a2637c23f" }) }, { type = it },
                            enabled = editEnabled, semanticId = "cash.import.account-form.type")
                        if (sourceCurrencies) {
                            FinanceNoticeBanner(
                                message = if (codes.isEmpty()) localizedText("import_no_currency")
                                    else localizedText("import_required_currency", codes.joinToString(" / ")),
                                tone = NoticeTone.INFO,
                                modifier = Modifier.testTag("cash.import.account-form.required-currencies"),
                                compact = true,
                            )
                        } else {
                        val currencyLabel = localizedText("cash_import_currencies")
                        val currencyMessage = if ((submitted || currencies.isNotEmpty()) && !currenciesValid)
                            localizedText("cash_invalid_currency") else null
                        OutlinedTextField(currencies, { currencies = it.uppercase() }, label = { Text(currencyLabel) },
                            isError = currencyMessage != null,
                            supportingText = { if (currencyMessage != null) Text(currencyMessage) },
                            singleLine = true, enabled = editEnabled, modifier = Modifier.fillMaxWidth().focusRequester(currenciesFocus)
                                .webFormLabel(currencyLabel, currencyMessage).testTag("cash.import.account-form.currencies"))
                        }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).imePadding().testTag("cash.import.account-notice"))
        }
    }
}
