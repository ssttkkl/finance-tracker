package com.finance.tracker.business.contracts

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val LEDGER_ASSISTANT_CONTEXT_VERSION = 1
const val LEDGER_ASSISTANT_HISTORY_TOOL = "read_tool_result"
const val LEDGER_ASSISTANT_PROVIDER_OVERFLOW = "assistant_provider_context_overflow"
const val LEDGER_ASSISTANT_HISTORY_BYTES = 480 * 1024

@Serializable
data class LedgerAssistantContextPolicy(
    val maxHistoryBytes: Int = LEDGER_ASSISTANT_HISTORY_BYTES,
    val triggerTokens: Int? = null,
    val retainTokens: Int? = null,
    val version: Int = LEDGER_ASSISTANT_CONTEXT_VERSION,
    val skillCapability: String? = null,
)

fun withoutRetiredLedgerAssistantToolCalls(wire: List<JsonObject>): List<JsonObject> = buildList {
    var removedCall: JsonElement? = null
    for (item in wire) {
        if (removedCall != null && item["tool_call_id"] == removedCall) {
            removedCall = null
            continue
        }
        val call = (item["tool_calls"] as? JsonArray)?.singleOrNull() as? JsonObject
        val name = (call?.get("function") as? JsonObject)?.get("name")
        if (name == JsonPrimitive(LEDGER_ASSISTANT_HISTORY_TOOL)) {
            removedCall = call?.get("id")
            val content = item["content"] as? JsonPrimitive
            if (content != null && content != JsonNull) add(JsonObject(item - "tool_calls"))
        } else {
            removedCall = null
            add(item)
        }
    }
}
