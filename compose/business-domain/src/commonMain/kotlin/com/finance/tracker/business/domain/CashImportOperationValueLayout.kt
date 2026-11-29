package com.finance.tracker.business.domain

internal class CashImportOperationValueLayout {
    private var declaredKeys: List<String>? = null
    private var finalizedKeys = emptyList<String>()
    private var positions = emptyMap<String, Int>()

    fun newValues(source: Map<String, Any?>): MutableMap<String, Any?> {
        val declared = declaredKeys
        if (declared == null) {
            val keys = source.keys.toList()
            declaredKeys = keys
            finalizedKeys = (keys + listOf("record_id", "source_type")).distinct()
            positions = finalizedKeys.withIndex().associate { it.value to it.index }
        } else if (source.size != declared.size || !source.keys.asSequence().zip(declared.asSequence()).all { it.first == it.second }) {
            return source.toMutableMap()
        }
        return Values(finalizedKeys, positions, source)
    }

    private class Values(
        private val keysByPosition: List<String>,
        private val positions: Map<String, Int>,
        source: Map<String, Any?>,
    ) : AbstractMutableMap<String, Any?>() {
        private val contents = arrayOfNulls<Any?>(keysByPosition.size)
        override var size = source.size
            private set

        init {
            for ((index, value) in source.values.withIndex()) contents[index] = value
        }

        override fun containsKey(key: String): Boolean = (positions[key] ?: size) < size

        override fun get(key: String): Any? = positions[key]?.takeIf { it < size }?.let { contents[it] }

        override fun put(key: String, value: Any?): Any? {
            val position = checkNotNull(positions[key])
            check(position <= size)
            val previous = contents[position]
            contents[position] = value
            if (position == size) size++
            return previous
        }

        override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>> get() = object :
            AbstractMutableSet<MutableMap.MutableEntry<String, Any?>>() {
            override val size get() = this@Values.size

            override fun add(element: MutableMap.MutableEntry<String, Any?>): Boolean =
                throw UnsupportedOperationException()

            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, Any?>> = object :
                MutableIterator<MutableMap.MutableEntry<String, Any?>> {
                private var index = 0

                override fun hasNext(): Boolean = index < size

                override fun next(): MutableMap.MutableEntry<String, Any?> {
                    if (!hasNext()) throw NoSuchElementException()
                    val position = index++
                    return object : MutableMap.MutableEntry<String, Any?> {
                        override val key get() = keysByPosition[position]
                        override val value get() = contents[position]
                        override fun setValue(newValue: Any?): Any? = put(key, newValue)
                        override fun equals(other: Any?): Boolean =
                            other is Map.Entry<*, *> && key == other.key && value == other.value

                        override fun hashCode(): Int = key.hashCode() xor (value?.hashCode() ?: 0)
                    }
                }

                override fun remove() = throw UnsupportedOperationException()
            }
        }
    }
}
