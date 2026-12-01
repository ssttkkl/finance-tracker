package com.finance.tracker.backend

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.PreparedCashImportSourceBindings

private const val SOURCE_BINDING_BATCH_ROWS = 64
private const val SOURCE_BINDING_BATCH_BYTES = 512 * 1024L

internal class CashImportWrittenBindings private constructor(
    val ids: Map<CashWriteReferenceDto, Long>,
    private val owner: CashImportWriteSetSourceResult,
    private var preparation: PreparedCashImportSourceBindings?,
) {
    fun prepareMetadata(context: CashSqlContext, sources: CashImportWriteSetSourceResult): CashWriteSetDto {
        owner.requireOwner(context)
        if (sources !== owner) throw CashProjectionFailure("projection.incomplete")
        val prepared = preparation ?: throw CashProjectionFailure("projection.incomplete")
        preparation = null
        return prepared.prepareMetadata()
    }

    companion object {
        fun save(context: CashSqlContext, sources: CashImportWriteSetSourceResult): CashImportWrittenBindings {
            sources.requireOwner(context)
            val prepared = PreparedCashImportSourceBindings(sources.changes, sources.before, sources.aliases)
            val ids = saveBindings(context, sources, prepared.normalized)
            return CashImportWrittenBindings(ids, sources, prepared)
        }
    }
}

private fun saveBindings(context: CashSqlContext, sources: CashImportWriteSetSourceResult,
    changes: CashWriteSetDto): Map<CashWriteReferenceDto, Long> {
    val writer = CashSourceBindingValueWriter(context)
    val saved = linkedMapOf<CashWriteReferenceDto, Long>()
    val pending = mutableListOf<Pair<CashWriteReferenceDto, NewCashSourceBinding>>()
    val keys = mutableSetOf<SourceBindingKey>()
    var pendingBytes = 0L
    fun flush() {
        if (pending.isEmpty()) return
        val generated = writer.insertPostgres(pending.map { it.second })
        for ((ref, value) in pending) saved[ref] = generated.getValue(value.key)
        pending.clear()
        keys.clear()
        pendingBytes = 0
    }
    for (row in changes.sourceBindings) {
        val parent = sources.transactions[row.transaction] ?: when (val ref = row.transaction) {
            is ExistingCashWriteReferenceDto -> ref.id.toLong()
            is NewCashWriteReferenceDto -> error("write_set.missing_source_identity")
        }
        val key = SourceBindingKey(row.sourceType, row.sourceScopeKind, row.sourceScopeKey, row.identityKind, row.identityKey)
        val reference = row.target.reference
        val oldId = sources.identities.bindings[reference] ?: sources.identities.deletedBindings[reference] ?:
            (reference as? ExistingCashWriteReferenceDto)?.id?.toLong()
        if (context.sqlite || oldId != null) {
            flush()
            saved[reference] = writer.save(parent, key, row.strategyVersion, row.coverage, row.stableEvidenceKey, oldId).first
        } else {
            val coverage = row.coverage.toString()
            // UTF-8 uses at most three bytes per UTF-16 unit. Include the bounded scalar columns as well.
            val weight = 3L * coverage.length + 4_096
            if (pending.size == SOURCE_BINDING_BATCH_ROWS || pendingBytes + weight > SOURCE_BINDING_BATCH_BYTES || key in keys) flush()
            pending += reference to NewCashSourceBinding(parent, key, row.strategyVersion, coverage, row.stableEvidenceKey)
            keys += key
            pendingBytes += weight
            if (weight > SOURCE_BINDING_BATCH_BYTES) flush()
        }
    }
    flush()
    return saved
}
