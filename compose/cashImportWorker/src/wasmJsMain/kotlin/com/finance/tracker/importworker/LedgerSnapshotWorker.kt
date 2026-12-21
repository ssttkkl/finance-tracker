@file:OptIn(kotlin.js.ExperimentalJsExport::class, kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.importworker

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import kotlinx.serialization.json.Json
import kotlin.js.JsAny
import kotlin.js.JsExport

fun main() = Unit

private val apiResponseJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

@JsExport
fun prepareCashImportSnapshot(workspace: String, apiBody: String): JsAny {
    val snapshot = apiResponseJson.decodeFromString<LedgerSnapshotDto>(apiBody)
    check(snapshot.workspaceId == workspace) { "ledger_snapshot_workspace_mismatch" }
    check(snapshot.ledgerSeq.toLongOrNull()?.let { it >= 0 } == true) { "ledger_version_invalid" }
    return snapshotResponse(Json.encodeToString(snapshot), snapshot.workspaceId, snapshot.ledgerSeq)
}

private class SnapshotPageReader(workspace: String) {
    private val assembly = com.finance.tracker.client.LedgerSnapshotAssembly(workspace, 0)

    fun append(text: String): JsAny {
        assembly.decodeDirect(com.finance.tracker.client.ClientHttpResponse(200, text), null).invoke()
        val position = assembly.position
        if (position != null) {
            // Snapshot pins are canonical decimal sequences and section names are protocol constants.
            val query = com.finance.tracker.client.pagePositionQuery(position, "ledger_seq", assembly.ledgerSeq) { it }
            return snapshotContinuation(query)
        }
        val snapshot = assembly.complete()
        return snapshotResponse(Json.encodeToString(snapshot), snapshot.workspaceId, snapshot.ledgerSeq)
    }
}

private var snapshotPageReader: SnapshotPageReader? = null

@JsExport
fun appendSnapshotPage(workspace: String, text: String): JsAny {
    val reader = snapshotPageReader ?: SnapshotPageReader(workspace).also { snapshotPageReader = it }
    return reader.append(text)
}

private fun snapshotContinuation(query: String): JsAny = js("({ query })")

private fun snapshotResponse(body: String, workspaceId: String, version: String): JsAny =
    js("({ body, workspaceId, version })")
