package com.finance.tracker.client

import com.finance.tracker.business.contracts.OnlineDetailRequestDto
import com.finance.tracker.business.contracts.OnlinePlanDetailDto
import com.finance.tracker.business.contracts.OnlinePlanRowDto
import kotlinx.serialization.json.JsonPrimitive
import com.finance.tracker.business.contracts.OnlineItemsPageDto
import com.finance.tracker.business.contracts.OnlineItemsRequestDto
import com.finance.tracker.business.contracts.OnlineProcessingPageDto
import com.finance.tracker.business.contracts.OnlineProcessingRequestDto
import com.finance.tracker.business.contracts.OnlinePlanSummaryDto
import com.finance.tracker.business.contracts.OnlineSummaryRequestDto
import com.finance.tracker.business.domain.CashAmount

private fun invalid(): Nothing = throw ClientOperationFailure("protocol_error")

private fun checkWindow(
    requested: Int?, cursor: String?, limit: Int, start: Int, count: Int, size: Int, next: String?,
) {
    if (limit !in 1..200 || start !in 0..count || size != minOf(count - start, limit) ||
        (cursor == null && start != (requested ?: 0)) ||
        (cursor != null && (requested != null || start == 0 || start == count || cursor.isBlank() || cursor == next)) ||
        (start + size < count) != (next != null) || next?.isBlank() == true) invalid()
}

internal fun readOnlineItems(input: OnlineItemsRequestDto, response: ClientHttpResponse): OnlineItemsPageDto {
    val page = readClientResponse(OnlineItemsPageDto.serializer(), response)
    if (page.sessionId != input.sessionId || page.planId != input.planId ||
        page.sessionId.isBlank() || page.planId.isBlank()) invalid()
    checkWindow(input.startIndex, input.cursor, input.limit, page.startIndex, page.totalCount, page.items.size, page.nextCursor)
    val rows = mutableSetOf<String>()
    val ids = mutableSetOf<String>()
    for (item in page.items) {
        checkPlanRow(item, input.confirmationStatus)
        if (!ids.add(item.previewItemId) || !rows.add(item.rowRef)) invalid()
    }
    return page
}

internal fun readOnlineProcessing(input: OnlineProcessingRequestDto, response: ClientHttpResponse): OnlineProcessingPageDto {
    val page = readClientResponse(OnlineProcessingPageDto.serializer(), response)
    if (page.sessionId != input.sessionId || page.planId != input.planId ||
        page.sessionId.isBlank() || page.planId.isBlank()) invalid()
    checkWindow(input.startIndex, input.cursor, input.limit, page.startIndex, page.totalCount, page.items.size, page.nextCursor)
    val refs = mutableSetOf<String>()
    for (row in page.items) {
        if ((input.originalRowRef == null && row.sourcePayload != null) ||
            (input.originalRowRef != null && (row.rowRef != input.originalRowRef || input.limit != 1)) ||
            (input.group != null && (input.group == "skip") != (row.plannedAction == "skip")) ||
            row.rowRef.isBlank() || !refs.add(row.rowRef) || row.fileRef.isBlank() ||
            row.plannedAction !in setOf("skip","duplicate","duplicate_in_batch") ||
            row.code.isBlank() || row.message.isBlank() ||
            (row.positionKind == null) != (row.rowNumber == null) ||
            row.positionKind?.let { it != "csv_record" && it != "worksheet_row" } == true ||
            row.rowNumber?.let { it < 1 } == true) invalid()
    }
    return page
}

private val monthPattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])")
private val moneyPattern = Regex("-?(0|[1-9][0-9]*)([.][0-9]{1,18})?")

