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
    private val readRows: Boolean,
    private val matchesOldGeneration: suspend () -> Boolean,
) : ClientRebaseSnapshotStage {
    private data class Range(val start: Int, val end: Int)
    private val generation = newReference()
    private val pending = mutableListOf<LedgerSourceBindingFactDto>()
    private val ordinals: dynamic = js("new WeakMap()")
    private val groups = mutableListOf<Range>()
    private val rowRanges = mutableListOf<Range>()
    private var activeOrdinal = -1
    private var activeCoverage: JsonElement = JsonNull
    private val observe = process.env.FT_DIAGNOSTIC_CASH_PHASES != null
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
        val text = ledgerBindingGroupText(pending)
        if (readRows) {
            val positions = stage.pushBindingGroup(text, pending.size).unsafeCast<Array<Number>>()
            for (index in positions.indices step 2) rowRanges += Range(positions[index].toInt(), positions[index + 1].toInt())
        } else {
            stage.push(text)
        }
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
        if (observe) traceCashPhase("ledger_binding_coverage_requested", position)
        val group = position / ledgerCacheRowsPerGroup
        val coverage = if (readRows) {
            if (position != activeOrdinal) {
                val range = rowRanges[position]
                val stored = Json.decodeFromString<LedgerSourceBindingFactDto>(read(range.start, range.end) as String)
                check(stored.id == binding.id && stored.transactionId == binding.transactionId && stored.revision == binding.revision)
                activeCoverage = stored.coverage
                activeOrdinal = position
                if (observe) traceCashPhase("ledger_binding_dto_decoded", 1)
            }
            activeCoverage
        } else {
            groupCoverage(group, position)
        }
        if (observe) {
            val bytes = process.getBuiltinModule("node:buffer").Buffer.byteLength(coverage.toString(), "utf8") as Number
            traceCashPhase("ledger_binding_coverage_bytes", bytes.toInt())
        }
        return coverage
    }

    private fun groupCoverage(group: Int, position: Int): JsonElement {
        if (group != activeGroup) {
            val range = groups[group]
            activeRows = emptyList()
            val text = read(range.start, range.end) as String
            activeRows = Json.decodeFromString("[$text]")
            activeGroup = group
            if (observe) traceCashPhase("ledger_binding_dto_decoded", activeRows.size)
        }
        return activeRows[position % ledgerCacheRowsPerGroup].coverage
    }

    override fun abort() {
        if (stage != null) stage.discard()
        pending.clear()
    }
}
