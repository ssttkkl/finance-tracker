package com.finance.tracker.backend

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Objects

private const val defaultPageUnits = 4096
private const val checkpointWidth = 5
private const val byteOffset = 0
private const val charOffset = 1
private const val pointOffset = 2
private const val lineNumber = 3
private const val lineStartPoint = 4

/** The only owner of the character window. Slices keep offsets into this already validated input. */
internal class CashWriteSetUtf8View(
    bytes: ByteArray,
    pageUnits: Int = defaultPageUnits,
    private val reads: Reads? = null,
) : CharSequence {
    data class Position(val line: Int, val column: Int, val points: Int)

    class Reads {
        var validationBytes = 0L
        var pageCount = 0
        var pageBytes = 0L
        var leafCount = 0
        var longestLeaf = 0
    }

    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    private val input = ByteBuffer.wrap(bytes)
    private val window = CharBuffer.allocate(minOf(pageUnits, maxOf(2, bytes.size)).also {
        require(pageUnits in 2..defaultPageUnits)
    })

    // An overflow leaves at most one unit unused, when the next code point needs a surrogate pair.
    private val checkpoints = IntArray((bytes.size / (window.capacity() - 1) + 2) * checkpointWidth)
    private var checkpointCount = 0
    private var page = -1

    init {
        var chars = 0
        var points = 0
        var line = 1
        var lineStart = 0
        checkpoint(0, chars, points, line, lineStart)
        while (true) {
            val before = input.position()
            window.clear()
            val result = decoder.decode(input, window, true)
            if (result.isError) result.throwException()
            if (result.isUnderflow) {
                val used = window.position()
                check(decoder.flush(window).isUnderflow && window.position() == used && !input.hasRemaining())
            }
            chars += window.position()
            val storage = window.array()
            for (index in 0 until window.position()) {
                val char = storage[index]
                if (!char.isLowSurrogate()) points++
                if (char == '\n') {
                    line++
                    lineStart = points
                }
            }
            if (input.position() > before) checkpoint(input.position(), chars, points, line, lineStart)
            if (result.isUnderflow) break
            check(input.position() > before)
        }
        reads?.validationBytes = bytes.size.toLong()
    }

    private fun checkpoint(bytes: Int, chars: Int, points: Int, line: Int, lineStart: Int) {
        val index = checkpointCount++ * checkpointWidth
        checkpoints[index + byteOffset] = bytes
        checkpoints[index + charOffset] = chars
        checkpoints[index + pointOffset] = points
        checkpoints[index + lineNumber] = line
        checkpoints[index + lineStartPoint] = lineStart
    }

    override val length: Int get() = checkpointAt(checkpointCount - 1, charOffset)

    private fun checkpointAt(index: Int, field: Int) = checkpoints[index * checkpointWidth + field]

    override fun get(index: Int): Char {
        if (page >= 0) {
            val first = checkpointAt(page, charOffset)
            if (index >= first && index < checkpointAt(page + 1, charOffset)) return window.array()[index - first]
        }
        val requestedPage = pageFor(Objects.checkIndex(index, length))
        load(requestedPage)
        return window.array()[index - checkpointAt(requestedPage, charOffset)]
    }

    private fun pageFor(index: Int): Int {
        var first = 0
        var last = checkpointCount - 2
        while (first <= last) {
            val middle = (first + last) ushr 1
            when {
                index < checkpointAt(middle, charOffset) -> last = middle - 1
                index >= checkpointAt(middle + 1, charOffset) -> first = middle + 1
                else -> return middle
            }
        }
        throw IndexOutOfBoundsException()
    }

    private fun load(requestedPage: Int) {
        if (page == requestedPage) return
        val start = checkpointAt(requestedPage, byteOffset)
        val end = checkpointAt(requestedPage + 1, byteOffset)
        input.clear().limit(end).position(start)
        window.clear()
        check(decoder.reset().decode(input, window, true).isUnderflow)
        val used = window.position()
        check(decoder.flush(window).isUnderflow && window.position() == used && !input.hasRemaining())
        check(used == checkpointAt(requestedPage + 1, charOffset) - checkpointAt(requestedPage, charOffset))
        page = requestedPage
        reads?.let {
            it.pageCount++
            it.pageBytes += end - start
        }
    }

    fun position(index: Int): Position {
        Objects.checkFromToIndex(index, index, length)
        val requestedPage = if (index == length) checkpointCount - 1 else pageFor(index)
        var points = checkpointAt(requestedPage, pointOffset)
        var line = checkpointAt(requestedPage, lineNumber)
        var lineStart = checkpointAt(requestedPage, lineStartPoint)
        val count = index - checkpointAt(requestedPage, charOffset)
        if (count > 0) {
            load(requestedPage)
            val storage = window.array()
            for (offset in 0 until count) {
                val char = storage[offset]
                if (!char.isLowSurrogate()) points++
                if (char == '\n') {
                    line++
                    lineStart = points
                }
            }
        }
        return Position(line, points - lineStart + 1, points)
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        Objects.checkFromToIndex(startIndex, endIndex, length)
        return Slice(this, startIndex, endIndex)
    }

    override fun toString(): String = error("The JSON reader must select a value before materializing characters")

    private fun leaf(start: Int, end: Int): String {
        val size = end - start
        reads?.let {
            it.leafCount++
            it.longestLeaf = maxOf(it.longestLeaf, size)
        }
        if (size == 0) return ""
        var requestedPage = pageFor(start)
        load(requestedPage)
        val pageStart = checkpointAt(requestedPage, charOffset)
        if (end <= checkpointAt(requestedPage + 1, charOffset)) return String(window.array(), start - pageStart, size)

        val assembled = CharArray(size)
        var offset = start
        while (offset < end) {
            load(requestedPage)
            val from = checkpointAt(requestedPage, charOffset)
            val until = minOf(end, checkpointAt(requestedPage + 1, charOffset))
            window.array().copyInto(assembled, offset - start, offset - from, until - from)
            offset = until
            requestedPage++
        }
        return String(assembled)
    }

    private class Slice(private val owner: CashWriteSetUtf8View, private val start: Int, private val end: Int) : CharSequence {
        override val length: Int get() = end - start
        override fun get(index: Int) = owner[start + Objects.checkIndex(index, length)]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            Objects.checkFromToIndex(startIndex, endIndex, length)
            return Slice(owner, start + startIndex, start + endIndex)
        }

        override fun toString(): String = owner.leaf(start, end)
    }
}
