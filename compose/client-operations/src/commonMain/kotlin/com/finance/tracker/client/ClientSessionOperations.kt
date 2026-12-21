package com.finance.tracker.client

import com.finance.tracker.business.contracts.Role
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class ClientOperationFailure(
    val code: String,
    val status: Int? = null,
    cause: Throwable? = null,
    val commitState: String? = null,
    val operationId: String? = null,
) : Exception(code, cause)
class ClientNetworkUnavailable(cause: Throwable? = null) : Exception("network_unavailable", cause)

data class ClientHttpResponse(val status: Int, val body: String, val supportsCompatibleReadPages: Boolean = false)

sealed interface ClientHttpBody {
    class Json(val text: String) : ClientHttpBody
    interface AuthenticatedJson : ClientHttpBody
    class Statement(val metadata: String, val ref: String, val name: String, val mediaType: String, val bytes: ByteArray) : ClientHttpBody
}

class ClientHttpRequest(
    val method: String,
    val path: String,
    val token: String?,
    val body: ClientHttpBody?,
    val headers: Map<String, String>,
)

/** A transport bound to one canonical server address by the host. */
fun interface ClientHttp {
    suspend fun request(request: ClientHttpRequest): ClientHttpResponse
}

@Serializable
data class ClientInvitation(
    val token: String,
    val role: Role,
    @SerialName("expires_in_days") val expiresInDays: Int,
) {
    override fun toString(): String = "ClientInvitation(***)"
}

internal val clientJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private val safeServerCode = Regex("[a-z][a-z0-9_.]{0,79}")

internal fun ClientOperationFailure.withoutWriteProof() =
    ClientOperationFailure(code, status, this, "unknown", operationId)

internal fun <T> readClientResponse(decoder: DeserializationStrategy<T>, response: ClientHttpResponse): T {
    if (response.status !in 200..299) {
        val serverError = try {
            clientJson.decodeFromString<ServerError>(response.body)
        } catch (_: SerializationException) {
            null
        }
        val fallback = when (response.status) {
            401 -> "authentication_required"
            403 -> "workspace_forbidden"
            else -> "request_failed"
        }
        val serverCode = serverError?.error?.code?.takeIf { safeServerCode.matches(it) }
        val commitState = serverError?.commitState?.takeIf { it in setOf("not_committed", "unknown") }
        throw ClientOperationFailure(serverCode ?: fallback, response.status, commitState = commitState)
    }
    return try {
        clientJson.decodeFromString(decoder, response.body)
    } catch (failure: SerializationException) {
        throw ClientOperationFailure("protocol_error", cause = failure)
    }
}

@Serializable
private data class ServerError(val error: ErrorDetail, @SerialName("commit_state") val commitState: String? = null)

@Serializable
private data class ErrorDetail(val code: String)
