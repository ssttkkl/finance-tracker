package com.finance.tracker.business.domain

import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Freeze a completed, exclusively computed plan without changing its values or raw JSON number kinds. */
fun freezeLocalCashImportPreviewPlan(value: Map<String, Any?>): JsonObject = freezeLocalCashImportPreviewPlan(value, null)

internal fun freezeLocalCashImportPreviewPlan(value: Map<String, Any?>, workspace: CashImportReviewWorkspace?): JsonObject =
    freezeLocalCashImportPreviewPlan(value, workspace, owner = null)

internal fun freezeOwnedLocalCashImportPreviewPlan(
    plan: MutableMap<String, Any?>, workspace: CashImportReviewWorkspace,
): JsonObject {
    val frozen = freezeLocalCashImportPreviewPlan(plan, workspace, owner = plan)
    plan.keys.retainAll(setOf("can_commit", "operations", "relation_groups", "invalidated_relation_choices",
        "relation_choice_generations", "entry_targets"))
    return frozen
}

private fun freezeLocalCashImportPreviewPlan(
    value: Map<String, Any?>, workspace: CashImportReviewWorkspace?, owner: MutableMap<String, Any?>?,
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
            val stored = workspace != null && path.size == 1 && path.single() in storedReviewArrays
            when {
                owner != null && path == listOf("operations") -> {
                    @Suppress("UNCHECKED_CAST")
                    val slots = value as MutableList<Any?>
                    val retained = ArrayList<Any?>(slots.size)
                    for (index in slots.indices) {
                        val row = slots[index]
                        val frozen = encode(row, itemPath)
                        retained.add(retainCashReviewOperationIdentity(row))
                        slots[index] = frozen
                    }
                    owner["operations"] = retained
                    JsonArray(OwnedFrozenReviewOperations(slots))
                }
                stored -> JsonArray(checkNotNull(workspace).storeList(value.asSequence().map { encode(it, itemPath) }))
                else -> JsonArray(buildList(value.size) { for (item in value) add(encode(item, itemPath)) })
            }
        }
        is Map<*, *> -> {
            if (workspace != null && path.size == 1 && path.single() in storedReviewObjects) {
                val keys = value.keys.map { it as? String ?: throw InvalidCashValue() }.sortedWith(::pythonStringOrder)
                val stored = workspace.storeList(keys.asSequence().map { name ->
                    name.encodeToByteArray(throwOnInvalidSequence = true)
                    val frozen = encode(value[name], path + name)
                    if (owner != null && path.single() == "item_details") (value as MutableMap<*, *>).remove(name)
                    frozen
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

private fun retainCashReviewOperationIdentity(raw: Any?): Any? {
    val row = raw as? Map<*, *> ?: return raw
    val values = row["values"]
    return mapOf("occurrence_key" to row["occurrence_key"], "transaction_id" to row["transaction_id"],
        "values" to if (values is Map<*, *>) mapOf("record_id" to values["record_id"]) else values)
}

private class OwnedFrozenReviewOperations(private val slots: List<Any?>) : AbstractList<JsonElement>() {
    override val size get() = slots.size
    override fun get(index: Int) = slots[index] as JsonElement
    override fun iterator(): Iterator<JsonElement> = OwnedFrozenReviewIterator(super.iterator())
}

private class OwnedFrozenReviewIterator(private val values: Iterator<JsonElement>) : Iterator<JsonElement> by values

internal fun JsonArray.isOwnedReviewOperations(): Boolean = iterator() is OwnedFrozenReviewIterator
