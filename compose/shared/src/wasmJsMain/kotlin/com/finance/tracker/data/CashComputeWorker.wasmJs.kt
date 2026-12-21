@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.data

import com.finance.tracker.core.CashLedgerWorkerClient
import com.finance.tracker.core.ComputeWorkerRequest
import kotlin.js.JsAny
import kotlin.js.Promise

internal external interface CashComputeWorkerClient : JsAny {
    fun createSnapshotReader(): SnapshotReader
    fun createCashLedgerClient(): CashLedgerWorkerClient
    fun packJsonRequest(body: String, compress: Boolean): ComputeWorkerRequest<BrowserJsonRequestBody>
    fun investmentDisplay(portfolio: String, account: String?, options: String): ComputeWorkerRequest<EncodedImportResponse>
    fun inspectSnapshot(workspace: String, text: String): ComputeWorkerRequest<PreparedSnapshotResponse>
    fun prepareSnapshot(workspace: String, text: String): ComputeWorkerRequest<PreparedSnapshotResponse>
}

internal external interface SnapshotReader : JsAny {
    fun append(workspace: String, text: String): ComputeWorkerRequest<PreparedSnapshotResponse>
    fun close()
}

internal fun loadCashComputeWorkerClient(): Promise<CashComputeWorkerClient> =
    js("import(/* webpackIgnore: true */ '/cash-import-worker/client.mjs')")