internal fun readOnlineSummary(input: OnlineSummaryRequestDto, response: ClientHttpResponse): OnlinePlanSummaryDto {
    val result = readClientResponse(OnlineSerializer(OnlinePlanSummaryDto.serializer()), response)
    if (result.sessionId != input.sessionId || result.planId != input.planId || result.timezone != input.timezone ||
        result.sessionId.isBlank() || result.planId.isBlank() || result.timezone.isBlank() ||
        result.duplicateCount < 0 || result.skippedCount < 0 ||
        result.postedCount < 0 || result.updatedCount < 0 || result.draftCount < 0 || result.deferredCount < 0 ||
        result.draftCount.toLong() + result.deferredCount > result.pending.count ||
        result.foldedCount !in 0..(result.postedCount / 2) ||
        result.postedCount.toLong() + result.updatedCount + result.draftCount + result.deferredCount !=
            result.all.count.toLong() + result.foldedCount ||
        result.all.count.toLong() != result.confirmed.count.toLong() + result.pending.count) invalid()
    for (group in listOf(result.all, result.confirmed, result.pending)) {
        if (group.months.size > group.count || group.months.isEmpty() != (group.count == 0)) invalid()
        var previous: String? = null
        for (month in group.months) {
            if (!monthPattern.matches(month.month) || previous != null && month.month >= previous) invalid()
            previous = month.month
            val currencies = mutableSetOf<String>()
            for (row in month.currencies) {
                if (row.currency.isBlank() || !currencies.add(row.currency) ||
                    !moneyPattern.matches(row.income) || !moneyPattern.matches(row.expense)) invalid()
            }
        }
    }
    return result
}

private fun debit(text: String): CashAmount {
    if (!text.startsWith("-") || !moneyPattern.matches(text) || text.none { it in '1'..'9' }) invalid()
    return CashAmount.parseOrNull(text) ?: invalid()
}

private fun checkPlanRow(item: OnlinePlanRowDto, status: String) {
    val missingType = item.anticipatedState == "draft" && "incomplete_record" in item.issueCodes &&
        item.recordType.isEmpty() && item.recordSubtype.isEmpty()
    item.netAmount?.let { net ->
        if (item.isUpdate || item.anticipatedState != "posted" ||
            item.confirmationStatus != "confirmed" && "relation_pending" !in item.issueCodes) invalid()
        if (net == "0") {
            if (item.statisticsEligible) invalid()
        } else if (item.recordType != "consumption" || debit(net) != debit(item.amount)) invalid()
    }
    if (item.previewItemId.isBlank() || item.fileRef.isBlank() ||
        item.rowRef.isBlank() || item.amount.isBlank() || item.currency.isBlank() ||
        item.occurredAt.isBlank() || (item.recordType.isBlank() && !missingType) ||
        item.confirmationStatus !in setOf("confirmed","pending") ||
        !when (status) {
            "all" -> true
            "draft" -> item.anticipatedState == "draft"
            "relation" -> "relation_pending" in item.issueCodes
            "deferred" -> "source_update_pending" in item.issueCodes
            else -> item.confirmationStatus == status
        } ||
        item.anticipatedState !in setOf("posted","draft") ||
        !item.isUpdate && item.anticipatedState == "posted" && !item.statisticsEligible && item.netAmount == null ||
        item.isUpdate && (item.anticipatedState != "posted" || item.statisticsEligible ||
            (item.confirmationStatus == "pending") != item.issueCodes.any { it == "source_update_pending" || it == "relation_pending" }) ||
        "relation_pending" in item.issueCodes && (item.anticipatedState != "posted" ||
            item.confirmationStatus != "pending" || "source_update_pending" in item.issueCodes) ||
        item.anticipatedState == "draft" && (item.statisticsEligible ||
            item.confirmationStatus != "pending" || item.issueCodes.isEmpty())) invalid()
}

