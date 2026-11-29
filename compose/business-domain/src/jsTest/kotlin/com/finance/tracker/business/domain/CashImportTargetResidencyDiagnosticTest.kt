package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashWriteSetDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant

class CashImportTargetResidencyDiagnosticTest {
    private val now = { Instant.parse("2026-10-03T09:00:00Z") }
    private val fixture = LocalCashImportRebindingTest().Fixture()
    private val fs = js("process.getBuiltinModule('fs')")
    private val node = js("process")
    private val samples = mutableListOf("rows,sample,arm,ms,startRssBytes,endRssBytes,highWaterBytes")
    private val sizes = mutableListOf("rows,count,fullTargets,projectedTargets,originalBytes,projectedBytes")
    private val assertions = mutableListOf<String>()

    private fun files(count: Int) = fixture.files.map { file ->
        val document = checkNotNull(file.document)
        val original = document.rows.single()
        file.copy(document = document.copy(
            rows = List(count) { index ->
                original.copy(position = index + 1, providerId = "RESIDENCY-" + index,
                    fields = checkNotNull(original.fields) + mapOf("record_type" to "consumption", "amount" to "-12.40",
                        "note" to ("开支𐐷-" + index)))
            },
            observedCount = count, declaredCount = count,
        ))
    }

    private fun confirm(files: List<ParsedImportFile>): LocalCashImportReview =
        prepareLocalCashImportReview(files, fixture.source, fixture.input, null, emptyMap(), false, {}, {}, now).confirmedReview()

    private fun LocalCashImportReview.reference(
        files: List<ParsedImportFile>, snapshot: LedgerSnapshotDto, requireActive: () -> Unit = {},
    ): LocalCashImportRecalculation = recalculate(snapshot) { facts, choices, previous, ids ->
        calculateLocalCashImportBusinessPlan(files, facts, choices, previous, ids, requireActive, now = now)
    }.also {
        requireActive()
        if (!it.conclusionUnchanged) throw CashImportPlanError("plan_changed")
    }

    private fun elapsed(): Double = js("performance.now()")

    private fun memory(field: String): Long {
        val status = fs.readFileSync("/proc/self/status", "utf8") as String
        val match = checkNotNull(Regex("^" + field + ":\\s+(\\d+) kB$", RegexOption.MULTILINE).find(status))
        return match.groupValues[1].toLong() * 1024
    }

    private fun bytes(writes: CashWriteSetDto): String = cashWriteSetJson.encodeToString(CashWriteSetDto.serializer(), writes)

    @Test
    fun producesOnlyConsumedRecoveryEntryStateAndKeepsTheFullConclusion() {
        try {
            val fresh = fixture.source.copy(ledgerSeq = (fixture.source.ledgerSeq.toLong() + 1).toString())
            for (count in listOf(64, 256, 512)) {
                val files = files(count)
                val review = confirm(files)
                val expectedWrite = run {
                    val legacy = review.reference(files, fresh)
                    val internal = review.recalculateLocalCashImportWritePlan(files, fresh, {}, now)
                    assertTrue(internal.conclusionUnchanged)
                    assertEquals(legacy.input, internal.input)
                    assertEquals(count, legacy.changes.transactions.size)
                    val expectedWrite = bytes(legacy.changes)
                    assertEquals(expectedWrite, bytes(internal.changes))
                    val previousFull = freezeLocalCashImportPreviewPlan(legacy.plan)
                    val current = freezeLocalCashImportPreviewPlan(internal.plan)
                    val targets = previousFull.getValue("entry_targets").jsonObject
                    val projected = current.getValue("entry_targets").jsonObject
                    assertEquals(count, targets.size)
                    assertEquals(targets.keys, projected.keys)
                    assertTrue(targets.values.all { it.jsonObject.size > 1 })
                    assertTrue(projected.entries.all { (key, value) ->
                        value.jsonObject == JsonObject(mapOf("parent_ids" to targets.getValue(key).jsonObject.getValue("parent_ids")))
                    })
                    assertEquals(previousFull - "entry_targets", current - "entry_targets")
                    assertEquals(review.conclusion(), localCashImportConclusion(fresh, previousFull, legacy.changes))
                    assertEquals(review.conclusion(), localCashImportConclusion(fresh, current, internal.changes))
                    sizes += "$count,${targets.size},${targets.size},${projected.size},${targets.toString().encodeToByteArray().size},${projected.toString().encodeToByteArray().size}"
                    expectedWrite
                }
                // Only the review and prepared inputs should survive into the two repeated command arms.
                repeat(2) {
                    assertEquals(expectedWrite, bytes(review.reference(files, fresh).changes))
                    assertEquals(expectedWrite, bytes(review.recalculateLocalCashImportWrites(files, fresh, {}, now)))
                }
                for ((sample, candidate) in listOf(false, true, true, false, true, false, false, true).withIndex()) {
                    fs.writeFileSync("/proc/self/clear_refs", "5")
                    val startRss = memory("VmRSS")
                    val from = elapsed()
                    val writes = if (candidate) review.recalculateLocalCashImportWrites(files, fresh, {}, now)
                        else review.reference(files, fresh).changes
                    val ms = elapsed() - from
                    val endRss = memory("VmRSS")
                    val high = memory("VmHWM")
                    samples += "$count,$sample,${if (candidate) "projected" else "full"},$ms,$startRss,$endRss,$high"
                    assertEquals(expectedWrite, bytes(writes))
                }
            }
            assertions += "identicalConclusionDisplayAndWriteSet=true"
            assertPreservesExplicitEdit(fresh)
            assertPreservesErrors(fresh)
        } finally {
            val directory = node.env.FT_TARGET_DIAGNOSTIC as String
            fs.writeFileSync("$directory/rebase-target-phases.csv", samples.joinToString("\n", postfix = "\n"))
            fs.writeFileSync("$directory/target-sizes.csv", sizes.joinToString("\n", postfix = "\n"))
            fs.writeFileSync("$directory/checks.txt", assertions.joinToString("\n", postfix = "\n"))
            fs.writeFileSync("$directory/node.txt", node.version as String)
        }
    }

