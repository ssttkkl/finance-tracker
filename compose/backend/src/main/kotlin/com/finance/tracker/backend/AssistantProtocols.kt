package com.finance.tracker.backend

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 上游协议翻译。canonical 请求/响应沿用既有 OpenAI 形状，业务侧只依赖它；
 * 各协议在这里只做“翻译与解析”，不理解助手语义。
 */
internal const val ASSISTANT_PROTOCOL_OPENAI = "openai"
internal const val ASSISTANT_PROTOCOL_ANTHROPIC = "anthropic"
internal const val ASSISTANT_PROTOCOL_GEMINI = "gemini"

private const val ANTHROPIC_VERSION = "2023-06-01"
private const val DEFAULT_MAX_TOKENS = 4096
internal val protocolJson = Json { ignoreUnknownKeys = true }

/** 解析实际请求地址；`fullAddress` 为 true 时按填写的地址原样使用。 */
internal fun assistantEndpoint(address: String, fullAddress: Boolean, protocol: String, model: String): URI {
    val base = address.trim()
    if (fullAddress) return URI(base)
    val root = base.trimEnd('/')
    val path = when (protocol) {
        ASSISTANT_PROTOCOL_OPENAI -> "/chat/completions"
        ASSISTANT_PROTOCOL_ANTHROPIC -> if (root.endsWith("/v1")) "/messages" else "/v1/messages"
        ASSISTANT_PROTOCOL_GEMINI -> "/models/$model:streamGenerateContent?alt=sse"
        else -> throw LedgerAssistantUnavailable()
    }
    return URI(root + path)
}

/** Gemini 的非流式请求地址；流式请求由 [assistantEndpoint] 给出。 */
internal fun geminiGenerateEndpoint(address: String, fullAddress: Boolean, model: String): URI {
    if (fullAddress) return URI(address.trim())
    return URI(address.trim().trimEnd('/') + "/models/$model:generateContent")
}

internal fun anthropicHeaders(apiKey: String): Map<String, String> = mapOf(
    "Content-Type" to "application/json",
    "x-api-key" to apiKey,
    "anthropic-version" to ANTHROPIC_VERSION,
)

internal fun geminiHeaders(apiKey: String): Map<String, String> = mapOf(
    "Content-Type" to "application/json",
    "x-goog-api-key" to apiKey,
)

internal fun openAiHeaders(apiKey: String): Map<String, String> =
    mapOf("Content-Type" to "application/json", "Authorization" to "Bearer $apiKey")

// ---------------------------------------------------------------- Anthropic

/** canonical 请求 → Anthropic Messages 请求。 */
internal fun anthropicRequest(canonical: JsonObject, stream: Boolean): JsonObject {
    val messages = canonical.getValue("messages").asArray().map { it.obj() }
    val system = messages.firstOrNull { it["role"]?.text() == "system" }?.get("content")?.text()
    val tools = canonical["tools"]?.asArray()?.map { descriptor ->
        val function = descriptor.obj().getValue("function").obj()
        buildJsonObject {
            put("name", function.requiredText("name"))
            put("description", function.requiredText("description"))
            put("input_schema", function.getValue("parameters"))
        }
    }
    return buildJsonObject {
        put("model", canonical.requiredText("model"))
        put("max_tokens", canonical["max_tokens"]?.intOrNull() ?: DEFAULT_MAX_TOKENS)
        if (system != null) put("system", system)
        put("messages", anthropicMessages(messages))
        if (tools != null) {
            put("tools", JsonArray(tools))
            put("tool_choice", buildJsonObject {
                put("type", JsonPrimitive("auto"))
                put("disable_parallel_tool_use", JsonPrimitive(true))
            })
        }
        if (stream) put("stream", JsonPrimitive(true))
    }
}