internal fun readOnlineDetail(input: OnlineDetailRequestDto, response: ClientHttpResponse): OnlinePlanDetailDto {
    val detail = readClientResponse(OnlinePlanDetailDto.serializer(), response)
    val item = detail.item
    checkPlanRow(item, "all")
    val pending = "relation_pending" in item.issueCodes
    val relations = detail.relations
    val accepted = relations.count { it.action == "accept" }
    val jointRefund = item.recordType == "refund" && relations.any { it.reviewTogether == true }
    val mixed = relations.size == 2 && relations.map { it.kind }.toSet() == setOf("payment_mirror", "refund_offset")
    detail.sourceOccurredAt?.let { source ->
        val payment = relations.singleOrNull { it.kind == "payment_mirror" && it.action == "accept" }
        if (source.isBlank() || !mixed || payment == null || payment.isPrimary ||
            payment.peer.foldedSource == null || payment.peer.occurredAt != item.occurredAt) invalid()
    }
    if (accepted > 1 || item.netAmount != null && accepted != 1 ||
        pending != relations.any { it.action == "defer" } || relations.distinctBy { it.suggestionId }.size != relations.size ||
        relations.distinctBy { it.peer.rowRef to it.peer.transactionId }.size != relations.size) invalid()
    relations.forEach { relation ->
        val peer = relation.peer
        val together = relation.reviewTogether == true
        if (together && (relation.kind != "payment_mirror" || relation.action != "defer")) invalid()
        if (relations.size > 1) {
            if (peer.accountId != detail.accountId || peer.currency != item.currency ||
                relation.mergedRefund != null && !together) invalid()
            if (!mixed && (relation.kind != "refund_offset" || relation.action != "defer")) invalid()
            if (relation.kind == "refund_offset") {
                if (relation.isPrimary == jointRefund) invalid()
                val expense = if (jointRefund) peer.amount else item.amount
                val refund = if (jointRefund) item.amount else peer.amount
                if (!expense.startsWith("-") || refund.startsWith("-") || mixed && debit("-$refund") != debit(expense)) invalid()
            }
        }
        if (relation.kind == "payment_mirror") {
            if (peer.currency != item.currency || peer.accountId != detail.accountId) invalid()
            if (jointRefund) {
                if (!together || relation.mergedRefund != null || debit("-${item.amount}") != debit("-${peer.amount}")) invalid()
            } else if (item.recordType != "consumption" || debit(item.amount) != debit(peer.amount)) invalid()
        }
        relation.mergedRefund?.let { saved ->
            val existing = listOf(saved.expense, saved.refund)
            if (saved.relationId.isBlank() || peer.accountId != detail.accountId || peer.currency != item.currency ||
                saved.refund.rowRef != null || saved.refund.transactionId.isNullOrBlank() ||
                saved.expense.transactionId == saved.refund.transactionId ||
                existing.any { (it.rowRef == null) == (it.transactionId == null) ||
                    it.rowRef?.isBlank() == true || it.transactionId?.isBlank() == true ||
                    it.accountId != detail.accountId || it.currency != item.currency || it.occurredAt.isBlank() ||
                    it.foldedSource != null }) invalid()
            val expected = debit(saved.expense.amount)
            if (debit("-${saved.refund.amount}") != expected) invalid()
            when {
                relation.kind == "payment_mirror" && relation.action == "defer" -> {
                    val updated = item.isUpdate && saved.expense.rowRef == item.rowRef &&
                        expected == debit(item.amount) && saved.expense.occurredAt == item.occurredAt
                    if (peer != saved.expense && !updated || peer.transactionId == saved.refund.transactionId) invalid()
                }
                relation.kind == "refund_offset" && relation.action == "accept" -> {
                    val expense = if (relation.isPrimary) item.amount else peer.amount
                    val refund = if (relation.isPrimary) peer.amount else item.amount
                    if (saved.expense.rowRef != null || existing.any { it.transactionId == peer.transactionId } ||
                        debit(expense) != expected || debit("-$refund") != expected) invalid()
                }
                else -> invalid()
            }
        }
        when (relation.action) {
            "defer" -> if (!pending) invalid()
            "accept" -> {
                if (item.anticipatedState != "posted" || item.confirmationStatus != "confirmed" && !mixed) invalid()
                when (relation.kind) {
                    "refund_offset" -> if (item.statisticsEligible || !item.isUpdate && item.netAmount != "0") invalid()
                    "payment_mirror" -> if (!item.isUpdate && item.netAmount?.startsWith("-") != true ||
                        item.statisticsEligible != (peer.foldedSource != null)) invalid()
                    else -> invalid()
                }
            }
            else -> invalid()
        }
        peer.foldedSource?.let { source ->
            val bankWithRefund = mixed && relation.kind == "payment_mirror"
            if (relation.action != "accept" || item.netAmount == null || !relation.isPrimary && !bankWithRefund || peer.rowRef == null ||
                source.editRef.isBlank() || source.editRef == detail.entry.editRef || source.sourcePayload.isEmpty() ||
                source.sourcePayload.values.any { (it as? JsonPrimitive)?.isString != true }) invalid()
        }
        if (relation.suggestionId.isBlank() ||
            relation.kind !in setOf("transfer_pair", "refund_offset", "payment_mirror") ||
            (peer.rowRef == null) == (peer.transactionId == null) ||
            peer.rowRef?.isBlank() == true || peer.rowRef == item.rowRef ||
            peer.transactionId?.isBlank() == true || peer.accountId.isBlank() ||
            peer.currency.isBlank() || !moneyPattern.matches(peer.amount) || peer.occurredAt.isBlank()) invalid()
    }
    val editable = detail.entry.editableFields
    if (editable.size != editable.toSet().size || editable.any {
        it !in com.finance.tracker.business.domain.commonCashFields
    }) invalid()
    val posted = item.anticipatedState == "posted"
    val action = when {
        !posted -> "save_draft"
        !item.isUpdate -> "create_posted"
        "source_update_pending" in item.issueCodes -> "defer_update"
        else -> "update_posted"
    }
    if (detail.changes.isNotEmpty() != item.isUpdate ||
        item.isUpdate && (editable.isNotEmpty() || detail.editableFields.isNotEmpty()) ||
        detail.changes.distinctBy { it.field to it.sourceField }.size != detail.changes.size ||
        detail.changes.any { change ->
            change.before == change.after || when (change.field) {
                "note", "counterparty", "counterparty_account" -> change.sourceField != null
                "source_payload" -> change.sourceField.isNullOrBlank()
                else -> true
            }
        }) invalid()
    if (detail.sessionId != input.sessionId || detail.planId != input.planId ||
        input.sessionId.isBlank() || input.planId.isBlank() || input.previewItemId != item.previewItemId ||
        detail.entry.categoryId != item.categoryId ||
        detail.entry.editRef.isBlank() || detail.entry.note != item.note || detail.entry.counterparty != item.counterparty ||
        detail.allowedActions.distinct().size != detail.allowedActions.size ||
        detail.allowedActions.any { it != "apply" && it != "defer" } ||
        detail.sourceType.isBlank() || detail.sourcePayload.isEmpty() ||
        detail.sourcePayload.values.any { (it as? JsonPrimitive)?.isString != true } ||
        detail.plannedAction != action ||
        posted && detail.components.isEmpty()) invalid()
    val single = detail.components.singleOrNull()
    if (detail.accountId != single?.accountId || single != null && single.amount != item.amount) invalid()
    if (detail.editableFields.isNotEmpty() && (detail.editableFields != listOf("components") ||
        detail.components.size < 2 || detail.allowedActions.isEmpty())) invalid()
    val partialSource = detail.sourceType == "alipay" && detail.components.size > 1 &&
        detail.components.any { it.sourceAccountRef != null }
    for ((ordinal, part) in detail.components.withIndex()) {
        if (part.ordinal != ordinal) invalid()
        if ((part.sourceAccountRef?.isBlank() ?: !partialSource) || part.currency != item.currency ||
            part.accountId?.isBlank() == true || part.amount?.let { !moneyPattern.matches(it) } == true ||
            posted && (part.accountId == null || part.amount == null)) invalid()
    }
    return detail
}
