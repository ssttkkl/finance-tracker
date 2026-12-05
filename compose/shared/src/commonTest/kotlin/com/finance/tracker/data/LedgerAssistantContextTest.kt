package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerAssistantContextPolicy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LedgerAssistantContextTest {
    @Test
    fun onlyPrunesUnderPressureAndCanReadExactOriginal() = runTest {
        val result = "前😀" + "中".repeat(8_300) + "尾"
        val exchange = listOf(user("核对"), call, tool(result), user("导出"))
        val context = LedgerAssistantContext("local-chat")
        var summaries = 0
        val summarize: suspend (JsonArray) -> String = { summaries++; "Unexpected summary" }
        assertEquals(JsonArray(exchange), context.project(exchange, LedgerAssistantContextPolicy(50_000), summarize = summarize))

        val window = context.project(exchange, LedgerAssistantContextPolicy(20_000), summarize = summarize)
        assertTrue("result:local-chat:2" in window.toString())
        assertTrue("前😀" in window.toString())
        assertTrue("尾" in window.toString())
        assertFalse(result in window.toString())
        assertEquals(0, summaries)
        assertEquals(result, readAll(context, "result:local-chat:2"))
        assertEquals(JsonPrimitive("unknown_result"), context.readResult("result:other-chat:2", 0)["error"])
        assertEquals(JsonPrimitive("unknown_result"), context.readResult("result:local-chat:1", 0)["error"])
    }

    @Test
    fun compactsBalancedHistoryAndReusesCheckpointAfterOpening() = runTest {
        val previous = listOf(user("核对"), call, tool("100 USD"), reply("详情".repeat(2000)))
        val active = listOf(user("继续上次"))
        val full = previous + active
        val context = LedgerAssistantContext("local-chat")
        val budget = LedgerAssistantContextPolicy(3000)
        val project = context.project(full, budget) { selected ->
            assertEquals(4, selected.size)
            assertTrue("result:local-chat:2" in selected.toString())
            "An earlier lookup returned 100 USD [result:local-chat:2]."
        }
        assertEquals(active, project.drop(1))
        assertTrue("<compacted-summary>" in project.first().toString())
        val reopened = LedgerAssistantContext("local-chat", context.projection)
        assertEquals(project, reopened.project(full, budget) { error("Already compacted") })
        assertEquals("100 USD", readAll(reopened, "result:local-chat:2"))
    }

    @Test
    fun doesNotReplaceHistoryWithAnOversizedSummary() = runTest {
        val raw = listOf(user("核对"), reply("record ".repeat(500)), user("继续"))
        val context = LedgerAssistantContext("local-chat")
        assertFailsWith<ApiFailure> {
            context.project(raw, LedgerAssistantContextPolicy(20_000, triggerTokens = 450, retainTokens = 250)) {
                "bloated ".repeat(1000)
            }
        }
        assertEquals(JsonArray(raw), context.project(raw, LedgerAssistantContextPolicy(20_000)) { error("No pressure") })
    }

    @Test
    fun preservesCurrentUserAndLatestToolAfterCompactingAClosedExchange() = runTest {
        val input = user("核对三笔")
        val firstTool = tool("old detail ".repeat(500))
        val active = listOf(input, call, firstTool, call, tool("latest result"))
        val context = LedgerAssistantContext("local-chat")
        val history = context.project(active, LedgerAssistantContextPolicy(4000)) { selected ->
            assertEquals(input, selected.first())
            assertTrue("result:local-chat:2" in selected.last().toString())
            "One lookup completed. See result:local-chat:2."
        }
        assertEquals(listOf(input, call, active.last()), history.drop(1))
        val fresh = user("继续")
        val next = context.project(active + reply("完成") + fresh, LedgerAssistantContextPolicy(4000)) {
            error("Already compacted")
        }
        assertFalse(input in next)
        assertEquals(fresh, next.last())
    }

    @Test
    fun rejectsInventedOrForeignReferencesAndDoesNotUpdateProjection() = runTest {
        val full = listOf(user("核对"), call, tool("100 USD"), reply("详情".repeat(2000)), user("继续"))
        val context = LedgerAssistantContext("local-chat")
        for (reference in listOf("result:foreign:2", "result:local-chat:3")) {
            assertFailsWith<ApiFailure> {
                context.project(full, LedgerAssistantContextPolicy(3000)) { "Check $reference." }
            }
            assertEquals(0, context.projection.coveredMessages)
        }
    }

    @Test
    fun resultDirectoryStillFindsEveryOriginalWhenTheSummaryOmitsReferences() = runTest {
        val outputs = (1..22).map { "Result $it" }
        val raw = listOf(user("核对")) + outputs.flatMap { listOf(call, tool(it)) } +
            listOf(reply("详细".repeat(2000)), user("继续"))
        val context = LedgerAssistantContext("local-chat")
        val window = context.project(raw, LedgerAssistantContextPolicy(3000)) { "Earlier lookups were completed." }
        assertFalse("result:local-chat" in window.toString())
        val first = context.readResult(null, 0)
        assertEquals(20, (first["results"] as JsonArray).size)
        val tail = context.readResult(null, (first.getValue("next_offset") as JsonPrimitive).content.toInt())
        val remaining = (tail["results"] as JsonArray).filterIsInstance<JsonObject>()
        assertEquals(2, remaining.size)
        val oldestReference = (remaining.last().getValue("result_ref") as JsonPrimitive).content
        assertEquals("Result 1", readAll(context, oldestReference))
        assertFalse("next_offset" in tail)
    }

    @Test
    fun explicitOverflowGetsOnlyOneSmallerRetry() = runTest {
        var attempts = 0
        assertFailsWith<ApiFailure> {
            assistantRecoverExplicitOverflow(JsonArray(listOf(user("long input"))), { JsonArray(listOf(user("short"))) }) {
                attempts++
                throw ApiFailure("assistant_provider_context_overflow", 400)
            }
        }
        assertEquals(2, attempts)
        attempts = 0
        assertFailsWith<ApiFailure> {
            assistantRecoverExplicitOverflow(JsonArray(listOf(user("only"))), { error("Connection failure cannot compact") }) {
                attempts++
                throw ApiFailure("assistant_unavailable", 503)
            }
        }
        assertEquals(1, attempts)
        attempts = 0
        assertFailsWith<ApiFailure> {
            val unchanged = JsonArray(listOf(user("same")))
            assistantRecoverExplicitOverflow(unchanged, { unchanged }) {
                attempts++
                throw ApiFailure("assistant_provider_context_overflow", 400)
            }
        }
        assertEquals(1, attempts)
    }

    private fun readAll(context: LedgerAssistantContext, reference: String): String = buildString {
        var offset = 0
        do {
            val page = context.readResult(reference, offset)
            append((page.getValue("text") as JsonPrimitive).content)
            offset = (page["next_offset"] as? JsonPrimitive)?.content?.toInt() ?: break
        } while (true)
    }

    private fun user(value: String) = buildJsonObject { put("role", "user"); put("content", value) }
    private fun reply(value: String) = buildJsonObject { put("role", "assistant"); put("content", value) }
    private fun tool(value: String) = buildJsonObject { put("role", "tool"); put("tool_call_id", "one"); put("content", value) }
    private val call = buildJsonObject {
        put("role", "assistant")
        put("tool_calls", JsonArray(listOf(buildJsonObject {
            put("id", "one")
            put("function", buildJsonObject { put("name", "list_accounts") })
        })))
    }
}
