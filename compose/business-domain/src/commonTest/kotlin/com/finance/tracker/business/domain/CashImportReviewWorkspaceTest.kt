package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashWriteSetDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class CashImportReviewWorkspaceTest {
    private val fixture = LocalCashImportBusinessPlanTest()

    private class Blocks : CashImportReviewWorkspace {
        val texts = mutableListOf<String>()
        var reads = 0
        override fun write(text: String): Int = texts.size.also { texts += text }
        override fun read(block: Int): String = texts[block].also { reads++ }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test fun frozenPagesPreserveOrderWideNumbersAndReadOnlyTheirBlock() {
        val notes = (0..8).map { index ->
            mapOf("description" to "原😀\u0001".repeat(2500) + index,
                "wide" to JsonUnquotedLiteral("90071992547409939999"), "optional" to JsonNull)
        }
        val input = mapOf("items" to notes, "item_details" to notes.withIndex().associate { "pi_${it.index}" to it.value })
        val blocks = Blocks()
        val reference = freezeLocalCashImportPreviewPlan(input)
        val stored = freezeLocalCashImportPreviewPlan(input, blocks)
        assertTrue(blocks.texts.size > 2)
        assertEquals(0, blocks.reads)
        assertEquals(reference.getValue("items").jsonArray.last(), stored.getValue("items").jsonArray.last())
        assertEquals(1, blocks.reads)
        assertEquals(reference.getValue("item_details").jsonObject["pi_2"], stored.getValue("item_details").jsonObject["pi_2"])
        assertEquals(2, blocks.reads)
        assertEquals(reference.toString(), stored.toString())
    }

    @Test fun choicesWithoutSelectedRelationsOrEntriesDoNotReadTrustedPreviewKeys() {
        val source = fixture.source()
        val unusedPlan = JsonObject(emptyMap())
        val context = localCashImportChoiceContextFromPlan(unusedPlan)
        val bindings = freezeLocalCashImportChoiceBindings(source, unusedPlan, CashWriteSetDto(),
            fixture.input(fixture.files()), context, trustedPlan = true)
        assertEquals(JsonPrimitive(source.workspaceId), bindings["workspace"])
        assertEquals(JsonPrimitive(CASH_RULES_VERSION), bindings["rules"])
        assertEquals(JsonObject(emptyMap()), bindings["relations"])
        assertEquals(JsonObject(emptyMap()), bindings["entries"])
    }

    @Test fun authenticatedBlockRepresentationPreservesTheWriteSetAndOldConclusion() {
        val files = fixture.files()
        val source = fixture.source()
        fun prepare(workspace: CashImportReviewWorkspace?) = prepareLocalCashImportReview(
            files, source, fixture.input(files), null, emptyMap(), false, {}, {},
            { Instant.parse("2026-10-01T00:00:00Z") }, workspace)
        val reference = prepare(null)
        val stored = prepare(Blocks())
        assertEquals(reference.plan.toString(), stored.plan.toString())
        assertEquals(reference.changes, stored.changes)
        assertEquals(reference.confirmedReview().encode(), stored.confirmedReview().encode())
    }
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test fun ownedDisplayValidatesUnreferencedOperationsAndPreservesDisplayOutput() {
        val files = fixture.files()
        val source = fixture.source()
        val prepared = prepareLocalCashImportReview(
            files, source, fixture.input(files), null, emptyMap(), false, {}, {},
            { Instant.parse("2026-10-01T00:00:00Z") }, Blocks(),
        ).plan
        val rows = prepared.getValue("operations").jsonArray.mapIndexed { index, raw ->
            val operation = raw.jsonObject
            val payload = JsonObject(linkedMapOf(
                "原文😀" to JsonArray(listOf(JsonUnquotedLiteral("90071992547409939999"), JsonNull)),
                "exponent" to JsonUnquotedLiteral("1e+2"),
            ))
            val values = operation.getValue("values").jsonObject
            val fields = if (index == 0) values - "components" else values
            JsonObject(operation + ("values" to JsonObject(fields + ("source_payload" to payload))))
        }
        val stored = JsonObject(prepared + ("operations" to JsonArray(rows)))
        var reads = 0
        val observed = JsonArray(object : AbstractList<JsonElement>() {
            override val size get() = rows.size
            override fun get(index: Int): JsonElement {
                reads++
                return rows[index]
            }
        })
        val borrowed = LocalCashImportPlanReader.ownedReview(JsonObject(stored + ("operations" to observed))) { _, _ -> emptyMap() }
        assertEquals(0, reads)
        borrowed.validateReadable()
        assertTrue(reads >= rows.size)
        val original = LocalCashImportPlanReader(stored, true) { _, _ -> emptyMap() }
        fun display(reader: LocalCashImportPlanReader): List<Pair<JsonObject, JsonObject?>> =
            buildList { reader.visitReviewItems { item, detail -> add(item to detail) } }
        val expected = display(original)
        assertTrue(expected.any { (_, detail) -> detail.toString().contains("90071992547409939999") })
        assertEquals(expected.map { it.toString() }, display(borrowed).map { it.toString() })

        val invalid = JsonObject(stored + ("operations" to JsonArray(rows + rows.last())))
        val oldError = assertFailsWith<CashImportPlanError> {
            LocalCashImportPlanReader(invalid, true) { _, _ -> emptyMap() }.validateReadable()
        }
        val newError = assertFailsWith<CashImportPlanError> {
            LocalCashImportPlanReader.ownedReview(invalid) { _, _ -> emptyMap() }.validateReadable()
        }
        assertEquals(oldError.message, newError.message)
    }

    @Test fun transferringAnOwnedRowChecksFrozenRowsInTheOriginalOrder() {
        val first = linkedMapOf<String, Any?>("occurrence_key" to "first", "values" to mapOf("record_id" to "one"))
        val failing = linkedMapOf<String, Any?>("occurrence_key" to "second", "values" to mapOf("record_id" to "two"))
        val rows: MutableList<MutableMap<String, Any?>> = arrayListOf(first, failing)
        val owner = OwnedReviewOperations(rows)
        val visits = mutableListOf<Any?>()
        assertFailsWith<InvalidCashValue> {
            owner.freeze {
                visits += it["occurrence_key"]
                if (it === failing) throw InvalidCashValue()
                JsonObject(emptyMap())
            }
        }
        assertEquals(listOf<Any?>("first", "second"), visits.toList())
        assertTrue(rows[0].isEmpty())
        assertEquals(failing, rows[1])
        assertEquals(listOf("first"), owner.history.map { it["occurrence_key"] })
    }

}
