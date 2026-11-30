package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotSection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SnapshotProbeRowTest {
    @Test
    fun rejectsValidJsonMissingFieldsInASectionOutsideFirstCashPage() {
        val section = LedgerSnapshotSection.ACCOUNT_ALIASES.ordinal
        assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> {
            validateSnapshotProbeRow(section, "{}")
        }.code)
    }
}
