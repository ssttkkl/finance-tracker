package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashWriteSetDto
import com.finance.tracker.business.contracts.ExistingCashWriteReferenceDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class LocalCashImportEntryMaterializationDiagnosticTest {
    private class Probe {
        private val node = js("process")
        private val fs = js("process.getBuiltinModule('fs')")
        private val header = "fixture,extras,sample,arm,phase,count,ms,rssBytes,highWaterBytes"
        private val output = mutableListOf(header)
        val checks = mutableListOf<String>()
        private fun now(): Double = js("performance.now()")

        fun trace(fixture: String, extras: Int, sample: Int, selected: Boolean): (String, Int) -> Unit {
            fs.writeFileSync("/proc/self/clear_refs", "5")
            val start = now()
            return { phase, count ->
                val elapsed = now() - start
                val status = fs.readFileSync("/proc/self/status", "utf8") as String
                fun memory(field: String): Long =
                    checkNotNull(Regex("^" + field + ":\\s+(\\d+) kB$", RegexOption.MULTILINE).find(status)).groupValues[1].toLong() * 1024
                output += "$fixture,$extras,$sample,${if (selected) "selected" else "all"},$phase,$count,$elapsed,${memory("VmRSS")},${memory("VmHWM")}"
            }
        }

        fun save() {
            val directory = node.env.FT_ENTRY_DIAGNOSTIC as String
            fs.writeFileSync("$directory/entry-phases.csv", output.joinToString("\n", postfix = "\n"))
            fs.writeFileSync("$directory/checks.txt", checks.joinToString("\n", postfix = "\n"))
            fs.writeFileSync("$directory/node.txt", node.version as String)
        }
    }

    @Test
    fun selectedOwnerMaterializationWithUnchangedPreparationAndTopology() {
        val probe = Probe()
        val (source, plan, changes) = LocalCashImportRelationWritesTest().calculate(action = "accept", multipleRows = true)
        try {
            val original = buildLocalCashImportEntryWrites(source, plan, changes)
            assertEquals(3, original.entries.single().members.size)
            assertEquals("9007199254740996", original.entryDependencies.single().expectedRevision)
            // Changing the irrelevant ledger facts must leave the complete serialized write set identical.
            val encoded = cashWriteSetJson.encodeToString(CashWriteSetDto.serializer(), original)
            val sizes = listOf(0, 64, 256)
            for (count in sizes) {
                val snapshot = withExtraEntries(source, count)
                val baseline = buildLocalCashImportEntryWrites(snapshot, plan, changes)
                assertEquals(encoded, cashWriteSetJson.encodeToString(CashWriteSetDto.serializer(), baseline))
                repeat(2) {
                    diagnoseLocalCashImportEntryMaterialization(snapshot, plan, changes, false) { _, _ -> }
                    diagnoseLocalCashImportEntryMaterialization(snapshot, plan, changes, true) { _, _ -> }
                }
                for ((sample, selected) in listOf(false, true, true, false, true, false, false, true).withIndex()) {
                    val phases = mutableMapOf<String, Int>()
                    val sampling = probe.trace("acceptedRefund", count, sample, selected)
                    sampling("start", 0)
                    val value = diagnoseLocalCashImportEntryMaterialization(snapshot, plan, changes, selected) { label, n ->
                        phases[label] = n
                        sampling(label, n)
                    }
                    sampling("return", 0)
                    assertEquals(encoded, cashWriteSetJson.encodeToString(CashWriteSetDto.serializer(), value))
                    assertEquals(count + 1, phases["prepareReferences"])
                    assertEquals(1, phases["topology"])
                    assertEquals(if (selected) 1 else count + 1, phases["oldMembers"])
                    assertEquals(if (selected) 1 else count + 1, phases["oldEntries"])
                    // Common-field application creates two temporary entries before final reconciliation.
                    assertEquals(3, phases["ownerClosureEntries"])
                    assertEquals(3, phases["ownerClosureMembers"])
                }
            }
            probe.checks += "ordinaryAcceptedRefundFullWriteSetAndRevisions=true"
            val only = original.entries.single()
            val missing = original.copy(entries = listOf(only.copy(
                members = only.members.filterNot { it.transaction.reference == ExistingCashWriteReferenceDto("1") },
            )))
            assertFails { validateCashImportWriteSetEntryTopology(missing, source.facts) }
            probe.checks += "omittedOldMemberRejected=true"
            checkFailures(withExtraEntries(source, 2), plan, changes)
            probe.checks += "badMemberBeforeBadEntryAndBeforePlanCheck=true"
            probe.checks += "offScopeDuplicateAndRevisionRejected=true"
            checkTwoMemberOwner(probe)
        } finally {
            probe.save()
        }
    }

    private fun withExtraEntries(source: LedgerSnapshotDto, count: Int): LedgerSnapshotDto {
        val facts = source.facts
        val tx = facts.cashTransactions.single()
        val part = facts.cashTransactionComponents.single()
        val entry = facts.cashEntries.single()
        val member = facts.cashEntryMembers.single()
        val ids = List(count) { (10_000 + it).toString() }
        fun entryId(id: String) = if (id == "10000") "local-entry:0" else "unrelated:$id"
        return source.copy(facts = facts.copy(
            cashTransactions = facts.cashTransactions + ids.map { id ->
                tx.copy(id = id, recordId = "unrelated:$id", occurredAt = "2020-01-01T00:00:00Z")
            },
            cashTransactionComponents = facts.cashTransactionComponents + ids.map { id ->
                part.copy(id = "1$id", cashTransactionId = id)
            },
            cashEntries = facts.cashEntries + ids.map { id ->
                entry.copy(id = entryId(id), rootTransactionId = id, identityTransactionId = id)
            },
            cashEntryMembers = facts.cashEntryMembers + ids.map { id ->
                member.copy(entryId = entryId(id), transactionId = id)
            },
        ))
    }

    private fun checkTwoMemberOwner(probe: Probe) {
        val (source, preview, input) = LocalCashImportRelationWritesTest().calculate(alternatives = true)
        val changes = input.copy(relations = emptyList(), relationGroups = emptyList())
        val parents = JsonArray(listOf(JsonPrimitive("1"), JsonPrimitive("2")))
        val target = JsonObject(mapOf("parent_ids" to parents))
        val patch = JsonObject(mapOf("note" to JsonPrimitive("old owner")))
        val edit = JsonObject(mapOf("target" to target, "patch" to patch))
        val plan = JsonObject(preview + ("entry_edits" to JsonArray(listOf(edit))))
        val facts = source.facts
        val existing = LocalCashRelationContextTest().snapshot().facts.transactionRelations.first()
        val extended = source.copy(facts = facts.copy(
            transactionRelations = listOf(existing),
            cashEntryMembers = facts.cashEntryMembers + facts.cashEntryMembers.single().copy(transactionId = "2"),
        ))
        val old = buildLocalCashImportEntryWrites(extended, plan, changes)
        val counts = mutableMapOf<String, Int>()
        val candidate = diagnoseLocalCashImportEntryMaterialization(extended, plan, changes, true) { stage, count -> counts[stage] = count }
        assertEquals(old, candidate)
        assertEquals(1, counts["ownerClosureEntries"])
        assertEquals(2, counts["ownerClosureMembers"])
        assertTrue(candidate.entries.flatMap { it.members }.any { it.transaction.reference == ExistingCashWriteReferenceDto("2") })
        probe.checks += "secondOldOwnerMemberAndRevisionPreserved=true"

        val orphan = extended.copy(facts = extended.facts.copy(cashEntries = emptyList()))
        val a = assertFails { buildLocalCashImportEntryWrites(orphan, plan, changes) }
        val b = assertFails { diagnoseLocalCashImportEntryMaterialization(orphan, plan, changes, true) { _, _ -> } }
        assertEquals(a::class, b::class)
        assertEquals(a.message, b.message)
        probe.checks += "missingPersistedOwnerRejected=true"
    }

    private fun checkFailures(source: LedgerSnapshotDto, plan: JsonObject, changes: CashWriteSetDto) {
        val facts = source.facts
        val invalid = JsonArray(listOf(JsonPrimitive(false)))
        val badEntries = facts.cashEntries.dropLast(1) + facts.cashEntries.last().copy(manualFields = invalid)
        val badMembers = facts.cashEntryMembers.dropLast(1) + facts.cashEntryMembers.last().copy(standaloneManualFields = invalid)
        val deniedPlan = JsonObject(plan + ("can_commit" to JsonPrimitive(false)))
        fun same(s: LedgerSnapshotDto, p: JsonObject): Throwable {
            val a = assertFails { buildLocalCashImportEntryWrites(s, p, changes) }
            val b = assertFails { diagnoseLocalCashImportEntryMaterialization(s, p, changes, true) { _, _ -> } }
            assertEquals(a::class, b::class)
            assertEquals(a.message, b.message)
            if (a is CashWriteSetReferenceFailure && b is CashWriteSetReferenceFailure) {
                assertEquals(a.code, b.code)
                assertEquals(a.fieldPath, b.fieldPath)
            }
            return a
        }
        assertTrue(same(source.copy(facts = facts.copy(cashEntries = badEntries)), deniedPlan) is IllegalStateException)
        same(source.copy(facts = facts.copy(cashEntries = badEntries, cashEntryMembers = badMembers)), deniedPlan)
        val wrongValues = facts.cashEntryMembers.dropLast(1) + facts.cashEntryMembers.last().copy(standaloneValues = JsonPrimitive(false))
        assertTrue(same(source.copy(facts = facts.copy(cashEntries = badEntries, cashEntryMembers = wrongValues)), deniedPlan) is IllegalArgumentException)
        same(source.copy(facts = facts.copy(cashEntryMembers = facts.cashEntryMembers + facts.cashEntryMembers.last())), deniedPlan)
        same(source.copy(facts = facts.copy(cashEntries = facts.cashEntries + facts.cashEntries.last())), deniedPlan)
        same(source.copy(facts = facts.copy(cashEntries = facts.cashEntries.dropLast(1) +
            facts.cashEntries.last().copy(revision = "unknown"))), deniedPlan)
    }
}
