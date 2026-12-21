package com.finance.tracker.client

import com.finance.tracker.business.contracts.ConfirmOnlineImportDto
import com.finance.tracker.business.contracts.OnlineImportReceiptDto
import com.finance.tracker.business.contracts.OnlineImportResolutionDto
import com.finance.tracker.business.contracts.OnlineReceiptRequestDto
import com.finance.tracker.business.contracts.OnlineResultsRequestDto
import com.finance.tracker.business.contracts.OnlineResultsPageDto

private fun invalid(): Nothing = throw ClientOperationFailure("protocol_error")

private fun OnlineImportReceiptDto.validate() {
    val written = commitOutcome.hasBusinessWrites
    if (written != (postedCount > 0 || draftCount > 0 || updatedCount > 0 || deferredCount > 0) || commitOutcome.hasNewFailures ||
        commitOutcome.reasonCodes.isNotEmpty()) invalid()
    when (status) {
        "completed" -> if (!written || skippedCount != 0) invalid()
        "no_changes" -> if (written || skippedCount != 0) invalid()
        "failed" -> if (written || duplicateCount != 0 || skippedCount == 0) invalid()
        "partial" -> if ((!written && duplicateCount == 0) || skippedCount == 0) invalid()
        else -> invalid()
    }
    if (!committed || operationKind != "import_confirm" || sessionId.isBlank() ||
        receiptId.isBlank() || planId.isBlank() || createdAt.isBlank() || sessionRevision < 2 ||
        ledgerSeq.toLongOrNull()?.let { it >= 0 && it.toString() == ledgerSeq } != true ||
        minOf(postedCount, draftCount, duplicateCount, skippedCount, updatedCount, deferredCount) < 0) invalid()
}

internal fun readSavedImportReceipt(input: OnlineReceiptRequestDto, response: ClientHttpResponse): OnlineImportReceiptDto {
    val receipt = readClientResponse(OnlineImportReceiptDto.serializer(), response)
    receipt.validate()
    if ((input.receiptId == null) == (input.idempotencyKey == null) ||
        input.idempotencyKey?.isBlank() == true ||
        input.receiptId?.let { it != receipt.receiptId } == true) invalid()
    return receipt
}

private fun OnlineImportReceiptDto.validate(input: ConfirmOnlineImportDto, resolving: Boolean) {
    validate()
    if (sessionId != input.sessionId) invalid()
    if (planId == input.planId) {
        if (sessionRevision != input.expectedSessionRevision) invalid()
    } else if (!resolving || sessionRevision <= input.expectedSessionRevision) invalid()
}

internal fun readImportReceipt(input: ConfirmOnlineImportDto, response: ClientHttpResponse): OnlineImportReceiptDto =
    readClientResponse(OnlineImportReceiptDto.serializer(), response).also { it.validate(input, false) }

internal fun readImportResolution(input: ConfirmOnlineImportDto, response: ClientHttpResponse): OnlineImportResolutionDto {
    val result = readClientResponse(OnlineImportResolutionDto.serializer(), response)
    when (result.status) {
        "committed" -> (result.receipt ?: invalid()).validate(input, true)
        "retryable", "not_committed" -> if (result.receipt != null) invalid()
        else -> invalid()
    }
    return result
}

internal fun readOnlineImportResults(input: OnlineResultsRequestDto, response: ClientHttpResponse): OnlineResultsPageDto {
    val page = readClientResponse(OnlineResultsPageDto.serializer(), response)
    var previous = input.after.toLongOrNull()?.takeIf { it >= 0 && it.toString() == input.after } ?: invalid()
    if (page.receiptId.isBlank() || page.receiptId != input.receiptId || page.resultKind != input.resultKind ||
        page.resultKind !in setOf("row", "relation") || input.limit !in 1..200 || page.items.size > input.limit ||
        page.projectionVersion < 0 || previous > 0 && page.items.isEmpty()) invalid()
    val targets = mutableSetOf<String>()
    val refs = mutableSetOf<String>()
    for (row in page.items) {
        previous = row.resultId.toLongOrNull()?.takeIf { it > previous && it.toString() == row.resultId } ?: invalid()
        if (row.itemRef.isBlank() || !refs.add(row.itemRef) || row.outcome.isBlank()) invalid()
        if (page.resultKind == "row") {
            when (row.outcome) {
                "draft", "posted", "updated", "deferred" -> {
                    val id = row.transactionId ?: invalid()
                    if (id.toLongOrNull()?.let { it > 0 && it.toString() == id } != true || !targets.add(id)) invalid()
                }
                "duplicate", "batch_duplicate", "skipped" -> if (row.transactionId != null) invalid()
                else -> invalid()
            }
        }
    }
    if (page.nextAfter != null && (page.items.size != input.limit || page.nextAfter != previous.toString())) invalid()
    for (ref in page.projectionRefs) {
        if (!targets.remove(ref.transactionId) || !ref.projectionId.startsWith("cash-entry:") ||
            ref.projectionId.substringAfter(':').isBlank()) invalid()
    }
    return page
}
