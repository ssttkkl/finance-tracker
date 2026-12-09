package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LedgerAssistantContextPolicy
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class AssistantHttpRequest(
    val url: URI,
    val headers: Map<String, String>,
    val body: String,
    val timeoutSeconds: Long,
    val acceptEventStream: Boolean = false,
    val method: String = "POST",
)

internal class AssistantHttpResponse(val status: Int, val contentType: String?, val body: InputStream)

/** 可替换的上游 HTTP 通道；推理链路与「测试连接」共用同一实现。 */
internal fun interface AssistantHttp {
    fun send(request: AssistantHttpRequest): AssistantHttpResponse
}

internal class JavaAssistantHttp : AssistantHttp {
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    override fun send(request: AssistantHttpRequest): AssistantHttpResponse {
        val publisher = if (request.method == "GET") {
            HttpRequest.BodyPublishers.noBody()
        } else {
            HttpRequest.BodyPublishers.ofString(request.body)
        }
        val builder = HttpRequest.newBuilder(request.url)
            .timeout(Duration.ofSeconds(request.timeoutSeconds))
            .method(request.method, publisher)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        if (request.acceptEventStream) builder.header("Accept", "text/event-stream")
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        return AssistantHttpResponse(
            response.statusCode(),
            response.headers().firstValue("Content-Type").orElse(null),
            response.body(),
        )
    }
}

/**
 * 把 canonical 请求按当前协议翻译并解析回来；调用方看不到协议差异。
 * 三条出口（缓冲、SSE、网关忽略 stream 的整包 JSON）都经过同一个 [validate]，
 * 非法工具名或参数不会绕到客户端。
 */
