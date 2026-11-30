package com.finance.tracker.business.domain

import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Freeze a completed, exclusively computed plan without changing its values or raw JSON number kinds. */
fun freezeLocalCashImportPreviewPlan(value: Map<String, Any?>): JsonObject = freezeLocalCashImportPreviewPlan(value, null)

internal fun freezeLocalCashImportPreviewPlan(
    value: Map<String, Any?>,
    workspace: CashImportReviewWorkspace?,
    ownedOperations: OwnedReviewOperations? = null,
): JsonObject {
    fun count(value: Any?, nullable: Boolean = false): Any? {
        if ((value == null || value == JsonNull) && nullable) return null
        val exact = localCashIntegerText(value)
        val number = if (exact != null) exact.toIntOrNull() else (value as? Number)?.toDouble()?.let {
            if (!it.isFinite() || it < 0 || it > Int.MAX_VALUE || it % 1.0 != 0.0) null else it.toInt()
        }
        if (number == null || number < 0) throw InvalidCashValue()
        return SourceJsonInteger(number)
    }

    fun encode(value: Any?, path: List<String>): JsonElement = when (value) {
        is CashAmount -> encodeLocalCashValue(localCashStoredDecimalText(value.toString()))
        is CashDecimalLiteral -> encodeLocalCashValue(localCashStoredDecimalText(value.text))
        is Instant -> encodeLocalCashValue(formatPythonCashTimestamp(value))
        is JsonPrimitive -> {
            if (value != JsonNull && !value.isString && value.booleanOrNull == null && !localCashInteger.matches(value.content) &&
                value.doubleOrNull?.isFinite() != true) throw InvalidCashValue()
            encodeLocalCashValue(value)
        }
        is Number -> {
            if (!value.toDouble().isFinite()) throw InvalidCashValue()
            encodeLocalCashValue(value)
        }
        is List<*> -> {
            val itemPath = path + "[]"
            if (ownedOperations != null && ownedOperations.owns(value)) {
                JsonArray(ownedOperations.freeze { encode(it, itemPath) })
            } else {
                val stored = workspace != null && path.size == 1 && path.single() in storedReviewArrays
                JsonArray(if (stored) checkNotNull(workspace).storeList(value.asSequence().map { encode(it, itemPath) })
                    else buildList(value.size) { for (item in value) add(encode(item, itemPath)) })
            }
        }
        is Map<*, *> -> {
            if (workspace != null && path.size == 1 && path.single() in storedReviewObjects) {
                val keys = value.keys.map { it as? String ?: throw InvalidCashValue() }.sortedWith(::pythonStringOrder)
                val stored = workspace.storeList(keys.asSequence().map { name ->
                    name.encodeToByteArray(throwOnInvalidSequence = true)
                    encode(value[name], path + name)
                })
                JsonObject(lazyReviewMap(keys, stored::get))
            } else encodeLocalCashObject(value) { name, item ->
            val normalized = when {
                path == listOf("summary") -> count(item)
                path == listOf("file_results", "[]") && name == "recognized_row_count" -> count(item, true)
                path == listOf("file_results", "[]", "diagnostic") && name == "total_locations" -> count(item)
                path == listOf("file_results", "[]", "diagnostic", "locations", "[]") && name == "row_number" -> count(item, true)
                else -> item
            }
                encode(normalized, path + name)
            }
        }
        else -> encodeLocalCashValue(value)
    }
    return encode(value, emptyList()).jsonObject
}

internal val storedReviewArrays = setOf("items", "monthly_source", "processing_details", "row_decisions")
internal val storedReviewObjects = setOf("item_details", "detail_values")

internal class OwnedReviewOperations(private val live: MutableList<MutableMap<String, Any?>>) {
    private val retained = ArrayList<Map<String, Any?>>(live.size)
    private var freezingStarted = false
    val history: List<Map<String, Any?>> get() = retained

    fun owns(value: List<*>): Boolean = value === live

    fun freeze(encode: (Map<String, Any?>) -> JsonElement): List<JsonElement> {
        check(!freezingStarted)
        freezingStarted = true
        val consumed = linkedMapOf<String, Any?>()
        return buildList(live.size) {
            for (index in live.indices) {
                val operation = live[index]
                add(encode(operation))
                val values = operation["values"] as? Map<*, *>
                retained += mapOf("occurrence_key" to operation["occurrence_key"], "transaction_id" to operation["transaction_id"],
                    "values" to if (values == null) operation["values"] else mapOf("record_id" to values["record_id"]))
                live[index] = consumed
            }
        }
    }
}
