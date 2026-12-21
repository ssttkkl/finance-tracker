@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.data

import com.finance.tracker.core.awaitResult
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import com.finance.tracker.domain.LedgerSnapshotSource
import com.finance.tracker.domain.PreparedLedgerSnapshot
import kotlinx.coroutines.await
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

internal actual fun importSnapshotPreparation(source: LedgerSnapshotSource, workspaceId: String): (suspend () -> PreparedLedgerSnapshot)? {
    if (source !is KtorLedgerSnapshotSource) return null
    return {
        val response = if (source.supportsReadPages()) readSnapshotPages(source, workspaceId) else {
            val text = source.snapshotText(workspaceId)
            importComputeWorkerCall { loadCashComputeWorkerClient().await().prepareSnapshot(workspaceId, text).awaitResult() }
        }
        response.checkHandler()
        PreparedLedgerSnapshot(checkNotNull(response.body) { "cash_import_worker_snapshot_invalid" },
            checkNotNull(response.workspaceId) { "cash_import_worker_snapshot_invalid" },
            checkNotNull(response.version) { "cash_import_worker_snapshot_invalid" })
    }
}

private suspend fun readSnapshotPages(source: KtorLedgerSnapshotSource, workspace: String): PreparedSnapshotResponse {
    val reader = importComputeWorkerCall { loadCashComputeWorkerClient().await().createSnapshotReader() }
    try {
        var query = ""
        while (true) {
            val text = source.snapshotPage(workspace, query)
            val result = importComputeWorkerCall { reader.append(workspace, text).awaitResult() }
            result.checkHandler()
            query = result.query ?: return result
        }
    } finally { reader.close() }
}

internal external interface PreparedSnapshotResponse : ImportComputeResponse {
    val query: String?
    val body: String?
    val workspaceId: String?
    val version: String?
}

internal actual suspend fun validateCachedLedgerVersion(workspaceId: String, body: String): Long? {
    val response = importComputeWorkerCall {
        loadCashComputeWorkerClient().await().inspectSnapshot(workspaceId, body).awaitResult()
    }
    response.checkHandler()
    return checkNotNull(response.version?.toLongOrNull()?.takeIf { it >= 0 }) { "ledger_version_invalid" }
}

internal suspend fun <T> importComputeWorkerCall(call: suspend () -> T): T = try {
    call()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (cause: Exception) {
    throw DomainFailure("cash_import_worker_failed", 0, FailureCategory.RECOVERABLE, cause = cause)
}
