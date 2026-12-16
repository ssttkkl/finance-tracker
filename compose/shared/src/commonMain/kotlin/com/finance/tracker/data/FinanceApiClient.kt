package com.finance.tracker.data

import com.finance.tracker.business.contracts.COMPATIBLE_READ_PAGES_HEADER
import com.finance.tracker.business.contracts.COMPATIBLE_READ_PAGES_VERSION
import kotlinx.coroutines.flow.MutableStateFlow
import com.finance.tracker.client.ClientHttp
import com.finance.tracker.client.ClientHttpBody
import com.finance.tracker.client.ClientHttpResponse
import com.finance.tracker.core.TokenStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException

internal val apiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal class FinanceTransportFailure(cause: Throwable, message: String = cause.message ?: "network_unavailable") : IOException(message, cause)

internal object NoRequestBody
internal class FrozenJsonBody(val text: String, val gzip: ByteArray? = null, val compressInBrowser: Boolean = false)

/** An immutable request identity; an explicit null must not pick up a later login. */
internal class ApiCredentialSnapshot(val token: String?, val apiOrigin: String, val workspaceId: String? = null)

class FinanceApiClient private constructor(
    internal val baseUrl: () -> String,
    internal val tokenStore: TokenStore,
    engine: HttpClientEngine?,
    internal val allowInsecureHttp: Boolean,
    private val shared: FinanceApiClient?,
    internal val boundCredentials: ApiCredentialSnapshot?,
    internal val expectedWorkspace: String?,
    internal val expectedPrincipalEmail: String?,
    internal val requireCurrentRequest: suspend () -> Unit,
) {
    constructor(baseUrl: () -> String, tokenStore: TokenStore, engine: HttpClientEngine? = null, allowInsecureHttp: Boolean = false) :
        this(baseUrl, tokenStore, engine, allowInsecureHttp, null, null, null, null, {})

    internal fun boundTo(credentials: ApiCredentialSnapshot, workspaceId: String, principalEmail: String? = null,
        requireCurrentRequest: suspend () -> Unit = {}): FinanceApiClient {
        require(workspaceId.isNotEmpty())
        return FinanceApiClient({ credentials.apiOrigin }, tokenStore, null, allowInsecureHttp, this, credentials, workspaceId, principalEmail,
            requireCurrentRequest)
    }

    internal val allowsBrowserJsonTransport: Boolean = shared?.allowsBrowserJsonTransport ?: (engine == null)
    internal val pagedReadIdentity: MutableStateFlow<ApiCredentialSnapshot?> = shared?.pagedReadIdentity ?: MutableStateFlow(null)

    internal fun supportsReadPages(credentials: ApiCredentialSnapshot): Boolean =
        pagedReadIdentity.value?.let { it.token == credentials.token && it.apiOrigin == credentials.apiOrigin } == true

    internal suspend fun checkPageCredentials(credentials: ApiCredentialSnapshot) {
        requireCurrentRequest()
        if (readToken() != credentials.token || normalizeApiOrigin((shared ?: this).baseUrl(), allowInsecureHttp) != credentials.apiOrigin)
            throw CancellationException("ledger_session_operation_superseded")
    }

    internal val credentialMutex: Mutex = shared?.credentialMutex ?: Mutex()
    private val transportFailures: PlatformTransportFailureTracker = shared?.transportFailures ?: PlatformTransportFailureTracker()
    internal fun isTrackedTransportFailure(failure: Throwable): Boolean = transportFailures.matches(failure)
    internal val httpClient: HttpClient = shared?.httpClient ?: engine?.let { injectedEngine ->
        HttpClient(injectedEngine) {
            expectSuccess = false
            install(ContentNegotiation) { json(apiJson) }
            install(SSE)
        }
    } ?: HttpClient {
        transportFailures.configure(this)
        expectSuccess = false
        install(ContentNegotiation) { json(apiJson) }
        install(SSE)
    }

    fun close() { if (shared == null) httpClient.close() }
}

internal suspend inline fun <reified T> FinanceApiClient.request(
    method: HttpMethod,
    path: String,
    body: Any? = NoRequestBody,
    extraHeaders: Map<String, String> = emptyMap(),
    bodyContentType: ContentType? = null,
    clearUnauthorizedToken: Boolean = true,
    credentials: ApiCredentialSnapshot? = null,
    preserveHttpRejectionOnBodyFailure: Boolean = false,
    requireResponseBody: Boolean = false,
    browserJson: Boolean = false,
    maxResponseBytes: Int? = null,
    noinline beforeSend: suspend () -> Unit = {},
    noinline decodeResponse: ((String) -> T)? = null,
): T {
    val fixedCredentials = credentials ?: boundCredentials
    val origin = normalizeApiOrigin(fixedCredentials?.apiOrigin ?: baseUrl(), allowInsecureHttp)
    val token = if (fixedCredentials == null) readToken() else fixedCredentials.token
    val readPayload: suspend (Int, String) -> T = readPayload@{ status, responseText ->
        if (status !in 200..299) rejectApiPayload(status, responseText, token, clearUnauthorizedToken)
        if (status == HttpStatusCode.NoContent.value || responseText.isBlank()) {
            if (requireResponseBody) throw ApiFailure("request_failed", status,
                cause = kotlinx.serialization.SerializationException("response_body_required"))
            @Suppress("UNCHECKED_CAST")
            return@readPayload EmptyResultDto() as T
        }
        try {
            decodeResponse?.invoke(responseText) ?: apiJson.decodeFromString<T>(responseText)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw ApiFailure("request_failed", status, cause = failure)
        }
    }
    return exchange(method, path, origin, token, body, extraHeaders, bodyContentType, clearUnauthorizedToken,
        preserveHttpRejectionOnBodyFailure, browserJson, maxResponseBytes, beforeSend, readPayload = readPayload)
}

