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

internal data class OnlineImportResultView(val receipt: ImportReceipt, val pendingFilters: CashFilters)

private fun OnlineImportReceiptDto.pendingFilters() =
    CashFilters(importReceiptId = receiptId, confirmationStatus = "pending", hideZeroAmount = false)

internal suspend fun FinanceApiClient.openOnlineImportResult(saved: OnlineImportReceiptDto): OnlineImportResultView {
    val filters = saved.pendingFilters()
    val page = onlineCashPage(CashPageRequestDto(filters.toDto(), getLocalTimeZoneId(), 1, startIndex = 0))
    val version = saved.ledgerSeq.toLongOrNull() ?: throw ApiFailure("protocol_error", 200)
    if (page.projectionVersion < version) throw ApiFailure("read_snapshot_changed", 409)
    val receipt = ImportReceipt(
        receiptId = saved.receiptId, planId = saved.planId, operationKind = saved.operationKind,
        committed = saved.committed, createdAt = saved.createdAt, status = saved.status,
        summary = mapOf(
            "created_posted" to saved.postedCount.toLong(), "saved_draft" to saved.draftCount.toLong(),
            "updated_posted" to saved.updatedCount.toLong(), "deferred_update" to saved.deferredCount.toLong(),
            "duplicate" to saved.duplicateCount.toLong(), "skipped" to saved.skippedCount.toLong(),
        ),
        needsAttentionCount = null, pendingItemCount = page.pendingItemCount,
        pendingRelationCount = checkNotNull(page.pendingRelationCount),
        projectionVersion = page.projectionVersion, retainedTransactionId = null,
        accountId = null, accountRevision = null, account = null,
        commitOutcome = saved.commitOutcome.let { ImportCommitOutcome(it.hasNewFailures, it.hasBusinessWrites, it.reasonCodes) },
        ledgerSeq = saved.ledgerSeq, importSessionId = saved.sessionId, importSessionRevision = saved.sessionRevision,
    )
    return OnlineImportResultView(receipt, filters)
}
