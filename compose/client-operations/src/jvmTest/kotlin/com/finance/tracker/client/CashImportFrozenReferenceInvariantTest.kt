package com.finance.tracker.client

import com.finance.tracker.business.contracts.FrozenCashImportRequestReference
import com.finance.tracker.business.contracts.StoredCashImportSubmission
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CashImportFrozenReferenceInvariantTest {
    private val reference = FrozenCashImportRequestReference("local-generation", 1, 2, "fixture")

    @Test
    fun inlineRequestsAndLocalReferencesAreDistinctRepresentations() {
        val inline = StoredCashImportSubmission("batch", "{}")
        assertEquals("""{"key":"batch","request":"{}"}""", Json.encodeToString(inline))
        val referenceOnly = StoredCashImportSubmission("batch", null, requestReference = reference)
        assertNull(referenceOnly.request)
        assertEquals(referenceOnly, Json.decodeFromString(Json.encodeToString(referenceOnly)))

        assertFailsWith<IllegalStateException> { StoredCashImportSubmission("batch", null) }
        assertFailsWith<IllegalStateException> {
            StoredCashImportSubmission("batch", "{}", requestReference = reference)
        }
        assertFailsWith<IllegalStateException> {
            StoredCashImportSubmission("batch", null, transport = "{}", requestReference = reference)
        }
        assertFailsWith<IllegalStateException> { ClientCashImportReviewedCommand("rules", null, "{}") }
        assertFailsWith<IllegalStateException> { ClientCashImportReviewedCommand("rules", "{}", "{}", reference) }
    }
}
