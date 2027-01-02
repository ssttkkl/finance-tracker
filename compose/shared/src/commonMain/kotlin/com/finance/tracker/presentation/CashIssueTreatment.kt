package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.domain.*
import com.finance.tracker.core.ControlAccessibilityState
import com.finance.tracker.core.PlatformControlAccessibility
import com.finance.tracker.core.WindowSizeClass

internal fun importDisplayLedgerRowContent(
    id: String,
    display: ImportDisplay,
    categoryLabel: String,
    typeLabel: String?,
    unknownAmountLabel: String,
    fallbackCounterparty: String,
    fallbackAccount: String,
    amountOverride: String? = display.amount,
    accountLabelOverride: String? = null,
    confirmationStatus: String = "confirmed",
): CashLedgerRowContent {
    val amount = amountOverride
    val unknown = cashRecordAmountUnknown(amount)
    return CashLedgerRowContent(
        id = id,
        occurredAt = display.occurredAt,
        counterparty = display.counterparty?.takeIf(String::isNotBlank) ?: fallbackCounterparty,
        note = display.note.orEmpty(),
        accountLabel = accountLabelOverride ?: display.accounts.joinToString("、").ifEmpty { fallbackAccount },
        categoryLabel = categoryLabel,
        economicLabel = typeLabel,
        sourceLabel = null,
        confirmationStatus = confirmationStatus,
        amountLabel = if (unknown) unknownAmountLabel else cashAmountWithCurrencyLabel(amount, display.currency),
        negative = !unknown && amount?.startsWith("-") == true,
        amountUnknown = unknown,
    )
}

