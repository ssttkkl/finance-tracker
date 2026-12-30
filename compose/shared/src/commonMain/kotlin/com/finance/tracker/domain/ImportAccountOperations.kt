package com.finance.tracker.domain

import com.finance.tracker.business.domain.pythonWhitespace

internal val ImportAccount.selectableForCash: Boolean
    get() = !deleted && active && type in setOf("cash", "loan", "lend")

private val currencyCode = Regex("[A-Za-z]{3}")

internal fun ImportAccount.missingCurrencies(required: List<String>): List<String> {
    if (required.size > 100) invalidCurrencies()
    return required.map { value ->
        val currency = value.trim { it.code in pythonWhitespace }
        if (!currencyCode.matches(currency)) invalidCurrencies()
        currency.uppercase()
    }.distinct().filterNot { it in currencies }
}

private fun invalidCurrencies(): Nothing =
    throw DomainFailure("account_payload_invalid", 422, FailureCategory.RECOVERABLE)

private val accountOperations = setOf("account_create", "account_update", "account_delete")
private val accountRefusals = setOf(
    "account_payload_invalid", "account_changed", "account_not_found", "account_in_use", "account_active",
    "account_name_unavailable", "workspace_role_insufficient",
)
private val batchRefusals = setOf("account_payload_invalid", "workspace_role_insufficient")

internal val DomainFailure.accountReceiptAbsent: Boolean
    get() = status == 404 && code == "receipt_not_found" && commitState == null && receiptId == null

// 后一次拒绝不能证明原操作没有生效。
internal fun DomainFailure.rejectsAccountWrite(firstAttempt: Boolean, batch: Boolean = false): Boolean {
    if (!firstAttempt || receiptId != null || category == FailureCategory.UNKNOWN) return false
    if (commitState != null) return commitState == "not_committed"
    return status in 400..499 && code in (if (batch) batchRefusals else accountRefusals)
}

internal fun ImportAccount.requireWriteResult(kind: String, expectedId: String?, previousRevision: Long?): ImportAccount {
    val id = accountId.toLongOrNull()
    check(kind in accountOperations && committed == true && !receiptId.isNullOrBlank() &&
        id != null && id > 0 && id.toString() == accountId && revision > 0 &&
        (kind == "account_delete") == deleted && (expectedId == null || accountId == expectedId) &&
        (previousRevision == null || revision - 1 == previousRevision)) { "account_result_invalid" }
    return this
}

internal fun ImportReceipt.requireAccountResult(kind: String?, expectedId: String?, previousRevision: Long?): ImportAccount {
    val result = checkNotNull(account) { "account_result_invalid" }
    check(committed && status == null && commitOutcome == null && planId == null &&
        (kind == null || operationKind == kind) && receiptId == result.receiptId &&
        accountId == result.accountId && accountRevision == result.revision) { "account_result_invalid" }
    return result.requireWriteResult(operationKind, expectedId, previousRevision)
}
