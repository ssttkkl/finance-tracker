package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.CashMutationResultDto
import com.finance.tracker.business.contracts.CashMutationResultPageDto
import io.ktor.http.HttpMethod
import com.finance.tracker.business.domain.validateImportResultPage
import com.finance.tracker.business.domain.validateImportResultItems

internal data class ResultContinuation(val count: Int, val next: String?)

internal suspend fun collectImportResultPages(receipt: CashMutationReceiptDto,
    read: suspend (kind: String, after: String, remaining: Int) -> ResultContinuation) {
    validateCashWriteSetReceipt(receipt)
    val identities = checkNotNull(receipt.writeSetResult)
    for ((kind, expected) in listOf("rows" to identities.transactions.size, "relations" to identities.relations.size)) {
        var remaining = expected
        var after = "0"
        while (remaining > 0) {
            val page = read(kind, after, remaining)
            remaining -= page.count
            after = page.next ?: break
        }
        check(remaining == 0) { "cash_import_result_items_invalid" }
    }
}

internal suspend fun FinanceApiClient.readCashImportResultPage(workspace: String, receiptId: String, kind: String,
    after: String, credentials: ApiCredentialSnapshot, checkActive: suspend () -> Unit): String {
    val path = appendQuery("/api/v1/cash-import/write-set/receipt/${encodePathSegment(receiptId)}/$kind",
        listOf("workspace_id" to workspace, "after" to after, "limit" to "200"))
    val text = boundedCashImportRequest {
        request<String>(HttpMethod.Get, path, clearUnauthorizedToken = false, credentials = credentials,
            preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true, browserJson = true,
            beforeSend = checkActive, decodeResponse = { it })
    }
    checkActive()
    return text
}

internal suspend fun FinanceApiClient.readCashImportResultItems(workspaceId: String, receipt: CashMutationReceiptDto,
    credentials: ApiCredentialSnapshot, checkActive: suspend () -> Unit): List<CashMutationResultDto> {
    val items = mutableListOf<CashMutationResultDto>()
    collectImportResultPages(receipt) { kind, after, remaining ->
        val text = readCashImportResultPage(workspaceId, receipt.receiptId, kind, after, credentials, checkActive)
        val page = apiJson.decodeFromString<CashMutationResultPageDto>(text)
        validateImportResultPage(page, kind, after, remaining)
        items += page.items
        ResultContinuation(page.items.size, page.nextAfter)
    }
    validateImportResultItems(receipt, items)
    return items
}
