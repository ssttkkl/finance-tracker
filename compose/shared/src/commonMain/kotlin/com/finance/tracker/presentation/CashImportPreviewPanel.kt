package com.finance.tracker.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

internal val ImportProjectedItem.reviewAmount: String? get() = netAmount ?: display.amount

@Composable
internal fun ImportProjectedItem.reviewAccounts(): String {
    val missing = attentionReasons.any { it.code == "account_missing" || it.code == "funding_unrecognized" }
    val labels = if (missing) display.accounts + localizedText("cash_import_account_needed") else display.accounts
    return labels.joinToString("、").ifEmpty { localizedText("display_not_provided") }
}

@Composable
internal fun CashImportPreviewPanel(item: ImportProjectedItem, detail: ImportItemDetail?, planId: String, busy: Boolean,
    sizeClass: WindowSizeClass, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    errorCode: String?, canRetry: Boolean, onUpdateChoice: (ImportRecordChoice) -> Unit, onRetry: () -> Unit, onClose: () -> Unit) {

    CashRecordModalPanel(sizeClass, localizedText("copy_8cb72a44a5"), true,
        semanticStateKey = "$planId:${item.itemId}", onDismiss = onClose, onBack = onClose) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(top = if (sizeClass == WindowSizeClass.COMPACT) 0.dp else 24.dp, bottom = 16.dp).testTag("cash.import.detail"),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SessionConnectionNotice()
            val recordType = cashRecordTypeAndSubtypeLabel(item.display.recordType, item.display.recordSubtype, options)
            val amount = item.reviewAmount
            val amountUnknown = cashRecordAmountUnknown(amount)
            val amountLabel = if (amountUnknown) localizedText("cash_import_amount_unknown") else cashAmountWithCurrencyLabel(amount, item.display.currency)
            val components = detail?.members?.singleOrNull()?.fields?.fields?.get("components") as? StructuredArray
            val showParts = components != null && components.values.size > 1 && !item.isUpdate
            CashRecordSummary(
                amountLabel, !amountUnknown && amount?.startsWith("-") == true, item.display.counterparty.takeUnless { item.isUpdate },
                listOfNotNull(item.excluded?.location() ?: if (item.isUpdate) item.reviewAccounts() else recordType,
                    localDateTimeDisplayLabel(item.display.occurredAt)).joinToString(" · "),
                if (item.isUpdate || item.excluded != null) emptyList() else buildList {
                    if (!showParts) add("copy_c3d92b20c8" to item.reviewAccounts())
                    add("copy_a42e73f0a7" to cashCategoryDisplayPath(categories.firstOrNull { it.id == item.display.categoryId }))
                    item.display.note?.takeIf { it.isNotBlank() }?.let { add("copy_e0361480e3" to it) }
                }, amountTag = "cash.import.amount", amountUnknown = amountUnknown)
            val relationChoices = detail?.relationChoices.orEmpty().distinctBy { it.suggestionId }
            val issues = (detail?.issues.orEmpty() + item.attentionReasons).distinctBy { it.code to it.fieldPath }
                .filterNot { it.code == "relation_pending" && relationChoices.any { choice -> choice.action == "defer" } }
            item.excluded?.let { CashRecordStatusBanner(localizedText(it.statusTag().labelId), it.reason.message, Modifier.testTag("cash.import.status")) }
            val statusTitle = when {
                item.isUpdate -> null
                item.anticipatedState == "draft" -> localizedText("cash_import_draft_tag")
                issues.isNotEmpty() -> localizedText("cash_import_pending_title")
                else -> null
            }
            val statusBody = when {
                item.anticipatedState == "draft" -> cashDraftIncompleteMessage(issues, preview = true) + "\n" + localizedText("cash_import_preview_path")
                issues.isNotEmpty() -> issues.joinToString("\n") { it.message }.ifBlank { localizedText("cash_import_excluded_statistics") }
                else -> null
            }
            if (statusTitle != null && statusBody != null) {
                CashRecordStatusBanner(statusTitle, statusBody, Modifier.testTag("cash.import.status"))
            }
            if (showParts) {
                Column(Modifier.fillMaxWidth().testTag("cash.import.components"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(localizedText("cash_account_allocations"), style = MaterialTheme.typography.titleSmall)
                    CashSourcePatchValue("components", components, accounts)
                }
            }
            if (busy) TaskProgressIndicator()
            errorCode?.let { Text(ledgerErrorText(it), color = MaterialTheme.colorScheme.error) }
            if (detail == null) {
                if (canRetry) TextButton(onClick = onRetry) { Text(localizedText("copy_e2d53a6d3a")) }
            } else {
                if (item.isUpdate) {
                    val member = detail.members.single()
                    val later = member.plannedAction == "defer_update"
                    val decision = if (later) ImportRowDecision.APPLY else ImportRowDecision.DEFER
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().testTag("cash.import.changes"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(localizedText(if (later) "cash_import_defer" else "cash_import_apply_update"),
                            style = MaterialTheme.typography.titleMedium)
                        CashStatementFields(detail.fieldDiffs, accounts, categories, options, incoming = true)
                        if (decision.name.lowercase() in member.allowedActions && member.rowRef != null) {
                            TextButton(enabled = canRetry, modifier = Modifier.testTag("cash.import.update-choice"),
                                onClick = { onUpdateChoice(ImportRecordChoice(member.rowRef, decision)) }) {
                                Text(localizedText(if (later) "cash_import_apply_update" else "cash_import_defer"))
                            }
                        }
                    }
                }
                val relationEffects = detail.relationEffects.distinctBy { it.relationId }
                val hasAssociation = detail.members.size > 1 || relationChoices.isNotEmpty() || relationEffects.isNotEmpty()
                if (hasAssociation) CashAssociationSection("cash.import.associations") {
                    val current = detail.members.map { ImportMemberRef(it.rowRef, it.transactionId) }.toSet()
                    val peers = detail.relationMembers.associateBy { ImportMemberRef(it.rowRef, it.transactionId) }
                    val pending = relationChoices.filter { it.action == "defer" }
                    val pendingByType = pending.flatMap { group ->
                        if (group.candidates.size <= 1) suggestionSegments(group).toList()
                        else group.candidates.flatMap { suggestionSegments(group.copy(candidates = listOf(it))).toList() }
                    }.groupBy({ it.first }, { it.second })
                    pendingByType.forEach { (kind, sets) ->
                        val refs = sets.flatten().distinct().filterNot { it in current }
                        val resolved = importRelationMembers(refs, peers)
                        CashAssociationHint(cashRelationTypeLabel(kind, options), resolved?.size,
                            "cash.import.pending-relations-$kind", sizeClass == WindowSizeClass.COMPACT)
                        if (resolved != null) SelectedAssociationRows(sets.size == 1) {
                            resolved.forEach { AssociationRow(it.rowRef ?: it.transactionId.orEmpty(), it.fields, accounts, categories, options,
                                relationLabels = listOf(cashRelationTypeLabel(kind, options))) }
                        }
                    }
                    val grouped = relationEffects.flatMap { it.members }.toSet() + relationChoices.flatMap { it.members }
                    val ungroupedMembers = detail.members.filterNot { ImportMemberRef(it.rowRef, it.transactionId) in grouped }
                    if (ungroupedMembers.size > 1) {
                        Text(localizedText("ledger_detail_other_records"), style = MaterialTheme.typography.titleSmall)
                        ungroupedMembers.forEach { AssociationRow(it.rowRef ?: it.transactionId.orEmpty(), it.fields, accounts, categories, options) }
                    }
                    relationEffects.forEach { effect ->
                        val title = when (effect.effect) {
                            "existing" -> localizedText("cash_import_existing_refund")
                            "merge" -> localizedText("cash_import_merge_saved_refund")
                            else -> cashRelationTypeLabel(effect.kind, options)
                        }
                        Text(title, style = MaterialTheme.typography.titleSmall)
                        CashImportRelationMembers(effect.members, peers + detail.members.associateBy { ImportMemberRef(it.rowRef, it.transactionId) }, accounts, categories, options)
                    }
                    relationChoices.forEach { group ->
                        Column(Modifier.fillMaxWidth().testTag("cash.import.relation-${group.suggestionId}"),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            val title = when {
                                group.reviewTogether && item.display.recordType == "refund" -> localizedText("cash_import_same_refund")
                                group.kind != null -> cashRelationTypeLabel(group.kind, options)
                                else -> localizedText("cash_import_related_entries")
                            }
                            if (group.action != "defer" || group.reviewTogether) Text(title, style = MaterialTheme.typography.titleSmall)
                            val status = when {
                                group.reviewTogether -> "cash_import_review_together"
                                group.action == "accept" -> "cash_import_pair_proposed"
                                else -> "cash_import_pair_unmerged"
                            }
                            Text(localizedText(status), style = MaterialTheme.typography.bodyMedium)
                            group.code?.let { code -> cashRelationErrorText(code)?.let { Text(it, color = MaterialTheme.colorScheme.error) } }
                            if (group.action == "defer") {
                                group.candidates.mapNotNull { it.code }.distinct().forEach { code ->
                                    cashRelationErrorText(code)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                }
                            } else if (group.candidates.isEmpty()) {
                                CashImportRelationMembers(group.members, peers, accounts, categories, options)
                            } else {
                                group.candidates.forEachIndexed { index, candidate ->
                                    if (index > 0) HorizontalDivider()
                                    Column(Modifier.fillMaxWidth().testTag("cash.import.candidate-${candidate.candidateId}"),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(localizedText("cash_relation_candidate_label"), style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.primary)
                                        candidate.code?.let { code -> cashRelationErrorText(code)?.let { Text(it, color = MaterialTheme.colorScheme.error) } }
                                        CashImportRelationMembers(candidate.members, peers, accounts, categories, options)
                                    }
                                }
                            }
                            group.commonFieldConflicts.forEach { (field, values) ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    cashFieldLabel(field)?.let { Text(localizedText(it), style = MaterialTheme.typography.titleSmall) }
                                    values.distinct().forEach { value ->
                                        Text(if (value == StructuredNull || value == StructuredText("") || value == StructuredArray(emptyList())) localizedText("cash_clear_value")
                                            else cashBusinessFieldValue(field, value, accounts, categories, options), style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text(localizedText("cash_statement_content"), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.testTag("cash.import.sources"))
                val originals = detail.members.distinctBy { ImportMemberRef(it.rowRef, it.transactionId) }
                originals.forEach { member ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (originals.size > 1) {
                                CashImportMemberSummary(member, accounts, categories, options)
                                HorizontalDivider()
                            }
                            StatementValues(member.fields.fields["source_payload"] as? StructuredObject)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CashImportRelationMembers(refs: List<ImportMemberRef>, members: Map<ImportMemberRef, ImportMemberDetail>, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions) {
    val actual = importRelationMembers(refs, members)
    if (actual == null) Text(localizedText("cash_import_member_missing"), color = MaterialTheme.colorScheme.error)
    else actual.distinctBy { it.rowRef to it.transactionId }.forEach { AssociationRow(it.rowRef ?: it.transactionId.orEmpty(), it.fields, accounts, categories, options) }
}

internal fun importRelationMembers(refs: List<ImportMemberRef>, members: Map<ImportMemberRef, ImportMemberDetail>): List<ImportMemberDetail>? {
    if (refs.isEmpty() || refs.any { it.rowRef == null && it.transactionId == null }) return null
    return refs.map { members[it] ?: return null }
}

@Composable
internal fun CashImportMemberSummary(
    member: ImportMemberDetail,
    accounts: List<Account>,
    categories: List<CashCategory>,
    options: LedgerOptions,
) {
    val fields = member.fields.fields
    val components = fields["components"] as? StructuredArray
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AssociationRow(
            id = member.rowRef ?: member.transactionId.orEmpty(),
            fields = member.fields,
            accounts = accounts,
            categories = categories,
            options = options,
            showDivider = false,
            horizontalPadding = 0.dp,
        )
        if (components != null && components.values.size > 1) {
            CashSourcePatchValue("components", components, accounts)
        }
    }
}

@Composable
internal fun cashImportMemberAccountLabel(fields: Map<String, StructuredValue>, accounts: List<Account>): String {
    val ids = fields["account_id"].cashText()?.let(::listOf) ?: (fields["components"] as? StructuredArray)?.values.orEmpty()
        .mapNotNull { (it as? StructuredObject)?.fields?.get("account_id").cashText() }
    return ids.distinct().map { id -> accounts.firstOrNull { it.id.toString() == id }?.name ?: localizedText("display_not_provided") }
        .joinToString("、").ifEmpty { localizedText("display_not_provided") }
}

internal fun ImportExcludedRow.statusTag() =
    if (group == "duplicate") CashLedgerRowStatusTag.DUPLICATE else CashLedgerRowStatusTag.SKIPPED

@Composable
internal fun ImportExcludedRow.location(): String = listOfNotNull(
    fileName ?: cashImportSourceChannelLabel(sourceType.orEmpty()),
    reason.rowNumber?.let { importSourcePositionText(reason.positionKind, it) }
).joinToString(" · ")
