package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.LedgerCashEntryFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryMemberFactDto
import kotlinx.serialization.json.*

internal fun localCashEntrySnapshotDigest(entry: LedgerCashEntryFactDto, member: LedgerCashEntryMemberFactDto): String {
    fun stringList(value: JsonElement): JsonArray = JsonArray(value.jsonArray.map {
        require(it is JsonPrimitive && it.isString)
        JsonPrimitive(it.content)
    })
    fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.entries.sortedWith { a, b -> pythonStringOrder(a.key, b.key) }
            .associate { it.key to canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }
    val values = buildJsonObject {
        put("category_id", entry.categoryId?.let(::JsonPrimitive) ?: JsonNull); put("note", entry.note)
        put("counterparty", entry.counterparty); put("counterparty_account", entry.counterpartyAccount)
        put("counterparty_account_attrs", entry.counterpartyAccountAttrs)
    }
    val payload = JsonArray(listOf(values, stringList(entry.manualFields), JsonPrimitive(entry.identityTransactionId.toLong()),
        member.standaloneValues.jsonObject, stringList(member.standaloneManualFields)))
    return sha256Hex(canonical(payload).toString().encodeToByteArray(throwOnInvalidSequence = true))
}
