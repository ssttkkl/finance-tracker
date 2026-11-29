package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.*
import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.CashWriteSetSourceAliases
import com.finance.tracker.business.domain.prepareCashImportWriteSetSourceValues
import kotlinx.serialization.json.*
import org.jooq.Field

internal class CashImportWriteSetSourceResult(
    private val owner: CashSqlContext,
    val changes: CashWriteSetDto,
    val before: LedgerFactsDto,
    val transactions: Map<CashWriteReferenceDto, Long>,
    val components: Map<CashWriteReferenceDto, Long>,
    val balanceChanges: List<Pair<Map<String, Any?>?, Map<String, Any?>>>,
    val affected: Set<Long>,
    val identities: CashImportWriteSetSourceIdentities,
    val aliases: CashWriteSetSourceAliases,
) {
    private var rolledBack = false
    init { (owner.connection as CashSqlTransactionBoundary).cashOnSavepointRollback { rolledBack = true } }
    fun requireOwner(context: CashSqlContext) {
        identities.requireOwner(context)
        owner.requireTransactionStamp()
        context.requireTransactionStamp()
        if (rolledBack || owner.connection !== context.connection || owner.workspace != context.workspace) {
            throw CashProjectionFailure("projection.incomplete")
        }
    }
    /** Execution view only: the command has proved these complete relation groups already applied. */
    fun withoutAppliedRelations(context: CashSqlContext, applied: Set<CashWriteReferenceDto>): CashImportWriteSetSourceResult {
        requireOwner(context)
        if (applied.isEmpty()) return this
        check(changes.relations.map { it.target.reference }.containsAll(applied)) { "write_set.invalid_relation_replay" }
        val groups = changes.relationGroups.filter { group ->
            val count = group.relations.count { it in applied }
            check(count == 0 || count == group.relations.size) { "write_set.incomplete_relation_replay" }
            count == 0
        }
        return CashImportWriteSetSourceResult(owner, changes.copy(relations = changes.relations.filter { it.target.reference !in applied }, relationGroups = groups),
            before, transactions, components, balanceChanges, affected, identities, aliases)
    }
}

internal class CashImportSourceTiming(private val report: (String, Long) -> Unit) {
    enum class Phase(val label: String) {
        BASE_FACTS("base_facts"), IDENTITIES("identities"), PREPARATION("preparation"),
        RUNNING_CHECKS("running_checks"), OLD_PARENT("old_parent"), ROW_VALUES("row_values"),
        PARENT_WRITER("parent_writer"), COMPONENT_WRITER("component_writer"), RESULT_MAPPING("result_mapping")
    }

    private val nanos = LongArray(Phase.entries.size)
    fun finish() {
        for (phase in Phase.entries) report("sources_" + phase.label, nanos[phase.ordinal] / 1_000_000)
    }

    fun add(phase: Phase, began: Long) {
        nanos[phase.ordinal] += System.nanoTime() - began
    }
}

internal inline fun <T> CashImportSourceTiming?.time(phase: CashImportSourceTiming.Phase, action: () -> T): T {
    if (this == null) return action()
    val began = System.nanoTime()
    try {
        return action()
    } finally {
        add(phase, began)
    }
}

private data class PendingNewCashSource(
    val row: CashTransactionWriteDto,
    val values: Map<String, Any?>,
    val parentFields: Map<Field<*>, Any?>,
    val componentRows: List<Pair<Long, Map<Field<*>, Any?>>>,
)

private const val newSourceBatchParents = 64
private const val newSourceBatchComponents = 128
private const val newSourceBatchBytes = 512 * 1024L

private fun activeCashSourceKey(type: String?, recordId: String): Pair<String, String>? =
    type?.takeIf { it.isNotEmpty() && recordId.isNotEmpty() }?.let { it to recordId }

