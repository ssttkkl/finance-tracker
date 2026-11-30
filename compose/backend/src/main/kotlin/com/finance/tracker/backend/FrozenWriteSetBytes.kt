package com.finance.tracker.backend

import io.ktor.utils.io.*
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.StandardCharsets

internal interface FrozenWriteSetBytes {
    val size: Int
    operator fun get(index: Int): Byte
    fun characters(start: Int, end: Int, decoder: CharsetDecoder): java.nio.CharBuffer
    fun open(): InputStream
    fun text(): String
}

internal class ContiguousFrozenWriteSet(private val bytes: ByteArray) : FrozenWriteSetBytes {
    override val size get() = bytes.size
    override fun get(index: Int) = bytes[index]
    override fun characters(start: Int, end: Int, decoder: CharsetDecoder) =
        decoder.decode(ByteBuffer.wrap(bytes, start, end - start))
    override fun open() = bytes.inputStream()
    override fun text() = bytes.toString(StandardCharsets.UTF_8)
}

private const val uploadBlockShift = 16
private const val uploadBlockSize = 1 shl uploadBlockShift
private const val uploadBlockMask = uploadBlockSize - 1

internal class SegmentedFrozenWriteSet private constructor(
    private val blocks: MutableList<ByteArray>,
    override val size: Int,
) : FrozenWriteSetBytes, AutoCloseable {
    private var scratch: ByteArray? = null

    override fun get(index: Int): Byte = blocks[index ushr uploadBlockShift][index and uploadBlockMask]

    override fun characters(start: Int, end: Int, decoder: CharsetDecoder): java.nio.CharBuffer {
        val length = end - start
        val inBlock = start and uploadBlockMask
        val block = blocks[start ushr uploadBlockShift]
        if (length <= block.size - inBlock) return decoder.decode(ByteBuffer.wrap(block, inBlock, length))
        val buffer = scratch?.takeIf { it.size >= length } ?: ByteArray(length).also { scratch = it }
        copy(start, buffer, 0, length)
        return decoder.decode(ByteBuffer.wrap(buffer, 0, length))
    }

    private fun copy(from: Int, target: ByteArray, offset: Int, length: Int) {
        var read = 0
        while (read < length) {
            val index = from + read
            val block = blocks[index ushr uploadBlockShift]
            val inBlock = index and uploadBlockMask
            val amount = minOf(length - read, block.size - inBlock)
            block.copyInto(target, offset + read, inBlock, inBlock + amount)
            read += amount
        }
    }

    override fun open(): InputStream = object : InputStream() {
        private var offset = 0
        override fun read(): Int = if (offset == size) -1 else this@SegmentedFrozenWriteSet[offset++].toInt() and 0xff
        override fun read(target: ByteArray, start: Int, length: Int): Int {
            java.util.Objects.checkFromIndexSize(start, length, target.size)
            if (length == 0) return 0
            if (offset == size) return -1
            val amount = minOf(length, size - offset)
            copy(offset, target, start, amount)
            offset += amount
            return amount
        }
    }

    override fun text() = open().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }

    fun flattenAndClose(): ByteArray = try {
        ByteArray(size).also { copy(0, it, 0, size) }
    } finally {
        close()
    }

    override fun close() {
        scratch = null
        blocks.clear()
    }

    companion object {
        suspend fun read(channel: ByteReadChannel, limit: Int, declaredLength: Long?): SegmentedFrozenWriteSet {
            require(limit in 0 until Int.MAX_VALUE)
            val blocks = ArrayList<ByteArray>()
            try {
                var bytes = 0
                while (bytes <= limit) {
                    val block = ByteArray(minOf(uploadBlockSize, limit + 1 - bytes))
                    var used = 0
                    while (used < block.size) {
                        val count = channel.readAvailable(block, used, block.size - used)
                        if (count < 0) break
                        if (count == 0) {
                            if (!channel.awaitContent()) break
                        } else used += count
                    }
                    if (used > 0) blocks.add(block)
                    bytes += used
                    if (used < block.size) break
                }
                if (bytes > limit) throw CashImportProtocolError("payload_too_large")
                channel.closedCause?.let { throw it }
                if (declaredLength != null && bytes.toLong() != declaredLength) throw CashImportProtocolError()
                return SegmentedFrozenWriteSet(blocks, bytes)
            } catch (failure: Throwable) {
                blocks.clear()
                throw failure
            }
        }
    }
}
