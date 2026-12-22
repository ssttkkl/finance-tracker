package com.finance.tracker.domain

internal val assistantOrdinaryFields = setOf(
    "account_id", "currency", "record_subtype", "category_id", "counterparty",
    "counterparty_account", "counterparty_account_attrs",
)
internal val assistantTransferFields = setOf("from_account_id", "from_currency", "to_account_id", "to_currency", "to_amount")

internal fun validateAssistantCounterpartyAccount(account: String?, format: List<String>): Boolean {
    val text = account.orEmpty().trim()
    if (text.isEmpty()) return format.isEmpty()
    val masked = '*' in text || '＊' in text
    return when (format.singleOrNull()) {
        "tail" -> text.length == 4 && text.all { it in '0'..'9' }
        "masked" -> masked
        "full" -> !masked && (text.length > 4 || text.any { it !in '0'..'9' })
        else -> false
    }
}
