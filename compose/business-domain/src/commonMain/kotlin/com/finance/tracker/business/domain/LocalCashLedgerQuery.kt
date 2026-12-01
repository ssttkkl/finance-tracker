package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.time.Instant

/** Only the input adapter constructs this after normalizing the complete filter map and zone. */
class LocalCashLedgerQueryInput internal constructor(filters: Map<String, String?>,
    val start: Instant? = null, val end: Instant? = null, internal val transactionIds: Set<String>? = null) {
    internal val normalizedFilters: Map<String, String?> = filters.toMap()
    val filters: Map<String, String?> get() = normalizedFilters.toMap()
    internal val minimum = normalizedFilters["amount_min"]?.let(LedgerArithmeticValue::fromCanonical)
    internal val maximum = normalizedFilters["amount_max"]?.let(LedgerArithmeticValue::fromCanonical)
}

@Serializable
data class CachedCashFirstPage(
    val page: CashPageDto,
    val positions: List<String>,
    val missingAccountIds: Set<String>? = null,
) {
    fun afterAccountCreation(accountId: String, version: Long): CachedCashFirstPage? {
        val missing = missingAccountIds ?: return null
        if (missing.size > MAX_CACHED_ACCOUNT_MISSES || accountId in missing ||
            version <= 0 || page.projectionVersion != version - 1 ||
            page.items.any { it.projectionVersion != page.projectionVersion }) return null
        return copy(page = page.copy(projectionVersion = version,
            items = page.items.map { it.copy(projectionVersion = version) }))
    }

    fun firstPage(workspace: String, input: LocalCashLedgerQueryInput, limit: Int): CashPageDto {
        val count = checkNotNull(page.totalCount)
        check(count >= 0 && positions.size == minOf(count, page.pageSize) && page.items.size == positions.size)
        check(page.filters == input.normalizedFilters && limit in 1..50 && minOf(count, limit) <= positions.size)
        val items = page.items.take(limit)
        val next = if (limit < count) CashLedgerCursorScope(workspace, page.projectionVersion, input.normalizedFilters)
            .encode(Instant.parse(positions[limit - 1]), items.last().projectionId) else null
        return page.copy(items = items, nextCursor = next, pageSize = limit, startIndex = null,
            totalCount = null, itemsBefore = null, itemsAfter = null, monthPositions = emptyList())
    }
    fun firstPositionPage(input: LocalCashLedgerQueryInput, limit: Int): CashPageDto {
        val count = checkNotNull(page.totalCount)
        check(page.startIndex == 0 && page.filters == input.normalizedFilters && limit in 1..50)
        check(count >= 0 && page.items.size == minOf(count, page.pageSize) && minOf(count, limit) <= page.items.size)
        val items = page.items.take(limit)
        return page.copy(items = items, pageSize = limit, itemsAfter = count - items.size)
    }
}

private const val MAX_CACHED_ACCOUNT_MISSES = 128

