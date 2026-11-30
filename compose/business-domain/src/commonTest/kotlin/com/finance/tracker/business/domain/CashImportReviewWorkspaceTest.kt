package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashWriteSetDto
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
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

    @OptIn(CashImportCaptureStagingApi::class)
    @Test fun sourcePlanRetainsFieldReferencesThroughTheOriginalOperationRules() {
        val file = fixture.files().single()
        val document = checkNotNull(file.document)
        val captured = captureCashStatement(file.fileRef, file.filename, null, null, document.sourceType,
            "synthetic-capture".encodeToByteArray(), document)
        val files = listOf(captured.toParsedImportFile())
        val workspace = Blocks()
        val staged = listOf(StagedCashReviewCaptures(workspace).store(captured))
        val referenced = checkNotNull(staged.single().document!!.rows.first().fields)
        val rows = CashSourceRows.sourceBatchRows(staged, emptyMap(), emptyList(), workspace)
        assertSame(referenced, rows.rows.values.first().fields)
        assertEquals(0, workspace.reads)
        val snapshot = fixture.source()
        val input = fixture.input(files)
        fun prepare(inputFiles: List<ParsedImportFile>, captureWorkspace: CashImportReviewWorkspace?) = prepareOwnedLocalCashImportOperations(inputFiles,
            snapshot, input.getValue("account_selections"), input.getValue("row_choices"), emptyMap(), captureWorkspace)
        val original = prepare(files, null)
        val candidate = prepare(staged, workspace)
        assertSame(referenced, candidate.source.rows.rows.values.first().fields)
        assertEquals(original.source.plan, candidate.source.plan)
        assertEquals(original.rows, candidate.rows)
        assertEquals(original.operations, candidate.operations)
        assertEquals(1, workspace.reads)
        val outside = CashSourceRows.sourceBatchRows(staged, emptyMap(), emptyList(), Blocks())
        assertTrue(outside.rows.values.first().fields !== referenced)
    }
}
