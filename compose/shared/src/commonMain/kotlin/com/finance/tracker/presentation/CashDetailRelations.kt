package com.finance.tracker.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dialog
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_keyboard_arrow_down
import com.finance.tracker.resources.ic_search
import com.finance.tracker.resources.ic_add
import com.finance.tracker.resources.ic_check
import com.finance.tracker.resources.ic_close
import com.finance.tracker.resources.ic_link_off
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource

internal fun cashDetailRelationKinds(member: CashSourceMember): List<String> =
    member.relations.filter { it.active && it.state == "confirmed" }.map { it.kind }.distinct()

internal fun suggestionKinds(group: ImportPairOption): List<String> =
    (group.relations + group.candidates.flatMap { it.relations }).map { it.kind }.distinct().sorted()
        .ifEmpty { listOf(group.kind.orEmpty()) }

internal fun suggestionPeerCount(groups: List<ImportPairOption>, currentId: String): Int? {
    val refs = groups.filterNot(::cashJointRejectOnly).flatMap { group ->
        if (group.candidates.isEmpty()) group.members else group.candidates.flatMap { it.members }
    }
    if (refs.any { it.transactionId.isNullOrBlank() }) return null
    return refs.mapNotNull { it.transactionId }.toSet().minus(currentId).size.takeIf { it > 0 }
}

internal fun associationPreviewPeers(
    segments: List<Pair<String, List<ImportMemberRef>>>, existingIds: Set<String>,
): Map<String, List<String>> = segments.flatMap { (kind, refs) ->
    refs.mapNotNull { ref -> ref.transactionId?.takeUnless(existingIds::contains)?.let { it to kind } }
}.distinct().groupBy({ it.first }, { it.second })

@Composable
private fun AssociationCurrentRow(
    projection: CashProjection?, record: CashCurrentRecord, accounts: List<Account>,
    categories: List<CashCategory>, options: LedgerOptions,
) {
    if (projection != null && projection.memberCount > 1) {
        CashProjectionRow(projection, options, checked = false, canWrite = false, sizeClass = WindowSizeClass.COMPACT,
            selectionMode = false, lastInMonth = false, onChecked = {}, onOpen = {}, showOpenAction = false,
            statusTags = cashAttentionTags(projection.state, projection.confirmationStatus, projection.attentionCodes) -
                CashLedgerRowStatusTag.RELATION_PENDING)
    } else AssociationRow(record.transactionId, record.fields, accounts, categories, options)
}

@Composable
internal fun CashAssociationSection(
    tag: String,
    onAdd: (() -> Unit)? = null,
    addEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(localizedText("copy_f46e36d281"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (onAdd != null) {
                IconButton(onClick = onAdd, enabled = addEnabled, modifier = Modifier.testTag("cash.current.add-association")) {
                    Icon(painterResource(Res.drawable.ic_add), contentDescription = localizedText("cash_detail_add"))
                }
            }
        }
        content()
    }
}

@Composable
internal fun CashAssociationHint(type: String, count: Int?, tag: String, compact: Boolean) {
    CashReviewHint(
        if (count == null) localizedText("cash_detail_pending_relations", type)
        else localizedText("cash_detail_matches", type, count),
        tag, compact,
    )
}

internal fun suggestionSegments(group: ImportPairOption): Map<String, List<ImportMemberRef>> {
    val candidate = group.candidates.singleOrNull()
    val relations = candidate?.relations.orEmpty().ifEmpty { group.relations }
    return relations.groupBy { it.kind }.mapValues { (_, parts) -> parts.flatMap { it.members }.distinct() }
        .ifEmpty { mapOf(group.kind.orEmpty() to (candidate?.members ?: group.members)) }
}

@Composable
internal fun suggestionRelationLabel(group: ImportPairOption, options: LedgerOptions): String {
    val types = suggestionKinds(group)
    val labels = mutableListOf<String>()
    for (kind in types) labels += cashRelationTypeLabel(kind, options)
    return labels.joinToString(" · ")
}

@Composable
private fun AssociationRelationSummary(relations: List<ImportPairRelation>, options: LedgerOptions) {
    relations.distinctBy { it.kind }.forEach {
        Text(cashRelationTypeLabel(it.kind, options), style = MaterialTheme.typography.titleSmall)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemberTags(member: CashSourceMember, currentId: String?, options: LedgerOptions, modifier: Modifier = Modifier) {
    val labels = if (member.transactionId == currentId) listOf(localizedText("ledger_detail_current_record"))
        else cashDetailRelationKinds(member).map { kind -> cashRelationTypeLabel(kind, options) }
    RelationLabels(labels, modifier)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RelationLabels(labels: List<String>, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEach { label -> Surface(shape = MaterialTheme.shapes.extraSmall, color = Color.Transparent,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } }
    }
}

@Composable
private fun DetailValue(label: String, value: String, monospace: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null)
    }
}

/** 原始账单字段：技术字段名可能较长，标签按内容取宽，避免在单词中间断行。 */
@Composable
private fun StatementFieldValue(label: String, value: String, labelWidth: Dp, monospace: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label.replace("_", "_\u200B"), Modifier.width(labelWidth), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null)
    }
}

@Composable
internal fun AssociationRow(
    id: String, fields: StructuredObject, accounts: List<Account>,
    categories: List<CashCategory>, options: LedgerOptions, checked: Boolean = false,
    onSelect: (() -> Unit)? = null, relationLabels: List<String> = emptyList(),
    showDivider: Boolean = true,
    horizontalPadding: Dp = 12.dp,
) {
    val f = fields.fields
    val amount = f["amount"].cashText()
    val unknown = cashRecordAmountUnknown(amount)
    val item = CashLedgerRowContent(id, f["occurred_at"].cashText(), f["counterparty"].cashText().orEmpty(), f["note"].cashText().orEmpty(),
        f["account_name"].cashText() ?: cashImportMemberAccountLabel(f, accounts),
        cashCategoryDisplayPath(categories.firstOrNull { it.id == f["category_id"].cashText() }),
        cashRecordTypeAndSubtypeLabel(f["record_type"].cashText(), f["record_subtype"].cashText(), options),
        f["source_type"].cashText()?.takeIf(String::isNotBlank)?.let { cashEvidenceSourceTypeLabel(it) }, "confirmed",
        cashAmountWithCurrencyLabel(amount, f["currency"].cashText()), !unknown && amount?.startsWith("-") == true,
        amountUnknown = unknown, relationLabels = relationLabels)
    CashLedgerRow(item, checked, onSelect != null, WindowSizeClass.COMPACT, onSelect != null, !showDivider,
        { onSelect?.invoke() }, { onSelect?.invoke() }, showSelection = false, singleSelection = true,
        showOpenAction = onSelect != null, horizontalPadding = horizontalPadding)
}

@Composable
private fun MemberHeading(member: CashSourceMember, tags: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(member.counterparty.ifBlank { localizedText("display_not_provided") }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        tags?.invoke()
        FinanceAmount(cashAmountWithCurrencyLabel(member.amount, member.currency), negative = member.amount?.startsWith("-") == true)
    }
    Text(listOfNotNull(localDateTimeDisplayLabel(member.occurredAt), member.accountName).joinToString(" · "),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CashSourceMemberCard(
    member: CashSourceMember,
    modifier: Modifier = Modifier,
    showHeading: Boolean = true,
    tags: (@Composable () -> Unit)? = null,
    details: @Composable () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    Card(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showHeading) {
                MemberHeading(member, tags)
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }
            details()
            action?.invoke()
        }
    }
}

