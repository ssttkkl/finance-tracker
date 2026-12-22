package com.finance.tracker.presentation

import com.finance.tracker.client.LedgerAssistantDeliveryStatus
import com.finance.tracker.domain.AssistantDelivery
import com.finance.tracker.data.LedgerAssistantDraft
import com.finance.tracker.data.LedgerAssistantFile
import com.finance.tracker.domain.AssistantMessage
import com.finance.tracker.domain.LedgerAssistantToolStatus
import com.finance.tracker.domain.AssistantToolTrace
import com.finance.tracker.domain.StructuredObject
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LedgerAssistantRowsTest {
    @Test
    fun confirmationRemainsBeforeTheReplyThatFollowsTheWrite() {
        val trace = AssistantToolTrace("run_script", StructuredObject(emptyMap()), LedgerAssistantToolStatus.SAVED, null, null)
        val card = LedgerAssistantDraft("card", "call", JsonObject(emptyMap())).display
        val messages = listOf(AssistantMessage(toolTrace = trace, confirmation = card), AssistantMessage(reply = "Recorded."))
        val rows = assistantMessageRows(messages)
        assertEquals(listOf(listOf(messages[0]), listOf(messages[1])), rows)
    }

    @Test
    fun attachmentsFollowCompletedTextAndAreDeferredDuringStreaming() {
        val input = AssistantMessage(delivery = AssistantDelivery("turn", "Export", LedgerAssistantDeliveryStatus.SENDING))
        val file = LedgerAssistantFile("csv", "report.csv", "text/csv", 18, attached = true)
        val messages = listOf(input, AssistantMessage(attachment = file), AssistantMessage(reply = "Exported."))
        val finished = assistantMessageRows(messages).flatten()
        assertEquals("Exported.", finished[1].reply)
        assertEquals(file, finished.last().attachment)
        assertFalse(assistantMessageRows(messages, deferLatestFiles = true).flatten().any { it.attachment != null })
        val next = AssistantMessage(delivery = AssistantDelivery("next", "Another question", LedgerAssistantDeliveryStatus.SENDING))
        assertEquals(file, assistantMessageRows(messages + next, deferLatestFiles = true).flatten()[2].attachment)
    }
}