internal fun FinanceApiClient.clientHttp(
    credentials: ApiCredentialSnapshot, clearUnauthorizedToken: Boolean = true,
    preserveHttpRejectionOnBodyFailure: Boolean = false,
): ClientHttp = ClientHttp { request ->
    check(request.token == credentials.token) { "request_token_scope_invalid" }
    val body = when (val supplied = request.body) {
        null -> NoRequestBody
        is ClientHttpBody.Json -> FrozenJsonBody(supplied.text)
        is ClientHttpBody.AuthenticatedJson -> error("Unsupported authenticated request body")
        is ClientHttpBody.Statement -> error("Statement requests use the platform statement transport")
    }
    val headers = request.headers.filterNot { (key, value) ->
        if (!key.equals("X-FT-Workspace-ID", ignoreCase = true)) return@filterNot false
        check(expectedWorkspace == value) { "workspace_header_override" }
        true
    }
    var supportsPages = false
    exchange(HttpMethod.parse(request.method), request.path,
        normalizeApiOrigin(credentials.apiOrigin, allowInsecureHttp), request.token, body, headers,
        clearUnauthorizedToken = clearUnauthorizedToken, preserveHttpRejectionOnBodyFailure = preserveHttpRejectionOnBodyFailure,
        onHeaders = { supportsPages = it[COMPATIBLE_READ_PAGES_HEADER] == COMPATIBLE_READ_PAGES_VERSION }) { status, response ->
        if (status !in 200..299) rejectApiPayload(status, response, request.token, clearUnauthorizedToken)
        ClientHttpResponse(status, response, supportsPages)
    }
}

internal suspend fun FinanceApiClient.rejectApiPayload(
    status: Int, responseText: String, token: String?, clearUnauthorizedToken: Boolean,
): Nothing {
    val code = apiErrorCode(status, responseText) ?: "request_failed"
    val receiptId = runCatching {
        ((apiJson.parseToJsonElement(responseText) as? JsonObject)?.get("receipt_id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_:.~-]{1,36}")) }
    }.getOrNull()
    val commitState = runCatching {
        ((apiJson.parseToJsonElement(responseText) as? JsonObject)?.get("commit_state") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it in setOf("unknown", "not_committed") }
    }.getOrNull()
    val failure = ApiFailure(code, status, receiptId = receiptId, commitState = commitState,
        diagnostic = apiErrorDiagnostic(responseText))
    return rejectHttpFailure(failure, token, clearUnauthorizedToken)
}

