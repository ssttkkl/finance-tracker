package com.finance.tracker.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class LedgerAssistantHistoryWindowTest {
    @Test
    fun keepsCompletedToolPairWhenItFits() {
        val messages = question("先查账户") + call + result + answer + question("第二个账户")
        assertEquals(messages, assistantHistoryWindow(messages, 4096))
    }

    @Test
    fun removesWholeOldRoundWhenItDoesNotFit() {
        val older = question("先查账户") + call + result + answer
        val recent = question("继续核对") + answer + question("再导出")
        val exactBudget = JsonArray(recent).toString().encodeToByteArray().size
        assertEquals(recent, assistantHistoryWindow(older + recent, exactBudget))
    }

    @Test
    fun keepsTheToolPairBeforeACorrectionEvenUnderPressure() {
        val round = question("记38元") + draft + cancellation + question("改成36元")
        assertEquals(round, assistantHistoryWindow(round, 1))
    }

    @Test
    fun neverStartsOldHistoryWithADetachedCorrection() {
        val original = question("记38元") + draft + cancellation
        val correction = question("改成36元") + answer
        val current = question("再导出")
        val budget = JsonArray(correction + current).toString().encodeToByteArray().size
        assertEquals(current, assistantHistoryWindow(original + correction + current, budget))
    }

    private fun question(text: String) = listOf(message("""{"role":"user","content":"$text"}"""))
    private val call = message("""{"role":"assistant","content":null,"tool_calls":[{"id":"one","type":"function","function":{"name":"list_accounts","arguments":"{}"}}]}""")
    private val result = message("""{"role":"tool","tool_call_id":"one","content":"{}"}""")
    private val draft = message("""{"role":"assistant","tool_calls":[{"id":"draft","type":"function","function":{"name":"create_transaction","arguments":"{\"amount\":\"38\"}"}}]}""")
    private val cancellation = message("""{"role":"tool","tool_call_id":"draft","content":"{\"status\":\"cancelled\"}"}""")
    private val answer = message("""{"role":"assistant","content":"已核对"}""")
    private fun message(json: String) = Json.parseToJsonElement(json) as JsonObject
}