    private fun assertPreservesExplicitEdit(fresh: LedgerSnapshotDto) {
        val files = files(2)
        val initial = calculateLocalCashImportBusinessPlan(files, fixture.source, fixture.input, requireActive = {}, now = now)
        val edit = (initial.first.getValue("entry_targets") as Map<*, *>).keys.first() as String
        val choices = buildJsonArray { add(buildJsonObject {
            put("edit_ref", edit); put("patch", buildJsonObject { put("note", "明确修改𐐷") })
        }) }
        val input = JsonObject(fixture.input + ("entry_choices" to choices))
        val chosen = calculateLocalCashImportBusinessPlan(files, fixture.source, input, initial.first, requireActive = {}, now = now)
        val review = LocalCashImportReview.freeze(input, chosen.first, fixture.source, chosen.second)
        val old = review.reference(files, fresh)
        val actual = review.recalculateLocalCashImportWritePlan(files, fresh, {}, now)
        assertTrue(actual.conclusionUnchanged)
        assertEquals(bytes(old.changes), bytes(actual.changes))
        assertTrue(actual.changes.entries.any { it.note == "明确修改𐐷" })
        assertEquals(old.plan, actual.plan)
        assertions += "explicitEntryEditKeepsCompleteTargetAndWrite=true"
    }

    private class Interrupted : RuntimeException()

    private fun assertPreservesErrors(fresh: LedgerSnapshotDto) {
        val input = files(2)
        val review = confirm(input)
        val previous = linkedMapOf<String, Any?>("parent_ids" to listOf("1"), "unsafe" to Double.NaN)
        assertSame(previous, compactRecoveryEntryTarget(previous))
        assertFailsWith<InvalidCashValue> {
            freezeLocalCashImportPreviewPlan(mapOf("entry_targets" to mapOf("fixture" to previous)))
        }
        fun interrupted(required: () -> Unit, useRecovery: Boolean) {
            if (useRecovery) review.recalculateLocalCashImportWrites(input, fresh, required, now)
            else review.reference(input, fresh, required)
        }
        var expected = 0
        interrupted({ expected++ }, false)
        for (point in 1..expected) {
            for (mode in listOf(false, true)) {
                var calls = 0
                assertFailsWith<Interrupted> { interrupted({ if (++calls == point) throw Interrupted() }, mode) }
                assertEquals(point, calls)
            }
        }
        val changedFiles = input.map { file ->
            val document = checkNotNull(file.document)
            file.copy(document = document.copy(rows = document.rows.map { row ->
                row.copy(fields = checkNotNull(row.fields) + ("note" to "业务内容变化"))
            }))
        }
        assertEquals("plan_changed", assertFailsWith<CashImportPlanError> { review.reference(changedFiles, fresh) }.code)
        assertEquals("plan_changed", assertFailsWith<CashImportPlanError> {
            review.recalculateLocalCashImportWrites(changedFiles, fresh, {}, now)
        }.code)
        assertFailsWith<InvalidCashValue> {
            review.recalculate(fresh) { facts, choices, previous, ids ->
                val legacy = calculateLocalCashImportBusinessPlan(input, facts, choices, previous, ids, {}, now = now)
                legacy.first + ("summary" to mapOf("count" to -1)) to legacy.second
            }
        }
        assertions += "cancellationChangedConclusionAndPublicInvalidInputUnchanged=true"
    }
}
