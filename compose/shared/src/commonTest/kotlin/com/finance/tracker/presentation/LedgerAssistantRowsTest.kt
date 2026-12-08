package com.finance.tracker.presentation

import com.finance.tracker.client.LedgerAssistantDelivery
import com.finance.tracker.data.LedgerAssistantDraft
import com.finance.tracker.data.LedgerAssistantFile
import com.finance.tracker.data.LedgerAssistantMessage
import com.finance.tracker.data.LedgerAssistantToolStatus
import com.finance.tracker.data.LedgerAssistantToolTrace
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LedgerAssistantRowsTest {
    @Test
    fun confirmationRemainsBeforeTheReplyThatFollowsTheWrite() {
        val trace = LedgerAssistantToolTrace("run_script", JsonObject(emptyMap()), LedgerAssistantToolStatus.SAVED)
        val card = LedgerAssistantDraft("card", "call", JsonObject(emptyMap()))
        val messages = listOf(LedgerAssistantMessage(toolTrace = trace, confirmation = card), LedgerAssistantMessage(reply = "Recorded."))
        val rows = assistantMessageRows(messages)
        assertEquals(listOf(listOf(messages[0]), listOf(messages[1])), rows)
    }

    @Test
    fun attachmentsFollowCompletedTextAndAreDeferredDuringStreaming() {
        val input = LedgerAssistantMessage(delivery = LedgerAssistantDelivery("turn", "Export"))
        val file = LedgerAssistantFile("csv", "report.csv", "text/csv", 18, attached = true)
        val messages = listOf(input, LedgerAssistantMessage(attachment = file), LedgerAssistantMessage(reply = "Exported."))
        val finished = assistantMessageRows(messages).flatten()
        assertEquals("Exported.", finished[1].reply)
        assertEquals(file, finished.last().attachment)
        assertFalse(assistantMessageRows(messages, deferLatestFiles = true).flatten().any { it.attachment != null })
        val next = LedgerAssistantMessage(delivery = LedgerAssistantDelivery("next", "Another question"))
        assertEquals(file, assistantMessageRows(messages + next, deferLatestFiles = true).flatten()[2].attachment)
    }
}
