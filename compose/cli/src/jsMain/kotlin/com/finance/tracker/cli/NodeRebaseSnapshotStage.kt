package com.finance.tracker.cli

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import com.finance.tracker.client.ClientRebaseSnapshotStage
import com.finance.tracker.client.ClientStoredLedger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/** Owns the unpublished stream and the authenticated ranges for one rejected-import calculation. */
internal class NodeRebaseSnapshotStage(
    private val database: dynamic,
    private val slot: String,
    private val matchesOldGeneration: suspend () -> Boolean,
) : ClientRebaseSnapshotStage {
    private data class Range(val start: Int, val end: Int)
    private val generation = newReference()
    private val pending = mutableListOf<LedgerSourceBindingFactDto>()
    private val ordinals: dynamic = js("new WeakMap()")
    private val groups = mutableListOf<Range>()
    private var stage: dynamic = null
    private var read: dynamic = null
    private var ordinal = 0
    private var activeGroup = -1
    private var activeRows = emptyList<LedgerSourceBindingFactDto>()

    override fun beforePageRequest() { database.releaseImportRead() }
    override fun afterPageRequest() { database.resumeImportWrite() }

    override fun beginBindings(prefix: LedgerSnapshotDto) {
        check(stage == null)
        val metadata = js("Object.create(null)")
        metadata.generation = generation
        metadata.workspace = prefix.workspaceId
        metadata.ledgerSeq = prefix.ledgerSeq
        metadata.rules = prefix.rulesVersion
        // The ordinary path captures syncedAt at complete snapshot validation.
        metadata.syncedAt = "unpublished"
        stage = database.stageLedgerSnapshot(slot, metadata)
        ledgerCachePrefix(generation, prefix).forEach { stage.push(it) }
        stage.push("\"cash_source_bindings\":[")
    }

    override fun acceptBindings(rows: List<LedgerSourceBindingFactDto>): List<LedgerSourceBindingFactDto> = rows.map { row ->
        pending += row
        if (pending.size == ledgerCacheRowsPerGroup) flush()
        row.copy(coverage = JsonNull).also { ordinals.set(it, ordinal++) }
    }

    private fun flush() {
        if (pending.isEmpty()) return
        if (groups.isNotEmpty()) stage.push(",")
        val start = (stage.position() as Number).toInt()
        stage.push(ledgerBindingGroupText(pending))
        groups += Range(start, (stage.position() as Number).toInt())
        pending.clear()
    }

    override suspend fun publish(ledger: ClientStoredLedger): Boolean {
        if (!matchesOldGeneration()) return false
        flush()
        stage.push("],")
        ledgerCacheSuffix(ledger).forEach { stage.push(it) }
        val verify: (dynamic) -> Unit = { manifest ->
            read = database.openLedgerSnapshotRanges(slot, manifest)
        }
        stage.publish(ledger.syncedAt, verify)
        return true
    }

    override fun coverage(binding: LedgerSourceBindingFactDto): JsonElement {
        val position = (ordinals.get(binding) as? Number)?.toInt() ?: error("unscoped_source_binding")
        val group = position / ledgerCacheRowsPerGroup
        if (group != activeGroup) {
            val range = groups[group]
            activeRows = emptyList()
            val text = read(range.start, range.end) as String
            activeRows = Json.decodeFromString("[$text]")
            activeGroup = group
        }
        return activeRows[position % ledgerCacheRowsPerGroup].coverage
    }

    override fun abort() {
        if (stage != null) stage.discard()
        pending.clear()
    }
}