@Composable
internal fun CashDetailRelations(
    state: CashRecordTaskState, projection: CashProjection?, evidence: CashSourceEvidence?, sourceError: String?, sizeClass: WindowSizeClass,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    onLoadSources: () -> Unit, onBegin: (() -> Unit)?, onSave: (List<CashRelationDecision>) -> Unit,
    onAdd: (CashRelationAddition, String?) -> Unit, onSearch: suspend (CashAssociationSearch) -> CashAssociationPage,
    onConfirm: () -> Unit, onCancel: () -> Unit,
    onCommonFields: (StructuredObject) -> Unit, onResolve: (() -> Unit)?, onRefresh: () -> Unit,
    onAssociationVisibilityChanged: (Boolean) -> Unit,
) {
    val record = state.record ?: return
    var dialog by remember(record.transactionId, state.savedRevision) { mutableStateOf<String?>(null) }
    var targetRelationIds by remember(record.transactionId) { mutableStateOf<List<String>>(emptyList()) }
    var chosenCandidate by remember(record.transactionId) { mutableStateOf<String?>(null) }
    var suggestionId by remember(record.transactionId) { mutableStateOf<String?>(null) }
    val groups = state.relationGroups.ifEmpty { state.details.flatMap { it.relationChoices }.distinctBy { it.suggestionId } }
    val suggestions = groups.filter { "ignore" in it.allowedActions }
    val members = evidence?.members.orEmpty()
    val canAssociate = onBegin != null && record.isImported && record.state == "posted"
    val busy = state.busy || state.unresolved || (projection != null && projection.memberCount > 1 && evidence == null)
    fun open(mode: String, id: String? = null, relationIds: List<String> = emptyList(), candidateId: String? = null) {
        chosenCandidate = candidateId
        dialog = mode; suggestionId = id; targetRelationIds = relationIds
        onBegin?.invoke()
    }
    val byType = suggestions.groupBy(::suggestionKinds)
    val pendingKinds = record.relations.filter { it.active && it.state == "draft" }.map { it.kind }.distinct()
        .filterNot { it in byType.keys.flatten() }
    val compact = sizeClass == WindowSizeClass.COMPACT
    if (members.size > 1 || suggestions.isNotEmpty() || pendingKinds.isNotEmpty() || canAssociate) {
        CashAssociationSection(
            "cash.current.associations",
            onAdd = if (canAssociate) ({ open("add") }) else null,
            addEnabled = !busy,
        ) {
            pendingKinds.forEach { kind ->
                CashReviewHint(localizedText("cash_detail_pending_relations", cashRelationTypeLabel(kind, options)),
                    "cash.current.pending-relations-$kind", compact)
            }
            byType.forEach { (_, choices) ->
                val splitJoint = choices.size == 1 && choices.first().let {
                    !cashJointRejectOnly(it) && cashDetailAlternativeCount(it) == 1 && suggestionSegments(it).size > 1
                }
                val automatic = if (canAssociate) choices.filterNot(::requiresManualRelationSearch) else choices
                if (!splitJoint && automatic.isNotEmpty()) CashAssociationHint(suggestionRelationLabel(automatic.first(), options),
                    suggestionPeerCount(automatic, record.transactionId), "cash.current.pending-relations-${automatic.first().suggestionId}", compact)
                choices.forEach { group ->
                    key(group.suggestionId) {
                        Column(Modifier.fillMaxWidth().testTag("cash.current.suggestion-${group.suggestionId}"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val records = state.relationRecords + state.affectedRecords + (record.transactionId to record)
                            val manual = canAssociate && requiresManualRelationSearch(group)
                            val multiple = group.candidates.size > 1 && !cashJointRejectOnly(group)
                            var selected by remember(record.transactionId, state.savedRevision, group) {
                                mutableStateOf(cashRelationInitialCandidate(group))
                            }
                            val canAccept = canAssociate && !busy && "accept" in group.allowedActions
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (cashRelationIsJoint(group)) 8.dp else 0.dp)) {
                                if (manual) {
                                    CashReviewHint(cashSearchHint(group.kind, record), "cash.current.pending-relations-${group.suggestionId}", compact)
                                } else if (multiple) {
                                    Column(Modifier.selectableGroup()) {
                                        group.candidates.forEach { option ->
                                            val members = cashRelationMemberRecords(option.members, records)
                                            val checked = selected == option.candidateId
                                            val selectable = canAccept && members != null
                                            AssociationChoice(option.candidateId, checked, selectable, { selected = option.candidateId }) {
                                                if (members == null) FinanceNoticeBanner(ledgerErrorText("record_changed"), NoticeTone.ERROR, compact = true)
                                                else AssociationTable(members.filterNot { it.transactionId == record.transactionId }, accounts, categories, options,
                                                    relationLabels = suggestionKinds(group).map { cashRelationTypeLabel(it, options) })
                                                if (cashRelationIsJoint(group)) AssociationRelationSummary(option.relations.ifEmpty { group.relations }, options)
                                            }
                                        }
                                    }
                                } else SuggestionSummary(group, record, records, accounts, categories, options, compact, splitJoint)
                                if (canAssociate && !cashRelationIsJoint(group) && !group.kind.isNullOrBlank()) {
                                    TextButton(onClick = { open("replace", group.suggestionId) }, enabled = !busy,
                                        modifier = Modifier.fillMaxWidth().testTag("cash.association.choose-other")) {
                                        Icon(painterResource(Res.drawable.ic_search), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                        Text(localizedText(if (manual) "cash_detail_choose_manual" else "cash_detail_choose_other"))
                                    }
                                }
                            }
                            val enabled = canAccept &&
                                cashRelationChoicesLoaded(listOf(CashRelationDecision(group.suggestionId, "accept", candidateId = selected)), listOf(group), records)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (canAssociate) TextButton(onClick = { open("reject", group.suggestionId) }, enabled = !busy,
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                    Icon(painterResource(Res.drawable.ic_close), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(localizedText("cash_detail_reject"))
                                }
                                Spacer(Modifier.weight(1f))
                                if (canAssociate && cashDetailAlternativeCount(group) > 0 && !cashJointRejectOnly(group)) OutlinedButton(onClick = { open("suggestion", group.suggestionId, candidateId = selected) }, enabled = enabled,
                                    modifier = Modifier.testTag("cash.current.accept-${group.suggestionId}"),
                                    border = financeInteractiveBorder(enabled)) {
                                    Icon(painterResource(Res.drawable.ic_check), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(localizedText("cash_detail_accept"))
                                }
                            }
                        }
                    }
                }
            }
            members.filterNot { it.transactionId == record.transactionId }.forEach { member ->
                Column(Modifier.fillMaxWidth().testTag("cash.current.associated-${member.transactionId}")) {
                    AssociationRow(member.transactionId, member.fields, accounts, categories, options,
                        relationLabels = cashDetailRelationKinds(member).map { cashRelationTypeLabel(it, options) })
                    if (canAssociate) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { open("remove", relationIds = member.relations.filter { it.active && it.state == "confirmed" }.map { it.relationId }) }, enabled = !busy,
                                modifier = Modifier.testTag("cash.current.remove-${member.transactionId}"),
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                Icon(painterResource(Res.drawable.ic_link_off), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text(localizedText("cash_detail_remove"))
                            }
                        }
                    }
                }
            }
        }
    }
    if (record.recordOrigin != "manual" || cashStatementLines(record.fields.fields["source_payload"]).isNotEmpty() ||
        members.any { cashStatementLines(it.sourcePayload).isNotEmpty() }) {
        HorizontalDivider()
        Text(localizedText("cash_statement_content"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("cash.current.sources-title"))
        if (evidence == null && record.projectionRef != null) CashSourceReadStatus(sourceError, state.canReloadRecord, onLoadSources)
        else if (members.isEmpty()) {
            val payload = record.fields.fields["source_payload"] as? StructuredObject
            Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) { Column(Modifier.padding(16.dp)) { StatementValues(payload) } }
        } else members.forEach { member ->
            CashSourceMemberCard(
                member = member,
                modifier = Modifier.testTag("cash.current.source-body-${member.transactionId}"),
                showHeading = members.size > 1,
                tags = { MemberTags(member, record.transactionId, options, Modifier.widthIn(max = 160.dp)) },
                details = { StatementValues(member.sourcePayload) },
            )
        }
    }
    dialog?.let { mode ->
        DisposableEffect(Unit) {
            onAssociationVisibilityChanged(true)
            onDispose { onAssociationVisibilityChanged(false) }
        }
        CashAssociationDialog(state, projection, members.map { it.transactionId }.toSet() + record.transactionId, mode, suggestionId, chosenCandidate, targetRelationIds, sizeClass, accounts, categories, options,
            onSearch, onSave, onAdd, onConfirm, onCommonFields, onResolve,
            onRestart = { onBegin?.invoke() }, onRefresh = { dialog = null; onCancel(); onRefresh() },
            onDismiss = { if (!state.busy) { dialog = null; if (!state.unresolved) onCancel() } })
    }
}

