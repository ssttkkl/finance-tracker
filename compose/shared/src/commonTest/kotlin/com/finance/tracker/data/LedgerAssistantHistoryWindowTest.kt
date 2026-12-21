package com.finance.tracker.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class LedgerAssistantHistoryWindowTest {
    @Test
    fun keepsCompletedToolPairWhenItFits() = kotlinx.coroutines.test.runTest {
        val messages = question("先查账户") + call + result + answer + question("第二个账户")
        val policy = com.finance.tracker.business.contracts.LedgerAssistantContextPolicy(4096)
        assertEquals(JsonArray(messages), LedgerAssistantContext().project(messages, policy) { error("no overflow") })
    }

    @Test
    fun correctionContinuesTheSameRoundAsTheOriginalWrite() {
        val messages = question("记38元") + draft + cancellation + question("改成36元") + answer + question("再导出")
        assertEquals(listOf(0, 5), messages.indices.filter { assistantStartsRound(messages, it) })
    }

    private fun question(text: String) = listOf(message("""{"role":"user","content":"$text"}"""))
    private val call = message("""{"role":"assistant","content":null,"tool_calls":[{"id":"one","type":"function","function":{"name":"read_skill","arguments":"{\"skill_id\":\"ft-api\"}"}}]}""")
    private val result = message("""{"role":"tool","tool_call_id":"one","content":"{}"}""")
    private val draft = message("""{"role":"assistant","tool_calls":[{"id":"draft","type":"function","function":{"name":"run_script","arguments":"{\"skill_id\":\"ledger-record\",\"resource\":\"draft.js\"}"}}]}""")
    private val cancellation = message("""{"role":"tool","tool_call_id":"draft","content":"{\"status\":\"cancelled\"}"}""")
    private val answer = message("""{"role":"assistant","content":"已核对"}""")
    private fun message(json: String) = Json.parseToJsonElement(json) as JsonObject
}
