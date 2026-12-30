package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashPageRequestDto
import com.finance.tracker.business.contracts.ConfirmOnlineImportDto
import com.finance.tracker.core.getLocalTimeZoneId
import com.finance.tracker.business.contracts.OnlineImportReceiptDto
import com.finance.tracker.business.contracts.OnlineImportResolutionDto
import com.finance.tracker.business.contracts.OnlineResultsRequestDto
import com.finance.tracker.domain.*

private fun ImportFrozenCommand.request(sessionId: String): ConfirmOnlineImportDto {
    if (sessionId.isBlank() || planId.isBlank() || revision < 2 || idempotencyKey.isBlank()) {
        throw ApiFailure("import_recovery_invalid", 422)
    }
    return ConfirmOnlineImportDto(sessionId, planId, revision)
}

internal suspend fun FinanceApiClient.confirmOnlineImport(
    sessionId: String, command: ImportFrozenCommand,
): OnlineImportReceiptDto = planRequest { token, workspace ->
    confirmOnlineImport(token, workspace, command.idempotencyKey, command.request(sessionId))
}

internal suspend fun FinanceApiClient.resolveOnlineImport(
    sessionId: String, command: ImportFrozenCommand,
): OnlineImportResolutionDto = planRequest { token, workspace ->
    resolveOnlineImport(token, workspace, command.idempotencyKey, command.request(sessionId))
}

internal suspend fun FinanceApiClient.onlineImportResults(
    receiptId: String, kind: ImportResultKind, after: String, limit: Int,
): ImportResultPage {
    val request = OnlineResultsRequestDto(receiptId, kind.name.lowercase(), after, limit)
    val page = planRequest { token, workspace -> onlineImportResults(token, workspace, request) }
    return ImportResultPage(
        items = page.items.map {
            ImportResultItem(it.resultId, page.resultKind, it.itemRef, it.outcome, it.code,
                null, it.operationRef, it.transactionId, it.relationId, it.accountId)
        },
        nextAfter = page.nextAfter,
        projectionRefs = page.projectionRefs.map { ImportProjectionRef(it.transactionId, it.projectionId) },
        projectionVersion = page.projectionVersion,
    )
}

internal fun OnlineImportReceiptDto.savedImportReceipt(): ImportReceipt =
    ImportReceipt(
        receiptId = receiptId, planId = planId, operationKind = operationKind,
        committed = committed, createdAt = createdAt, status = status,
        summary = mapOf(
            "created_posted" to postedCount.toLong(), "saved_draft" to draftCount.toLong(),
            "updated_posted" to updatedCount.toLong(), "deferred_update" to deferredCount.toLong(),
            "duplicate" to duplicateCount.toLong(), "skipped" to skippedCount.toLong(),
        ),
        needsAttentionCount = null, pendingItemCount = null, projectionVersion = null, retainedTransactionId = null,
        accountId = null, accountRevision = null, account = null,
        commitOutcome = commitOutcome.let { ImportCommitOutcome(it.hasNewFailures, it.hasBusinessWrites, it.reasonCodes) },
        ledgerSeq = ledgerSeq, importSessionId = sessionId, importSessionRevision = sessionRevision,
    )

internal suspend fun FinanceApiClient.openOnlineImportResult(receipt: ImportReceipt): ImportReceipt {
    val version = receipt.ledgerSeq?.toLongOrNull() ?: throw ApiFailure("protocol_error", 200)
    val page = onlineCashPage(CashPageRequestDto(receipt.pendingCashFilters().toDto(), getLocalTimeZoneId(), 1, startIndex = 0))
    if (page.projectionVersion < version) throw ApiFailure("read_snapshot_changed", 409)
    return receipt.copy(pendingItemCount = page.pendingItemCount, pendingRelationCount = checkNotNull(page.pendingRelationCount),
        projectionVersion = page.projectionVersion)
}
