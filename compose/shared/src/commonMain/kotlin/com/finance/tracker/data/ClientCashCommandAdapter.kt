package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.CashCreationReceiptDto
import com.finance.tracker.business.contracts.CashImportCommitOutcomeDto
import com.finance.tracker.client.ClientNetworkUnavailable
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.ClientPendingCommand
import com.finance.tracker.client.executeCashCommand
import io.ktor.http.HttpMethod

internal suspend fun FinanceApiClient.executeFixedCashCommand(
    command: ClientPendingCommand, lookupFirst: Boolean = false,
): CashMutationReceiptDto = executeCashCommand(command, lookupFirst,
    findReceipt = { originalKey ->
        commandRequest {
            try {
                if (command.kind in setOf("cash_create_manual", "cash_create_transfer")) {
                    request<CashCreationReceiptDto>(HttpMethod.Get, receiptLookupPath(originalKey),
                        preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true).checkedReceipt()
                } else readCashMutationReceiptByKey(originalKey)
            } catch (failure: ApiFailure) {
                if (failure.status == 404 && failure.code == "receipt_not_found") null
                else if (failure.status in setOf(401, 403)) throw ApiFailure(failure.code, failure.status, failure.receiptId,
                    "unknown", failure.diagnostic, failure).also { it.rejectedToken = failure.rejectedToken }
                else throw failure
            }
        }
    },
    submit = { original ->
        commandRequest {
            val headers = buildMap {
                put("Idempotency-Key", original.id)
                if (original.accountIds.isNotEmpty()) put("X-FT-Account-IDs", original.accountIds.joinToString(","))
            }
            if (original.kind in setOf("cash_create_manual", "cash_create_transfer")) {
                request<CashCreationReceiptDto>(HttpMethod.parse(original.method), original.path, FrozenJsonBody(original.body),
                    extraHeaders = headers, preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true).checkedReceipt()
            } else request<CashMutationReceiptDto>(HttpMethod.parse(original.method), original.path, FrozenJsonBody(original.body),
                extraHeaders = headers, preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true)
        }
    }).receipt

private fun CashCreationReceiptDto.checkedReceipt(): CashMutationReceiptDto {
    val valid = when (status) {
        "success" -> commitOutcome == null && (retainedTransactionId?.toLongOrNull() ?: 0) > 0
        "failed" -> retainedTransactionId == null && commitOutcome != null
        else -> false
    }
    if (!valid || (ledgerSeq.toLongOrNull() ?: -1) < 0 || createdAt.isBlank()) {
        throw ClientOperationFailure("protocol_error", commitState = "unknown")
    }
    return CashMutationReceiptDto(receiptId = receiptId, operationKind = operationKind, committed = committed,
        createdAt = createdAt, ledgerSeq = ledgerSeq, retainedTransactionId = retainedTransactionId, status = status,
        commitOutcome = commitOutcome?.let { CashImportCommitOutcomeDto(it.hasNewFailures, it.hasBusinessWrites, it.reasonCodes) })
}

private suspend fun <T> commandRequest(request: suspend () -> T): T = try {
    request()
} catch (failure: ApiFailure) {
    if (failure.status in setOf(401, 403)) throw failure
    val code = if (failure.status in 200..299) "protocol_error" else failure.code
    throw ClientOperationFailure(code, failure.status, failure, failure.commitState)
} catch (failure: FinanceTransportFailure) {
    throw ClientNetworkUnavailable(failure)
}