private fun anthropicMessages(messages: List<JsonObject>): JsonArray = buildJsonArray {
    var pendingToolResults = mutableListOf<JsonObject>()
    fun flushToolResults() {
        if (pendingToolResults.isEmpty()) return
        add(buildJsonObject {
            put("role", JsonPrimitive("user"))
            put("content", JsonArray(pendingToolResults.toList()))
        })
        pendingToolResults = mutableListOf()
    }
    messages.forEach { message ->
        when (message["role"]?.text()) {
            "system" -> Unit
            "user" -> {
                flushToolResults()
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", JsonPrimitive("text"))
                            put("text", JsonPrimitive(message["content"]?.text().orEmpty()))
                        })
                    })
                })
            }
            "assistant" -> {
                flushToolResults()
                add(buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", buildJsonArray {
                        message["content"]?.text()?.takeIf { it.isNotBlank() }?.let { text ->
                            add(buildJsonObject {
                                put("type", JsonPrimitive("text"))
                                put("text", JsonPrimitive(text))
                            })
                        }
                        message["tool_calls"]?.asArray()?.forEach { call ->
                            val toolCall = call.obj()
                            val function = toolCall.getValue("function").obj()
                            add(buildJsonObject {
                                put("type", JsonPrimitive("tool_use"))
                                put("id", JsonPrimitive(toolCall.requiredText("id")))
                                put("name", JsonPrimitive(function.requiredText("name")))
                                put("input", parseToolArguments(function.requiredText("arguments")))
                            })
                        }
                    })
                })
            }
            "tool" -> pendingToolResults.add(buildJsonObject {
                put("type", JsonPrimitive("tool_result"))
                put("tool_use_id", JsonPrimitive(message.requiredText("tool_call_id")))
                put("content", JsonPrimitive(message["content"]?.text().orEmpty()))
            })
            else -> throw LedgerAssistantUnavailable()
        }
    }
    flushToolResults()
}

/** Anthropic Messages 响应 → canonical choice。 */
internal fun anthropicChoice(response: JsonObject): JsonObject {
    val blocks = response["content"]?.asArray() ?: throw LedgerAssistantUnavailable()
    val text = StringBuilder()
    val toolCalls = mutableListOf<JsonObject>()
    blocks.forEach { raw ->
        val block = raw as? JsonObject ?: return@forEach
        when (block["type"]?.text()) {
            "text" -> text.append(block["text"]?.text().orEmpty())
            "tool_use" -> toolCalls.add(buildJsonObject {
                put("id", JsonPrimitive(block.requiredText("id")))
                put("type", JsonPrimitive("function"))
                put("function", buildJsonObject {
                    put("name", JsonPrimitive(block.requiredText("name")))
                    put("arguments", JsonPrimitive((block["input"] ?: JsonObject(emptyMap())).toString()))
                })
            })
            else -> Unit
        }
    }
    val stopReason = response["stop_reason"]?.text()
    if (stopReason == "refusal" || stopReason == "max_tokens") throw LedgerAssistantUnavailable()
    return canonicalChoice(text.toString(), toolCalls)
}

// ------------------------------------------------------------------- Gemini

/** canonical 请求 → Gemini generateContent 请求。 */
internal fun geminiRequest(canonical: JsonObject): JsonObject {
    val messages = canonical.getValue("messages").asArray().map { it.obj() }
    val system = messages.firstOrNull { it["role"]?.text() == "system" }?.get("content")?.text()
    val toolNames = mutableMapOf<String, String>()
    messages.forEach { message ->
        message["tool_calls"]?.asArray()?.forEach { call ->
            val toolCall = call.obj()
            val id = toolCall["id"]?.text() ?: return@forEach
            val name = toolCall["function"]?.obj()?.get("name")?.text() ?: return@forEach
            toolNames[id] = name
        }
    }
    val tools = canonical["tools"]?.asArray()?.map { descriptor ->
        val function = descriptor.obj().getValue("function").obj()
        buildJsonObject {
            put("name", JsonPrimitive(function.requiredText("name")))
            put("description", JsonPrimitive(function.requiredText("description")))
            put("parameters", function.getValue("parameters"))
        }
    }
    val maxOutput = canonical["max_tokens"]?.intOrNull()
    return buildJsonObject {
        if (system != null) put("systemInstruction", buildJsonObject {
            put("parts", buildJsonArray { add(buildJsonObject { put("text", JsonPrimitive(system)) }) })
        })
        put("contents", geminiContents(messages, toolNames))
        if (tools != null) put("tools", buildJsonArray {
            add(buildJsonObject { put("functionDeclarations", JsonArray(tools)) })
        })
        if (maxOutput != null) put("generationConfig", buildJsonObject { put("maxOutputTokens", JsonPrimitive(maxOutput)) })
    }
}

