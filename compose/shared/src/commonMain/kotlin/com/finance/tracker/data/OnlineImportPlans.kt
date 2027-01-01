package com.finance.tracker.data

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.cashImportIssue
import com.finance.tracker.client.CashLedgerCalls
import com.finance.tracker.domain.*
import kotlinx.serialization.json.*

internal suspend fun <T> FinanceApiClient.planRequest(
    request: suspend CashLedgerCalls.(String, String) -> T,
): T = withOnlineCredentials { credentials, token, workspace ->
    CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false,
        preserveHttpRejectionOnBodyFailure = true)).request(token, workspace)
}

private fun invalidPlan(): Nothing = throw ApiFailure("protocol_error", 200)

internal suspend fun FinanceApiClient.previewOnlineImport(
    context: OnlineImportContextDto, choices: ImportChoiceSet, timezone: String, namesByFileRef: Map<String, String>,
    replaceEntryChoices: Boolean = false, replaceRowChoices: Boolean = false,
): ImportPlan {
    if (choices.rows.any { row -> row.patch.fields.keys.any { it != "components" } })
        throw ApiFailure("import_choices_unsupported", 422)
    val input = CreateOnlinePlanDto(context.sessionId, context.sessionRevision, context.lastPlanId,
        choices.accountSelections.map { OnlineAccountSelectionDto(it.sourceAccountRef, it.target.accountId, it.target.revision) },
        choices.entries.map { OnlineEntryChoiceDto(it.editRef, it.patch.toJsonObject()) }.takeIf { replaceEntryChoices || it.isNotEmpty() },
        choices.rows.map { OnlineRowChoiceDto(it.rowRef, it.action.name.lowercase(), it.patch.toJsonObject()) }
            .takeIf { replaceRowChoices || it.isNotEmpty() })
    val ref = planRequest { token, workspace -> createOnlinePlan(token, workspace, input) }
    return openOnlineImportPlan(context.copy(lastPlanId = ref.planId, sessionRevision = ref.sessionRevision,
        expiresAt = ref.expiresAt), timezone, namesByFileRef, ref)
}

internal suspend fun FinanceApiClient.openOnlineImportPlan(
    context: OnlineImportContextDto, timezone: String, namesByFileRef: Map<String, String>,
): ImportPlan = openOnlineImportPlan(context, timezone, namesByFileRef, null)

private suspend fun FinanceApiClient.openOnlineImportPlan(
    context: OnlineImportContextDto, timezone: String, namesByFileRef: Map<String, String>, created: OnlinePlanRefDto?,
): ImportPlan {
    val id = context.lastPlanId ?: throw ApiFailure("plan_changed", 409)
    val summary = planRequest { token, workspace ->
        onlinePlanSummary(token, workspace, OnlineSummaryRequestDto(context.sessionId, id, timezone))
    }
    val processed = summary.all.count.toLong() + summary.foldedCount + summary.duplicateCount + summary.skippedCount
    if (processed != context.files.sumOf { it.recognizedRowCount.toLong() }) invalidPlan()
    if (created != null && (created.postedCount != summary.postedCount ||
        created.draftCount != summary.draftCount ||
        created.processingCount.toLong() != processed))
        invalidPlan()
    val groups = mapOf("all" to summary.all, "confirmed" to summary.confirmed, "pending" to summary.pending)
    val files = context.files.map { file ->
        ImportPlanFile(file.fileRef, namesByFileRef[file.fileRef], file.status,
            file.recognizedRowCount, emptyList(), null, false, sourceType = file.sourceType ?: invalidPlan())
    }
    return ImportPlan(id, context.sessionId, context.sessionRevision, context.expiresAt,
        summary = mapOf("create_posted" to summary.postedCount.toLong(),
            "save_draft" to summary.draftCount.toLong(),
            "update_posted" to summary.updatedCount.toLong(), "defer_update" to summary.deferredCount.toLong(),
            "duplicate" to summary.duplicateCount.toLong(), "skip" to summary.skippedCount.toLong()),
        itemCounts = groups.mapValues { it.value.count.toLong() } + mapOf(
            "draft" to summary.draftCount.toLong(), "deferred" to summary.deferredCount.toLong(),
            "relation" to summary.pending.count.toLong() - summary.draftCount - summary.deferredCount,
            "duplicate" to summary.duplicateCount.toLong(), "skip" to summary.skippedCount.toLong()), canCommit = summary.canCommit,
        items = emptyList(), files = files, nextCursor = null, invalidatedChoices = emptyList(),
        monthlySummaries = groups.mapValues { (_, group) -> group.months.map { it.toDomain() } } +
            ("relation" to summary.pending.months.map { it.toDomain() }))
}

