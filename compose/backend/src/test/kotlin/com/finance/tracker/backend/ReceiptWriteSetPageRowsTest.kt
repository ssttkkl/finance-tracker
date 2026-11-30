package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashImportReceiptSection
import com.finance.tracker.business.contracts.ReadPagePosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.*

class ReceiptWriteSetPageRowsTest {
    private fun result(section: CashImportReceiptSection, vararg rows: JsonElement) = buildJsonObject {
        for (field in CashImportReceiptSection.entries.drop(1).dropLast(1))
            put(field.wireName, JsonArray(if (field == section) rows.asList() else emptyList()))
    }

    @Test fun preservesCanonicalRowsAndCursorAtTheWindowBoundary() {
        for ((section, text) in listOf(
            CashImportReceiptSection.TRANSACTIONS to """{"component_ids":["2","9007199254740995"],"row_revision":"9223372036854775807","id":"9007199254740993"}""",
            CashImportReceiptSection.SOURCE_BINDINGS to """{"revision":"9223372036854775807","id":"9007199254740993"}""",
        )) {
            val row = Json.parseToJsonElement(text)
            val input = result(section, row, row)
            val old = receiptWriteSetResult(input).getValue(section.wireName).jsonArray
            val actual = receiptWriteSetPageRows(input, section)
            assertEquals(old.toString(), JsonArray(actual.toList()).toString())
            val position = ReadPagePosition(section.wireName, 0)
            val sections = CashImportReceiptSection.entries.map { it.wireName }
            val expectedPage = boundedReadPageChunk(position, sections, 2, old.asSequence(), 4096, 1)
            assertEquals(expectedPage, boundedReadPageChunk(position, sections, 2, actual, 4096, 1))
        }
    }

    @Test fun rejectsAnInvalidCandidateBeforeAnyRowCanBeConsumed() {
        val section = CashImportReceiptSection.SOURCE_BINDINGS
        val valid = Json.parseToJsonElement("""{"id":"9007199254740993","revision":"4"}""")
        for (invalid in listOf(
            """{"id":"1","revision":4}""",
            """{"id":"01","revision":"4"}""",
            """{"id":"9223372036854775808","revision":"4"}""",
            """{"id":"1","revision":"4","unknown":"nested"}""",
            """{"id":"1"}""",
        )) {
            val input = result(section, valid, Json.parseToJsonElement(invalid))
            val expected = assertFailsWith<IllegalArgumentException> { receiptWriteSetResult(input, "mutation_receipt_invalid") }
            assertEquals(expected.message, assertFailsWith<IllegalArgumentException> { receiptWriteSetPageRows(input, section) }.message)
        }
    }

    @Test fun preservesTheOriginalFragmentBytesAndResumePosition() {
        val section = CashImportReceiptSection.TRANSACTIONS
        val row = buildJsonObject {
            put("component_ids", JsonArray(List(140) { JsonPrimitive("9007199254740995") }))
            put("row_revision", "4")
            put("id", "9007199254740993")
        }
        val input = result(section, row)
        val old = receiptWriteSetResult(input).getValue(section.wireName).jsonArray
        val actual = receiptWriteSetPageRows(input, section)
        val sections = CashImportReceiptSection.entries.map { it.wireName }
        val first = ReadPagePosition(section.wireName, 0)
        val expected = boundedReadPageChunk(first, sections, 1, old.asSequence(), 4096, 1024)
        assertEquals(expected, boundedReadPageChunk(first, sections, 1, actual, 4096, 1024))
        val continued = checkNotNull(expected.next)
        check(continued.fragmentOffset > 0)
        assertEquals(
            boundedReadPageChunk(continued, sections, 1, old.asSequence(), 4096, 1024),
            boundedReadPageChunk(continued, sections, 1, actual, 4096, 1024),
        )
    }
}
