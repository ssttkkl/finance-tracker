package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashMutationReceiptDto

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