@Composable
internal fun CashIssueTreatment(record: CashCurrentRecord, issue: CashRecordIssue, busy: Boolean, canSubmit: Boolean,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    onResolve: (String, String?) -> Unit) {
    var target by remember(issue.issueId, issue.revision) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().testTag("cash.issue.treatment-${issue.issueId}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val current = record.currentFields().fields
        val pending = issue.pendingFields.fields.toMutableMap()
        if (issue.pendingSourcePayloadPresent == true || issue.pendingSourcePayload != null) pending["source_payload"] = issue.pendingSourcePayload ?: StructuredNull
        pending.forEach { (field, incoming) ->
            cashFieldLabel(field)?.let { label ->
                Text(localizedText(label), style = MaterialTheme.typography.labelMedium)
                if (field == "source_payload" || field == "components") {
                    Text(localizedText("cash_current_value"), style = MaterialTheme.typography.labelSmall)
                    CashSourcePatchValue(field, current[field], accounts)
                    Text(localizedText("cash_statement_value"), style = MaterialTheme.typography.labelSmall)
                    CashSourcePatchValue(field, incoming, accounts)
                } else {
                    Text(localizedText("cash_current_value"), style = MaterialTheme.typography.labelSmall)
                    Text(cashBusinessFieldValue(field, current[field], accounts, categories, options), style = MaterialTheme.typography.bodyMedium)
                    Text(localizedText("cash_import_incoming_value", cashBusinessFieldValue(field, incoming, accounts, categories, options)), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if ("merge_into" in issue.allowedResolutions) {
            Text(localizedText("cash_choose_existing_record"), style = MaterialTheme.typography.titleSmall)
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                issue.candidates.forEachIndexed { index, candidate ->
                    val row = importDisplayLedgerRowContent(
                        id = "candidate-${candidate.transactionId}",
                        display = candidate.display,
                        categoryLabel = cashCategoryDisplayPath(categories.firstOrNull { it.id == candidate.display.categoryId }),
                        typeLabel = cashRecordTypeAndSubtypeLabel(candidate.display.recordType, candidate.display.recordSubtype, options),
                        unknownAmountLabel = localizedText("cash_import_amount_unknown"),
                        fallbackCounterparty = localizedText("display_not_provided"),
                        fallbackAccount = localizedText("display_not_provided"),
                    )
                    AssociationChoice(
                        id = candidate.transactionId,
                        selected = target == candidate.transactionId,
                        enabled = !busy,
                        onSelect = { target = candidate.transactionId },
                        semanticTag = "cash.issue.target-${candidate.transactionId}",
                    ) {
                        CashLedgerRow(
                            item = row,
                            checked = false,
                            canWrite = false,
                            sizeClass = WindowSizeClass.COMPACT,
                            selectionMode = false,
                            lastInMonth = index == issue.candidates.lastIndex,
                            onChecked = {},
                            onOpen = {},
                            showSelection = false,
                            showOpenAction = false,
                        )
                    }
                }
            }
        }
        for (resolution in issue.allowedResolutions) {
            val label = when (resolution) {
                "apply_source" -> "cash_apply_source"
                "keep_existing" -> "cash_keep_existing"
                "create_independent" -> "cash_create_independent"
                "merge_into" -> "cash_merge_existing"
                else -> null
            }
            if (label != null) OutlinedButton(onClick = { onResolve(resolution, target.takeIf { resolution == "merge_into" }) },
                enabled = !busy && canSubmit && (resolution != "merge_into" || target != null),
                border = financeInteractiveBorder(!busy && canSubmit && (resolution != "merge_into" || target != null)),
                modifier = Modifier.testTag("cash.issue.$resolution")) { Text(localizedText(label)) }
        }
    }
}

internal fun cashFieldLabel(field: String): String? = when (field) {
    "amount" -> "copy_34943c40c9"
    "currency" -> "copy_a81ab5e100"
    "occurred_at" -> "copy_51f85a78ca"
    "counterparty" -> "copy_4b5a03c119"
    "counterparty_account" -> "copy_27a7edc87c"
    "note" -> "copy_e0361480e3"
    "category_id" -> "copy_a42e73f0a7"
    "account_id", "account_name" -> "copy_c3d92b20c8"
    "record_type" -> "copy_e81089915c"
    "record_subtype" -> "copy_1fcff8b8d5"
    "counterparty_account_attrs" -> "cash_account_attributes"
    "source_payload" -> "cash_statement_content"
    "components" -> "cash_account_allocations"
    "cash_granularity" -> "cash_account_allocations"
    else -> null
}

@Composable
internal fun CashSourcePatchValue(field: String, value: StructuredValue?, accounts: List<Account>) {
    if (field == "components") {
        val parts = (value as? StructuredArray)?.values.orEmpty()
        if (parts.isEmpty()) Text(localizedText("display_not_provided"))
        parts.forEach { part ->
            val fields = (part as? StructuredObject)?.fields.orEmpty()
            val id = fields["account_id"].cashText()
            val name = if (id == null) listOfNotNull(fields["label"].cashText()?.takeIf { it.isNotBlank() },
                localizedText("cash_import_account_needed")).joinToString(" · ")
            else accounts.firstOrNull { it.id.toString() == id }?.name ?: localizedText("display_not_provided")
            val amount = fields["amount"].cashText()
            val unknown = cashRecordAmountUnknown(amount)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (unknown) {
                    Text(
                        localizedText("cash_import_amount_needed"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        FinanceAmount(
                            cashAmountWithCurrencyLabel(amount, fields["currency"].cashText()),
                            negative = amount?.startsWith("-") == true,
                        )
                    }
                }
            }
        }
    } else {
        val lines = cashStatementLines(value)
        if (lines.isEmpty()) Text(localizedText("cash_statement_empty"))
        else lines.forEach { (label, text) -> Text(if (label.isEmpty()) text else "$label：$text", style = MaterialTheme.typography.bodyMedium) }
    }
}

internal fun cashStatementLines(value: StructuredValue?, prefix: String = ""): List<Pair<String, String>> = when (value) {
    is StructuredObject -> value.fields.filterKeys { !it.startsWith("_") }.flatMap { (key, child) -> cashStatementLines(child, listOf(prefix, key).filter { it.isNotEmpty() }.joinToString(" / ")) }
    is StructuredArray -> value.values.flatMap { cashStatementLines(it, prefix) }
    is StructuredText -> listOf(prefix to value.value)
    is StructuredNumber -> listOf(prefix to value.value)
    else -> emptyList()
}

internal fun cashReadableValue(value: StructuredValue?): String = when (value) {
    is StructuredText -> value.value.ifEmpty { "—" }
    is StructuredNumber -> value.value
    is StructuredArray -> value.values.joinToString("、") { cashReadableValue(it) }.ifEmpty { "—" }
    else -> "—"
}

internal fun cashAccountAttributeLabelKey(value: String): String? = when (value) {
    "full" -> "cash_account_full"
    "tail" -> "cash_account_tail"
    "masked" -> "cash_account_masked"
    "reconstructed" -> "cash_account_reconstructed"
    else -> null
}

@Composable
private fun cashAccountAttributeLabels(value: StructuredValue?): String = buildList {
    for (attribute in (value as? StructuredArray)?.values.orEmpty()) {
        val key = attribute.cashText()?.let(::cashAccountAttributeLabelKey) ?: continue
        add(localizedText(key))
    }
}.joinToString("、")

@Composable
internal fun cashCounterpartyAccountDisplay(account: String?, attributes: StructuredValue?): String? {
    if (account.isNullOrBlank() || account == "not_applicable") return null
    val labels = cashAccountAttributeLabels(attributes)
    return if (labels.isEmpty()) account else localizedText("cash_counterparty_account_with_type", account, labels)
}

@Composable
internal fun cashBusinessFieldValue(field: String, value: StructuredValue?, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions): String {
    val text = value.cashText()
    return when (field) {
        "occurred_at" -> localDateTimeDisplayLabel(text)
        "account_id" -> accounts.firstOrNull { it.id.toString() == text }?.name ?: localizedText("display_not_provided")
        "category_id" -> categories.firstOrNull { it.id == text }?.let { cashCategoryDisplayPath(it) } ?: localizedText("copy_f11956caf6")
        "record_type" -> text?.let { cashRecordTypeLabel(it, options) } ?: "—"
        "record_subtype" -> options.recordTypes.flatMap { it.subtypes }.firstOrNull { it.value == text }?.label ?: "—"
        "cash_granularity" -> when (text) { "atomic" -> localizedText("cash_allocation_single"); "aggregate" -> localizedText("cash_allocation_split"); else -> "—" }
        "counterparty_account_attrs" -> cashAccountAttributeLabels(value).ifEmpty { "—" }
        else -> cashReadableValue(value)
    }
}

@Composable
internal fun CashMaintenanceConfirmation(state: CashRecordTaskState, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    onConfirm: () -> Unit, onCancel: () -> Unit, showActions: Boolean = true,
    resultRows: (@Composable (List<ImportProjectedItem>) -> Unit)? = null,
) {
    val plan = state.plan ?: return
    Column(Modifier.fillMaxWidth().testTag("cash.maintenance.confirmation"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val relationReview = state.input?.let { it.intent == "maintain_relations" && (it.relationChoices.isNotEmpty() || it.relationAdditions.isNotEmpty()) } == true
        if (!relationReview || plan.additionalEffects.orEmpty().isNotEmpty() || state.details.any { it.fieldDiffs.isNotEmpty() }) {
            Text(localizedText("cash_confirm_changes"), style = MaterialTheme.typography.titleMedium)
        }
        val unresolvedEffect = cashHasUnresolvedEffects(state)
        val differences = state.details.flatMap { it.fieldDiffs }.filter(::cashVisibleDifference).distinct()
        val effects = plan.additionalEffects.orEmpty().map { it to cashEffectTargets(it, state.details, state.input) }
        val targets = (effects.flatMap { it.second } + differences.mapNotNull { it.transactionId }).distinct()
        targets.forEachIndexed { index, id ->
            if (index > 0) HorizontalDivider()
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.affectedRecords[id]?.let { CashAffectedRecordSummary(id, it.currentFields(), accounts, categories, options) }
                val targetDiffs = differences.filter { it.transactionId == id }
                effects.filter { id in it.second }.forEach { (effect, _) ->
                    if (!cashEffectHasVisibleDiff(effect, targetDiffs)) {
                        Text(localizedText(cashMaintenanceEffectLabel(effect.kind)), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                targetDiffs.forEach { CashMaintenanceFieldDifference(it, accounts, categories, options) }
            }
        }
        effects.filter { it.second.isEmpty() }.forEach { (effect, _) ->
            Text(localizedText(cashMaintenanceEffectLabel(effect.kind)), style = MaterialTheme.typography.bodyMedium)
        }
        differences.filter { it.transactionId == null }.forEach { CashMaintenanceFieldDifference(it, accounts, categories, options) }
        val previewTargets = effects.filter { (effect, ids) ->
            effect.kind != "field_value_changed" || ids.any { id ->
                !cashEffectHasVisibleDiff(effect, differences.filter { it.transactionId == id })
            }
        }.flatMap { it.second }.toSet()
        val results = plan.items.filter { item -> relationReview || item.members.any { it.transactionId in previewTargets } }
        if (resultRows != null) resultRows(results) else if (results.isNotEmpty()) {
            Text(localizedText("cash_after_save"), style = MaterialTheme.typography.labelSmall)
            results.forEachIndexed { index, item ->
                CashLedgerRow(
                    item = item.projectedLedgerRow("after-${item.itemId}", categories, options),
                    checked = false,
                    canWrite = false,
                    sizeClass = WindowSizeClass.COMPACT,
                    selectionMode = false,
                    lastInMonth = index == results.lastIndex,
                    onChecked = {},
                    onOpen = {},
                    showSelection = false,
                    showOpenAction = false,
                    horizontalPadding = 0.dp,
                )
            }
        }
        if (unresolvedEffect) FinanceNoticeBanner(localizedText("cash_effect_unavailable"), NoticeTone.ERROR, compact = true)
        if (state.previewDirty || plan.invalidatedChoices.isNotEmpty()) {
            FinanceNoticeBanner(localizedText("cash_preview_needs_refresh"), NoticeTone.WARNING, compact = true)
        }
        if (showActions) CashMaintenanceConfirmationActions(state, onConfirm, onCancel)
    }
}

private fun cashEffectHasVisibleDiff(effect: CashAdditionalEffect, differences: List<ImportFieldDiff>): Boolean =
    effect.kind == "field_value_changed" && effect.field != null && cashFieldLabel(effect.field) != null && differences.any { it.field == effect.field }

private fun cashMaintenanceEffectLabel(kind: String): String = when (kind) {
    "field_value_changed" -> "cash_effect_fields"
    "relation_changed" -> "cash_effect_relations"
    "funding_relation_removed" -> "cash_effect_funding"
    "choice_changed" -> "cash_effect_choices"
    "new_attention" -> "cash_effect_attention"
    else -> "cash_confirm_changes"
}

@Composable
private fun CashMaintenanceFieldDifference(diff: ImportFieldDiff, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions) {
    val label = cashFieldLabel(diff.field) ?: return
    Text(localizedText(label), style = MaterialTheme.typography.titleSmall)
    if (diff.field in setOf("source_payload", "components")) {
        Text(localizedText("cash_current_value"), style = MaterialTheme.typography.labelSmall)
        CashSourcePatchValue(diff.field, diff.current, accounts)
        Text(localizedText("cash_after_save"), style = MaterialTheme.typography.labelSmall)
        CashSourcePatchValue(diff.field, diff.effective, accounts)
    } else {
        Text(localizedText("cash_current_value"), style = MaterialTheme.typography.labelSmall)
        Text(cashBusinessFieldValue(diff.field, diff.current, accounts, categories, options))
        Text(localizedText("cash_after_save"), style = MaterialTheme.typography.labelSmall)
        Text(cashBusinessFieldValue(diff.field, diff.effective, accounts, categories, options))
    }
}

internal fun cashHasUnresolvedEffects(state: CashRecordTaskState): Boolean =
    state.plan?.additionalEffects.orEmpty().any { cashEffectTargets(it, state.details, state.input).isEmpty() }

@Composable
internal fun CashMaintenanceConfirmationActions(state: CashRecordTaskState, onConfirm: () -> Unit, onCancel: () -> Unit, sideSheet: Boolean = false) {
    val connection = LocalSessionConnection.current
    val plan = state.plan ?: return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!sideSheet) {
        TextButton(onClick = onCancel, enabled = !state.busy && !state.unresolved, modifier = Modifier.testTag("cash.maintenance.cancel")) { Text(localizedText("copy_4d0b4688c7")) }
        }
        PlatformControlAccessibility("cash.maintenance.confirm", ControlAccessibilityState.Button(connection.canSubmit && !state.busy && !state.unresolved && !state.previewDirty && !cashHasUnresolvedEffects(state) && plan.canCommit && plan.invalidatedChoices.isEmpty()))
        Button(onClick = { if (connection.canSubmit) onConfirm() }, enabled = connection.canSubmit && !state.busy && !state.unresolved && !state.previewDirty && !cashHasUnresolvedEffects(state) && plan.canCommit && plan.invalidatedChoices.isEmpty(),
            modifier = Modifier.testTag("cash.maintenance.confirm")) { BusyButtonLabel(state.busy, localizedText("cash_confirm_save")) }
        if (sideSheet) {
        TextButton(onClick = onCancel, enabled = !state.busy && !state.unresolved, modifier = Modifier.testTag("cash.maintenance.cancel")) { Text(localizedText("copy_4d0b4688c7")) }
        }
    }
}

@Composable
internal fun CashAffectedRecordSummary(
    id: String,
    fields: StructuredObject,
    accounts: List<Account>,
    categories: List<CashCategory>,
    options: LedgerOptions,
) {
    Text(localizedText("cash_current_value"), style = MaterialTheme.typography.labelSmall)
    AssociationRow(id, fields, accounts, categories, options, showDivider = false, horizontalPadding = 0.dp)
}
