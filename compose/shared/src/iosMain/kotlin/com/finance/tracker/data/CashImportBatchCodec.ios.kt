package com.finance.tracker.data

import com.finance.tracker.domain.PreparedLedgerSnapshot
import com.finance.tracker.domain.LedgerSnapshotSource

internal actual fun importSnapshotPreparation(source: LedgerSnapshotSource, workspaceId: String): (suspend () -> PreparedLedgerSnapshot)? =
    null

internal actual suspend fun validateCachedLedgerVersion(workspaceId: String, body: String): Long? = null

internal actual suspend fun fetchLargeBrowserJson(url: String, method: String, headers: Map<String, String>,
    body: String?, compress: Boolean, maxResponseBytes: Int?, beforeSend: suspend () -> Unit, onStatus: (Int) -> Unit): LargeBrowserJson? = null
