package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashPlanItemDetailDto
import com.finance.tracker.business.contracts.CashPlanItemDto
import com.finance.tracker.business.contracts.CashPlanItemPageDto
import com.finance.tracker.business.contracts.CashPlanProcessingDto
import com.finance.tracker.business.contracts.CashPlanProcessingPageDto
import com.finance.tracker.business.domain.CashImportPlanError
import com.finance.tracker.business.domain.LocalCashImportPlanReader
import com.finance.tracker.business.domain.cashImportPageWindow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
internal data class ReviewDisplayIndex(
    val items: ReviewDisplaySection,
    val processing: ReviewDisplaySection,
    val details: Map<String, Int>,
    val confirmed: List<Int>,
    val pending: List<Int>,
)

@Serializable
internal data class ReviewDisplaySection(val ends: List<Int>, val blocks: List<Int>) {
    val size get() = ends.lastOrNull() ?: 0

    fun select(indices: Iterable<Int>, read: (Int) -> JsonArray): List<JsonObject> = buildList {
        var previous = -1
        var rows = JsonArray(emptyList())
        for (index in indices) {
            val boundary = ends.binarySearch(index + 1)
            val block = if (boundary < 0) -boundary - 1 else boundary
            val start = if (block == 0) 0 else ends[block - 1]
            if (block != previous) {
                rows = read(blocks[block])
                check(rows.size == ends[block] - start)
                previous = block
            }
            add(rows[index - start].jsonObject)
        }
    }
}

internal class StoredReviewDisplay(
    private val planId: String, private val index: ReviewDisplayIndex, private val readBlock: (Int) -> String,
) {
    private fun read(block: Int): JsonArray = readDisplayState {
        clientJson.parseToJsonElement(readBlock(block)).jsonArray
    }

    fun items(cursor: String?, limit: Int, status: String): CashPlanItemPageDto {
        val indices = when (status) {
            "all" -> null
            "confirmed" -> index.confirmed
            "pending" -> index.pending
            else -> throw CashImportPlanError("plan_page_invalid")
        }
        val window = cashImportPageWindow(planId, "items", status, cursor, null, limit, indices?.size ?: index.items.size)
        return readDisplayState {
            val range = window.start until window.end
            val rows = index.items.select(if (indices == null) range else range.map(indices::get), ::read)
            CashPlanItemPageDto(rows.map { clientJson.decodeFromJsonElement(CashPlanItemDto.serializer(), it) }, window.nextCursor)
        }
    }

    fun item(id: String): CashPlanItemDetailDto {
        val block = index.details[id] ?: throw CashImportPlanError("plan_item_not_found")
        return readDisplayState {
            val detail = read(block).single { it.jsonObject.getValue("preview_item_id").jsonPrimitive.content == id }
            clientJson.decodeFromJsonElement(CashPlanItemDetailDto.serializer(), detail)
        }
    }

    fun processing(cursor: String?, limit: Int): CashPlanProcessingPageDto {
        val window = cashImportPageWindow(planId, "processing_details", "all", cursor, null, limit, index.processing.size)
        return readDisplayState {
            val rows = index.processing.select(window.start until window.end, ::read)
            CashPlanProcessingPageDto(rows.map { clientJson.decodeFromJsonElement(CashPlanProcessingDto.serializer(), it) }, window.nextCursor)
        }
    }
}

internal inline fun <T> readDisplayState(read: () -> T): T = try {
    read()
} catch (failure: Exception) {
    throw ClientOperationFailure("local_state_unreadable", cause = failure)
}

internal fun writeReviewedDisplay(reader: LocalCashImportPlanReader, write: (String) -> Unit): ReviewDisplayIndex {
    var nextBlock = 0
    fun output(text: String): Int = nextBlock.also { write(text); nextBlock++ }

    val items = ReviewDisplayWriter(::output)
    val detailIds = mutableMapOf<String, Int>()
    val details = ReviewDisplayWriter(::output) { id, block -> check(detailIds.put(id, block) == null) }
    val processing = ReviewDisplayWriter(::output)
    val confirmed = mutableListOf<Int>()
    val pending = mutableListOf<Int>()
    reader.visitReviewItems { item, detail ->
        when (item.getValue("confirmation_status").jsonPrimitive.content) {
            "confirmed" -> confirmed += items.size
            "pending" -> pending += items.size
        }
        items.append(item)
        if (detail != null) {
            details.append(detail, item.getValue("preview_item_id").jsonPrimitive.content)
        }
    }
    reader.visitReviewProcessing { processing.append(it) }
    val itemSection = items.finish()
    val processingSection = processing.finish()
    details.finish()
    return ReviewDisplayIndex(itemSection, processingSection, detailIds, confirmed, pending)
}

private class ReviewDisplayWriter(
    private val write: (String) -> Int,
    private val detailId: (String, Int) -> Unit = { _, _ -> },
) {
    private val ends = mutableListOf<Int>()
    private val blocks = mutableListOf<Int>()
    private val pendingIds = mutableListOf<String>()
    private val text = StringBuilder()
    var size = 0
        private set

    fun append(value: JsonObject, id: String? = null) {
        val encoded = value.toString()
        if (text.isNotEmpty() && text.length + encoded.length + 3 > 64 * 1024) flush()
        if (text.isNotEmpty()) text.append(',')
        text.append(encoded)
        if (id != null) pendingIds += id
        size++
    }

    fun finish(): ReviewDisplaySection {
        flush()
        return ReviewDisplaySection(ends, blocks)
    }

    private fun flush() {
        if (text.isEmpty()) return
        val block = write("[$text]")
        ends += size
        blocks += block
        for (id in pendingIds) detailId(id, block)
        pendingIds.clear()
        text.clear()
    }
}
