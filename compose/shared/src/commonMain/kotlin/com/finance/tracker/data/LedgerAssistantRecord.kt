package com.finance.tracker.data

import com.finance.tracker.business.domain.CashAmount
import com.finance.tracker.client.ClientPendingCommand
import com.finance.tracker.client.NewCashTransfer
import com.finance.tracker.client.freezeCashRecord
import com.finance.tracker.client.freezeCashTransfer
import com.finance.tracker.business.contracts.AccountReferenceDto
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

internal val assistantOrdinaryFields = setOf(
    "account_id", "currency", "record_subtype", "category_id", "counterparty",
    "counterparty_account", "counterparty_account_attrs",
)
internal val assistantTransferFields = setOf("from_account_id", "from_currency", "to_account_id", "to_currency", "to_amount")
private val commonFields = setOf("record_type", "amount", "occurred_at", "note")
private val supportedAccountAttributes = setOf("full", "tail", "masked", "reconstructed")

internal fun JsonObject.assistantRecordField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)

internal fun JsonObject.requiredAssistantField(key: String): String =
    requireNotNull(assistantRecordField(key)) { "assistant_required_field" }

private fun assistantMagnitude(field: String, positive: Boolean): String {
    require(Regex("[0-9]+(?:\\.[0-9]+)?").matches(field) && CashAmount.parseOrNull(field) != null &&
        (!positive || field.any { it in '1'..'9' })) { "assistant_invalid_amount" }
    return field
}

internal fun assistantAccountAttributes(fields: JsonObject): List<String>? =
    fields.assistantRecordField("counterparty_account_attrs")?.split(',')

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

internal fun assistantProposalAccounts(fields: JsonObject): List<Pair<String, String?>> {
    val kind = fields.requiredAssistantField("record_type")
    require(kind in setOf("consumption", "income", "transfer")) { "assistant_invalid_record_type" }
    val transfer = kind == "transfer"
    require(fields.keys.all { it in commonFields || it in if (transfer) assistantTransferFields else assistantOrdinaryFields } &&
        fields.values.all { it is JsonPrimitive && it.isString }) { "assistant_invalid_fields" }
    assistantMagnitude(fields.requiredAssistantField("amount"), positive = transfer)
    if ("occurred_at" in fields) Instant.parse(fields.requiredAssistantField("occurred_at"))
    if (!transfer) require(assistantAccountAttributes(fields).orEmpty().all { it in supportedAccountAttributes })
    fields.assistantRecordField("to_amount")?.let { assistantMagnitude(it, positive = true) }
    val accounts = if (transfer) listOf("from_account_id" to "from_currency", "to_account_id" to "to_currency")
        else listOf("account_id" to "currency")
    return accounts.mapNotNull { (accountKey, currencyKey) ->
        val currency = fields.assistantRecordField(currencyKey)?.also {
            require(Regex("[A-Z]{3}").matches(it)) { "assistant_currency_unavailable" }
        }
        fields.assistantRecordField(accountKey)?.let { it to currency }
    }
}

internal fun freezeAssistantRecord(fields: JsonObject, accounts: List<AccountReferenceDto>, key: String): ClientPendingCommand {
    assistantProposalAccounts(fields)
    val time = Instant.parse(fields.requiredAssistantField("occurred_at"))
    fun account(id: String, currency: String): AccountReferenceDto {
        val account = accounts.singleOrNull { it.active && it.id.toString() == id }
            ?: throw IllegalArgumentException("assistant_account_unavailable")
        require(currency in account.currencies.orEmpty()) { "assistant_currency_unavailable" }
        return account
    }
    if (fields.assistantRecordField("record_type") != "transfer") {
        val input = draftInput(fields).copy(occurredAt = time.toString())
        require(validateAssistantCounterpartyAccount(input.counterpartyAccount, input.counterpartyAccountAttributes.orEmpty())) {
            "assistant_invalid_account_attributes"
        }
        return freezeCashRecord(input, account(input.accountId, input.currency).name, key)
    }
    val fromId = fields.requiredAssistantField("from_account_id")
    val toId = fields.requiredAssistantField("to_account_id")
    val fromCurrency = fields.requiredAssistantField("from_currency")
    val toCurrency = fields.requiredAssistantField("to_currency")
    require(fromId != toId || fromCurrency != toCurrency) { "assistant_account_unavailable" }
    val utc = time.toString()
    val transfer = NewCashTransfer(
        fromId, toId, fields.requiredAssistantField("amount"), fromCurrency, toCurrency,
        utc.substringBefore('T'), utc.substringAfter('T').removeSuffix("Z"),
        if (fromCurrency != toCurrency) fields.requiredAssistantField("to_amount") else null,
        fields.assistantRecordField("note"),
    )
    return freezeCashTransfer(transfer, account(fromId, fromCurrency).name, account(toId, toCurrency).name, key)
}
