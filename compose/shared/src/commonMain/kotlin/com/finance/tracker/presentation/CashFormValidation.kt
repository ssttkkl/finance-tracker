package com.finance.tracker.presentation

import com.finance.tracker.business.domain.CashAmount
import com.finance.tracker.core.instantForLocalDateTime
import com.finance.tracker.domain.Account
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput
import com.finance.tracker.domain.isExactDecimalString

data class CashFormError(val field: String, val messageKey: String, val allocationOrdinal: Int? = null, val transferAmountField: String? = null)

private fun amountError(value: String, positive: Boolean): String? {
    val amount = value.removePrefix("+")
    if (amount.isEmpty()) return "cash_amount_required"
    if (!Regex("\\d+(?:\\.\\d+)?").matches(amount) || positive && amount.none { it in '1'..'9' }) {
        return "invalid_amount"
    }
    return if (CashAmount.parseOrNull(amount) == null) "cash_amount_out_of_range" else null
}

/** 把金额错误码换成对应文案键：缺项与格式/范围错误分别是不同提示。 */
private fun amountMessage(value: String, positive: Boolean, malformed: String, outOfRange: String): String? =
    when (amountError(value, positive)) {
        null -> null
        "cash_amount_required" -> "cash_amount_required"
        "invalid_amount" -> malformed
        else -> outOfRange
    }

private fun signedAmountError(value: String): String? =
    if (!isExactDecimalString(value)) "copy_d9ea7affdf"
    else if (CashAmount.parseOrNull(value) == null) "cash_create_amount_out_of_range" else null

private fun currencyError(value: String, account: Account?): String? {
    if (!Regex("[A-Z]{3}").matches(value)) return "invalid_currency"
    if (account != null && value !in account.currencies.orEmpty()) return "invalid_currency"
    return null
}

private fun account(value: String, accounts: List<Account>): Account? =
    accounts.singleOrNull { it.id.toString() == value && it.active }

internal fun validateCashOrdinaryCreation(input: CashOrdinaryInput, accounts: List<Account>, timeZoneId: String): List<CashFormError> {
    val values = input.values
    val errors = mutableListOf<CashFormError>()
    amountMessage(values["amount"].orEmpty(), positive = false, "copy_d9ea7affdf", "cash_create_amount_out_of_range")?.let {
        errors += CashFormError("amount", it)
    }
    val account = account(values["account_id"].orEmpty(), accounts)
    currencyError(values["currency"].orEmpty(), account)?.let { errors += CashFormError("currency", it) }
    if (account == null) errors += CashFormError("account_id", "invalid_account")
    if (cashInstantForLocalDateTime(values["occurred_at"].orEmpty(), timeZoneId) == null) {
        errors += CashFormError("occurred_at", "invalid_datetime")
    }
    if (values["record_type"] !in setOf("consumption", "income")) {
        errors += CashFormError("record_type", "copy_245533bbc7")
    }
    return errors
}

internal fun validateCashTransferCreation(input: CashTransferInput, accounts: List<Account>, timeZoneId: String): List<CashFormError> {
    val errors = mutableListOf<CashFormError>()
    val from = account(input.fromAccountId, accounts)
    val to = account(input.toAccountId, accounts)
    if (from == null) errors += CashFormError("transfer", "invalid_account")
    if (to == null) errors += CashFormError("transfer", "invalid_account")
    if (from != null && to != null && from.id == to.id && input.fromCurrency == input.toCurrency) {
        errors += CashFormError("transfer", "invalid_account")
    }
    currencyError(input.fromCurrency, from)?.let { errors += CashFormError("transfer", it) }
    currencyError(input.toCurrency, to)?.let { errors += CashFormError("transfer", it) }
    amountMessage(input.amount, positive = true, "cash_create_invalid_amount", "cash_create_amount_out_of_range")?.let {
        errors += CashFormError("transfer", it, transferAmountField = "from-amount")
    }
    if (input.fromCurrency != input.toCurrency) {
        amountMessage(input.toAmount, positive = true, "cash_create_invalid_amount", "cash_create_amount_out_of_range")?.let {
            errors += CashFormError("transfer", it, transferAmountField = "to-amount")
        }
    }
    val investmentOnly = from?.type in setOf("security", "crypto") && to?.type in setOf("security", "crypto")
    val time = if (investmentOnly) instantForLocalDateTime(input.occurredAt, timeZoneId)
        else cashInstantForLocalDateTime(input.occurredAt, timeZoneId)
    if (time == null) errors += CashFormError("transfer", "invalid_datetime")
    return errors.distinct()
}

internal fun validateCashScalarChanges(changes: Map<String, String>, timeZoneId: String): List<CashFormError> {
    val errors = mutableListOf<CashFormError>()
    changes.forEach { (field, text) ->
        when (field) {
            "occurred_at" -> if (text.isNotEmpty() && cashInstantForLocalDateTime(text, timeZoneId) == null) {
                errors += CashFormError(field, "invalid_datetime")
            }
            "amount" -> if (text.isNotEmpty()) {
                signedAmountError(text)?.let { errors += CashFormError(field, it) }
            }
            "currency" -> if (text.isNotEmpty()) {
                currencyError(text, null)?.let { errors += CashFormError(field, it) }
            }
            "cash_granularity" -> if (text !in setOf("atomic", "aggregate")) {
                errors += CashFormError(field, "copy_245533bbc7")
            }
        }
    }
    return errors
}

internal fun CashDraftAllocation.amountError(): String? = amount.takeIf(String::isNotEmpty)?.let(::signedAmountError)

internal fun validateCashAllocation(parts: List<CashDraftAllocation>): CashFormError? {
    for (part in parts) {
        part.amountError()?.let { return CashFormError("components", it, allocationOrdinal = part.ordinal) }
        if (part.currency.isNotEmpty() && !Regex("[A-Z]{3}").matches(part.currency)) {
            return CashFormError("components", "cash_import_invalid_allocation")
        }
    }
    return null
}

internal fun validateCashTransferSides(outgoing: Map<String, String>, incoming: Map<String, String>, timeZoneId: String): List<CashFormError> {
    val errors = mutableListOf<CashFormError>()
    for (side in listOf(outgoing, incoming)) {
        amountMessage(side["amount"].orEmpty(), positive = true, "cash_create_invalid_amount", "cash_create_amount_out_of_range")?.let {
            errors += CashFormError("transfer", it)
        }
        if (side["account_id"].isNullOrEmpty()) errors += CashFormError("transfer", "invalid_account")
        currencyError(side["currency"].orEmpty(), null)?.let { errors += CashFormError("transfer", it) }
        if (cashInstantForLocalDateTime(side["occurred_at"].orEmpty(), timeZoneId) == null) {
            errors += CashFormError("transfer", "invalid_datetime")
        }
    }
    return errors.distinctBy { it.field to it.messageKey }
}