/** Source values and source identity only: caller owns authorization, baseline and complete effects/receipt. */
internal fun saveCashImportWriteSetSources(context: CashSqlContext, changes: CashWriteSetDto,
    verifyRunning: (() -> Unit)? = null, timing: CashImportSourceTiming? = null): CashImportWriteSetSourceResult {
    context.requireTransactionStamp()
    val identities = timing.time(CashImportSourceTiming.Phase.IDENTITIES) {
        resolveCashImportWriteSetSourceIdentities(context, changes, timing)
    }
    timing.time(CashImportSourceTiming.Phase.RUNNING_CHECKS) { verifyRunning?.invoke() }
    val before = identities.before
    val aliases = identities.aliases(context)
    val prepared = timing.time(CashImportSourceTiming.Phase.PREPARATION) {
        prepareCashImportWriteSetSourceValues(changes, before, aliases)
    }
    val oldParents = before.cashTransactions.associateBy { it.id }
    val oldParts = before.cashTransactionComponents.groupBy { it.cashTransactionId }
    val transactions = linkedMapOf<CashWriteReferenceDto, Long>()
    val components = linkedMapOf<CashWriteReferenceDto, Long>()
    val balances = mutableListOf<Pair<Map<String, Any?>?, Map<String, Any?>>>()
    val affected = linkedSetOf<Long>()
    val writer = CashRecordValueWriter(context)
    var canBatch = !context.sqlite && context.connection.metaData.databaseMajorVersion >= 17
    val batch = CashSourceInsertBatch(context)
    val activeKeys = if (canBatch) before.cashTransactions.filter { it.deletedAt == null }
        .mapNotNullTo(mutableSetOf()) { activeCashSourceKey(it.sourceType, it.recordId) } else mutableSetOf()
    val pending = mutableListOf<PendingNewCashSource>()
    var pendingBytes = 0L
    var pendingComponents = 0
    fun flush() {
        if (pending.isEmpty()) return
        val ids = timing.time(CashImportSourceTiming.Phase.PARENT_WRITER) {
            if (pending.size == 1) longArrayOf(writer.insertParent(pending.single().parentFields))
            else batch.insert(CASH_TRANSACTIONS, pending.map { it.parentFields })
        }
        val partRows = pending.flatMapIndexed { index, item ->
            val parent = ids[index]
            item.componentRows.map { (ordinal, fields) ->
                (parent to ordinal) to (fields + (CASH_TRANSACTION_COMPONENTS.CASH_TRANSACTION_ID to parent))
            }
        }
        val partIds = timing.time(CashImportSourceTiming.Phase.COMPONENT_WRITER) {
            batch.insert(CASH_TRANSACTION_COMPONENTS, partRows.map { it.second })
        }
        timing.time(CashImportSourceTiming.Phase.RESULT_MAPPING) {
            val byParentAndOrdinal = partRows.indices.associate { partRows[it].first to partIds[it] }
            for ((index, item) in pending.withIndex()) {
                val id = ids[index]
                transactions[item.row.target.reference] = id
                for (component in item.row.components) components[component.reference] =
                    byParentAndOrdinal.getValue(id to component.ordinal.toLong())
                affected += id
                balances += null to item.values
            }
        }
        pending.clear()
        pendingBytes = 0
        pendingComponents = 0
    }
    for ((position, row) in prepared.transactions.withIndex()) {
        if (position % 256 == 0) {
            flush()
            timing.time(CashImportSourceTiming.Phase.RUNNING_CHECKS) { verifyRunning?.invoke() }
        }
        val reference = row.target.reference
        identities.transactions[reference]?.let { id ->
            flush()
            transactions[reference] = id
            for (part in row.components) components[part.reference] = identities.components.getValue(part.reference)
        }
        if (reference in transactions) continue
        val old = (reference as? ExistingCashWriteReferenceDto)?.let { oldParents.getValue(it.id) }
        val oldId = old?.id?.toLong()
        if (oldId != null) {
            flush()
            // An existing write can affect the active source key set.
            canBatch = false
        }
        val stored = oldId?.let { id -> timing.time(CashImportSourceTiming.Phase.OLD_PARENT) {
            context.sql.selectFrom(CASH_TRANSACTIONS)
                .where(CASH_TRANSACTIONS.WORKSPACE_ID.eq(context.workspace).and(CASH_TRANSACTIONS.ID.eq(id)))
                .fetchOne() ?: throw CashPolicyError("record_changed", emptyList())
        } }
        if (stored != null && stored[CASH_TRANSACTIONS.ROW_REVISION]?.toString() != row.target.expectedRevision) {
            throw CashPolicyError("record_changed", emptyList())
        }
        val beforeValues = timing?.let { System.nanoTime() }
        val previous = old?.let { cashImportWriteSetStoredSourceFields(it, oldParts[it.id].orEmpty()) }
        val values = try {
            cashImportWriteSetSourceFields(row.values, row.components)
        } catch (failure: Exception) {
            flush()
            throw failure
        }
        val explanationChanged = old != null && cashImportWriteSetSourceExplanationChanged(old.relationMetadata, row.values.relationMetadata)
        val changed = old == null || !CashRecordPolicy.valuesEqual(previous, values) || explanationChanged
        val operation = mapOf(
            "values" to values, "transaction_id" to old?.id, "manual_fields" to emptyList<String>(),
            "pending_fields" to emptyMap<String, Any?>(), "source_explanation" to cashSourceValue(row.values.relationMetadata),
            "preview_components" to row.components.map { part -> mapOf("ordinal" to part.ordinal.toInt(), "component_id" to part.ordinal) },
        )
        if (beforeValues != null) timing?.add(CashImportSourceTiming.Phase.ROW_VALUES, beforeValues)
        val key = activeCashSourceKey(row.values.sourceType, row.values.recordId)
        var fieldsForSingle: Map<Field<*>, Any?>? = null
        if (canBatch && oldId == null && (key == null || activeKeys.add(key))) {
            val fields = try { writer.newParentFields(operation, values) } catch (failure: Exception) {
                flush()
                throw failure
            }
            val weight = cashSourceInsertWeight(fields) + row.components.size * 512L
            if (weight <= newSourceBatchBytes && row.components.size <= newSourceBatchComponents) {
                if (pending.size == newSourceBatchParents || pendingBytes + weight > newSourceBatchBytes ||
                    pendingComponents + row.components.size > newSourceBatchComponents) flush()
                val componentRows = try { writer.prepareNewComponentRows(values) } catch (failure: Exception) {
                    flush()
                    throw failure
                }
                pending += PendingNewCashSource(row, values, fields, componentRows)
                pendingBytes += weight
                pendingComponents += row.components.size
                continue
            }
            fieldsForSingle = fields
        }
        flush()
        val id = timing.time(CashImportSourceTiming.Phase.PARENT_WRITER) {
            if (fieldsForSingle != null) writer.insertParent(fieldsForSingle)
            else writer.saveParent(operation, values, oldId, stored, changed)
        }
        val mapping = timing.time(CashImportSourceTiming.Phase.COMPONENT_WRITER) {
            writer.saveComponents(id, operation, values, previous, old != null, old?.state == "posted") { removed ->
                detachCashDraftComponentReferences(context, removed)
            }
        }
        timing.time(CashImportSourceTiming.Phase.RESULT_MAPPING) {
            transactions[reference] = id
            for (part in row.components) components[part.reference] = mapping.getValue(part.ordinal).toLong()
            if (changed) {
                affected += id
                balances += previous to values
                if (oldId != null) context.markCashRelationCandidatesStale(setOf(id))
            }
        }
    }
    flush()
    timing?.finish()
    return CashImportWriteSetSourceResult(context, prepared, before, transactions, components, balances, affected, identities, aliases)
}

