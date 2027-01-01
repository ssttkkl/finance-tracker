package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

// 草稿输入跟随当前记录，在全屏和侧板之间切换时保留。
internal class CashDraftForm(record: CashCurrentRecord) {
    val initial = cashDraftInitialValues(record)
    val initialAllocations = cashDraftInitialAllocations(record)
    var edits by mutableStateOf(emptyMap<String, String>())
    var allocationInput by mutableStateOf(CashDraftAllocationInput(initialAllocations))
    var dismissedServerError by mutableStateOf<String?>(null)
    var errorRevision by mutableIntStateOf(0)
    var input by mutableStateOf(CashDraftEdit())
}

@Composable
internal fun CashDraftForm.CashDraftEditor(record: CashCurrentRecord, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    sizeClass: WindowSizeClass, busy: Boolean, onSave: (StructuredObject, Boolean) -> Unit,
    serverErrorCode: String? = null) = CompositionLocalProvider(LocalWebFormMenus provides isWebPlatform) {
    val connection = LocalSessionConnection.current
    val defaults = remember(initial, options.recordTypes) { initial.withDraftSubtype(options) }
    val values = defaults + edits
    val split = values["cash_granularity"] == "aggregate"
    val changes = values.filter { (field, value) -> initial[field] != value }.toMutableMap().apply {
        if (split && initial["account_id"].orEmpty().isNotEmpty()) put("account_id", "")
        else if (split) remove("account_id")
    }
    val allocationChanges = allocationInput.patchParts(split, values, initialAllocations)
    val effectiveAllocations = if (split) allocationInput.parts else allocationChanges ?: initialAllocations
    val dirty = values != defaults || allocationChanges != null
    val zone = getLocalTimeZoneId()
    val edit = remember(record, changes, allocationChanges, accounts, zone, dirty) {
        cashDraftEdit(record, values, changes, allocationChanges, accounts, zone, dirty)
    }
    SideEffect { input = edit }
    val canSave = connection.canSubmit && !busy && edit.hasChanges
    PlatformControlAccessibility("cash.draft.save", ControlAccessibilityState.Button(canSave))
    val serverCode = serverErrorCode?.takeUnless { it == dismissedServerError }
    val serverField = cashFieldErrorKeyFor(serverCode, split = split)
    val missingParts = if (split && "components" in record.editableFields) effectiveAllocations.mapNotNull { part ->
        val message = when {
            part.accountId.isBlank() -> "cash_missing_account"
            part.amount.isBlank() -> "cash_amount_required"
            part.currency.isBlank() -> "cash_missing_currency"
            else -> return@mapNotNull null
        }
        CashFormError("components", message, part.ordinal)
    } else emptyList()
    val missing = edit.missingFields.mapNotNull { field ->
        if (field !in record.editableFields || !values[field].isNullOrBlank() || split && field == "account_id") return@mapNotNull null
        val key = when (field) {
            "amount" -> "cash_amount_required"
            "account_id" -> "cash_missing_account"
            "record_type" -> "cash_missing_type"
            "record_subtype" -> "cash_missing_subtype"
            "currency" -> "cash_missing_currency"
            "occurred_at" -> "cash_missing_time"
            else -> return@mapNotNull null
        }
        CashFormError(field, key)
    } + missingParts + listOfNotNull(
        if ("components" in record.editableFields && (split && effectiveAllocations.isEmpty() && "components" in edit.missingFields ||
            !split && edit.missingFields.any { it.startsWith("components.") })) {
            CashFormError("components", "cash_import_invalid_allocation")
        } else null,
    )
    val submittedErrors = if (errorRevision > 0) edit.fieldErrors else emptyList()
    val serverError = serverField?.let { CashFormError(it.field, it.messageKey) }
    val effectiveErrors = (submittedErrors + listOfNotNull(serverError)).distinctBy { it.field }
    // 输入中可实时更新错误，只有本次提交的首错能移动焦点。
    var focusTarget by remember(this, serverCode) { mutableStateOf(serverError) }
    val fieldErrorMessages = effectiveErrors.filterNot { split && it.allocationOrdinal != null }
        .associate { it.field to it.message() }
    val effectiveError = edit.errorCode?.takeIf { errorRevision > 0 } ?: serverCode
    fun clearFieldError(field: String) {
        focusTarget = null
        if (serverField?.field == field ||
            serverField?.field == "components" && field in setOf("cash_granularity", "amount", "currency") ||
            serverCode == "account_changed" && field == "currency") {
            dismissedServerError = serverCode
        }
    }
    fun change(field: String, value: String) {
        if (field == "cash_granularity") allocationInput = allocationInput.switchMode()
        clearFieldError(field)
        edits = edits + (field to value)
    }
    fun save(finalize: Boolean) {
        if (!connection.canSubmit) return
        focusTarget = edit.fieldErrors.firstOrNull() ?: missing.firstOrNull()?.takeIf { finalize }
        val patch = edit.patch
        if (patch == null || finalize && missing.isNotEmpty()) {
            errorRevision++
            return
        }
        dismissedServerError = null
        onSave(patch, finalize)
    }
    Column(Modifier.fillMaxWidth().testTag("cash.draft.editor"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CashRecordFieldInputs(values, record.editableFields, accounts, categories, options, sizeClass, busy, "cash.draft",
            fieldErrors = fieldErrorMessages, errorRevision = errorRevision,
            fieldHints = missing.filter { it.allocationOrdinal == null }.associate {
                it.field to if (it.field == "components") localizedText("cash_import_draft_incomplete_fields",
                    localizedText("cash_import_split_amounts")) else it.message()
            },
            firstErrorField = focusTarget?.takeIf { it.allocationOrdinal == null }?.field,
            openingField = record.firstDraftField(), selectSingleSubtype = true,
            bookingContent = if ("components" in record.editableFields) ({
                CashDraftAllocationEditor(split, effectiveAllocations, accounts, busy,
                    focusAmount = focusTarget?.allocationOrdinal, errorRevision = errorRevision,
                    showMissingFields = true,
                    singleNeedsRepair = !allocationInput.singleChosen && !cashDraftSingleAllocationMatches(initial, initialAllocations),
                    onChange = { allocationInput = allocationInput.changeParts(it); clearFieldError("components") },
                    onUseSingle = { allocationInput = allocationInput.chooseSingle(); clearFieldError("components") })
            }) else null, onChange = ::change)
        val formError = effectiveErrors.isEmpty() ||
            effectiveErrors.any { it.field == "components" } && "components" !in record.editableFields
        if (formError && effectiveError != null) {
            Text(
                cashFieldErrorFor(effectiveError, split = split)?.message ?: ledgerErrorText(effectiveError),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("cash.draft.error"),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            PlatformControlAccessibility("cash.draft.finalize", ControlAccessibilityState.Button(connection.canSubmit && !busy))
            Button(onClick = { save(true) }, enabled = connection.canSubmit && !busy,
                colors = if (edit.patch == null || missing.isNotEmpty()) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest, contentColor = MaterialTheme.colorScheme.onSurface,
                ) else ButtonDefaults.buttonColors(),
                modifier = Modifier.testTag("cash.draft.finalize")) {
                Text(localizedText("cash_finalize_record"))
            }
            TextButton(onClick = { save(false) }, enabled = canSave, modifier = Modifier.testTag("cash.draft.save")) {
                Text(localizedText("cash_save_pending"))
            }
        }
    }
}
