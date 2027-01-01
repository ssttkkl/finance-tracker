package com.finance.tracker

import com.finance.tracker.domain.CashFilters
import com.finance.tracker.presentation.LedgerStatus
import com.finance.tracker.presentation.ledgerStatus
import com.finance.tracker.presentation.withLedgerStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class LedgerStatusTest {
    @Test fun allKeepsPendingAndItsImportScope() {
        for (filters in listOf(
            CashFilters(confirmationStatus = "pending", importReceiptId = "receipt"),
            CashFilters(confirmationStatus = "pending", importTransactionIds = setOf("1")),
            CashFilters(confirmationStatus = "pending"),
        )) {
            for (status in listOf(LedgerStatus.All, LedgerStatus.Draft, LedgerStatus.Suggestion)) {
                assertEquals(filters, filters.withLedgerStatus(status).withLedgerStatus(LedgerStatus.All))
            }
        }
    }

    @Test fun changingStatusReplacesPreviousChoiceAndKeepsOtherFilters() {
        val filters = CashFilters(counterparty = "coffee", economicType = "expense", hideZeroAmount = false)
        for (first in LedgerStatus.entries) for (second in LedgerStatus.entries) {
            val query = filters.withLedgerStatus(first).withLedgerStatus(second)
            assertEquals(second, query.ledgerStatus)
            assertEquals(filters, query.withLedgerStatus(LedgerStatus.All))
        }
        assertEquals("confirmed", filters.withLedgerStatus(LedgerStatus.Normal).confirmationStatus)
        assertEquals("relation_pending", filters.withLedgerStatus(LedgerStatus.Suggestion).state)
        assertEquals("draft", filters.withLedgerStatus(LedgerStatus.Draft).state)
    }
}