internal suspend fun FinanceApiClient.onlineImportItems(
    plan: ImportPlan, cursor: String?, limit: Int, status: String, start: Int?,
): ImportItemPage {
    if (status == "duplicate" || status == "skip") {
        val page = planRequest { token, workspace ->
            onlinePlanProcessing(token, workspace, OnlineProcessingRequestDto(plan.sessionId, plan.planId, limit, cursor, status, start))
        }
        if (page.totalCount.toLong() != plan.itemCounts[status]) invalidPlan()
        return ImportItemPage(page.items.mapIndexed { offset, row ->
            val file = plan.files.singleOrNull { it.fileRef == row.fileRef } ?: invalidPlan()
            val reason = ImportProcessingDetail(row.fileRef, row.plannedAction, row.message, row.positionKind, row.rowNumber)
            ImportProjectedItem(row.rowRef, "excluded", status,
                ImportDisplay(row.occurredAt, row.amount, row.currency, row.counterparty, null, emptyList()),
                false, listOf(ImportMemberRef(row.rowRef, null)), emptyList(), true, fileRef = row.fileRef,
                excluded = ImportExcludedRow(status, page.startIndex + offset, file.displayName, file.sourceType, reason))
        }, page.nextCursor, page.startIndex, page.totalCount)
    }
    val page = planRequest { token, workspace ->
        onlinePlanItems(token, workspace, OnlineItemsRequestDto(plan.sessionId, plan.planId, limit, cursor, start, status))
    }
    if (page.totalCount.toLong() != plan.itemCounts[status]) invalidPlan()
    val files = plan.files.map { it.fileRef }.toSet()
    val items = page.items.map { row ->
        if (row.fileRef !in files) invalidPlan()
        projected(row)
    }
    return ImportItemPage(items, page.nextCursor, page.startIndex, page.totalCount)
}

internal suspend fun FinanceApiClient.onlineImportProcessing(
    plan: ImportPlan, cursor: String?, limit: Int,
): ImportProcessingPage {
    val page = planRequest { token, workspace ->
        onlinePlanProcessing(token, workspace, OnlineProcessingRequestDto(plan.sessionId, plan.planId, limit, cursor))
    }
    if (page.totalCount.toLong() != plan.summary.getValue("duplicate") + plan.summary.getValue("skip")) invalidPlan()
    val files = plan.files.map { it.fileRef }.toSet()
    return ImportProcessingPage(page.items.map { row ->
        if (row.fileRef !in files) invalidPlan()
        ImportProcessingDetail(row.fileRef, row.plannedAction, row.message, row.positionKind, row.rowNumber)
    }, page.nextCursor)
}

private fun projected(row: OnlinePlanRowDto): ImportProjectedItem {
    val display = ImportDisplay(row.occurredAt, row.amount, row.currency, row.counterparty, row.note, row.accounts,
        categoryId = row.categoryId,
        recordType = row.recordType.ifEmpty { null }, recordSubtype = row.recordSubtype.ifEmpty { null })
    val reasons = row.issueCodes.map { code ->
        val issue = try { cashImportIssue(code).toDomain() } catch (_: IllegalArgumentException) { invalidPlan() }
        if (code == "incomplete_record" && display.recordType == null) issue.copy(fieldPath = "record_type") else issue
    }
    return ImportProjectedItem(row.previewItemId, row.confirmationStatus, row.anticipatedState, display,
        row.statisticsEligible, listOf(ImportMemberRef(row.rowRef, null)), reasons, detailAvailable = true,
        fileRef = row.fileRef, isUpdate = row.isUpdate, netAmount = row.netAmount)
}