private fun geminiContents(messages: List<JsonObject>, toolNames: Map<String, String>): JsonArray = buildJsonArray {
    messages.forEach { message ->
        when (message["role"]?.text()) {
            "system" -> Unit
            "user" -> add(buildJsonObject {
                put("role", JsonPrimitive("user"))
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", JsonPrimitive(message["content"]?.text().orEmpty())) })
                })
            })
            "assistant" -> add(buildJsonObject {
                put("role", JsonPrimitive("model"))
                put("parts", buildJsonArray {
                    message["content"]?.text()?.takeIf { it.isNotBlank() }?.let { text ->
                        add(buildJsonObject { put("text", JsonPrimitive(text)) })
                    }
                    message["tool_calls"]?.asArray()?.forEach { call ->
                        val function = call.obj().getValue("function").obj()
                        add(buildJsonObject {
                            put("functionCall", buildJsonObject {
                                put("name", JsonPrimitive(function.requiredText("name")))
                                put("args", parseToolArguments(function.requiredText("arguments")))
                            })
                        })
                    }
                })
            })
            "tool" -> {
                val id = message["tool_call_id"]?.text().orEmpty()
                val name = toolNames[id] ?: throw LedgerAssistantUnavailable()
                add(buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("functionResponse", buildJsonObject {
                                put("name", JsonPrimitive(name))
                                put("response", buildJsonObject {
                                    put("result", JsonPrimitive(message["content"]?.text().orEmpty()))
                                })
                            })
                        })
                    })
                })
            }
            else -> Unit
        }
    }
}

/** Gemini generateContent 响应 → canonical choice。 */
internal fun geminiChoice(response: JsonObject): JsonObject {
    val candidate = response["candidates"]?.asArray()?.firstOrNull() as? JsonObject
        ?: throw LedgerAssistantUnavailable()
    val finishReason = candidate["finishReason"]?.text()
    if (finishReason == "SAFETY" || finishReason == "RECITATION") throw LedgerAssistantUnavailable()
    val text = StringBuilder()
    val toolCalls = mutableListOf<JsonObject>()
    candidate["content"]?.obj()?.get("parts")?.asArray()?.forEachIndexed { index, raw ->
        val part = raw as? JsonObject ?: return@forEachIndexed
        part["text"]?.text()?.let(text::append)
        (part["functionCall"] as? JsonObject)?.let { call ->
            toolCalls.add(buildJsonObject {
                put("id", JsonPrimitive("gemini-${index + 1}"))
                put("type", JsonPrimitive("function"))
                put("function", buildJsonObject {
                    put("name", JsonPrimitive(call.requiredText("name")))
                    put("arguments", JsonPrimitive((call["args"] ?: JsonObject(emptyMap())).toString()))
                })
            })
        }
    }
    return canonicalChoice(text.toString(), toolCalls)
}

// -------------------------------------------------------------------- 共用

/** 按协议把上游响应翻译成 canonical choice；三条出口共用这一处映射。 */
internal fun canonicalChoiceFor(protocol: String, response: JsonObject): JsonObject = when (protocol) {
    ASSISTANT_PROTOCOL_ANTHROPIC -> anthropicChoice(response)
    ASSISTANT_PROTOCOL_GEMINI -> geminiChoice(response)
    else -> openAiChoice(response)
}

/** OpenAI chat 响应 → canonical choice；其他协议先翻译再走这里。 */
internal fun openAiChoice(response: JsonObject): JsonObject =
    (response["choices"] as? JsonArray)?.singleOrNull() as? JsonObject ?: throw LedgerAssistantUnavailable()

internal fun canonicalChoice(content: String, toolCalls: List<JsonObject>): JsonObject = buildJsonObject {
    put("finish_reason", JsonPrimitive(if (toolCalls.isEmpty()) "stop" else "tool_calls"))
    put("message", buildJsonObject {
        put("role", JsonPrimitive("assistant"))
        put("content", if (content.isEmpty() && toolCalls.isNotEmpty()) JsonNull else JsonPrimitive(content))
        if (toolCalls.isNotEmpty()) put("tool_calls", JsonArray(toolCalls))
    })
}

internal fun parseToolArguments(arguments: String): JsonElement =
    runCatching { protocolJson.parseToJsonElement(arguments) }.getOrNull() as? JsonObject
        ?: throw LedgerAssistantUnavailable()

internal fun JsonElement.asArray(): JsonArray = this as? JsonArray ?: throw LedgerAssistantUnavailable()

internal fun JsonElement.obj(): JsonObject = this as? JsonObject ?: throw LedgerAssistantUnavailable()

internal fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement.intOrNull(): Int? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

internal fun JsonObject.requiredText(key: String): String =
    this[key]?.text()?.takeIf { it.isNotEmpty() } ?: throw LedgerAssistantUnavailable()
