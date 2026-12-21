package com.finance.tracker.business.domain

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class CashOccurrenceTimeTest {
    @Test fun utcInputRangeIncludes1900Through2100() {
        val first = Instant.parse("1900-01-01T00:00:00Z").epochSeconds
        val end = Instant.parse("2101-01-01T00:00:00Z").epochSeconds
        assertFalse(cashOccurrenceTimeInRange(first - 1))
        assertTrue(cashOccurrenceTimeInRange(first))
        assertTrue(cashOccurrenceTimeInRange(end - 1))
        assertFalse(cashOccurrenceTimeInRange(end))
    }
}