private fun OnlinePlanPeerDto.summary(action: String): ImportMemberDetail {
    val peerFields = buildJsonObject {
        put("account_id", accountId)
        put("amount", amount)
        put("currency", currency)
        put("occurred_at", occurredAt)
        put("counterparty", counterparty)
        put("note", note)
    }
    return ImportMemberDetail(rowRef, transactionId, action, peerFields.toStructuredObject(),
        editableFields = emptyList(), allowedActions = emptyList(), rowRevision = null)
}

internal suspend fun FinanceApiClient.onlineImportDetail(plan: ImportPlan, selected: ImportProjectedItem): ImportItemDetail {
    selected.excluded?.let { excluded ->
        val page = planRequest { token, workspace ->
            onlinePlanProcessing(token, workspace, OnlineProcessingRequestDto(plan.sessionId, plan.planId, 1, null,
                excluded.group, excluded.index, selected.itemId))
        }
        val row = page.items.singleOrNull() ?: invalidPlan()
        if (row.fileRef != selected.fileRef || page.totalCount.toLong() != plan.itemCounts[excluded.group]) invalidPlan()
        val fields = buildJsonObject { put("source_payload", row.sourcePayload ?: JsonObject(emptyMap())) }
        val member = ImportMemberDetail(row.rowRef, null, row.plannedAction, fields.toStructuredObject(), emptyList(), emptyList(), null)
        return ImportItemDetail(selected.itemId, listOf(member), emptyList(), emptyList(), emptyList(), emptyList())
    }
    val detail = planRequest { token, workspace ->
        onlinePlanDetail(token, workspace, OnlineDetailRequestDto(plan.sessionId, plan.planId, selected.itemId))
    }
    val row = detail.item
    if (projected(row) != selected || plan.files.none { it.fileRef == row.fileRef }) invalidPlan()
    val fields = buildJsonObject {
        put("file_ref", row.fileRef)
        put("source_type", detail.sourceType)
        put("source_payload", detail.sourcePayload)
        put("occurred_at", detail.sourceOccurredAt ?: row.occurredAt)
        put("amount", row.amount)
        put("currency", row.currency)
        put("counterparty", detail.sourceCounterparty)
        put("note", detail.sourceNote)
        put("record_type", selected.display.recordType)
        put("record_subtype", selected.display.recordSubtype)
        put("account_id", detail.accountId)
        put("state", row.anticipatedState)
        put("components", Json.encodeToJsonElement(detail.components))
    }
    val common = buildJsonObject {
        put("note", detail.entry.note)
        put("counterparty", detail.entry.counterparty)
        put("category_id", detail.entry.categoryId)
        put("counterparty_account", detail.entry.counterpartyAccount)
        put("counterparty_account_attrs", Json.encodeToJsonElement(detail.entry.counterpartyAccountAttrs))
    }
    val member = ImportMemberDetail(row.rowRef, null, detail.plannedAction, fields.toStructuredObject(),
        editableFields = detail.editableFields, allowedActions = detail.allowedActions, rowRevision = null)
    val changes = detail.changes.map {
        val before = StructuredText(it.before)
        val after = StructuredText(it.after)
        ImportFieldDiff(row.rowRef, null, it.field, before, after,
            if (detail.plannedAction == "defer_update") before else after, detail.plannedAction, it.sourceField)
    }
    val entry = ImportEntryFields(common.toStructuredObject(), detail.entry.editableFields, detail.entry.editRef)
    val current = ImportItemDetail(selected.itemId, listOf(member), changes, selected.attentionReasons,
        emptyList(), emptyList(), entry)
    val relations = detail.relations
    if (relations.isEmpty()) return current
    val projectedFields = buildJsonObject {
        put("source_type", detail.sourceType)
        put("record_type", selected.display.recordType)
        put("record_subtype", selected.display.recordSubtype)
        put("category_id", selected.display.categoryId)
        put("account_id", detail.accountId)
        put("components", Json.encodeToJsonElement(detail.components))
        put("amount", row.amount)
        put("currency", row.currency)
        put("occurred_at", detail.sourceOccurredAt ?: row.occurredAt)
        put("counterparty", row.counterparty)
        put("note", row.note)
    }
    val selectedMember = member.copy(fields = projectedFields.toStructuredObject(),
        editableFields = emptyList(), allowedActions = emptyList())
    val others = relations.map { it.peer.summary(it.action) }
    val options = relations.zip(others) { relation, other ->
        val pair = if (relation.isPrimary) listOf(selectedMember, other) else listOf(other, selectedMember)
        ImportPairOption(relation.suggestionId, relation.kind, relation.action, candidateId = null,
            candidates = emptyList(), members = pair.map { ImportMemberRef(it.rowRef, it.transactionId) },
            allowedActions = emptyList(), code = null, reviewTogether = relation.reviewTogether == true)
    }
    val members = if (relations.first().isPrimary) listOf(selectedMember) + others else others + selectedMember
    val linked = current.copy(relationChoices = options, relationMembers = members)
    val folded = relations.indexOfFirst { it.peer.foldedSource != null }
    val sources = if (folded < 0) current.members else {
        val peer = relations[folded].peer
        val source = checkNotNull(peer.foldedSource)
        val original = buildJsonObject {
            put("account_id", peer.accountId)
            put("amount", peer.amount)
            put("currency", peer.currency)
            put("occurred_at", peer.occurredAt)
            put("counterparty", source.sourceCounterparty)
            put("note", source.sourceNote)
            put("source_payload", source.sourcePayload)
        }
        listOf(member, others[folded].copy(fields = original.toStructuredObject()))
    }
    val result = linked.copy(members = sources)
    val relation = relations.singleOrNull { it.mergedRefund != null } ?: return result
    val saved = checkNotNull(relation.mergedRefund)
    val action = if (relation.action == "defer") "existing" else "merge"
    val existing = listOf(saved.expense.summary(action), saved.refund.summary(action))
    val effect = ImportPairEffect(saved.relationId, "refund_offset", action,
        existing.map { ImportMemberRef(it.rowRef, it.transactionId) }, null)
    return result.copy(relationEffects = listOf(effect),
        relationMembers = (members + existing).distinctBy { ImportMemberRef(it.rowRef, it.transactionId) })
}

