package com.finance.tracker.client

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

private const val NULL = 0
private const val STRING = 1
private const val LITERAL = 2
private const val OBJECT = 3
private const val ARRAY = 4
private const val GROUP_LOGICAL_BYTES = 256 * 1024
private const val MAX_OBJECT_KEYS = 16

private class CoverageBuilder {
    private val text = StringBuilder()
    private val nodes = mutableListOf<Int>()
    private val children = mutableListOf<Int>()

    private fun requireRoom(textUnits: Int = 0, slots: Int = 0) {
        val remaining = GROUP_LOGICAL_BYTES - 2 * text.length - 4 * (nodes.size + children.size)
        if (textUnits > remaining / 2 || slots > (remaining - 2 * textUnits) / 4)
            throw CoverageUnrepresentable()
    }

    private fun node(tag: Int, start: Int, size: Int): Int {
        requireRoom(slots = 3)
        val id = nodes.size
        nodes.add(tag); nodes.add(start); nodes.add(size)
        return id
    }

    private fun addText(tag: Int, value: String): Int {
        requireRoom(value.length, 3)
        val id = node(tag, text.length, value.length)
        text.append(value)
        return id
    }

    fun tryAppend(value: JsonElement): Int? {
        val textSize = text.length
        val nodeSize = nodes.size
        val edgeSize = children.size
        return try { append(value, 0) } catch (_: CoverageUnrepresentable) {
            text.setLength(textSize)
            nodes.subList(nodeSize, nodes.size).clear()
            children.subList(edgeSize, children.size).clear()
            null
        }
    }

    private fun append(value: JsonElement, depth: Int): Int {
        if (depth > 96) throw CoverageUnrepresentable()
        return when (value) {
            JsonNull -> node(NULL, 0, 0)
            is JsonPrimitive -> addText(if (value.isString) STRING else LITERAL, value.content)
            is JsonObject -> {
                if (value.size > MAX_OBJECT_KEYS) throw CoverageUnrepresentable()
                requireRoom(slots = 2 * value.size + 3)
                val start = children.size
                repeat(value.size * 2) { children.add(0) }
                val id = node(OBJECT, start, value.size)
                value.entries.forEachIndexed { index, entry ->
                    children[start + index * 2] = addText(STRING, entry.key)
                    children[start + index * 2 + 1] = append(entry.value, depth + 1)
                }
                id
            }
            is JsonArray -> {
                if (value.size > GROUP_LOGICAL_BYTES / 4) throw CoverageUnrepresentable()
                requireRoom(slots = value.size + 3)
                val start = children.size
                repeat(value.size) { children.add(0) }
                val id = node(ARRAY, start, value.size)
                value.forEachIndexed { index, element -> children[start + index] = append(element, depth + 1) }
                id
            }
        }
    }

    fun finish(): CoverageTape = CoverageTape(text.toString(), nodes.toIntArray(), children.toIntArray())
}

private class CoverageTape(private val text: String, private val nodes: IntArray, private val children: IntArray) {
    private fun scalar(id: Int): String = text.substring(nodes[id + 1], nodes[id + 1] + nodes[id + 2])

    @OptIn(ExperimentalSerializationApi::class)
    fun value(id: Int): JsonElement {
        val start = nodes[id + 1]
        val count = nodes[id + 2]
        return when (nodes[id]) {
            NULL -> JsonNull
            STRING -> JsonPrimitive(scalar(id))
            LITERAL -> JsonUnquotedLiteral(scalar(id))
            OBJECT -> JsonObject(TapeMap(start, count))
            ARRAY -> JsonArray(object : AbstractList<JsonElement>() {
                override val size: Int = count
                override fun get(index: Int): JsonElement {
                    if (index !in indices) throw IndexOutOfBoundsException(index.toString())
                    return value(children[start + index])
                }
            })
            else -> error("coverage_node")
        }
    }

    private inner class TapeMap(private val start: Int, override val size: Int) : AbstractMap<String, JsonElement>() {
        private fun key(index: Int): String = scalar(children[start + index * 2])
        private fun item(index: Int): JsonElement = value(children[start + index * 2 + 1])

        override fun get(key: String): JsonElement? {
            for (index in 0 until size) if (key(index) == key) return item(index)
            return null
        }

        override val entries: Set<Map.Entry<String, JsonElement>> = object : AbstractSet<Map.Entry<String, JsonElement>>() {
            override val size: Int get() = this@TapeMap.size
            override fun iterator(): Iterator<Map.Entry<String, JsonElement>> = object : Iterator<Map.Entry<String, JsonElement>> {
                private var index = 0
                override fun hasNext() = index < size
                override fun next(): Map.Entry<String, JsonElement> {
                    if (!hasNext()) throw NoSuchElementException()
                    return TapeEntry(key(index), item(index++))
                }
            }
        }
    }

    private class TapeEntry(override val key: String, override val value: JsonElement) : Map.Entry<String, JsonElement> {
        override fun hashCode(): Int = key.hashCode() xor value.hashCode()
        override fun equals(other: Any?): Boolean = other is Map.Entry<*, *> && key == other.key && value == other.value
    }
}


private class CoverageUnrepresentable : RuntimeException()

internal class DetachedCoverage {
    private class Group {
        var builder: CoverageBuilder? = CoverageBuilder()
        private var tape: CoverageTape? = null

        fun value(id: Int): JsonElement = checkNotNull(tape).value(id)
        fun freeze() {
            tape = checkNotNull(builder).finish()
            builder = null
        }
    }

    private var group = Group()
    private var count = 0
    private var finished = false

    private fun rotate() {
        group.freeze()
        group = Group()
        count = 0
    }

    fun pack(value: JsonElement): JsonElement {
        check(!finished)
        if (value !is JsonObject && value !is JsonArray) return value
        var packed = checkNotNull(group.builder).tryAppend(value)
        if (packed == null && count != 0) {
            rotate()
            packed = checkNotNull(group.builder).tryAppend(value)
        }
        val ordinal = packed ?: return value
        val current = group
        val rootSize = when (value) {
            is JsonObject -> value.size
            is JsonArray -> value.size
            else -> error("coverage_shape")
        }
        val wrapped = when (value) {
            is JsonObject -> JsonObject(object : AbstractMap<String, JsonElement>() {
                private val view by lazy { current.value(ordinal).jsonObject }
                override val size = rootSize
                override fun get(key: String): JsonElement? = view[key]
                override val entries: Set<Map.Entry<String, JsonElement>> get() = view.entries
            })
            is JsonArray -> JsonArray(object : AbstractList<JsonElement>() {
                private val view by lazy { current.value(ordinal).jsonArray }
                override val size = rootSize
                override fun get(index: Int): JsonElement = view[index]
            })
            else -> value
        }
        if (++count == 256) rotate()
        return wrapped
    }

    fun finish() {
        if (finished) return
        group.freeze()
        finished = true
    }
}
