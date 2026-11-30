package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.NormalizedCashRowDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal class OwnedCashCaptureRows(rows: List<NormalizedCashRowDto>) : AbstractList<ParsedCashRow>() {
    private val positions = IntArray(rows.size)
    private val metadata = arrayOfNulls<RowMetadata>(rows.size)
    private val fields = arrayOfNulls<Map<String, Any?>>(rows.size)
    private val explanations = arrayOfNulls<Map<String, Any?>>(rows.size)

    init {
        val objects = CashObjectBuilder()
        rows.forEachIndexed { index, row ->
            positions[index] = row.position
            metadata[index] = RowMetadata(row.paymentMethod, row.providerId, immutableCashList(row.issueCodes),
                row.errorCode, row.disposition, row.sourceAccountIdentifier, row.documentPosition)
            fields[index] = row.fields?.let(objects::decodeObject)
            explanations[index] = objects.decodeObject(row.sourceExplanation)
        }
    }

    override val size: Int get() = positions.size

    override fun get(index: Int): ParsedCashRow {
        val row = checkNotNull(metadata[index])
        return ParsedCashRow(positions[index], fields[index], row.paymentMethod, row.providerId, row.issueCodes,
            row.errorCode, row.disposition, row.sourceAccountIdentifier, row.documentPosition, checkNotNull(explanations[index]))
    }

    private data class RowMetadata(
        val paymentMethod: String,
        val providerId: String?,
        val issueCodes: List<String>,
        val errorCode: String?,
        val disposition: String,
        val sourceAccountIdentifier: String?,
        val documentPosition: String?,
    )
}

private fun <T> immutableCashList(items: List<T>): List<T> =
    if (items.isEmpty()) emptyList() else OwnedCashList(Array<Any?>(items.size) { items[it] })

private class OwnedCashList<T>(private val items: Array<Any?>) : AbstractList<T>() {
    override val size: Int get() = items.size

    @Suppress("UNCHECKED_CAST")
    override fun get(index: Int): T = items[index] as T
}

private class CashObjectBuilder {
    private val shapes = CashObjectShapes()

    private fun decode(value: JsonElement): Any? = when (value) {
        is JsonObject -> decodeObject(value)
        is JsonArray -> OwnedCashList<Any?>(Array(value.size) { index -> decode(value[index]) })
        else -> decodeLocalCashValue(value)
    }

    fun decodeObject(value: JsonObject): Map<String, Any?> {
        if (value.isEmpty()) return emptyMap()
        val names = value.keys.toList()
        val shape = shapes.forNames(names)
        val items = arrayOfNulls<Any?>(value.size)
        value.entries.forEachIndexed { index, entry -> items[index] = decode(entry.value) }
        return OwnedCashObject(shape, items)
    }
}

private class CashObjectShapes {
    private val frequent = mutableMapOf<List<String>, CashObjectShape>()
    private val observed = mutableSetOf<List<String>>()

    fun forNames(names: List<String>): CashObjectShape {
        frequent[names]?.let { return it }
        if (observed.remove(names)) {
            return CashObjectShape(names, indexed = true).also { frequent[names] = it }
        }
        if (frequent.size + observed.size < 64) observed += names
        return CashObjectShape(names)
    }
}

private class CashObjectShape(val names: List<String>, indexed: Boolean = false) {
    private val ordinals = if (indexed) names.withIndex().associate { it.value to it.index } else null

    fun indexOf(key: String): Int = ordinals?.let { it[key] ?: -1 } ?: names.indexOf(key)
}

private class OwnedCashObject(private val shape: CashObjectShape, private val items: Array<Any?>) :
    AbstractMap<String, Any?>(), OwnedCaptureFields {
    override val size: Int get() = items.size
    override fun containsKey(key: String): Boolean = shape.indexOf(key) >= 0
    override fun get(key: String): Any? = items.getOrNull(shape.indexOf(key))

    override val entries: Set<Map.Entry<String, Any?>>
        get() = object : AbstractSet<Map.Entry<String, Any?>>() {
            override val size: Int get() = items.size

            override fun iterator(): Iterator<Map.Entry<String, Any?>> =
                items.indices.asSequence().map { index -> OwnedCashEntry(shape.names[index], items[index]) }.iterator()
        }
}

private class OwnedCashEntry(override val key: String, override val value: Any?) : Map.Entry<String, Any?> {
    override fun equals(other: Any?): Boolean = other is Map.Entry<*, *> && key == other.key && value == other.value
    override fun hashCode(): Int = key.hashCode() xor (value?.hashCode() ?: 0)
}

internal interface OwnedCaptureFields : Map<String, Any?>

internal class OwnedCashProjectionShapes {
    private val shapes = CashObjectShapes()

    fun project(base: OwnedCaptureFields, names: List<String>): OwnedCaptureFields =
        compact(base, names, emptyMap())

    fun overlay(base: OwnedCaptureFields, values: Map<String, Any?>): OwnedCaptureFields =
        compact(base, values.keys.toList(), values)

    fun applyChanges(base: OwnedCaptureFields, changes: Map<String, Any?>): OwnedCaptureFields =
        compact(base, (base.keys + changes.keys).toList(), changes)

    private fun compact(base: OwnedCaptureFields, names: List<String>, values: Map<String, Any?>): OwnedCaptureFields {
        val shape = shapes.forNames(names)
        val replacements = names.mapNotNull { name ->
            if (!values.containsKey(name)) return@mapNotNull null
            val value = values[name]
            if (base.containsKey(name) && sameCashCell(base[name], value)) null else name to value
        }.toMap()
        return OwnedCashProjection(shape, base, replacements)
    }
}

private fun sameCashCell(owned: Any?, candidate: Any?): Boolean {
    if (owned === candidate) return true
    return when (owned) {
        null -> false
        is OwnedCaptureFields -> candidate is Map<*, *> && sameCashObject(owned, candidate)
        is OwnedCashList<*> -> candidate is List<*> && owned.size == candidate.size &&
            owned.indices.all { sameCashCell(owned[it], candidate[it]) }
        is String -> candidate is String && owned == candidate
        is Boolean -> candidate is Boolean && owned == candidate
        is kotlinx.serialization.json.JsonPrimitive -> candidate is kotlinx.serialization.json.JsonPrimitive &&
            owned.isString == candidate.isString && owned.content == candidate.content
        else -> false
    }
}

private fun sameCashObject(owned: OwnedCaptureFields, candidate: Map<*, *>): Boolean {
    if (owned.size != candidate.size) return false
    val other = candidate.entries.iterator()
    for (entry in owned.entries) {
        val next = other.next()
        if (entry.key != next.key || !sameCashCell(entry.value, next.value)) return false
    }
    return true
}

private class OwnedCashProjection(
    private val shape: CashObjectShape,
    private val base: OwnedCaptureFields,
    private val replacements: Map<String, Any?>,
) : AbstractMap<String, Any?>(), OwnedCaptureFields {
    override val size: Int get() = shape.names.size
    override fun containsKey(key: String): Boolean = shape.indexOf(key) >= 0
    override fun get(key: String): Any? = if (shape.indexOf(key) < 0) null
        else if (key in replacements) replacements[key] else base[key]

    override val entries: Set<Map.Entry<String, Any?>>
        get() = object : AbstractSet<Map.Entry<String, Any?>>() {
            override val size: Int get() = shape.names.size

            override fun iterator(): Iterator<Map.Entry<String, Any?>> =
                shape.names.asSequence().map { key -> OwnedCashEntry(key, get(key)) }.iterator()
        }
}
