package com.finance.tracker.data

import com.finance.tracker.domain.LedgerAssistantToolStatus
import com.finance.tracker.domain.assistantOrdinaryFields
import com.finance.tracker.domain.assistantTransferFields
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal data class LedgerAssistantToolTrace(
    val tool: String,
    val parameters: JsonObject,
    val status: LedgerAssistantToolStatus,
    val result: JsonObject? = null,
    val draftId: String? = null,
) {
    override fun toString(): String = "LedgerAssistantToolTrace(status=$status)"
}

private val ledgerDraftParameters = assistantOrdinaryFields + assistantTransferFields +
    setOf("amount", "occurred_at", "record_type", "note")

internal fun ledgerAssistantTraceParameters(tool: String, fields: JsonObject?): JsonObject {
    val allowed = when (tool) {
        "read_skill" -> setOf("skill_id", "resource")
        "run_script" -> setOf("code", "skill_id", "resource")
        else -> emptySet()
    }
    return JsonObject(fields.orEmpty().filter { (key, value) -> key in allowed && value is JsonPrimitive })
}

internal fun ledgerAssistantTraceResult(tool: String, output: JsonObject): JsonObject? {
    val allowed = when (tool) {
        "read_skill" -> setOf("error", "skill_id", "version", "resource")
        "run_script" -> setOf("error")
        "send_file" -> setOf("error", "name", "content_type", "bytes")
        else -> return null
    }
    return buildJsonObject {
        output.filterKeys { it in allowed }.forEach { (name, value) -> put(name, value) }
        val files = output["files"] as? JsonArray
        if (files != null) put("files", JsonArray(files.filterIsInstance<JsonObject>().map {
            JsonObject(it.filterKeys { key -> key in setOf("name", "content_type", "bytes") })
        }))
    }
}

internal fun ledgerAssistantDraftParameters(fields: JsonObject) =
    fields.filter { (name, value) -> name in ledgerDraftParameters && value is JsonPrimitive }
