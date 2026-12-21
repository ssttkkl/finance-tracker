package com.finance.tracker.domain

import com.finance.tracker.business.contracts.LedgerSnapshotDto

/** Fact storage ownership; independent of the legacy server-import recovery pointer lifecycle. */
data class LedgerCacheScope(val apiOrigin: String, val principal: String, val workspaceId: String) {
    init { require(apiOrigin.isNotBlank() && principal.isNotBlank() && workspaceId.isNotBlank()) }
}

/** Implementations atomically replace facts plus their version; pending user intents live separately. */
interface LedgerFactCache {
    suspend fun read(scope: LedgerCacheScope): LedgerSnapshotDto?
    suspend fun replace(scope: LedgerCacheScope, snapshot: LedgerSnapshotDto)
    /** Erase scoped facts and their encryption material; safe to retry after partial cleanup. */
    suspend fun clear(scope: LedgerCacheScope)
    /** Fence this owner and release its resources without erasing facts or encryption material. */
    suspend fun close()
}
