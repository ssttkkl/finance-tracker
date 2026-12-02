package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashStatementDocument
import java.io.DataOutputStream
import java.io.OutputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream

@Serializable
private data class XlsWorkerDocument(val document: CashStatementDocument)

@OptIn(ExperimentalSerializationApi::class)
internal fun prepareXlsWorkerResponse(
    limit: Int = PDF_RESPONSE_LIMIT,
    readDocument: () -> CashStatementDocument,
): (DataOutputStream) -> Unit = statementWorkerResponse({ failure ->
    val bytes = failure.toString().toByteArray(Charsets.UTF_8)
    val send: (DataOutputStream) -> Unit = { output ->
        require(bytes.size in 1..limit)
        output.writeInt(bytes.size)
        output.write(bytes)
    }
    send
}) {
    val document = XlsWorkerDocument(readDocument())
    val buffer = XlsWorkerResponseBuffer(limit)
    Json.encodeToStream(XlsWorkerDocument.serializer(), document, buffer)
    buffer::writeFrame
}

private class XlsWorkerResponseBuffer(private val limit: Int) : OutputStream() {
    private val blocks = mutableListOf<ByteArray>()
    private var size = 0
    private var overflowed = false

    override fun write(value: Int) {
        if (!reserve(1)) return
        val blockOffset = size % BLOCK_SIZE
        if (blockOffset == 0) addBlock()
        blocks.last()[blockOffset] = value.toByte()
        size++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (!reserve(length)) return
        var position = offset
        val end = offset + length
        while (position < end) {
            val blockOffset = size % BLOCK_SIZE
            if (blockOffset == 0) addBlock()
            val copied = minOf(end - position, blocks.last().size - blockOffset)
            bytes.copyInto(blocks.last(), blockOffset, position, position + copied)
            size += copied
            position += copied
        }
    }

    private fun addBlock() {
        blocks += ByteArray(minOf(BLOCK_SIZE, limit - size))
    }

    private fun reserve(length: Int): Boolean {
        if (length > limit - size) overflowed = true
        return !overflowed
    }

    fun writeFrame(output: DataOutputStream) {
        require(!overflowed && size in 1..limit)
        output.writeInt(size)
        var remaining = size
        for (block in blocks) {
            val length = minOf(block.size, remaining)
            output.write(block, 0, length)
            remaining -= length
        }
    }

    private companion object {
        const val BLOCK_SIZE = 64 * 1024
    }
}
