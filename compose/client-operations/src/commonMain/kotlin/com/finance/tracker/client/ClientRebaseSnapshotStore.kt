package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import kotlinx.serialization.json.JsonElement

/** Host capability used only by the rejected-import recovery path. */
interface ClientRebaseSnapshotStore {
    fun stageRebaseSnapshot(session: ClientStoredSession, workspace: String, expectedGeneration: String?): ClientRebaseSnapshotStage?
}

interface ClientRebaseSnapshotStage {
    fun beforePageRequest()
    fun afterPageRequest()
    fun beginBindings(prefix: LedgerSnapshotDto)
    fun acceptBindings(rows: List<LedgerSourceBindingFactDto>): List<LedgerSourceBindingFactDto>
    suspend fun publish(ledger: ClientStoredLedger): Boolean
    fun coverage(binding: LedgerSourceBindingFactDto): JsonElement
    fun abort()
}
