package com.finance.tracker.client

import com.finance.tracker.business.contracts.OnlineItemsPageDto
import com.finance.tracker.business.contracts.OnlineItemsRequestDto
import com.finance.tracker.business.contracts.OnlineProcessingPageDto
import com.finance.tracker.business.contracts.OnlineProcessingRequestDto
import com.finance.tracker.business.contracts.OnlinePlanSummaryDto
import com.finance.tracker.business.contracts.OnlineSummaryRequestDto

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
        if (item.previewItemId.isBlank() || !ids.add(item.previewItemId) || item.fileRef.isBlank() ||
            item.rowRef.isBlank() || !rows.add(item.rowRef) || item.amount.isBlank() || item.currency.isBlank() ||
            item.occurredAt.isBlank() || item.recordType.isBlank() ||
            item.confirmationStatus !in setOf("confirmed","pending") ||
            input.confirmationStatus != "all" && item.confirmationStatus != input.confirmationStatus ||
            item.anticipatedState !in setOf("posted","draft") ||
            item.anticipatedState == "draft" && (item.statisticsEligible ||
                item.confirmationStatus != "pending" || item.issueCodes.isEmpty())) invalid()
    }
    return page
}

internal fun readOnlineProcessing(input: OnlineProcessingRequestDto, response: ClientHttpResponse): OnlineProcessingPageDto {
    val page = readClientResponse(OnlineProcessingPageDto.serializer(), response)
    if (page.sessionId != input.sessionId || page.planId != input.planId ||
        page.sessionId.isBlank() || page.planId.isBlank()) invalid()
    checkWindow(null, input.cursor, input.limit, page.startIndex, page.totalCount, page.items.size, page.nextCursor)
    val refs = mutableSetOf<String>()
    for (row in page.items) {
        if (row.rowRef.isBlank() || !refs.add(row.rowRef) || row.fileRef.isBlank() ||
            row.plannedAction !in setOf("skip","duplicate","duplicate_in_batch") ||
            row.code.isBlank() || row.message.isBlank()) invalid()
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
