@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.data

import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import kotlinx.coroutines.CancellationException
import kotlin.js.JsAny

internal external interface EncodedImportResponse : ImportComputeResponse {
    val rejection: String?
    val body: String?
}

internal external interface ImportComputeResponse : JsAny {
    val code: String?
    val phase: String?
    val kind: String?
}

internal fun ImportComputeResponse.checkHandler() {
    check(code == null) { "cash_import_worker_handler_failed:${phase ?: "unknown"}:${kind ?: "runtime"}" }
}

internal suspend fun <T> importComputeWorkerCall(call: suspend () -> T): T = try {
    call()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (cause: Exception) {
    throw DomainFailure("cash_import_worker_failed", 0, FailureCategory.RECOVERABLE, cause = cause)
}