internal class HttpAssistantTransport(
    private val connection: AssistantConnection,
    private val http: AssistantHttp = JavaAssistantHttp(),
) {
    suspend fun complete(canonical: JsonObject, validate: (JsonObject) -> JsonObject): JsonObject =
        bounded(COMPLETE_TIMEOUT_MS) {
            val response = post(buildRequest(canonical, stream = false))
            response.body.use { body ->
                if (response.status !in 200..299) rejectAssistantProvider(response.status, body)
                validate(canonicalChoiceFor(connection.protocol, readJson(body)))
            }
        }

    suspend fun stream(
        canonical: JsonObject,
        capability: String?,
        validate: (JsonObject) -> JsonObject,
        emit: suspend (JsonObject) -> Unit,
    ) {
        val request = buildRequest(canonical, stream = true)
        bounded(STREAM_TIMEOUT_MS) {
            val response = post(request)
            response.body.buffered().use { body ->
                if (response.status !in 200..299) rejectAssistantProvider(response.status, body)
                if (response.contentType.orEmpty().startsWith("text/event-stream", ignoreCase = true)) {
                    when (connection.protocol) {
                        ASSISTANT_PROTOCOL_ANTHROPIC -> relayAnthropicStream(body, capability, emit)
                        ASSISTANT_PROTOCOL_GEMINI -> relayGeminiStream(body, capability, emit)
                        else -> relayAssistantStream(body, capability = capability, emit = emit)
                    }
                } else {
                    // 少数网关忽略 stream 参数返回整包 JSON；仍按单块完成处理并走同一校验。
                    val choice = validate(canonicalChoiceFor(connection.protocol, readJson(body)))
                    val message = choice["message"] as? JsonObject ?: throw LedgerAssistantUnavailable()
                    (message["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.takeIf { it.isNotEmpty() }?.let { emit(assistantStreamFrame("text", JsonPrimitive(it))) }
                    emit(assistantStreamFrame("complete", message))
                }
            }
        }
    }

    private fun buildRequest(canonical: JsonObject, stream: Boolean): AssistantHttpRequest {
        val timeout = if (stream) STREAM_TIMEOUT_SECONDS else COMPLETE_TIMEOUT_SECONDS
        return when (connection.protocol) {
            ASSISTANT_PROTOCOL_ANTHROPIC -> AssistantHttpRequest(
                url = assistantEndpoint(connection.address, connection.fullAddress, ASSISTANT_PROTOCOL_ANTHROPIC, connection.model),
                headers = anthropicHeaders(connection.apiKey),
                body = anthropicRequest(canonical, stream).toString(),
                timeoutSeconds = timeout,
                acceptEventStream = stream,
            )
            ASSISTANT_PROTOCOL_GEMINI -> AssistantHttpRequest(
                url = if (stream) {
                    assistantEndpoint(connection.address, connection.fullAddress, ASSISTANT_PROTOCOL_GEMINI, connection.model)
                } else {
                    geminiGenerateEndpoint(connection.address, connection.fullAddress, connection.model)
                },
                headers = geminiHeaders(connection.apiKey),
                body = geminiRequest(canonical).toString(),
                timeoutSeconds = timeout,
                acceptEventStream = stream,
            )
            else -> AssistantHttpRequest(
                url = assistantEndpoint(connection.address, connection.fullAddress, ASSISTANT_PROTOCOL_OPENAI, connection.model),
                headers = openAiHeaders(connection.apiKey),
                body = if (stream) JsonObject(canonical + ("stream" to JsonPrimitive(true))).toString() else canonical.toString(),
                timeoutSeconds = timeout,
                acceptEventStream = stream,
            )
        }
    }

    /** 阻塞调用放在可中断的 IO 上，并把网络与地址错误统一折叠成暂不可用。 */
    private suspend fun post(request: AssistantHttpRequest): AssistantHttpResponse = try {
        runInterruptible(Dispatchers.IO) { http.send(request) }
    } catch (failure: IOException) {
        throw LedgerAssistantUnavailable(failure)
    } catch (failure: IllegalArgumentException) {
        throw LedgerAssistantUnavailable(failure)
    }

    private suspend fun readJson(body: InputStream): JsonObject = runInterruptible(Dispatchers.IO) {
        val bytes = body.readNBytes(MAX_INFERENCE_BYTES + 1)
        if (bytes.size > MAX_INFERENCE_BYTES) throw LedgerAssistantUnavailable()
        parseAssistantJson(bytes) as? JsonObject ?: throw LedgerAssistantUnavailable()
    }

    private suspend fun <T> bounded(timeoutMillis: Long, block: suspend () -> T): T =
        withTimeoutOrNull(timeoutMillis) { withContext(Dispatchers.IO) { block() } }
            ?: throw LedgerAssistantUnavailable()

    private companion object {
        const val COMPLETE_TIMEOUT_SECONDS = 45L
        const val STREAM_TIMEOUT_SECONDS = 60L
        const val COMPLETE_TIMEOUT_MS = 45_000L
        const val STREAM_TIMEOUT_MS = 60_000L
    }
}

/** 连接预算：由系统配置的上下文窗口换算压缩阈值与回复上限。 */
internal data class AssistantBudget(val policy: LedgerAssistantContextPolicy, val maxOutput: Int?)

internal fun assistantBudget(connection: AssistantConnection): AssistantBudget {
    val maxOutput = connection.maxOutputTokens?.takeIf { it >= 1 }
    val window = connection.contextWindowTokens?.takeIf { it >= 8192 }
    if (window == null || maxOutput == null) return AssistantBudget(LedgerAssistantContextPolicy(), maxOutput)
    val headroom = connection.headroomTokens?.takeIf { it >= 0 } ?: 65_536
    val remaining = window.toLong() - maxOutput
    val trigger = minOf(window.toLong() * 80 / 100, remaining - headroom) - 4096
    val retain = remaining * 16 / 100
    if (trigger <= retain) return AssistantBudget(LedgerAssistantContextPolicy(), maxOutput)
    return AssistantBudget(
        LedgerAssistantContextPolicy(triggerTokens = trigger.toInt(), retainTokens = retain.toInt()),
        maxOutput,
    )
}

/**
 * 由系统配置驱动的推理实现。每次调用重新读取配置，因此保存后立即生效；
 * 未配置、密钥不可解密或协议不可用时按暂不可用降级。
 */
internal class ConfiguredLedgerAssistantInference(
    private val config: SystemConfigService,
    private val http: AssistantHttp = JavaAssistantHttp(),
) : LedgerAssistantInference {
    override val roundTokens: AssistantRoundTokens
        get() = currentConnection()?.roundSigningKey
            ?.takeIf { it.length in 32..256 }
            ?.let { AssistantRoundTokens(it.encodeToByteArray()) }
            ?: localAssistantRoundTokens

    override val available: Boolean get() = currentConnection() != null

    override val contextPolicy: LedgerAssistantContextPolicy
        get() = currentConnection()?.let { assistantBudget(it).policy } ?: LedgerAssistantContextPolicy()

    /** 一次请求只读一次配置：读库与解密都在 IO 派发里完成，避免逐属性开新连接。 */
    override suspend fun policySnapshot(): LedgerAssistantContextPolicy? = runInterruptible(Dispatchers.IO) {
        currentConnection()?.let { assistantBudget(it).policy }
    }

    override suspend fun complete(messages: JsonElement, localDate: LocalDate?): JsonObject {
        val connection = connection()
        val choice = HttpAssistantTransport(connection, http)
            .complete(assistantModelRequest(connection.model, messages, localDate, assistantBudget(connection).maxOutput)) {
                validateMessage(it, messages)
            }
        return choice["message"] as? JsonObject ?: throw LedgerAssistantUnavailable()
    }

    override suspend fun compact(messages: JsonElement): String {
        val connection = connection()
        val choice = HttpAssistantTransport(connection, http)
            .complete(assistantCompactionRequest(connection.model, messages, assistantBudget(connection).maxOutput)) {
                it
            }
        val message = choice["message"] as? JsonObject ?: throw LedgerAssistantUnavailable()
        val text = (message["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (choice["finish_reason"] != JsonPrimitive("stop") || message["role"] != JsonPrimitive("assistant") ||
            message["tool_calls"]?.let { it != JsonNull && it != JsonArray(emptyList()) } == true ||
            text.isNullOrBlank() || text.encodeToByteArray().size > 24 * 1024
        ) throw LedgerAssistantUnavailable()
        return text
    }

    override suspend fun stream(messages: JsonElement, localDate: LocalDate?, emit: suspend (JsonObject) -> Unit) {
        val connection = connection()
        val input = assistantClientRequest(messages)
        HttpAssistantTransport(connection, http).stream(
            assistantModelRequest(connection.model, messages, localDate, assistantBudget(connection).maxOutput),
            input.capability,
            { validateMessage(it, messages) },
            emit,
        )
    }

    /** canonical 消息的唯一校验出口：字段白名单、形状与工具参数都在这里收口。 */
    private fun validateMessage(choice: JsonObject, messages: JsonElement): JsonObject {
        val message = choice["message"] as? JsonObject ?: throw LedgerAssistantUnavailable()
        val allowed = message.filterKeys { it in setOf("role", "content", "tool_calls") }
        val input = assistantClientRequest(messages)
        val safeMessage = try {
            assistantMessage(JsonObject(allowed), input.tools)
        } catch (failure: InvalidAssistantInference) {
            throw LedgerAssistantUnavailable(failure)
        }
        if (input.hasSkills) (safeMessage["tool_calls"] as? JsonArray)?.forEach { call ->
            val safeCall = call as JsonObject
            val id = (safeCall.getValue("id") as JsonPrimitive).content
            val function = safeCall.getValue("function") as JsonObject
            val name = (function.getValue("name") as JsonPrimitive).content
            val arguments = (function.getValue("arguments") as JsonPrimitive).content
            if (id.isBlank() || !validAssistantArguments(input.tools, name, arguments)) throw LedgerAssistantUnavailable()
        }
        val content = (safeMessage["content"] as? JsonPrimitive)?.takeIf { it.isString }
        if (safeMessage["role"] != JsonPrimitive("assistant") ||
            (content?.content.orEmpty().isBlank() && "tool_calls" !in safeMessage)
        ) throw LedgerAssistantUnavailable()
        return choice.let { JsonObject(it + ("message" to safeMessage)) }
    }

    private fun currentConnection(): AssistantConnection? = config.assistantConnection()

    private suspend fun connection(): AssistantConnection =
        runInterruptible(Dispatchers.IO) { currentConnection() } ?: throw LedgerAssistantUnavailable()
}
