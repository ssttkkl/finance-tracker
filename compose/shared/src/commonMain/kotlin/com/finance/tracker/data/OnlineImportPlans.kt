package com.finance.tracker.data

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.cashImportIssue
import com.finance.tracker.client.CashLedgerCalls
import com.finance.tracker.domain.*

private suspend fun <T> FinanceApiClient.planRequest(
    request: suspend CashLedgerCalls.(String, String) -> T,
): T = withOnlineCredentials { credentials, token, workspace ->
    CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false,
        preserveHttpRejectionOnBodyFailure = true)).request(token, workspace)
}

private fun invalidPlan(): Nothing = throw ApiFailure("protocol_error", 200)

internal suspend fun FinanceApiClient.previewOnlineImport(
    context: OnlineImportContextDto, choices: ImportChoiceSet, timezone: String, names: Map<String, String>,
): ImportPlan {
    if (choices.rows.isNotEmpty() || choices.entries.isNotEmpty() || choices.relations.isNotEmpty())
        throw ApiFailure("import_choices_unsupported", 422)
    val input = CreateOnlinePlanDto(context.sessionId, context.sessionRevision, context.lastPlanId,
        choices.accountSelections.map { OnlineAccountSelectionDto(it.sourceAccountRef, it.target.accountId, it.target.revision) })
    val ref = planRequest { token, workspace -> createOnlinePlan(token, workspace, input) }
    return openOnlineImportPlan(context.copy(lastPlanId = ref.planId, sessionRevision = ref.sessionRevision,
        expiresAt = ref.expiresAt), timezone, names, ref)
}

internal suspend fun FinanceApiClient.openOnlineImportPlan(
    context: OnlineImportContextDto, timezone: String, names: Map<String, String>,
): ImportPlan = openOnlineImportPlan(context, timezone, names, null)

private suspend fun FinanceApiClient.openOnlineImportPlan(
    context: OnlineImportContextDto, timezone: String, names: Map<String, String>, created: OnlinePlanRefDto?,
): ImportPlan {
    val id = context.lastPlanId ?: throw ApiFailure("plan_changed", 409)
    val summary = planRequest { token, workspace ->
        onlinePlanSummary(token, workspace, OnlineSummaryRequestDto(context.sessionId, id, timezone))
    }
    val processed = summary.all.count.toLong() + summary.duplicateCount + summary.skippedCount
    if (processed != context.files.sumOf { it.recognizedRowCount.toLong() }) invalidPlan()
    if (created != null && (created.postedCount != summary.confirmed.count ||
        created.draftCount != summary.pending.count ||
        created.processingCount.toLong() != processed))
        invalidPlan()
    val groups = mapOf("all" to summary.all, "confirmed" to summary.confirmed, "pending" to summary.pending)
    val files = context.files.map { file ->
        ImportPlanFile(file.fileRef, names[file.clientFileRef] ?: file.sourceType, "parsed",
            file.recognizedRowCount, emptyList(), null, false)
    }
    val plan = ImportPlan(id, context.sessionId, context.sessionRevision, context.expiresAt,
        summary = mapOf("create_posted" to summary.confirmed.count.toLong(), "save_draft" to summary.pending.count.toLong(),
            "duplicate" to summary.duplicateCount.toLong(), "skip" to summary.skippedCount.toLong()),
        itemCounts = groups.mapValues { it.value.count.toLong() }, canCommit = false,
        items = emptyList(), files = files, nextCursor = null, invalidatedChoices = emptyList(),
        monthlySummaries = groups.mapValues { (_, group) -> group.months.map { it.toDomain() } })
    val first = onlineImportItems(plan, null, 50, "all", null)
    return plan.copy(items = first.items, nextCursor = first.nextCursor)
}

internal suspend fun FinanceApiClient.onlineImportItems(
    plan: ImportPlan, cursor: String?, limit: Int, status: String, start: Int?,
): ImportItemPage {
    val page = planRequest { token, workspace ->
        onlinePlanItems(token, workspace, OnlineItemsRequestDto(plan.sessionId, plan.planId, limit, cursor, start, status))
    }
    if (page.totalCount.toLong() != plan.itemCounts[status]) invalidPlan()
    val files = plan.files.map { it.fileRef }.toSet()
    val items = page.items.map { row ->
        if (row.fileRef !in files) invalidPlan()
        val display = ImportDisplay(row.occurredAt, row.amount, row.currency, row.counterparty, row.note, row.accounts,
            recordType = row.recordType, recordSubtype = row.recordSubtype)
        val reasons = row.issueCodes.map { code ->
            try { cashImportIssue(code).toDomain() } catch (_: IllegalArgumentException) { invalidPlan() }
        }
        ImportProjectedItem(row.previewItemId, row.confirmationStatus, row.anticipatedState, display,
            row.statisticsEligible, listOf(ImportMemberRef(row.rowRef, null)), reasons, detailAvailable = false)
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
        ImportProcessingDetail(row.rowRef, null, row.fileRef, row.plannedAction, null, null,
            row.code, row.message, null, null, null)
    }, page.nextCursor)
}