/** One committed snapshot; filtering, counts and pagination cannot observe different captures. */
class LocalCashLedgerQuery private constructor(
    facts: CashLedgerReadFacts,
    private val monthAt: (Instant, String) -> String,
    private val sample: (String, Int?) -> Unit,
    detailSnapshot: LedgerSnapshotDto?,
    missingAccount: ((String) -> Unit)? = null,
) {
    constructor(snapshot: LedgerSnapshotDto, monthAt: (Instant, String) -> String, sample: (String, Int?) -> Unit) :
        this(snapshot.cashLedgerReadFacts(), monthAt, sample, snapshot)
    constructor(snapshot: LedgerSnapshotDto, monthAt: (Instant, String) -> String) : this(snapshot, monthAt, { _, _ -> })
    private val workspace = facts.workspaceId
    private val version = facts.ledgerSeq.toLong()
    private val renderer = LocalCashProjectionViews(facts, sample, missingAccount).also { sample("ledger_graph_ready", null) }
    private val details by lazy { LocalCashEntryRead(checkNotNull(detailSnapshot), renderer) }
    private val records by lazy { LocalCashRecordRead(checkNotNull(detailSnapshot), renderer) }
    private val projectionByTransactionId by lazy {
        buildMap {
            for (entry in renderer.entries) for (id in entry.projection.memberIds) {
                check(put(id.toString(), entry.projectionId) == null) { "cash_projection_member_repeated" }
            }
        }
    }
    private val options = renderer.options().also { sample("ledger_options_ready", null) }
    private val categories = facts.cashCategories.associateBy { it.id }
    private val componentAccounts by lazy {
        buildMap<String, MutableSet<String>> {
            for (part in facts.cashTransactionComponents) {
                val account = part.accountId ?: continue
                getOrPut(part.cashTransactionId) { mutableSetOf() }.add(account)
            }
        }
    }
    private val rows by lazy {
        sample("ledger_sort_start", null)
        renderer.entries.filter { it.projection.visible || it.projection.attentionCount > 0 }
            .sortedWith { first, second ->
                second.projection.sortAt.compareTo(first.projection.sortAt).takeIf { it != 0 }
                    ?: pythonStringOrder(second.projectionId, first.projectionId)
            }.also { sample("ledger_sort_ready", null) }
    }

    fun writeDiagnosticCashList(write: (Int, Boolean, String) -> Unit): DiagnosticCashListDirectory =
        writeDiagnosticCashList(null, write).first

    fun writeDiagnosticCashList(
        defaultInput: LocalCashLedgerQueryInput?,
        write: (Int, Boolean, String) -> Unit,
    ): Pair<DiagnosticCashListDirectory, DiagnosticCashFirstPage?> {
        val blockRows = 32
        var blocks = 0
        val locations = defaultInput?.let { ArrayList<DiagnosticCashFirstLocation>(50) }
        val summaries = defaultInput?.let { input ->
            CashProjectionMonthlyRules<Instant>(monthAt = { monthAt(it, input.normalizedFilters.getValue("timezone")!!) })
        }
        for (group in rows.asSequence().chunked(blockRows)) {
            val metadata = group.mapIndexed { offset, row ->
                val projection = row.projection
                if (defaultInput != null && accepts(row, defaultInput)) {
                    checkNotNull(summaries).addAmount(projection.occurredAt, projection.economicType?.value,
                        projection.primaryRecord.currency, projection.statisticsEligible, projection.attentionCount.toLong()) {
                        LedgerArithmeticValue.fromCashAmount(requireNotNull(projection.netAmount))
                    }
                    val first = checkNotNull(locations)
                    if (first.size < 50) first.add(DiagnosticCashFirstLocation(blocks, offset,
                        row.projectionId, DiagnosticCashTime(projection.sortAt)))
                }
                val members = projection.memberIds.map { it.toString() }
                val accounts = buildSet {
                    projection.primaryRecord.accountId?.toString()?.let(::add)
                    for (member in members) addAll(componentAccounts[member].orEmpty())
                }
                DiagnosticCashListRow(row.projectionId, DiagnosticCashTime(projection.sortAt),
                    projection.occurredAt?.let(::DiagnosticCashTime), projection.state, projection.attentionCount,
                    projection.statisticsEligible, projection.netAmount?.toString(), projection.primaryRecord.currency,
                    projection.economicType?.value, projection.businessLabel, projection.compositions, row.entry.categoryId,
                    renderer.category(row.entry.categoryId)?.path.orEmpty().map { it.id },
                    row.entry.counterparty, row.entry.note, accounts, members)
            }
            write(blocks, false, Json.encodeToString(metadata))
            write(blocks, true, Json.encodeToString(group.map(renderer::render)))
            blocks++
        }
        val directory = DiagnosticCashListDirectory(workspace, version.toString(), options, categories.keys, blocks)
        val first = summaries?.result()?.let { values ->
            DiagnosticCashFirstPage(checkNotNull(defaultInput).filters, values.total.toInt(), checkNotNull(locations),
                values.summaries.map { Json.decodeFromJsonElement<CashMonthlySummaryDto>(it) }, values.pending)
        }
        return directory to first
    }

    /** Current stable entry locations, including members which are not the display representative. */
    fun projectionRefs(transactionIds: List<String>): List<CashMutationProjectionRefDto> =
        transactionIds.distinct().mapNotNull { id -> projectionByTransactionId[id]?.let { CashMutationProjectionRefDto(id, it) } }

    fun currentGroup(projectionId: String): CashCurrentMembersDto = details.currentGroup(projectionId)

    fun evidence(projectionId: String): JsonObject = details.evidence(projectionId)

    fun record(transactionId: String, canWrite: Boolean): JsonObject = records.read(transactionId, canWrite)

    private fun accepts(row: LocalCashLedgerEntry, input: LocalCashLedgerQueryInput): Boolean {
        val filters = input.normalizedFilters
        val projection = row.projection
        val root = projection.primaryRecord
        if (input.transactionIds != null && projection.memberIds.none { it.toString() in input.transactionIds }) return false
        if (filters["state"] != "all" && projection.state != filters["state"]) return false
        val confirmation = filters["confirmation_status"]
        if (confirmation != null && (projection.attentionCount > 0) != (confirmation == "pending")) return false
        val amount = projection.netAmount
        if (filters["hide_zero_amount"] == "True" && amount?.representation?.coefficient == "0") return false
        val occurred = projection.occurredAt
        if (input.start != null && (occurred == null || occurred < input.start)) return false
        if (input.end != null && (occurred == null || occurred >= input.end)) return false
        filters["account_id"]?.let { account ->
            if (root.accountId?.toString() != account &&
                projection.memberIds.none { account in componentAccounts[it.toString()].orEmpty() }) return false
        }
        filters["currency"]?.let { if (root.currency != it) return false }
        filters["category_id"]?.let { category ->
            if (renderer.category(row.entry.categoryId)?.path.orEmpty().none { it.id == category }) return false
        } ?: run { if (filters["uncategorized"] == "True" && row.entry.categoryId != null) return false }
        filters["economic_type"]?.let { if (projection.economicType?.value != it) return false }
        filters["business_label"]?.let { if (projection.businessLabel != it) return false }
        if (!cashLedgerKeywordMatches(row.entry.counterparty, row.entry.note, filters["counterparty"])) return false
        if (input.minimum != null || input.maximum != null) {
            val value = amount?.let(LedgerArithmeticValue::fromCashAmount) ?: return false
            if (input.minimum != null && value < input.minimum || input.maximum != null && value > input.maximum) return false
        }
        when (filters["composition"]) {
            "single" -> if (projection.compositions.isNotEmpty()) return false
            "payment_mirror" -> if ("payment_mirror" !in projection.compositions) return false
            "refund_offset" -> if ("refund_offset" !in projection.compositions) return false
            "combined" -> if (projection.compositions.size < 2) return false
        }
        return true
    }

    fun page(input: LocalCashLedgerQueryInput, cursor: String? = null, startIndex: Int? = null,
        expectedLedgerSeq: Long? = null, limit: Int = 20): CashPageDto =
        selectPage(input, cursor, startIndex, expectedLedgerSeq, limit)

    fun cacheFirstPage(input: LocalCashLedgerQueryInput): CachedCashFirstPage = cacheFirstPage(input, 50)

    fun cacheFirstPage(input: LocalCashLedgerQueryInput, limit: Int): CachedCashFirstPage {
        var positions = emptyList<String>()
        val page = selectPage(input, null, 0, null, limit) { items ->
            positions = items.map { it.projection.sortAt.toString() }
        }
        return CachedCashFirstPage(page, positions)
    }

    companion object {
        fun cacheFirstPage(facts: CashLedgerReadFacts, monthAt: (Instant, String) -> String,
            input: LocalCashLedgerQueryInput, sample: (String, Int?) -> Unit): CachedCashFirstPage =
            LocalCashLedgerQuery(facts, monthAt, sample, detailSnapshot = null).cacheFirstPage(input)

        fun cacheDefaultFirstPage(snapshot: LedgerSnapshotDto, monthAt: (Instant, String) -> String,
            input: LocalCashLedgerQueryInput, sample: (String, Int?) -> Unit): CachedCashFirstPage =
            cacheDefaultFirstPage(snapshot.cashLedgerReadFacts(), monthAt, input, sample)

        fun cacheDefaultFirstPage(facts: CashLedgerReadFacts, monthAt: (Instant, String) -> String,
            input: LocalCashLedgerQueryInput, sample: (String, Int?) -> Unit): CachedCashFirstPage {
            // Use the same lookup for option calculation and all 50 rendered cache rows.
            var missing: MutableSet<String>? = linkedSetOf()
            val query = LocalCashLedgerQuery(facts, monthAt, sample, detailSnapshot = null, missingAccount = { id ->
                missing?.let { if (it.add(id) && it.size > MAX_CACHED_ACCOUNT_MISSES) missing = null }
            })
            val first = query.cacheFirstPage(input)
            sample("ledger_first_account_misses", missing?.size)
            return first.copy(missingAccountIds = missing)
        }
    }

    private fun selectPage(input: LocalCashLedgerQueryInput, cursor: String?, startIndex: Int?,
        expectedLedgerSeq: Long?, limit: Int, capture: ((List<LocalCashLedgerEntry>) -> Unit)? = null): CashPageDto {
        if (limit !in 1..50) throw CashProjectionDomainFailure("invalid_filter")
        if (startIndex != null && (startIndex < 0 || cursor != null) ||
            expectedLedgerSeq != null && (startIndex == null || expectedLedgerSeq < 0)) throw CashProjectionDomainFailure("invalid_cursor")
        if (expectedLedgerSeq != null && expectedLedgerSeq != version) throw CashProjectionDomainFailure("read_snapshot_changed")
        val scope = CashLedgerCursorScope(workspace, version, input.normalizedFilters)
        val position = cursor?.takeIf(String::isNotEmpty)?.let(scope::decode)
        input.normalizedFilters["category_id"]?.let { if (it !in categories) throw CashProjectionDomainFailure("invalid_filter") }
        val summaries = if (expectedLedgerSeq == null)
            CashProjectionMonthlyRules<Instant>(monthAt = { monthAt(it, input.normalizedFilters.getValue("timezone")!!) })
        else null
        val items = ArrayList<LocalCashLedgerEntry>(limit)
        var filteredCount = 0
        var pendingWithoutSummaries = 0L
        var hasNext = false
        val sortedRows = rows
        sample("ledger_scan_start", null)
        for (row in sortedRows) {
            if (!accepts(row, input)) continue
            val projection = row.projection
            summaries?.addAmount(projection.occurredAt, projection.economicType?.value, projection.primaryRecord.currency,
                projection.statisticsEligible, projection.attentionCount.toLong()) {
                LedgerArithmeticValue.fromCashAmount(requireNotNull(projection.netAmount))
            }
            if (summaries == null && projection.attentionCount > 0) pendingWithoutSummaries++
            val index = filteredCount++
            if (hasNext) continue
            val inPage = if (startIndex != null) index >= startIndex
                else position == null || position.isAfter(projection.sortAt, row.projectionId)
            if (inPage) {
                if (items.size < limit) items.add(row) else hasNext = true
            }
        }
        val monthly = summaries?.result()
        sample("ledger_scan_ready", filteredCount)
        capture?.invoke(items)
        val rendered = items.map(renderer::render)
        sample("ledger_items_ready", rendered.size)
        return CashPageDto(version, items = rendered,
            nextCursor = if (startIndex == null && hasNext) items.last().let { scope.encode(it.projection.sortAt, it.projectionId) } else null,
            pageSize = limit, filters = input.filters, filterOptions = options,
            monthlySummaries = monthly?.summaries?.map { Json.decodeFromJsonElement<CashMonthlySummaryDto>(it) }.orEmpty(),
            pendingItemCount = monthly?.pending ?: pendingWithoutSummaries,
            monthPositions = if (startIndex != null) monthly?.positions?.map { Json.decodeFromJsonElement<CashMonthPositionDto>(it) }.orEmpty() else emptyList(),
            startIndex = startIndex, totalCount = if (startIndex != null) filteredCount else null,
            itemsBefore = startIndex?.coerceAtMost(filteredCount),
            itemsAfter = startIndex?.let { (filteredCount - it - items.size).coerceAtLeast(0) })
    }
}
