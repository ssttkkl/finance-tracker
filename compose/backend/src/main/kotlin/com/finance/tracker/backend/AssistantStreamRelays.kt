package com.finance.tracker.backend

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val STREAM_BYTE_BUDGET = 512 * 1024
private val relayJson = Json { ignoreUnknownKeys = true }

/** 逐行读取上游 SSE，并按总字节预算保护内存。 */
private class SseLineReader(private val input: InputStream) {
    private var remaining = STREAM_BYTE_BUDGET

    private fun readLine(): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next == -1) return if (bytes.size() == 0) null else throw LedgerAssistantUnavailable()
            if (--remaining < 0) throw LedgerAssistantUnavailable()
            if (next == '\n'.code) return bytes.toString(Charsets.UTF_8).trimEnd('\r')
            bytes.write(next)
        }
    }

    /** 只返回 `data:` 负载；其他字段、注释与空行一律跳过。 */
    suspend fun readPayload(): String? {
        while (true) {
            val line = runInterruptible(Dispatchers.IO) { readLine() } ?: return null
            if (!line.startsWith("data:")) continue
            val payload = line.substringAfter(':').trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            return payload
        }
    }
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.index(): Int? = (get("index") as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

/**
 * 各协议流式结果统一收口：canonical 合同只接受一条工具调用，且必须指向本次能力可用的
 * 工具、参数合法；纯文本结果必须非空，否则按暂不可用降级。
 */
private fun canonicalStreamComplete(text: String, toolCalls: List<JsonObject>, capability: String?): JsonObject {
    if (toolCalls.isEmpty() && text.isBlank()) throw LedgerAssistantUnavailable()
    if (toolCalls.size > 1) throw LedgerAssistantUnavailable()
    toolCalls.forEach { call ->
        val id = call.text("id").orEmpty()
        val function = call["function"] as? JsonObject ?: throw LedgerAssistantUnavailable()
        if (id.isBlank() || !validAssistantArguments(
                assistantToolsFor(capability),
                function.text("name").orEmpty(),
                function.text("arguments").orEmpty(),
            )
        ) throw LedgerAssistantUnavailable()
    }
    return assistantStreamFrame("complete", buildJsonObject {
        put("role", JsonPrimitive("assistant"))
        put("content", JsonPrimitive(text))
        if (toolCalls.isNotEmpty()) put("tool_calls", JsonArray(toolCalls))
    })
}

/**
 * Anthropic Messages 流式响应 → canonical 帧。
 * 文本增量转发为 text；工具参数按 `content_block` 的 index 分组拼接，避免并行块互相污染。
 */
internal suspend fun relayAnthropicStream(
    input: InputStream,
    capability: String? = null,
    emit: suspend (JsonObject) -> Unit,
) {
    val reader = SseLineReader(input)
    val text = StringBuilder()
    val blocks = sortedMapOf<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>()
    var stopReason: String? = null
    while (true) {
        val payload = reader.readPayload() ?: break
        val event = runCatching { relayJson.parseToJsonElement(payload) as? JsonObject }.getOrNull()
            ?: throw LedgerAssistantUnavailable()
        when (event.text("type")) {
            "content_block_start" -> (event["content_block"] as? JsonObject)?.let { block ->
                if (block.text("type") == "tool_use") {
                    val index = event.index() ?: throw LedgerAssistantUnavailable()
                    blocks.getOrPut(index) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                        .let { (id, name, _) ->
                            id.append(block.text("id").orEmpty())
                            name.append(block.text("name").orEmpty())
                        }
                }
            }
            "content_block_delta" -> (event["delta"] as? JsonObject)?.let { delta ->
                when (delta.text("type")) {
                    "text_delta" -> {
                        val chunk = delta.text("text").orEmpty()
                        if (chunk.isNotEmpty()) {
                            text.append(chunk)
                            if (text.length > STREAM_BYTE_BUDGET) throw LedgerAssistantUnavailable()
                            emit(assistantStreamFrame("text", JsonPrimitive(chunk)))
                        }
                    }
                    "input_json_delta" -> {
                        val index = event.index() ?: throw LedgerAssistantUnavailable()
                        blocks.getOrPut(index) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                            .third.append(delta.text("partial_json").orEmpty())
                    }
                    else -> Unit
                }
            }
            "message_delta" -> (event["delta"] as? JsonObject)?.let { delta ->
                stopReason = delta.text("stop_reason") ?: stopReason
            }
            "error" -> {
                val code = (event["error"] as? JsonObject)?.text("type").orEmpty()
                if (code.contains("context", ignoreCase = true) || code.contains("too_long", ignoreCase = true)) {
                    throw LedgerAssistantProviderOverflow()
                }
                throw LedgerAssistantUnavailable()
            }
            else -> Unit
        }
    }
    if (stopReason == "refusal" || stopReason == "max_tokens") throw LedgerAssistantUnavailable()
    val toolCalls = blocks.values.map { (id, name, arguments) ->
        buildJsonObject {
            put("id", JsonPrimitive(id.toString()))
            put("type", JsonPrimitive("function"))
            put("function", buildJsonObject {
                put("name", JsonPrimitive(name.toString()))
                put("arguments", JsonPrimitive(arguments.ifEmpty { "{}" }.toString()))
            })
        }
    }
    emit(canonicalStreamComplete(text.toString(), toolCalls, capability))
}

/**
 * Gemini 流式响应 → canonical 帧。Gemini 不提供工具参数增量，按到达的完整 functionCall 累计。
 */
internal suspend fun relayGeminiStream(
    input: InputStream,
    capability: String? = null,
    emit: suspend (JsonObject) -> Unit,
) {
    val reader = SseLineReader(input)
    val text = StringBuilder()
    val toolCalls = mutableListOf<JsonObject>()
    var blocked = false
    while (true) {
        val payload = reader.readPayload() ?: break
        val chunk = runCatching { relayJson.parseToJsonElement(payload) as? JsonObject }.getOrNull()
            ?: throw LedgerAssistantUnavailable()
        (chunk["promptFeedback"] as? JsonObject)?.text("blockReason")?.let { blocked = true }
        val candidate = (chunk["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
        val finishReason = candidate.text("finishReason")
        if (finishReason in setOf("SAFETY", "RECITATION", "MAX_TOKENS")) blocked = true
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray
        parts?.forEach { raw ->
            val part = raw as? JsonObject ?: return@forEach
            part.text("text")?.takeIf { it.isNotEmpty() }?.let { chunkText ->
                text.append(chunkText)
                if (text.length > STREAM_BYTE_BUDGET) throw LedgerAssistantUnavailable()
                emit(assistantStreamFrame("text", JsonPrimitive(chunkText)))
            }
            (part["functionCall"] as? JsonObject)?.let { call ->
                val name = (call["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
                    ?: throw LedgerAssistantUnavailable()
                toolCalls.add(buildJsonObject {
                    put("id", JsonPrimitive("gemini-${toolCalls.size + 1}"))
                    put("type", JsonPrimitive("function"))
                    put("function", buildJsonObject {
                        put("name", JsonPrimitive(name))
                        put("arguments", JsonPrimitive((call["args"] ?: JsonObject(emptyMap())).toString()))
                    })
                })
            }
        }
    }
    if (blocked) throw LedgerAssistantUnavailable()
    emit(canonicalStreamComplete(text.toString(), toolCalls.toList(), capability))
}