@Composable
internal fun CashSourceReadStatus(error: String?, canReloadRecord: Boolean, onRetry: () -> Unit) {
    if (error == null) {
        val label = localizedText("copy_fcabadb2a7")
        CircularProgressIndicator(Modifier.semantics { contentDescription = label })
    } else {
        val message = if (error == "record_changed" || error == "network_unavailable") ledgerErrorText(error)
            else localizedText("cash_sources_unavailable")
        StateMessage(message, isError = true) {
            TextButton(onClick = onRetry, enabled = error != "record_changed" || canReloadRecord,
                modifier = Modifier.testTag("cash.current.sources-retry")) {
                Text(localizedText("copy_e2d53a6d3a"))
            }
        }
    }
}

@Composable
internal fun StatementValues(payload: StructuredObject?) {
    val lines = cashStatementLines(payload)
    if (lines.isEmpty()) Text(localizedText("cash_statement_empty"), style = MaterialTheme.typography.bodyMedium)
    else BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 窄屏给值列留出 ISO 时间戳的宽度，宽屏用更宽的标签列保持值列对齐。
        val labelWidth = if (maxWidth < 500.dp) 128.dp else 160.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            lines.forEach { (label, value) -> if (label.isBlank()) Text(value) else StatementFieldValue(label, value, labelWidth) }
        }
    }
}

internal fun cashJointRejectOnly(group: ImportPairOption): Boolean =
    cashRelationIsJoint(group) && "ignore" in group.allowedActions && "accept" !in group.allowedActions

internal fun requiresManualRelationSearch(group: ImportPairOption): Boolean =
    "ignore" in group.allowedActions && !group.kind.isNullOrBlank() && !cashRelationIsJoint(group) &&
        cashDetailAlternativeCount(group) == 0

internal fun cashDetailAlternativeCount(group: ImportPairOption): Int =
    group.candidates.size.takeIf { it > 0 } ?: if ("accept" in group.allowedActions) 1 else 0

