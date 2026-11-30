package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashImportReceiptSection
import com.finance.tracker.business.contracts.CashWriteSetIdentityDto
import com.finance.tracker.business.contracts.ReadPagePosition
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanonicalBindingRowsTest {
    private val section = CashImportReceiptSection.SOURCE_BINDINGS
    private val names = CashImportReceiptSection.entries.map { it.wireName }
    private val sample = CashWriteSetIdentityDto("1", Long.MAX_VALUE.toString())
    private val row = Json.encodeToString(CashWriteSetIdentityDto.serializer(), sample)

    @Test
    fun acceptsExactlyTheOriginalSerializerWireAndUsesTheSamePageBoundary() {
        val rows = listOf(row, Json.encodeToString(CashWriteSetIdentityDto.serializer(), sample.copy(id = "9007199254740993")))
        val candidate = assertNotNull(CanonicalBindingRows.Candidate.forSection(section, 8192))
        rows.forEach { assertTrue(candidate.append(it)) }
        val position = ReadPagePosition(section.wireName, 7)
        val old = boundedReadPageChunk(position, names, 10, rows.asSequence().map(Json::parseToJsonElement), 8192)
        val fast = boundedReadPageChunk(position, names, 10, candidate.complete(), 8192, readPageRowWindow)
        assertEquals(old, fast)
        assertNull(CanonicalBindingRows.Candidate.forSection(CashImportReceiptSection.TRANSACTIONS, 8192))
        assertFalse(assertNotNull(CanonicalBindingRows.Candidate.forSection(section, pageEnvelopeReserveBytes + row.length)).append(row))
    }

    @Test
    fun rejectsAnythingOutsideTheCompleteTwoFieldTemplate() {
        val candidates = listOf(
            """{"id":"1","revision":"9223372036854775808"}""",
            """{"id":"9223372036854775808","revision":"2"}""",
            """{"id":"01","revision":"2"}""",
            """{"id":"١","revision":"2"}""",
            """{"id":"\u0031","revision":"2"}""",
            """{"id":"-1","revision":"2"}""",
            """{"id":"0","revision":"2"}""",
            """{"id":"1","revision":2}""",
            """{"id":"1", "revision":"2"}""",
            """{"revision":"2","id":"1"}""",
            """{"id":"1","id":"1","revision":"2"}""",
            """{"id":"1","revision":"2","extra":"3"}""",
            """{"id":"1" "revision":"2"}""",
            row + " ",
        )
        val builder = assertNotNull(CanonicalBindingRows.Candidate.forSection(section, 8192))
        assertTrue(builder.append(row))
        for (text in candidates) assertFalse(builder.append(text), text)
        assertEquals(listOf(row), builder.complete().rows)
    }
}
