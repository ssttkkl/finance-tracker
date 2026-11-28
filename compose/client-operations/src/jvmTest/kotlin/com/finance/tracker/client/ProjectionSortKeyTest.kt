package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.domain.CashProjectionDomainFailure
import com.finance.tracker.business.domain.buildLocalCashProjections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json

class ProjectionSortKeyTest {
    private val snapshot = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json"))
        .use { Json.decodeFromString<LedgerSnapshotDto>(it.readBytes().decodeToString()) }
    private val row = snapshot.facts.cashTransactions.single()

    @Test
    fun remembersExactIdsAboveJavaScriptSafeRangeAndIgnoresDeletedFacts() {
        val upper = row.copy(id = Long.MAX_VALUE.toString(), recordId = "upper")
        val lower = row.copy(id = "9007199254740993", recordId = "lower")
        val deleted = row.copy(id = "malformed", deletedAt = row.createdAt)
        val ordered = snapshot.copy(facts = snapshot.facts.copy(cashTransactions = listOf(row, lower, upper)))
        val reversed = snapshot.copy(facts = snapshot.facts.copy(cashTransactions = listOf(upper, deleted, lower, row)))
        val reference = buildLocalCashProjections(ordered)
        assertEquals(reference, buildLocalCashProjections(reversed))
        assertEquals(setOf(row.id.toLong(), 9007199254740993L, Long.MAX_VALUE), reference.memberIds)
    }

    @Test
    fun preservesDuplicateAndMalformedValidation() {
        val comparableId = row.copy(id = "+${row.id}", recordId = "duplicate numeric ID")
        assertEquals("projection.invalid_fact", assertFailsWith<CashProjectionDomainFailure> {
            buildLocalCashProjections(snapshot.copy(facts = snapshot.facts.copy(cashTransactions = listOf(row, comparableId))))
        }.code)
        fun failure(id: String, amount: String?): String? = assertFailsWith<NumberFormatException> {
            buildLocalCashProjections(snapshot.copy(facts = snapshot.facts.copy(cashTransactions = listOf(row.copy(id = id, amount = amount)))))
        }.message
        assertEquals(failure(row.id, "bad amount"), failure("bad identity", "bad amount"))
        assertFailsWith<NumberFormatException> {
            buildLocalCashProjections(snapshot.copy(facts = snapshot.facts.copy(cashTransactions = listOf(row, row.copy(id = "bad identity")))))
        }
    }
}
