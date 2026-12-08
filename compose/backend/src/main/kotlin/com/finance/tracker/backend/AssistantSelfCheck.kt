package com.finance.tracker.backend

import com.finance.tracker.business.contracts.AssistantConnectionTestDto
import com.finance.tracker.business.contracts.AssistantModelsDto
import java.io.IOException
import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 运维自检：用当前已保存的配置发一次真实请求，或读取上游模型列表。
 * 探测强度固定为“最小请求 + Reply OK”，不写库、不影响正在提供的推理。
 */
internal class AssistantSelfCheck(
    private val http: AssistantHttp = JavaAssistantHttp(),
) {
    fun test(connection: AssistantConnection): AssistantConnectionTestDto {
        val endpoint = probeEndpoint(connection)
        val started = System.nanoTime()
        val request = AssistantHttpRequest(
            url = endpoint,
            headers = headers(connection),
            body = probeBody(connection).toString(),
            timeoutSeconds = PROBE_TIMEOUT_SECONDS,
        )
        return try {
            val response = http.post(request)
            response.body.use { body ->
                val text = body.readNBytes(PROBE_BODY_BYTES + 1).decodeToString()
                val succeeded = response.status in 200..299 &&
                    runCatching { assistantText(connection.protocol, text) }.getOrNull()?.isNotBlank() == true
                AssistantConnectionTestDto(
                    ok = succeeded,
                    protocol = connection.protocol,
                    model = connection.model,
                    endpoint = endpoint.toString(),
                    latencyMs = (System.nanoTime() - started) / 1_000_000,
                    status = response.status,
                    message = (if (succeeded) assistantText(connection.protocol, text) else text)
                        .take(PROBE_MESSAGE_CHARS)
                        .trim(),
                )
            }
        } catch (failure: IOException) {
            AssistantConnectionTestDto(
                ok = false,
                protocol = connection.protocol,
                model = connection.model,
                endpoint = endpoint.toString(),
                latencyMs = (System.nanoTime() - started) / 1_000_000,
                message = failure.message?.take(PROBE_MESSAGE_CHARS) ?: "network_error",
            )
        }
    }

    fun models(connection: AssistantConnection): AssistantModelsDto {
        if (connection.fullAddress) {
            return AssistantModelsDto(message = "assistant_models_requires_base_address")
        }
        val endpoint = modelsEndpoint(connection) ?: return AssistantModelsDto(message = "assistant_models_unsupported")
        val url = if (connection.protocol == ASSISTANT_PROTOCOL_GEMINI) {
            URI(endpoint.toString() + "?pageSize=1000")
        } else {
            endpoint
        }
        val request = AssistantHttpRequest(url, headers(connection), "", PROBE_TIMEOUT_SECONDS, method = "GET")
        return try {
            val response = http.post(request)
            response.body.use { body ->
                val text = body.readNBytes(PROBE_BODY_BYTES + 1).decodeToString()
                if (response.status !in 200..299) {
                    return AssistantModelsDto(message = text.take(PROBE_MESSAGE_CHARS).trim())
                }
                val parsed = runCatching { protocolJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    ?: return AssistantModelsDto(message = "assistant_models_invalid")
                AssistantModelsDto(models = modelNames(connection.protocol, parsed))
            }
        } catch (failure: IOException) {
            AssistantModelsDto(message = failure.message?.take(PROBE_MESSAGE_CHARS) ?: "network_error")
        }
    }

    private fun headers(connection: AssistantConnection): Map<String, String> = when (connection.protocol) {
        ASSISTANT_PROTOCOL_ANTHROPIC -> anthropicHeaders(connection.apiKey)
        ASSISTANT_PROTOCOL_GEMINI -> geminiHeaders(connection.apiKey)
        else -> openAiHeaders(connection.apiKey)
    }

    private fun probeEndpoint(connection: AssistantConnection): URI = when (connection.protocol) {
        ASSISTANT_PROTOCOL_GEMINI -> geminiGenerateEndpoint(connection.address, connection.fullAddress, connection.model)
        else -> assistantEndpoint(connection.address, connection.fullAddress, connection.protocol, connection.model)
    }

    private fun modelsEndpoint(connection: AssistantConnection): URI? {
        val root = connection.address.trim().trimEnd('/')
        return when (connection.protocol) {
            ASSISTANT_PROTOCOL_OPENAI -> URI("$root/models")
            ASSISTANT_PROTOCOL_ANTHROPIC -> URI(if (root.endsWith("/v1")) "$root/models" else "$root/v1/models")
            ASSISTANT_PROTOCOL_GEMINI -> URI("$root/models")
            else -> null
        }
    }

    /** 统一形状的最小请求：一条系统提示 + “Reply OK”，不注册工具。 */
    private fun probeBody(connection: AssistantConnection): JsonObject {
        val canonical = buildJsonObject {
            put("model", connection.model)
            put("max_tokens", PROBE_MAX_TOKENS)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", "You are a connectivity probe.") })
                add(buildJsonObject { put("role", "user"); put("content", "Reply OK") })
            })
        }
        return when (connection.protocol) {
            ASSISTANT_PROTOCOL_ANTHROPIC -> anthropicRequest(canonical, stream = false)
            ASSISTANT_PROTOCOL_GEMINI -> geminiRequest(canonical)
            else -> canonical
        }
    }

    private fun assistantText(protocol: String, body: String): String {
        val payload = protocolJson.parseToJsonElement(body) as? JsonObject ?: return ""
        return when (protocol) {
            ASSISTANT_PROTOCOL_ANTHROPIC -> anthropicChoice(payload)["message"]?.obj()
                ?.get("content")?.text().orEmpty()
            ASSISTANT_PROTOCOL_GEMINI -> geminiChoice(payload)["message"]?.obj()
                ?.get("content")?.text().orEmpty()
            else -> openAiChoice(payload)["message"]?.obj()
                ?.get("content")?.text().orEmpty()
        }
    }

    private fun modelNames(protocol: String, payload: JsonObject): List<String> {
        val names = when (protocol) {
            ASSISTANT_PROTOCOL_GEMINI -> (payload["models"] as? JsonArray)?.mapNotNull { item ->
                (item as? JsonObject)?.get("name")?.text()
            }.orEmpty()
            else -> (payload["data"] as? JsonArray)?.mapNotNull { item ->
                (item as? JsonObject)?.get("id")?.text()
            }.orEmpty()
        }
        return names.map { it.substringAfterLast('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .take(MODEL_LIMIT)
    }

    private companion object {
        const val PROBE_TIMEOUT_SECONDS = 30L
        const val PROBE_BODY_BYTES = 64 * 1024
        const val PROBE_MESSAGE_CHARS = 500
        const val PROBE_MAX_TOKENS = 64
        const val MODEL_LIMIT = 200
    }
}
