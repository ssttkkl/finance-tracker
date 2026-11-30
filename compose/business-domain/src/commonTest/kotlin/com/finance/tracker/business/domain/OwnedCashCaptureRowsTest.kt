package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.NormalizedCashRowDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OwnedCashCaptureRowsTest {
    @Test
    fun nestedViewsCannotModifyAnotherReadAndKeepExactOpenValues() {
        val fields = Json.parseToJsonElement("""{"data":[{"missing":null,"id":9007199254740993,"numeric":1e+2}],"empty":null}""").jsonObject
        val rawIssues = mutableListOf("first")
        val rows = OwnedCashCaptureRows(listOf(NormalizedCashRowDto(1, fields, "", null, rawIssues,
            null, "candidate", null, null, kotlinx.serialization.json.JsonObject(emptyMap()))))
        rawIssues.clear()

        val row = rows[0]
        val values = checkNotNull(row.fields)
        val payload = values["data"] as List<*>
        val item = payload.single() as Map<*, *>
        assertFails { (rows as MutableList<ParsedCashRow>).clear() }
        assertFails { (row.issueCodes as MutableList<String>).clear() }
        assertFails { (payload as MutableList<*>).clear() }
        assertFails { (item as MutableMap<*, *>).clear() }
        assertFails { (item.entries as MutableSet<*>).clear() }
        assertFails { (item.entries.iterator() as MutableIterator<*>).remove() }
        assertTrue("missing" in item)
        assertEquals(listOf("first"), rows[0].issueCodes)
        assertSame(values, rows[0].fields)
        assertEquals(listOf("missing", "id", "numeric"), item.keys.toList())
        assertEquals("9007199254740993", item["id"].toString())
        assertEquals("1e+2", item["numeric"].toString())
    }
}
