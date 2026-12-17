package com.finance.tracker.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 三种上游协议都翻译到同一套 canonical 请求/响应，业务侧不感知协议差异。 */
internal class AssistantProtocolsTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val toolDescriptor = json(
        """{"type":"function","function":{"name":"list_transactions","description":"Read one page of transactions.",
        "parameters":{"type":"object","properties":{"limit":{"type":"integer"}}}}}""",
    )

    private fun conversation(): JsonArray = buildJsonArray {
        add(buildJsonObject { put("role", "system"); put("content", "你是账本助手") })
        add(buildJsonObject { put("role", "user"); put("content", "最近三笔") })
        add(buildJsonObject {
            put("role", "assistant")
            put("content", JsonPrimitive(""))
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", "call_1")
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", "list_transactions")
                        put("arguments", """{"limit":3}""")
                    })
                })
            })
        })
        add(buildJsonObject {
            put("role", "tool")
            put("tool_call_id", "call_1")
            put("content", """{"transactions":[]}""")
        })
    }

    private fun canonical(maxTokens: Int? = null): JsonObject = buildJsonObject {
        put("model", "test-model")
        maxTokens?.let { put("max_tokens", it) }
        put("messages", conversation())
        put("tools", buildJsonArray { add(toolDescriptor) })
        put("parallel_tool_calls", false)
    }

    @Test
    fun anthropicRequestCarriesSystemToolsAndToolResults() {
        val request = anthropicRequest(canonical(maxTokens = 1024), stream = true)

        assertEquals("test-model", request["model"]!!.jsonPrimitive.content)
        assertEquals(1024, request["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals("你是账本助手", request["system"]!!.jsonPrimitive.content)
        assertTrue(request["stream"]!!.jsonPrimitive.content.toBoolean())

        val messages = request["messages"]!! as JsonArray
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        val toolUse = messages[1].jsonObject["content"]!!.let { (it as JsonArray).single() }.jsonObject
        assertEquals("tool_use", toolUse["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolUse["id"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", toolUse["input"].toString())
        val toolResult = messages[2].jsonObject["content"]!!.let { (it as JsonArray).single() }.jsonObject
        assertEquals("tool_result", toolResult["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolResult["tool_use_id"]!!.jsonPrimitive.content)

        val tool = (request["tools"]!! as JsonArray).single().jsonObject
        assertEquals("list_transactions", tool["name"]!!.jsonPrimitive.content)
        assertEquals("object", tool["input_schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun anthropicRequestDefaultsMaxTokensAndOmitsStreamWhenBuffered() {
        val request = anthropicRequest(canonical(), stream = false)
        assertEquals(4096, request["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertTrue("stream" !in request)
    }

    @Test
    fun anthropicResponseFoldsTextAndToolUseIntoCanonicalChoice() {
        val choice = anthropicChoice(json(
            """{"stop_reason":"tool_use","content":[
                {"type":"text","text":"我先查一下。"},
                {"type":"tool_use","id":"toolu_9","name":"list_transactions","input":{"limit":3}}]}""",
        ))

        assertEquals("tool_calls", choice["finish_reason"]!!.jsonPrimitive.content)
        val message = choice["message"]!!.jsonObject
        assertEquals("assistant", message["role"]!!.jsonPrimitive.content)
        assertEquals("我先查一下。", message["content"]!!.jsonPrimitive.content)
        val call = (message["tool_calls"]!! as JsonArray).single().jsonObject
        assertEquals("toolu_9", call["id"]!!.jsonPrimitive.content)
        assertEquals("list_transactions", call["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun anthropicRefusalAndMaxTokensBecomeUnavailable() {
        assertFailsWith<LedgerAssistantUnavailable> {
            anthropicChoice(json("""{"stop_reason":"max_tokens","content":[{"type":"text","text":"半句"}]}"""))
        }
        assertFailsWith<LedgerAssistantUnavailable> {
            anthropicChoice(json("""{"stop_reason":"refusal","content":[]}"""))
        }
    }

    @Test
    fun geminiRequestUsesSystemInstructionAndReverseMapsToolResultNames() {
        val request = geminiRequest(canonical(maxTokens = 512))

        assertEquals("你是账本助手",
            request["systemInstruction"]!!.jsonObject["parts"]!!.let { (it as JsonArray).single() }
                .jsonObject["text"]!!.jsonPrimitive.content)

        val contents = request["contents"]!! as JsonArray
        assertEquals(listOf("user", "model", "user"), contents.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        val modelCall = (contents[1].jsonObject["parts"]!! as JsonArray).single().jsonObject
            .let { it["functionCall"]!!.jsonObject }
        assertEquals("list_transactions", modelCall["name"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", modelCall["args"].toString())
        val functionResponse = (contents[2].jsonObject["parts"]!! as JsonArray).single().jsonObject
            .let { it["functionResponse"]!!.jsonObject }
        assertEquals("list_transactions", functionResponse["name"]!!.jsonPrimitive.content)
        assertEquals("""{"transactions":[]}""",
            functionResponse["response"]!!.jsonObject["result"]!!.jsonPrimitive.content)

        val declarations = (request["tools"]!! as JsonArray).single().jsonObject["functionDeclarations"]!! as JsonArray
        assertEquals("list_transactions", declarations.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(512, request["generationConfig"]!!.jsonObject["maxOutputTokens"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun geminiResponseFoldsPartsIntoCanonicalChoice() {
        val choice = geminiChoice(json(
            """{"candidates":[{"content":{"parts":[{"text":"共三笔。"},
                {"functionCall":{"name":"list_transactions","args":{"limit":3}}}]},"finishReason":"STOP"}]}""",
        ))

        assertEquals("tool_calls", choice["finish_reason"]!!.jsonPrimitive.content)
        val message = choice["message"]!!.jsonObject
        assertEquals("共三笔。", message["content"]!!.jsonPrimitive.content)
        val call = (message["tool_calls"]!! as JsonArray).single().jsonObject
        assertEquals("list_transactions", call["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("""{"limit":3}""", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiSafetyAndEmptyCandidatesBecomeUnavailable() {
        assertFailsWith<LedgerAssistantUnavailable> {
            geminiChoice(json("""{"candidates":[{"content":{"parts":[{"text":"x"}]},"finishReason":"SAFETY"}]}"""))
        }
        assertFailsWith<LedgerAssistantUnavailable> { geminiChoice(json("""{"candidates":[]}""")) }
    }

    @Test
    fun allProtocolsTranslateTheSameAnswerToTheSameCanonicalChoice() {
        val openAi = openAiChoice(json(
            """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"好",
                "tool_calls":[{"id":"call_1","type":"function",
                "function":{"name":"list_transactions","arguments":"{\"limit\":3}"}}]}}]}""",
        ))
        val anthropic = anthropicChoice(json(
            """{"stop_reason":"tool_use","content":[{"type":"text","text":"好"},
                {"type":"tool_use","id":"call_1","name":"list_transactions","input":{"limit":3}}]}""",
        ))
        val gemini = geminiChoice(json(
            """{"candidates":[{"content":{"parts":[{"text":"好"},
                {"functionCall":{"name":"list_transactions","args":{"limit":3}}}]}}]}""",
        ))

        fun shape(choice: JsonObject): String {
            val message = choice["message"]!!.jsonObject
            val call = (message["tool_calls"]!! as JsonArray).single().jsonObject
            val function = call["function"]!!.jsonObject
            return listOf(
                choice["finish_reason"]!!.jsonPrimitive.content,
                message["role"]!!.jsonPrimitive.content,
                message["content"]!!.jsonPrimitive.content,
                (call["type"] as JsonPrimitive).content,
                function["name"]!!.jsonPrimitive.content,
                function["arguments"]!!.jsonPrimitive.content,
            ).joinToString("|")
        }

        assertEquals(shape(openAi), shape(anthropic))
        assertEquals(shape(openAi), shape(gemini))
        assertEquals(
            """{"limit":3}""",
            Json.parseToJsonElement(
                shape(gemini).substringAfterLast('|'),
            ).toString(),
        )
    }

    @Test
    fun endpointsFollowBaseUrlAndFullAddressSwitch() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            assistantEndpoint("https://api.openai.com/v1", false, ASSISTANT_PROTOCOL_OPENAI, "gpt-5").toString(),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            assistantEndpoint("https://api.anthropic.com", false, ASSISTANT_PROTOCOL_ANTHROPIC, "claude").toString(),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            assistantEndpoint("https://api.anthropic.com/v1", false, ASSISTANT_PROTOCOL_ANTHROPIC, "claude").toString(),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
            assistantEndpoint("https://generativelanguage.googleapis.com/v1beta/", false, ASSISTANT_PROTOCOL_GEMINI, "gemini-2.5-pro").toString(),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent",
            geminiGenerateEndpoint("https://generativelanguage.googleapis.com/v1beta", false, "gemini-2.5-pro").toString(),
        )
        assertEquals(
            "https://gateway.example/proxy/chat",
            assistantEndpoint("https://gateway.example/proxy/chat", true, ASSISTANT_PROTOCOL_GEMINI, "any").toString(),
        )
    }

    @Test
    fun headersUseProtocolSpecificAuthentication() {
        assertEquals("k", anthropicHeaders("k")["x-api-key"])
        assertEquals("2023-06-01", anthropicHeaders("k")["anthropic-version"])
        assertEquals("k", geminiHeaders("k")["x-goog-api-key"])
        assertEquals("Bearer k", openAiHeaders("k")["Authorization"])
        assertEquals("application/json", openAiHeaders("k")["Content-Type"])
    }

    @Test
    fun invalidToolArgumentsAreRejected() {
        assertFailsWith<LedgerAssistantUnavailable> { parseToolArguments("not json") }
        assertFailsWith<LedgerAssistantUnavailable> { parseToolArguments("[1,2]") }
        assertEquals("""{"limit":3}""", parseToolArguments("""{"limit":3}""").toString())
    }
}