internal fun cashImportWriteSetSourceFields(value: CashTransactionWriteValuesDto, children: List<CashComponentWriteDto>): Map<String, Any?> =
    linkedMapOf<String, Any?>(
        "state" to value.state, "source_type" to value.sourceType, "record_id" to value.recordId,
        "amount" to value.amount, "currency" to value.currency, "occurred_at" to value.occurredAt,
        "account_id" to value.accountId, "cash_granularity" to value.cashGranularity,
        "counterparty" to value.counterparty, "counterparty_account" to value.counterpartyAccount,
        "counterparty_account_attrs" to cashSourceValue(value.counterpartyAccountAttrs), "note" to value.note,
        "category_id" to value.categoryId, "record_type" to value.recordType, "record_subtype" to value.recordSubtype,
        "source_payload" to cashSourceValue(value.sourcePayload),
        "components" to children.sortedBy { it.ordinal.toInt() }.map { part -> linkedMapOf<String, Any?>(
            "component_id" to (part.reference as? ExistingCashWriteReferenceDto)?.id,
            "account_id" to part.accountId, "amount" to part.amount, "currency" to part.currency, "ordinal" to part.ordinal.toInt()) },
    ).mapValues { (key, value) -> CashRecordPolicy.normalize(key, value) }

internal fun cashImportWriteSetStoredSourceFields(value: LedgerCashTransactionFactDto, parts: List<LedgerCashComponentFactDto>): Map<String, Any?> = cashImportWriteSetSourceFields(
    CashTransactionWriteValuesDto(value.accountId, value.state, value.recordOrigin, value.manualTransferId,
        value.cashGranularity, value.sourceType, value.recordId, value.sourcePayload, value.relationMetadata,
        value.sourceFingerprint, value.manualOverrides, value.occurredAt, value.amount, value.currency, value.counterparty,
        value.counterpartyAccount, value.counterpartyAccountAttrs, value.note, value.categoryId, value.recordType, value.recordSubtype),
    parts.sortedBy { it.ordinal.toInt() }.map { part -> CashComponentWriteDto(ExistingCashWriteReferenceDto(part.id),
        part.accountId, part.amount, part.currency, part.ordinal, part.label, part.sourceKey, part.metadataJson) })

/** Preserve the original directional null/empty comparison used by sourceChanged. */
internal fun cashImportWriteSetSourceExplanationChanged(before: JsonElement, after: JsonElement): Boolean =
    before != after && !CashRecordPolicy.valuesEqual(cashSourceValue(after), cashSourceValue(before) ?: emptyMap<String, Any?>())
