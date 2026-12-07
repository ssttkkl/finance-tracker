@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.data

import com.finance.tracker.core.awaitResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise

internal actual suspend fun fetchLargeBrowserJson(url: String, method: String, headers: Map<String, String>,
    body: String?, compress: Boolean, maxResponseBytes: Int?, beforeSend: suspend () -> Unit, onStatus: (Int) -> Unit): LargeBrowserJson? {
    var browserHeaders = headers
    val requestBody = body?.let { text ->
        val response = importComputeWorkerCall { loadCashComputeWorkerClient().await().packJsonRequest(text, compress).awaitResult() }
        response.checkHandler()
        if (response.compressed) browserHeaders = headers + (io.ktor.http.HttpHeaders.ContentEncoding to "gzip")
        checkNotNull(response.blob) { "cash_import_request_body_missing" }
    }
    beforeSend()
    currentCoroutineContext().ensureActive()
    val controller = abortController()
    try {
        val response = browserFetchJson(url, method, Json.encodeToString(browserHeaders), requestBody, controller).awaitNetwork()
        onStatus(response.status)
        val text = if (maxResponseBytes == null) response.text().awaitNetwork().toString()
        else {
            val result = boundedText(response, maxResponseBytes).awaitNetwork()
            if (result.exceeded && response.status in 200..299) throw ApiFailure("request_failed", response.status)
            result.text
        }
        return LargeBrowserJson(response.status, text)
    } finally {
        abort(controller)
    }
}

private suspend fun <T : JsAny> Promise<T>.awaitNetwork(): T = try {
    await()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    throw FinanceTransportFailure(failure, "network_unavailable")
}

private external interface BrowserJsonResponse : JsAny {
    val status: Int
    fun text(): Promise<JsString>
}

private external interface BoundedText : JsAny {
    val text: String
    val exceeded: Boolean
}

private fun boundedText(response: BrowserJsonResponse, limit: Int): Promise<BoundedText> = js("""(async () => {
    if (!response.body) return { text: "", exceeded: false };
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let bytes = 0;
    const parts = [];
    try {
        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            bytes += value.byteLength;
            if (bytes > limit) return { text: "", exceeded: true };
            parts.push(decoder.decode(value, { stream: true }));
        }
        parts.push(decoder.decode());
        return { text: parts.join(""), exceeded: false };
    } finally { reader.releaseLock(); }
})()""")

private fun abortController(): JsAny = js("new AbortController()")
private fun abort(controller: JsAny): Unit = js("{ controller.abort(); }")
private fun browserFetchJson(url: String, method: String, headers: String, body: JsAny?, controller: JsAny): Promise<BrowserJsonResponse> =
    js("fetch(url, { method, headers: JSON.parse(headers), body, signal: controller.signal })")

internal external interface BrowserJsonRequestBody : ImportComputeResponse {
    val blob: JsAny?
    val compressed: Boolean
}