@PublishedApi
internal suspend fun <T> FinanceApiClient.exchange(
    method: HttpMethod,
    path: String,
    origin: String,
    token: String?,
    body: Any?,
    extraHeaders: Map<String, String>,
    bodyContentType: ContentType? = null,
    clearUnauthorizedToken: Boolean = true,
    preserveHttpRejectionOnBodyFailure: Boolean = false,
    browserJson: Boolean = false,
    maxResponseBytes: Int? = null,
    beforeSend: suspend () -> Unit = {},
    onHeaders: (io.ktor.http.Headers) -> Unit = {},
    readPayload: suspend (Int, String) -> T,
): T {
    check(extraHeaders.keys.none { it.equals("X-FT-Workspace-ID", ignoreCase = true) }) { "workspace_header_override" }
    val checkBeforeSend: suspend () -> Unit = { beforeSend(); requireCurrentRequest() }
    var rejectedStatus: Int? = null
    return try {
        if (browserJson && allowsBrowserJsonTransport) {
            val headers = buildMap {
                if (token != null) put(HttpHeaders.Authorization, "Bearer $token")
                expectedWorkspace?.let { put("X-FT-Workspace-ID", it) }
                putAll(extraHeaders)
                if (body !== NoRequestBody) put(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            }
            val jsonBody = if (body === NoRequestBody) null else (body as FrozenJsonBody).text
            val browserBody = body as? FrozenJsonBody
            val response = fetchLargeBrowserJson(origin + path, method.value, headers, jsonBody,
                browserBody?.compressInBrowser == true, maxResponseBytes, checkBeforeSend) { status ->
                if (preserveHttpRejectionOnBodyFailure && status !in 200..299) rejectedStatus = status
            }
            if (response != null) return readPayload(response.status, response.text)
        }
        val statement = httpClient.prepareRequest(origin + path) {
            this.method = method
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
            expectedWorkspace?.let { header("X-FT-Workspace-ID", it) }
            extraHeaders.forEach { (name, value) -> header(name, value) }
            if (body !== NoRequestBody) {
                val requestContentType = bodyContentType ?: ContentType.Application.Json
                contentType(requestContentType)
                if (body is JsonElement && requestContentType == ContentType.Application.Json) {
                    setBody(TextContent(body.toString(), ContentType.Application.Json))
                } else if (body is FrozenJsonBody && body.gzip != null) {
                    header(HttpHeaders.ContentEncoding, "gzip")
                    setBody(io.ktor.http.content.ByteArrayContent(body.gzip, ContentType.Application.Json))
                } else if (body is FrozenJsonBody) {
                    setBody(TextContent(body.text, ContentType.Application.Json))
                } else {
                    setBody(body)
                }
            }
        }
        val readResponse: suspend (HttpResponse) -> T = { response ->
            onHeaders(response.headers)
            val status = response.status.value
            if (preserveHttpRejectionOnBodyFailure && status !in 200..299) rejectedStatus = status
            val text = if (maxResponseBytes == null) response.bodyAsText() else {
                val bytes = response.bodyAsChannel().readRemaining(maxResponseBytes.toLong() + 1).readByteArray()
                if (bytes.size > maxResponseBytes) {
                    if (status !in 200..299) rejectApiPayload(status, "", token, clearUnauthorizedToken)
                    throw ApiFailure("request_failed", status)
                }
                bytes.decodeToString()
            }
            readPayload(status, text)
        }
        checkBeforeSend()
        if (preserveHttpRejectionOnBodyFailure || maxResponseBytes != null) statement.execute(readResponse)
        else readResponse(statement.execute())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (preserveHttpRejectionOnBodyFailure) currentCoroutineContext().ensureActive()
        if (failure is ApiFailure) throw failure
        val trackedTransportFailure = isTrackedTransportFailure(failure)
        if (preserveHttpRejectionOnBodyFailure) {
            val status = rejectedStatus
            if (status != null && (failure is IOException || failure is HttpRequestTimeoutException || trackedTransportFailure)) {
                rejectHttpFailure(ApiFailure(apiErrorCode(status, "") ?: "request_failed", status, cause = failure),
                    token, clearUnauthorizedToken)
            }
        }
        if (failure is FinanceTransportFailure) throw failure
        if (trackedTransportFailure || failure is IOException || failure is HttpRequestTimeoutException) {
            currentCoroutineContext().ensureActive()
            throw FinanceTransportFailure(failure, if (trackedTransportFailure) "network_unavailable" else failure.message ?: "network_unavailable")
        }
        throw failure
    }
}

/** A known HTTP rejection remains authoritative even if its diagnostic body could not be read. */
internal suspend fun FinanceApiClient.rejectHttpFailure(failure: ApiFailure, token: String?, clearUnauthorizedToken: Boolean): Nothing {
    if (failure.status == HttpStatusCode.Unauthorized.value) failure.rejectedToken = token
    if (failure.status == HttpStatusCode.Unauthorized.value && clearUnauthorizedToken) {
        try { clearTokenIfCurrent(token) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (cleanup: Throwable) { cleanup.addSuppressed(failure); throw cleanup }
    }
    throw failure
}

internal suspend fun FinanceApiClient.captureCredentials(): ApiCredentialSnapshot {
    val origin = normalizeApiOrigin(baseUrl(), allowInsecureHttp)
    return ApiCredentialSnapshot(readToken(), origin)
}

internal suspend fun FinanceApiClient.readToken(): String? = credentialMutex.withLock { readTokenLocked() }

/** Only called while holding this client's credentialMutex. */
internal suspend fun FinanceApiClient.readTokenLocked(): String? {
    return try { tokenStore.get()?.takeIf(String::isNotEmpty) }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Throwable) { throw ApiFailure("token_store_unavailable", 0, cause = failure) }
}

internal suspend fun FinanceApiClient.writeToken(value: String) = credentialMutex.withLock { writeTokenLocked(value) }

/** Only called while holding this client's credentialMutex. */
internal suspend fun FinanceApiClient.writeTokenLocked(value: String) {
    try { tokenStore.set(value); pagedReadIdentity.value = null }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Throwable) { throw ApiFailure("token_store_unavailable", 0, cause = failure) }
}

internal suspend fun FinanceApiClient.clearTokenIfCurrent(expected: String?) {
    if (expected == null) return
    credentialMutex.withLock {
        try { if (tokenStore.get() == expected) { tokenStore.clear(); pagedReadIdentity.value = null } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { throw ApiFailure("token_store_unavailable", 0, cause = failure) }
    }
}