@Composable
private fun SuggestionSummary(group: ImportPairOption, record: CashCurrentRecord, records: Map<String, CashCurrentRecord>,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions, compact: Boolean, splitJoint: Boolean) {
    val count = cashDetailAlternativeCount(group)
    if (cashJointRejectOnly(group)) FinanceNoticeBanner(localizedText("cash_detail_stale_title"), NoticeTone.WARNING, compact = true)
    else if (count == 1) {
        val segments = if (splitJoint) suggestionSegments(group)
            else mapOf(group.kind.orEmpty() to (group.candidates.singleOrNull()?.members ?: group.members))
        segments.forEach { (kind, refs) ->
            val peers = cashRelationMemberRecords(refs, records)?.filterNot { it.transactionId == record.transactionId }
            if (splitJoint) CashAssociationHint(cashRelationTypeLabel(kind, options), peers?.size,
                "cash.current.pending-relations-${group.suggestionId}-$kind", compact)
            if (peers.isNullOrEmpty()) FinanceNoticeBanner(ledgerErrorText("record_changed"), NoticeTone.ERROR, compact = true)
            else SelectedAssociationRows("accept" in group.allowedActions) {
                AssociationTable(peers, accounts, categories, options, relationLabels = listOf(cashRelationTypeLabel(kind, options)))
            }
        }
        if (splitJoint) Text(localizedText("cash_detail_joint_whole"), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun cashSearchHint(kind: String?, record: CashCurrentRecord): String = when (kind) {
    "payment_mirror" -> localizedText("cash_detail_find_payment")
    "transfer_pair" -> localizedText("cash_detail_find_transfer")
    "refund_offset" -> if (record.fields.fields["amount"].cashText()?.startsWith("-") == true) localizedText("cash_detail_find_refund") else localizedText("cash_detail_find_purchase")
    else -> localizedText("cash_detail_search_missing")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CashAssociationDialog(
    state: CashRecordTaskState, projection: CashProjection?, existingIds: Set<String>,
    mode: String, suggestionId: String?, initialCandidate: String?, relationIds: List<String>, sizeClass: WindowSizeClass,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    onSearch: suspend (CashAssociationSearch) -> CashAssociationPage, onSave: (List<CashRelationDecision>) -> Unit,
    onAdd: (CashRelationAddition, String?) -> Unit, onConfirm: () -> Unit,
    onCommonFields: (StructuredObject) -> Unit, onResolve: (() -> Unit)?,
    onRestart: () -> Unit, onRefresh: () -> Unit, onDismiss: () -> Unit,
) {
    val connection = LocalSessionConnection.current
    val record = state.record ?: return
    val initialGroups = state.relationGroups.ifEmpty { state.details.flatMap { it.relationChoices }.distinctBy { it.suggestionId } }
    val matches = initialGroups.filter { if (mode == "remove") it.relationIds.any(relationIds::contains) else if (mode == "suggestion" && suggestionId == null) "ignore" in it.allowedActions else it.suggestionId == suggestionId }
    var chosenGroup by remember { mutableStateOf<String?>(null) }
    val group = matches.singleOrNull() ?: matches.firstOrNull { it.suggestionId == chosenGroup }
    val records = state.relationRecords + state.affectedRecords + (record.transactionId to record)
    var step by remember { mutableStateOf(if (mode == "add" || mode == "replace") "search" else if (mode == "suggestion") "plans" else mode) }
    var candidate by remember { mutableStateOf<String?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var deferredDecision by remember { mutableStateOf<CashRelationDecision?>(null) }
    var returnStep by remember { mutableStateOf(step) }
    var query by remember { mutableStateOf("") }; var account by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }; var date by remember { mutableStateOf("") }
    var searchItems by remember { mutableStateOf<List<CashCurrentRecord>>(emptyList()) }
    var cursor by remember { mutableStateOf<String?>(null) }; var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }; var generation by remember { mutableStateOf(0) }
    var appliedSearch by remember { mutableStateOf(CashAssociationSearch()) }
    var selected by remember { mutableStateOf<CashCurrentRecord?>(null) }
    var kind by remember { mutableStateOf(group?.kind ?: "payment_mirror") }
    var anchorPart by remember { mutableStateOf<String?>(null) }; var targetPart by remember { mutableStateOf<String?>(null) }
    var inherit by remember { mutableStateOf<Boolean?>(null) }
    var common by remember { mutableStateOf<Map<String, StructuredValue>>(emptyMap()) }
    val compact = sizeClass == WindowSizeClass.COMPACT
    val busy = state.busy || state.unresolved
    val scope = rememberCoroutineScope()
    LaunchedEffect(group?.suggestionId) {
        if (!initialized && group != null) {
            initialized = true; candidate = initialCandidate ?: cashRelationInitialCandidate(group)
            kind = group.kind.orEmpty()
            if (mode == "suggestion" && !cashRelationIsJoint(group) && cashDetailAlternativeCount(group) == 0) step = "search"
        }
    }
    val changes = group?.splitFieldDiffs.orEmpty().filter { it.current != it.restored }.distinct()
    val activeConflicts = if (submitted) cashRelationConflictGroups(state.input, state.details.flatMap { it.relationChoices }).flatMap { it.commonFieldConflicts.entries }.associate { it.key to it.value }
        else group?.commonFieldConflicts.orEmpty()
    val preparedCommon = state.input?.relationAdditions?.singleOrNull()?.commonFields?.fields
        ?: state.input?.relationChoices?.singleOrNull { it.action == "accept" }?.commonFields?.fields.orEmpty()
    val needsConflict = submitted && !state.busy && activeConflicts.any { (field, values) -> preparedCommon[field] !in cashRelationCommonValues(field, values) } &&
        state.input?.let { it.relationAdditions.isNotEmpty() || it.relationChoices.any { choice -> choice.action == "accept" } } == true
    val ready = submitted && state.plan != null && !state.selectionPlan && !state.previewDirty
    val additions = state.input?.relationAdditions.orEmpty()
    val reviewed = additions.mapNotNull { cashReviewedAddition(record, records[it.targetTransactionId], it, accounts) }
    val view = cashAssociationView(state.unresolved, state.errorCode, ready, busy, reviewed.size, additions.size, needsConflict, step)
    val choosing = view in setOf("plans", "search")
    val joint = group?.let(::cashRelationIsJoint) == true
    val invalidAmount = amount.isNotBlank() && !isExactDecimalString(amount)
    fun currentSearch() = CashAssociationSearch(query, account.takeIf(String::isNotBlank), amount.takeIf(String::isNotBlank),
        date.takeIf(String::isNotBlank), date.takeIf(String::isNotBlank), kind = kind)
    suspend fun search(more: Boolean = false) {
        if (invalidAmount) return
        val requestGeneration = generation
        searching = true; error = null
        try {
            val input = if (more) appliedSearch.copy(cursor = cursor) else currentSearch()
            val page = onSearch(input)
            if (requestGeneration != generation) return
            if (!more) appliedSearch = input
            val selectableItems = page.items.filter { it.state == "posted" && it.unavailableReason == null && it.componentChoices.isNotEmpty() }
            searchItems = if (more) (searchItems + selectableItems).distinctBy { it.transactionId } else selectableItems
            cursor = page.nextCursor
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: DomainFailure) { if (requestGeneration == generation) error = failure.code }
        finally { if (requestGeneration == generation) searching = false }
    }
    val filters = currentSearch()
    var fetched by remember { mutableStateOf<CashAssociationSearch?>(null) }
    // 筛选条件或关系类型变化后，旧的搜索结果和已选分项不再适用。
    LaunchedEffect(query, account, amount, date, kind) {
        generation++; searching = false
        selected = null; anchorPart = null; targetPart = null; searchItems = emptyList(); cursor = null
        fetched = null
    }
    // 返回核对页时沿用本次结果和选择，只在筛选条件变化或首次进入搜索时请求。
    LaunchedEffect(view, filters, invalidAmount) {
        if (view != "search" || fetched == filters) return@LaunchedEffect
        if (invalidAmount) { searching = false; return@LaunchedEffect }
        fetched = filters
        searching = true
        delay(300)
        search()
    }
    // 更换核对目标、分项或关系类型后，旧的公共字段选择不再适用。
    LaunchedEffect(selected?.transactionId, anchorPart, targetPart, kind, candidate, chosenGroup) { common = emptyMap() }
    fun requestPreview() {
        if (step != "review" && step != "conflict") returnStep = step
        submitted = true; step = "review"
    }
    fun previewSuggestion(option: ImportPairOption) {
        val decision = CashRelationDecision(option.suggestionId, "accept", candidateId = candidate)
        if (option.commonFieldConflicts.isNotEmpty()) {
            deferredDecision = decision
            step = "conflict"
        } else {
            requestPreview()
            onSave(listOf(decision))
        }
    }
    val choiceLoaded = group?.let { g -> cashRelationChoicesLoaded(listOf(CashRelationDecision(g.suggestionId, "accept", candidateId = candidate)), listOf(g), records) } == true
    var previewRequested by remember { mutableStateOf(false) }
    LaunchedEffect(candidate, choiceLoaded, busy, state.plan?.planId) {
        if (initialCandidate != null && candidate == initialCandidate && !previewRequested && !busy &&
            group != null && "accept" in group.allowedActions && choiceLoaded && state.plan != null && state.errorCode == null) {
            previewRequested = true
            previewSuggestion(group)
        }
    }
    val confirmationDecision = when {
        mode == "reject" && group != null && "ignore" in group.allowedActions -> CashRelationDecision(group.suggestionId, "ignore")
        mode == "remove" && group != null && "remove" in group.allowedActions && (changes.isEmpty() || inherit != null) ->
            CashRelationDecision(group.suggestionId, "remove", inheritCommonFields = inherit.takeIf { changes.isNotEmpty() })
        else -> null
    }
    LaunchedEffect(confirmationDecision, state.busy, state.plan?.planId) {
        if (confirmationDecision != null && !busy && state.errorCode == null && state.plan != null &&
            state.input?.relationChoices != listOf(confirmationDecision)) {
            submitted = true
            onSave(listOf(confirmationDecision))
        }
    }
    val confirmationReady = confirmationDecision != null && ready && state.input?.relationChoices == listOf(confirmationDecision) &&
        !cashHasUnresolvedEffects(state) && state.plan?.canCommit == true && state.plan.invalidatedChoices.isEmpty()
    if (view == "reject") {
        val dismiss = { if (!state.busy) onDismiss() }
        val canReject = !busy && connection.canSubmit && confirmationReady
        if (isWebPlatform) PlatformModalEscapeHandler(enabled = true, onEscape = dismiss)
        FinanceAlertDialog(
            onDismissRequest = dismiss,
            webModal = true,
            modifier = Modifier.testTag("cash.association.dialog").semantics { dialog() },
            title = { Text(localizedText("cash_detail_reject"), style = MaterialTheme.typography.headlineSmall) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).testTag("cash.association.view-reject"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SessionConnectionNotice()
                    Text(localizedText("cash_detail_reject_effect"), style = MaterialTheme.typography.bodyMedium)
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.errorCode?.let {
                        FinanceNoticeBanner(
                            message = ledgerErrorText(it),
                            tone = NoticeTone.ERROR,
                            compact = true,
                            liveRegion = true,
                            action = if (!busy) ({
                                TextButton(onClick = onRestart) { Text(localizedText("copy_e2d53a6d3a")) }
                            }) else null,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = dismiss, enabled = !state.busy, modifier = Modifier.testTag("cash.association.cancel")) {
                    Text(localizedText("copy_4d0b4688c7"))
                }
            },
            confirmButton = {
                PlatformControlAccessibility("cash.association.continue", ControlAccessibilityState.Button(canReject))
                TextButton(onClick = onConfirm, enabled = canReject, modifier = Modifier.testTag("cash.association.continue")) {
                    Text(localizedText("cash_detail_confirm_reject"))
                }
            },
        )
        return
    }
    val title = when (view) {
        "search" -> "association_lookup"
        "review" -> "cash_detail_preview"; "conflict" -> "cash_detail_common_values"
        "remove" -> "cash_detail_remove"
        "unknown" -> when (mode) {
            "remove" -> "cash_detail_remove"
            "reject" -> "cash_detail_reject"
            else -> "copy_f46e36d281"
        }
        "stale" -> "cash_detail_stale_title"
        else -> if (mode == "add") "copy_f46e36d281" else "cash_detail_accept"
    }
    val paneTitleText = localizedText(title)
    var filterOpen by remember { mutableStateOf(false) }
    val associationContent: @Composable () -> Unit = {
        BoxWithConstraints(Modifier.fillMaxSize().then(
            if (compact) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier.padding(24.dp)
        ), contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = if (choosing && !compact) 1120.dp else 560.dp).fillMaxWidth()
                .then(if (compact) Modifier.fillMaxHeight() else Modifier.heightIn(max = maxHeight))
                .semantics { paneTitle = paneTitleText }
                .testTag("cash.association.dialog"), shape = if (compact) RoundedCornerShape(0.dp) else MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface) {
                Column {
                    ModalHeader(
                        variant = if (compact) ModalHeaderVariant.FullScreenDialog else ModalHeaderVariant.BasicDialog,
                        onClose = onDismiss,
                        closeEnabled = !state.busy,
                        headerTestTag = "cash.association.header",
                        closeTestTag = "cash.association.close",
                    ) { Text(localizedText(title), style = MaterialTheme.typography.titleLarge) }
                    Column(Modifier.weight(1f, fill = compact).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)
                        .padding(top = if (compact) 24.dp else 0.dp, bottom = if (compact) 24.dp else 0.dp)
                        .testTag("cash.association.view-$view"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SessionConnectionNotice()
                        if (state.busy) {
                            val label = localizedText("copy_1cac8ac7f5")
                            CircularProgressIndicator(Modifier.semantics { contentDescription = label })
                        }
                        if (view != "stale" && !state.unresolved) state.errorCode?.let {
                            FinanceNoticeBanner(
                                message = ledgerErrorText(it),
                                tone = NoticeTone.ERROR,
                                liveRegion = true,
                                action = if (view == "remove" && !busy) ({
                                    TextButton(onClick = onRestart) { Text(localizedText("copy_e2d53a6d3a")) }
                                }) else null,
                            )
                        }
                        when (view) {
                            "unknown" -> {
                                if (!state.busy) FinanceNoticeBanner(
                                    localizedText("cash_detail_unknown_hint"),
                                    NoticeTone.WARNING,
                                    liveRegion = true,
                                )
                            }
                            "stale" -> FinanceNoticeBanner(
                                localizedText(cashAssociationStaleHint(state.errorCode, additions.size)),
                                NoticeTone.WARNING,
                                liveRegion = true,
                            )
                            "review" -> {
                                if (ready) {
                                    Text(localizedText("ledger_detail_current_record"), style = MaterialTheme.typography.titleMedium)
                                    AssociationCurrentRow(projection, record, accounts, categories, options)
                                    Text(localizedText("cash_entries_to_link"), style = MaterialTheme.typography.titleMedium)
                                    val choices = state.input?.relationChoices.orEmpty()
                                    val segments = choices.filter { it.action == "accept" }.flatMap { choice ->
                                        val original = initialGroups.firstOrNull { it.suggestionId == choice.suggestionId }
                                            ?: return@flatMap emptyList()
                                        val selectedGroup = original.copy(candidates = original.candidates.filter { it.candidateId == choice.candidateId })
                                        suggestionSegments(selectedGroup).toList()
                                    } + reviewed.map { it.kind to listOf(ImportMemberRef(null, it.target.transactionId)) }
                                    val peers = associationPreviewPeers(segments, existingIds)
                                    Column(Modifier.fillMaxWidth().testTag("cash.association.peers")) {
                                        peers.forEach { (id, kinds) ->
                                            val peer = records[id] ?: return@forEach
                                            AssociationRow(id, peer.fields, accounts, categories, options,
                                                relationLabels = kinds.map { cashRelationTypeLabel(it, options) })
                                            reviewed.filter { it.target.transactionId == id && it.hasSplit }
                                                .forEach { SelectedComponentSummary(it, accounts) }
                                        }
                                    }
                                    if (choices.any { it.action == "ignore" }) {
                                        Text(localizedText("cash_detail_reject"), style = MaterialTheme.typography.bodyMedium)
                                    }
                                    CashMaintenanceConfirmation(state, accounts, categories, options, onConfirm, onDismiss, showActions = false) { items ->
                                        if (items.isNotEmpty()) Text(localizedText("cash_merged_entry"), style = MaterialTheme.typography.titleMedium)
                                        items.forEach { item ->
                                            CashLedgerRow(
                                                item.projectedLedgerRow("merged-${item.itemId}", categories, options),
                                                checked = false, canWrite = false, sizeClass = WindowSizeClass.COMPACT,
                                                selectionMode = false, lastInMonth = false, onChecked = {}, onOpen = {},
                                                showSelection = false, showOpenAction = false,
                                            )
                                        }
                                    }
                                }
                            }
                            "conflict" -> {
                                Text(localizedText("cash_detail_conflict_hint"))
                                activeConflicts.forEach { (field, values) ->
                                    OutlinedCard(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp).selectableGroup()) {
                                            Text(cashFieldLabel(field)?.let { localizedText(it) }.orEmpty(), style = MaterialTheme.typography.labelMedium)
                                            cashRelationCommonValues(field, values).forEachIndexed { index, value ->
                                                val clear = value == StructuredNull || value == StructuredText("") || value == StructuredArray(emptyList())
                                                val label = if (clear) localizedText("cash_clear_value") else cashBusinessFieldValue(field, value, accounts, categories, options)
                                                AssociationRadio(label, common[field] == value, !busy, "cash.association.common-$field-${if (clear) "clear" else index}") { common = common + (field to value) }
                                            }
                                        }
                                    }
                                }
                            }
                            "remove" -> {
                                Text(localizedText("cash_detail_remove_effect"))
                                if (matches.size > 1) Column(Modifier.selectableGroup()) {
                                    matches.forEach { choice -> AssociationRadio(suggestionRelationLabel(choice, options), chosenGroup == choice.suggestionId, !busy,
                                        "cash.association.remove-group-${choice.suggestionId}") { chosenGroup = choice.suggestionId; inherit = null } }
                                }
                                group?.let { choice ->
                                    AssociationRelationSummary(choice.relations, options)
                                    cashRelationMemberRecords(choice.members, records)?.forEach { AssociationRow(it.transactionId, it.fields, accounts, categories, options) }
                                }
                                if (changes.isNotEmpty()) {
                                    Text(localizedText("cash_detail_modified"), style = MaterialTheme.typography.titleSmall)
                                    changes.forEach { diff -> OutlinedCard(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(cashFieldLabel(diff.field)?.let { localizedText(it) }.orEmpty(), style = MaterialTheme.typography.labelMedium)
                                            DetailValue(localizedText("cash_current_value"), cashBusinessFieldValue(diff.field, diff.current, accounts, categories, options))
                                            DetailValue(localizedText("cash_detail_restored_value"), cashBusinessFieldValue(diff.field, diff.restored, accounts, categories, options))
                                        }
                                    } }
                                    Column(Modifier.selectableGroup()) {
                                        AssociationRadio(localizedText("cash_detail_keep_split"), inherit == true, !busy, "cash.association.inherit-keep") { inherit = true }
                                        AssociationRadio(localizedText("cash_detail_restore_split"), inherit == false, !busy, "cash.association.inherit-restore") { inherit = false }
                                    }
                                }
                                if (ready && state.input?.relationChoices == listOf(confirmationDecision)) {
                                    CashMaintenanceConfirmation(state, accounts, categories, options, onConfirm, onDismiss, showActions = false)
                                }
                            }
                            "plans" -> {
                                if (group != null) {
                                    Text(localizedText("cash_detail_suggested_options"), style = MaterialTheme.typography.titleSmall)
                                    val candidates = group.candidates.ifEmpty { if ("accept" in group.allowedActions) listOf(ImportPairCandidate("direct", null, group.members, null, group.relations)) else emptyList() }.filter { initialCandidate == null || it.candidateId == initialCandidate }
                                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        candidates.forEach { option ->
                                            val memberRecords = cashRelationMemberRecords(option.members, records)
                                            AssociationChoice(option.candidateId, candidates.size == 1 || candidate == option.candidateId,
                                                candidates.size > 1 && !busy && memberRecords != null, { candidate = option.candidateId },
                                                Modifier.testTag("cash.association.plan-${option.candidateId}")) {
                                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    if (candidates.size == 1) Text(localizedText("cash_detail_selected_plan"), style = MaterialTheme.typography.labelMedium,
                                                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("cash.association.single-selected"))

                                                    if (joint) Text(localizedText("cash_detail_joint_whole"), style = MaterialTheme.typography.labelMedium)
                                                    if (memberRecords == null) FinanceNoticeBanner(ledgerErrorText("record_changed"), NoticeTone.ERROR, compact = true)
                                                    else AssociationTable(memberRecords.filterNot { it.transactionId == record.transactionId }, accounts, categories, options)
                                                    AssociationRelationSummary(option.relations.ifEmpty { group.relations }, options)
                                                }
                                            }
                                        }
                                    }
                                    if (!joint) TextButton(onClick = { selected = null; step = "search" }, enabled = !busy,
                                        modifier = Modifier.testTag("cash.association.choose-other")) { Text(localizedText("cash_detail_choose_other")) }
                                }
                            }
                            "search" -> {
                                if (mode == "add") {
                                    FlowRow(Modifier.fillMaxWidth().selectableGroup().testTag("cash.association.relation-types"),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf("payment_mirror", "refund_offset", "transfer_pair").forEach { type ->
                                            CashQuickFilter(cashRelationTypeLabel(type, options), kind == type,
                                                "cash.association.kind-$type", compactLabel = false, enabled = !busy) { kind = type }
                                        }
                                    }
                                }
                                Text(localizedText("ledger_detail_current_record"), style = MaterialTheme.typography.titleMedium)
                                AssociationCurrentRow(projection, record, accounts, categories, options)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    BoxWithConstraints(Modifier.weight(1f)) {
                                        LedgerSearchField(query, { query = it }, localizedText("cash_detail_search"),
                                            localizedText("association_search_hint"), Modifier.fillMaxWidth(), maxWidth, "cash.association.search")
                                    }
                                    TextButton({ filterOpen = true }, Modifier.testTag("cash.association.filters")) {
                                        Text(localizedText("copy_dcce9a144a"))
                                        Icon(painterResource(Res.drawable.ic_keyboard_arrow_down), null)
                                    }
                                }
                                if (filterOpen) AssociationFilters(compact, accounts, account, amount, date, { filterOpen = false }) { a, m, d ->
                                    account = a; amount = m; date = d; filterOpen = false
                                }
                                if (mode != "add") {
                                    Text(localizedText("cash_detail_typed_matches", cashRelationTypeLabel(kind, options)),
                                        modifier = Modifier.testTag("cash.association.locked-type"), style = MaterialTheme.typography.titleMedium)
                                } else if (searchItems.isNotEmpty()) Text(localizedText("association_matches"), style = MaterialTheme.typography.titleMedium)
                                val searchProgressLabel = localizedText("copy_fcabadb2a7")
                                if (searching) CircularProgressIndicator(Modifier.semantics { contentDescription = searchProgressLabel })
                                error?.let { code ->
                                    FinanceNoticeBanner(
                                        message = ledgerErrorText(code),
                                        tone = NoticeTone.ERROR,
                                        compact = true,
                                        liveRegion = true,
                                        action = {
                                            TextButton(
                                                onClick = { scope.launch { search() } },
                                                enabled = !searching,
                                            ) { Text(localizedText("copy_e2d53a6d3a")) }
                                        },
                                    )
                                }
                                AssociationTable(searchItems, accounts, categories, options, selected?.transactionId, { selected = it; anchorPart = null; targetPart = null })
                                if (!searching && !invalidAmount && error == null && fetched == filters && searchItems.isEmpty() && cursor == null) {
                                    Text(localizedText(when (kind) {
                                        "payment_mirror" -> "cash_no_payment"
                                        "transfer_pair" -> "cash_no_transfer"
                                        "refund_offset" -> "cash_no_refund"
                                        else -> "copy_8eb3d2788b"
                                    }))
                                    if (listOf(query, account, amount, date).any(String::isNotBlank)) {
                                        TextButton(onClick = { query = ""; account = ""; amount = ""; date = "" }) {
                                            Text(localizedText("cash_reset_search"))
                                        }
                                    }
                                }
                                if (cursor != null) TextButton(onClick = { scope.launch { search(true) } }, enabled = !searching) { Text(localizedText("cash_detail_more")) }
                                selected?.let { target ->
                                    val choices = cashAssociationChoices(record, target)
                                    val (effectiveAnchor, effectiveTarget) = cashAssociationDisplayParts(record, target, anchorPart, targetPart)
                                    val matching = if (effectiveAnchor == null) choices else choices.filter { it.anchorComponentId == effectiveAnchor }
                                    ComponentChoices(record, true, accounts, effectiveAnchor, { anchorPart = it; targetPart = null }, choices.map { it.anchorComponentId }.toSet())
                                    ComponentChoices(target, false, accounts, effectiveTarget, { targetPart = it }, matching.map { it.targetComponentId }.toSet())
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().then(if (compact) Modifier.height(56.dp).padding(horizontal = 24.dp) else Modifier.padding(24.dp)), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                        if (view == "search" && mode == "suggestion" && group != null && cashDetailAlternativeCount(group) > 0) TextButton(onClick = { selected = null; step = "plans" }, enabled = !busy,
                            modifier = Modifier.testTag("cash.association.back-suggestions")) { Text(localizedText("cash_detail_back_suggestions")) }
                        if (view == "review") TextButton(onClick = { if (initialCandidate != null && returnStep == "plans") onDismiss() else { submitted = false; step = returnStep; onRestart() } }, enabled = !busy,
                            modifier = Modifier.testTag("cash.association.back-preview")) { Text(localizedText("cash_detail_back")) }
                        if (view !in setOf("stale", "review", "search")) TextButton(onClick = onDismiss, enabled = !state.busy) { Text(localizedText(if (view == "unknown") "cash_detail_close" else "copy_4d0b4688c7")) }
                        val selectedParts = selected?.let { cashAssociationChoice(record, it, anchorPart, targetPart) }
                        val canAct = !state.busy && (view !in setOf("review", "remove") || connection.canSubmit) && when (view) {
                            "unknown" -> connection.canSubmit && onResolve != null
                            "stale" -> true
                            "review" -> ready && !cashHasUnresolvedEffects(state) && state.plan?.canCommit == true && state.plan.invalidatedChoices.isEmpty()
                            "conflict" -> activeConflicts.isNotEmpty() && activeConflicts.all { (field, values) -> common[field] in cashRelationCommonValues(field, values) }
                            "remove" -> confirmationReady
                            "search" -> !invalidAmount && !joint && selected?.state == "posted" && !searching && selectedParts != null
                            "plans" -> group != null && "accept" in group.allowedActions && choiceLoaded
                            else -> false
                        }
                        if (view != "unknown" || !state.busy) {
                            PlatformControlAccessibility("cash.association.continue", ControlAccessibilityState.Button(canAct))
                            val continueLabel = localizedText(when (view) {
                                "unknown" -> when (mode) {
                                    "remove" -> "cash_detail_confirm_remove"
                                    "reject" -> "cash_detail_confirm_reject"
                                    else -> "copy_fadf24dbc5"
                                }
                                "stale" -> "cash_detail_close_refresh"
                                "review" -> "cash_confirm_save"; "conflict" -> "cash_detail_continue_review"
                                "remove" -> "cash_detail_confirm_remove"; else -> "association_preview_action"
                            })
                            val continueAction: () -> Unit = {
                                when (view) {
                                    "unknown" -> onResolve?.invoke()
                                    "stale" -> onRefresh()
                                    "review" -> onConfirm()
                                    "conflict" -> {
                                        val pending = deferredDecision
                                        requestPreview()
                                        if (pending != null) { deferredDecision = null; onSave(listOf(pending.copy(commonFields = StructuredObject(common)))) }
                                        else onCommonFields(StructuredObject(common))
                                    }
                                    "remove" -> onConfirm()
                                    "search" -> selected?.let { requestPreview(); onAdd(CashRelationAddition(it.transactionId, it.rowRevision, selectedParts!!.anchorComponentId, selectedParts.targetComponentId, kind), suggestionId) }
                                    "plans" -> group?.let { previewRequested = true; previewSuggestion(it) }
                                }
                            }
                            if (view == "remove") {
                                TextButton(onClick = continueAction, enabled = canAct,
                                    modifier = Modifier.testTag("cash.association.continue"),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(continueLabel) }
                            } else {
                                Button(onClick = continueAction, enabled = canAct,
                                    modifier = Modifier.testTag("cash.association.continue")) { Text(continueLabel) }
                            }
                        }
                    }
                }
            }
        }
    }
    val dismiss: () -> Unit = { if (filterOpen) filterOpen = false else if (!state.busy) onDismiss() }
    if (isWebPlatform) {
        PlatformModalEscapeHandler(enabled = true, onEscape = dismiss)
        WebRootOverlay(modal = true) {
            val focus = remember { FocusRequester() }
            WebOverlayHost(remember { WebOverlayController() }) {
                Box(Modifier.fillMaxSize().semantics { dialog() }.focusRequester(focus).focusGroup()) {
                    Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.32f))
                        .clearAndSetSemantics { }
                        .clickable(enabled = !compact, interactionSource = null, indication = null, onClick = dismiss))
                    associationContent()
                }
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
    } else {
        Dialog(onDismissRequest = dismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = !compact),
            content = associationContent)
    }
}