internal fun OnlineImportContextDto.toOnlineImportContext(namesByFileRef: Map<String,String>): ImportContext {
    val sources = sourceAccounts.map { source ->
        val suggestion = source.suggestedAccountId?.let { ImportAccountTarget(it, source.expectedAccountRevision) }
        val selection = if (source.selectionRecorded)
            ImportAccountTarget(source.selectedAccountId, source.selectedAccountRevision) else null
        ImportSourceAccount(source.sourceAccountRef, source.sourceType, source.displayName,
            source.currencies, source.rowCount, suggestion, source.basis, selection)
    }
    val choices = lastPlanId?.let {
        ImportChoiceSet(
            accountSelections = sources.mapNotNull { source ->
                source.selection?.let { ImportAccountSelection(source.sourceAccountRef, it) }
            },
            rows = rowChoices.map { row ->
                ImportRecordChoice(row.rowRef, ImportRowDecision.valueOf(row.action.uppercase()), row.patch.toStructuredObject())
            },
            entries = entryChoices.map { ImportEntryChoice(it.editRef, it.patch.toStructuredObject()) },
        )
    }
    return ImportContext(sessionId, sessionRevision, expiresAt, state,
        files.map { file ->
            val issue = file.issueCode?.let {
                val code = when (it) {
                    "import_password_required" -> "password_required"
                    "import_password_invalid" -> "password_incorrect"
                    "import_channel_unrecognized", "statement_unreadable", "import_source_account_invalid" -> it
                    else -> invalidPlan()
                }
                cashImportIssue(code, blockingScope = "file").toDomain()
            }
            ImportContextFile(file.fileRef, file.clientFileRef, namesByFileRef[file.fileRef],
                file.sourceType, file.status, file.recognizedRowCount, listOfNotNull(issue), issue != null,
                selectionOrder = file.selectionOrder)
        },
        sources, choices, lastPlanId, canPreview, receiptId = null)
}
