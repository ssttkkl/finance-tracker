package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashImportReceiptSection
import com.finance.tracker.business.contracts.ReadPagePosition
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CanonicalReceiptRowsTest {
    @Test fun onlyCanonicalValidatedRowsReachTheOriginalPageAssembly() {
        val section = CashImportReceiptSection.TRANSACTIONS
        val names = CashImportReceiptSection.entries.map { it.wireName }
        val first = """{"id":"9007199254740993","row_revision":"2","component_ids":["3","3","5"]}"""
        val second = """{"id":"9007199254740993","row_revision":"4","component_ids":[]}"""
        fun candidate(rows: List<String>, limit: Int, section: CashImportReceiptSection = CashImportReceiptSection.TRANSACTIONS):
            CanonicalReceiptRows? {
            val builder = CanonicalReceiptRows.Candidate.forSection(section, limit) ?: return null
            if (!rows.all(builder::append)) return null
            return builder.complete()
        }
        val position = ReadPagePosition(section.wireName, 0)
        val rows = listOf(first, second)
        val encoded = assertNotNull(candidate(rows, 16_384))
        val tree = boundedReadPageChunk(position, names, rows.size, rows.asSequence().map(Json::parseToJsonElement), 16_384)
        val canonical = boundedReadPageChunk(position, names, rows.size, encoded, 16_384, readPageRowWindow)
        assertEquals(tree, canonical)

        for (noncanonical in listOf(
            """{"id":"9007199254740993", "row_revision":"4","component_ids":[]}""",
            """{"id":"0","id":"9007199254740993","row_revision":"4","component_ids":[]}""",
            """{"id":"9007199254740993","row_revision":"0","component_ids":[]}""",
            """{"id":"9007199254740993","row_revision":"2","component_ids":[3]}""",
            """{"id":"9007199254740993","row_revision":"2","component_ids":[],"extra":"4"}""",
            "{}",
        )) assertNull(candidate(listOf(first, noncanonical), 16_384))
        assertNull(candidate(rows, 2_100))
        assertNull(candidate(rows, 16_384, CashImportReceiptSection.ENTRIES))
    }

}