@Composable
private fun AssociationRadio(label: String, selected: Boolean, enabled: Boolean, tag: String, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

internal fun cashAssociationParts(record: CashCurrentRecord): List<Pair<String, StructuredObject>> =
    (record.fields.fields["components"] as? StructuredArray)?.values.orEmpty().mapNotNull { value ->
        (value as? StructuredObject)?.let { part -> part.fields["component_id"].cashText()?.let { it to part } }
    }

internal fun cashAssociationChoices(anchor: CashCurrentRecord, target: CashCurrentRecord): List<CashAssociationComponentChoice> {
    if (anchor.transactionId == target.transactionId || anchor.state != "posted" || target.state != "posted" || target.unavailableReason != null) return emptyList()
    val anchors = cashAssociationParts(anchor).map { it.first }.toSet()
    val targets = cashAssociationParts(target).map { it.first }.toSet()
    return target.componentChoices.filter { it.anchorComponentId in anchors && it.targetComponentId in targets }.distinct()
}

internal fun cashAssociationChoice(anchor: CashCurrentRecord, target: CashCurrentRecord, anchorPart: String?, targetPart: String?): CashAssociationComponentChoice? {
    val choices = cashAssociationChoices(anchor, target)
    val source = anchorPart ?: choices.map { it.anchorComponentId }.distinct().singleOrNull() ?: return null
    val matching = choices.filter { it.anchorComponentId == source }
    val counterpart = targetPart ?: matching.map { it.targetComponentId }.distinct().singleOrNull() ?: return null
    return matching.singleOrNull { it.targetComponentId == counterpart }
}

internal fun cashAssociationDisplayParts(anchor: CashCurrentRecord, target: CashCurrentRecord, anchorPart: String?, targetPart: String?): Pair<String?, String?> {
    val choices = cashAssociationChoices(anchor, target)
    val effectiveAnchor = anchorPart ?: choices.map { it.anchorComponentId }.distinct().singleOrNull()
    val matching = if (effectiveAnchor == null) choices else choices.filter { it.anchorComponentId == effectiveAnchor }
    return effectiveAnchor to (targetPart ?: matching.map { it.targetComponentId }.distinct().singleOrNull())
}


@Composable
private fun cashAssociationPartLabel(part: StructuredObject, accounts: List<Account>): String {
    val account = part.fields["account_name"].cashText()?.takeIf { it.isNotBlank() }
        ?: accounts.firstOrNull { it.id.toString() == part.fields["account_id"].cashText() }?.name
        ?: localizedText("display_not_provided")
    return listOfNotNull(account, part.fields["label"].cashText()?.takeIf { it.isNotBlank() },
        cashAmountWithCurrencyLabel(part.fields["amount"].cashText(), part.fields["currency"].cashText())).distinct().joinToString(" · ")
}

internal data class CashReviewedAddition(
    val kind: String,
    val target: CashCurrentRecord,
    val anchorPart: StructuredObject,
    val targetPart: StructuredObject,
    val hasSplit: Boolean,
)

// 候选组合只用于搜索。核对时按送审的分项编号读取本次预览的双方详情。
internal fun cashReviewedAddition(
    anchor: CashCurrentRecord,
    target: CashCurrentRecord?,
    addition: CashRelationAddition,
    accounts: List<Account>,
): CashReviewedAddition? {
    if (target == null || target.transactionId != addition.targetTransactionId ||
        target.rowRevision != addition.expectedTargetRevision) return null
    val anchors = cashAssociationParts(anchor)
    val targets = cashAssociationParts(target)
    val anchorPart = anchors.singleOrNull { it.first == addition.anchorComponentId }?.second ?: return null
    val targetPart = targets.singleOrNull { it.first == addition.targetComponentId }?.second ?: return null
    if (!cashPartReadable(anchorPart, accounts) || !cashPartReadable(targetPart, accounts)) return null
    return CashReviewedAddition(
        addition.kind, target, anchorPart, targetPart,
        anchors.size > 1 || targets.size > 1,
    )
}

// 读不全账户、金额或币种时无法核对，按失效处理并交由刷新。
internal fun cashPartReadable(part: StructuredObject, accounts: List<Account>): Boolean =
    (part.fields["account_name"].cashText()?.isNotBlank() == true ||
        accounts.any { it.id.toString() == part.fields["account_id"].cashText() }) &&
        part.fields["amount"].cashText()?.isNotBlank() == true &&
        part.fields["currency"].cashText()?.isNotBlank() == true

internal val cashAssociationStaleCodes = setOf(
    "record_changed", "record_not_found", "plan_changed", "plan_expired", "relation_context_changed", "issue_changed",
)

// 送审的两端被改动或分项读不全时只保留刷新出口，不沿用上一次搜索结果。
internal fun cashAssociationView(
    unresolved: Boolean, errorCode: String?, ready: Boolean, busy: Boolean,
    reviewedAdditions: Int, additions: Int, needsConflict: Boolean, step: String,
): String = when {
    unresolved -> "unknown"
    errorCode in cashAssociationStaleCodes || (ready && !busy && reviewedAdditions != additions) -> "stale"
    needsConflict -> "conflict"
    else -> step
}

// 分项读不全与两端被改动是两种原因，只在分项丢失时说明缺少的内容。
internal fun cashAssociationStaleHint(errorCode: String?, additions: Int): String =
    if (errorCode == null && additions > 0) "cash_association_parts_unreadable" else "cash_detail_stale_hint"

@Composable
private fun SelectedComponentSummary(addition: CashReviewedAddition, accounts: List<Account>) {
    Column(Modifier.fillMaxWidth().testTag("cash.association.selected-parts"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(localizedText("ledger_detail_current_record") + " · " + cashAssociationPartLabel(addition.anchorPart, accounts),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(localizedText("cash_detail_counterpart") + " · " + cashAssociationPartLabel(addition.targetPart, accounts),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ComponentChoices(record: CashCurrentRecord, current: Boolean, accounts: List<Account>, selected: String?, onSelect: (String) -> Unit, available: Set<String>) {
    val parts = cashAssociationParts(record)
    if (parts.size > 1) {
        Text(localizedText(if (current) "ledger_detail_current_record" else "cash_detail_counterpart") + " · " +
            record.fields.fields["counterparty"].cashText().orEmpty(), style = MaterialTheme.typography.titleSmall)
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            parts.forEach { (id, part) ->
                AssociationRadio(cashAssociationPartLabel(part, accounts), selected == id, id in available, "cash.association.part-${record.transactionId}-$id") { onSelect(id) }
            }
        }
    }
}

@Composable
private fun selectedAssociationColorRoles(selected: Boolean): com.finance.tracker.core.design.FinanceColorRoles {
    val roles = LocalFinanceColorRoles.current
    return if (selected && roles.surface.luminance() < 0.5f) {
        roles.copy(
            danger = MaterialTheme.colorScheme.onErrorContainer,
            accent = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    } else roles
}

@Composable
internal fun SelectedAssociationRows(selected: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val roles = LocalFinanceColorRoles.current
    Surface(color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected }) {
        CompositionLocalProvider(LocalFinanceColorRoles provides selectedAssociationColorRoles(selected)) {
            Column(Modifier.fillMaxWidth().ledgerSelectionMark(selected, roles.accent), content = content)
        }
    }
}

@Composable
internal fun AssociationChoice(
    id: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    semanticTag: String = "cash.association.option-$id",
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactions = remember(id) { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val roles = LocalFinanceColorRoles.current
    val background = when {
        selected -> colors.primaryContainer
        enabled && (hovered || focused) -> colors.primary.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    Surface(
        selected = selected, enabled = enabled, onClick = onSelect, interactionSource = interactions,
        color = background, contentColor = colors.onSurface,
        modifier = modifier.fillMaxWidth().testTag(semanticTag).then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .semantics { role = Role.RadioButton },
    ) {
        CompositionLocalProvider(LocalFinanceColorRoles provides selectedAssociationColorRoles(selected)) {
            Column(Modifier.fillMaxWidth().ledgerSelectionMark(selected, roles.accent), content = content)
        }
    }
}

@Composable
private fun AssociationTable(records: List<CashCurrentRecord>, accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions,
    selectedId: String? = null, onSelectRecord: ((CashCurrentRecord) -> Unit)? = null, relationLabels: List<String> = emptyList()) {
    if (records.isEmpty()) return
    Column(Modifier.fillMaxWidth().then(if (onSelectRecord == null) Modifier else Modifier.selectableGroup())) {
        records.distinctBy { it.transactionId }.forEach { record ->
            val choose = onSelectRecord?.takeIf { record.state == "posted" && record.componentChoices.isNotEmpty() }
            AssociationRow(record.transactionId, record.fields, accounts, categories, options,
                selectedId == record.transactionId, choose?.let { { it(record) } }, relationLabels)
        }
    }
}

@Composable
private fun AssociationFilters(compact: Boolean, accounts: List<Account>, account: String, amount: String, date: String,
    onDismiss: () -> Unit, onApply: (String, String, String) -> Unit) {
    var selected by remember { mutableStateOf(account) }
    var value by remember { mutableStateOf(amount) }
    var day by remember { mutableStateOf(date) }
    val invalid = value.isNotBlank() && !isExactDecimalString(value)
    val title = localizedText("copy_dcce9a144a")
    AdaptiveTaskDialog(compact, title, onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(20.dp))
            HorizontalDivider()
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ChoicePicker(localizedText("cash_detail_account_id"), selected,
                    listOf("" to localizedText("copy_778fc8f994")) + accounts.map { it.id.toString() to it.name },
                    { selected = it }, modifier = Modifier.fillMaxWidth().testTag("cash.association.filter-account"))
                OutlinedTextField(value, { value = it }, label = { Text(localizedText("copy_34943c40c9")) }, isError = invalid,
                    supportingText = invalidAmountSupportingText(invalid), singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("cash.association.filter-amount"))
                DatePickerInput(day, { day = it }, localizedText("cash_detail_date"), semanticId = "cash.association.filter-date")
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ selected = ""; value = ""; day = "" }) { Text(localizedText("copy_7b15e5e8e7")) }
                Button({ onApply(selected, value, day) }, enabled = !invalid, modifier = Modifier.testTag("cash.association.apply")) {
                    Text(localizedText("ledger_category_apply"))
                }
            }
        }
    }
}
