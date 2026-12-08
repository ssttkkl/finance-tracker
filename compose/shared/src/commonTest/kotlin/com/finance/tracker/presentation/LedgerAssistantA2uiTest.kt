package com.finance.tracker.presentation

import dev.ynagai.a2ui.core.protocol.ActionMessage
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LedgerAssistantA2uiTest {
    @Test
    fun onlyActionsDeclaredByTheSourceCardCanDispatch() {
        val fields = buildJsonObject { put("amount", "36.50") }
        val event = ActionMessage(
            name = "confirm", surfaceId = "draft-1", sourceComponentId = "root",
            timestamp = "2026-12-06T00:00:00Z", context = fields,
        )

        assertEquals(fields, ledgerAssistantActionContext(event, "draft-1", setOf("confirm")))
        assertNull(ledgerAssistantActionContext(event, "draft-2", setOf("confirm")))
        assertNull(ledgerAssistantActionContext(event.copy(sourceComponentId = "other"), "draft-1", setOf("confirm")))
        assertNull(ledgerAssistantActionContext(event.copy(name = "delete"), "draft-1", setOf("confirm")))
    }
}
