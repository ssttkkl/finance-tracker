package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException

internal fun onlineImportRepository(
    operations: CashBusinessOperations,
    bind: ((Session) -> CashImportLifecycleRepository)? = null,
): CashImportLifecycleRepository =
    OnlineAccountRepository(OnlineImportWorkflow(operations, OnlineImportPreparation(operations)), operations, bind)

private class OnlineImportWorkflow(
    private val operations: CashBusinessOperations,
    private val preparation: OnlineImportPreparation,
) : CashImportWorkflow, CashImportPreparation by preparation {
    override val requiresResolutionBeforeRetry = true

    private suspend fun <T> request(write: Boolean = false, action: suspend FinanceApiClient.() -> T): T =
        try {
            operations.run(write) { client, _ -> client.action() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw failure.toDomainFailure()
        }

    override suspend fun confirm(planId: String, revision: Long, idempotencyKey: String): ImportReceipt {
        val (session, _) = preparation.reference(planId)
        return confirmInSession(session, ImportFrozenCommand(planId, revision, idempotencyKey), {}, {}, {})
    }

    override suspend fun confirmInSession(
        sessionId: String, command: ImportFrozenCommand, onStatus: suspend (CashImportConfirmation) -> Unit,
        onStage: suspend (ImportWorkStage) -> Unit, onCommitted: suspend (ImportReceipt) -> Unit,
    ): ImportReceipt {
        onStage(ImportWorkStage.SUBMITTING)
        val saved = request(true) { confirmOnlineImport(sessionId, command) }
        onStage(ImportWorkStage.REFRESHING)
        val receipt = request { openOnlineImportResult(saved).receipt }
        onCommitted(receipt)
        return receipt
    }

    override suspend fun resolve(planId: String, idempotencyKey: String): ImportResolveResult {
        val (session, revision) = preparation.reference(planId)
        return resolveInSession(session, ImportFrozenCommand(planId, revision, idempotencyKey)) {}
    }

    override suspend fun resolveInSession(
        sessionId: String, command: ImportFrozenCommand, onCommitted: suspend (ImportReceipt) -> Unit,
    ): ImportResolveResult {
        val result = request { resolveOnlineImport(sessionId, command) }
        val receipt = result.receipt?.let { request { openOnlineImportResult(it).receipt } }
        if (receipt != null) onCommitted(receipt)
        return ImportResolveResult(if (result.status == "retryable") "retry_original" else result.status, receipt)
    }

    override suspend fun receipt(receiptId: String) = request {
        openOnlineImportResult(onlineImportReceipt(receiptId)).receipt
    }

    override suspend fun receiptByKey(key: String) = request {
        openOnlineImportResult(onlineImportReceiptByKey(key)).receipt
    }

    override suspend fun results(receiptId: String, kind: ImportResultKind, after: String, limit: Int) =
        request { onlineImportResults(receiptId, kind, after, limit) }
}
