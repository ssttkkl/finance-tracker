package com.finance.tracker.data

import com.finance.tracker.domain.PreparedLedgerSnapshot
import com.finance.tracker.domain.LedgerSnapshotSource

internal expect fun importSnapshotPreparation(source: LedgerSnapshotSource, workspaceId: String): (suspend () -> PreparedLedgerSnapshot)?

internal expect suspend fun validateCachedLedgerVersion(workspaceId: String, body: String): Long?
