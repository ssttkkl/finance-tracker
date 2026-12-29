package com.finance.tracker.presentation

import com.finance.tracker.domain.AssistantDelivery
import com.finance.tracker.client.LedgerAssistantDeliveryStatus
import com.finance.tracker.data.LedgerAssistantFile
import com.finance.tracker.domain.AssistantMessage
import com.finance.tracker.domain.LedgerAssistantToolStatus
import com.finance.tracker.domain.AssistantToolTrace
import com.finance.tracker.domain.StructuredObject
import kotlin.test.Test
import kotlin.test.assertEquals

class AssistantReplyCopyTest {
    @Test
    fun rawMarkdownAppearsOnceAfterEachCompletedTurnWithText() {
        val rows = listOf(
            listOf(delivery("first")),
            listOf(AssistantMessage(reply = "**第一段**")),
            listOf(AssistantMessage(toolTrace = AssistantToolTrace("run_script", StructuredObject(emptyMap()), LedgerAssistantToolStatus.COMPLETED, null, null))),
            listOf(AssistantMessage(reply = "[第二段](https://example.org)")),
            listOf(AssistantMessage(attachment = LedgerAssistantFile("a", "report.csv", "text/csv", 51, attached = true))),
            listOf(delivery("second", LedgerAssistantDeliveryStatus.SENDING)),
            listOf(AssistantMessage(reply = "流式文字")),
        )
        assertEquals(mapOf(4 to AssistantReplyCopy("**第一段**\n\n[第二段](https://example.org)", null)), assistantReplyCopies(rows, latestPending = false))
        val completed = rows.toMutableList().apply { this[5] = listOf(delivery("second")) }
        assertEquals(mapOf(4 to AssistantReplyCopy("**第一段**\n\n[第二段](https://example.org)", null), 6 to AssistantReplyCopy("流式文字", null)),
            assistantReplyCopies(completed, latestPending = false))
        assertEquals(mapOf(4 to AssistantReplyCopy("**第一段**\n\n[第二段](https://example.org)", null)),
            assistantReplyCopies(completed, latestPending = true))
    }

    @Test
    fun missingBodyOrPendingToolDoesNotOfferCopy() {
        val rows = listOf(
            listOf(delivery("empty")),
            listOf(AssistantMessage(reply = "  ")),
            listOf(delivery("draft")),
            listOf(AssistantMessage(reply = "请核对")),
            listOf(AssistantMessage(toolTrace = AssistantToolTrace(
                "run_script", StructuredObject(emptyMap()), LedgerAssistantToolStatus.WAITING, null, null,
            ))),
        )
        assertEquals(emptyMap(), assistantReplyCopies(rows, latestPending = false))
    }

    @Test
    fun yesterdayTakesPriorityAcrossNewYear() {
        assertEquals(AssistantReplyDay.YESTERDAY, assistantReplyDay("2025-12-31", "2026-01-01"))
        assertEquals(AssistantReplyDay.YESTERDAY, assistantReplyDay("2024-02-29", "2024-03-01"))
        assertEquals(AssistantReplyDay.TODAY, assistantReplyDay("2026-01-01", "2026-01-01"))
        assertEquals(AssistantReplyDay.THIS_YEAR, assistantReplyDay("2026-01-01", "2026-02-01"))
        assertEquals(AssistantReplyDay.OTHER_YEAR, assistantReplyDay("2025-12-30", "2026-01-01"))
    }

    private fun delivery(id: String, status: LedgerAssistantDeliveryStatus = LedgerAssistantDeliveryStatus.DELIVERED) =
        AssistantMessage(delivery = AssistantDelivery(id, "用户文本", status = status))
}
