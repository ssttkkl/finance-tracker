package com.finance.tracker.backend

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 两种 SSE 方言都必须产出与 OpenAI 相同的 canonical 帧序列。 */
internal class AssistantStreamRelaysTest {

    private fun frames(relay: suspend (suspend (JsonObject) -> Unit) -> Unit): List<JsonObject> {
        val collected = mutableListOf<JsonObject>()
        runBlocking { relay { collected.add(it) } }
        return collected
    }

    private fun sse(vararg payloads: String): String =
        payloads.joinToString("") { "event: ignored\ndata: $it\n\n" }

    @Test
    fun anthropicStreamEmitsTextThenCompleteWithAssembledToolArguments() {
        val body = sse(
            """{"type":"message_start"}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"共"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"三笔。"}}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"list_transactions"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"lim"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"it\":3}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
        )
        val collected = frames { emit -> relayAnthropicStream(body.byteInputStream(), emit = emit) }

        assertEquals(listOf("text", "text", "complete"), collected.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("共", collected[0]["value"]!!.jsonPrimitive.content)
        val message = collected.last()["value"]!!.jsonObject
        assertEquals("assistant", message["role"]!!.jsonPrimitive.content)
        assertEquals("共三笔。", message["content"]!!.jsonPrimitive.content)
        val call = (message["tool_calls"]!! as JsonArray).single().jsonObject
        assertEquals("toolu_1", call["id"]!!.jsonPrimitive.content)
        val function = call["function"]!!.jsonObject
        assertEquals("list_transactions", function["name"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", function["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun anthropicStreamRejectsRefusalAndContextOverflow() {
        val refusal = sse(
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"x"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"refusal"}}""",
        )
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayAnthropicStream(refusal.byteInputStream()) { } }
        }
        val overflow = sse("""{"type":"error","error":{"type":"request_too_long"}}""")
        assertFailsWith<LedgerAssistantProviderOverflow> {
            runBlocking { relayAnthropicStream(overflow.byteInputStream()) { } }
        }
        val error = sse("""{"type":"error","error":{"type":"overloaded_error"}}""")
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayAnthropicStream(error.byteInputStream()) { } }
        }
    }

    @Test
    fun geminiStreamEmitsTextThenCompleteWithFunctionCall() {
        val body = sse(
            """{"candidates":[{"content":{"parts":[{"text":"共"}]}}]}""",
            """{"candidates":[{"content":{"parts":[{"text":"三笔。"}]}}]}""",
            """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"list_transactions","args":{"limit":3}}}]},"finishReason":"STOP"}]}""",
        )
        val collected = frames { emit -> relayGeminiStream(body.byteInputStream(), emit = emit) }

        assertEquals(listOf("text", "text", "complete"), collected.map { it["type"]!!.jsonPrimitive.content })
        val message = collected.last()["value"]!!.jsonObject
        assertEquals("共三笔。", message["content"]!!.jsonPrimitive.content)
        val function = (message["tool_calls"]!! as JsonArray).single().jsonObject["function"]!!.jsonObject
        assertEquals("list_transactions", function["name"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", function["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiStreamRejectsBlockedResponses() {
        val blocked = sse("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayGeminiStream(blocked.byteInputStream()) { } }
        }
    }

    @Test
    fun unknownToolsAndEmptyTextAreRejectedBeforeReachingTheClient() {
        val unknownTool = sse(
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"drop_database"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
        )
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayAnthropicStream(unknownTool.byteInputStream()) { } }
        }
        val emptyText = sse("""{"candidates":[{"content":{"parts":[]},"finishReason":"STOP"}]}""")
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayGeminiStream(emptyText.byteInputStream()) { } }
        }
    }

    @Test
    fun parallelAnthropicToolBlocksStaySeparateAndOnlyOneCallSurvives() {
        val body = sse(
            """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"list_accounts"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_2","name":"list_categories"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
        )
        // canonical 合同只接受一条工具调用，并行块必须被拒绝，不能拼成坏调用透传。
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayAnthropicStream(body.byteInputStream()) { } }
        }
    }

    @Test
    fun geminiTruncatedOrBlockedResponsesAreRejected() {
        val truncated = sse("""{"candidates":[{"content":{"parts":[{"text":"半句"}]},"finishReason":"MAX_TOKENS"}]}""")
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayGeminiStream(truncated.byteInputStream()) { } }
        }
        val parallel = sse(
            """{"candidates":[{"content":{"parts":[
                {"functionCall":{"name":"list_accounts","args":{}}},
                {"functionCall":{"name":"list_categories","args":{}}}]},"finishReason":"STOP"}]}""",
        )
        assertFailsWith<LedgerAssistantUnavailable> {
            runBlocking { relayGeminiStream(parallel.byteInputStream()) { } }
        }
    }

    @Test
    fun multimodalTextBlocksAreIgnoredWithoutBreakingTheStream() {
        val body = sse(
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"好"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
        )
        val collected = frames { emit -> relayAnthropicStream(body.byteInputStream(), emit = emit) }
        assertEquals(2, collected.size)
        assertTrue(collected.first()["type"]!!.jsonPrimitive.content == "text")
    }
}
