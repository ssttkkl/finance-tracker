package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** Diagnostic only. Matching borrows a pinned generation and never publishes it. */
class BoundedSourceReadDiagnostic(
    private val workspace: CashImportReviewWorkspace,
    private val requireActive: () -> Unit,
) {
    private data class Address(val block: Int, val offset: Int)
    private data class Transaction(val id: String, val alive: Boolean, val origin: String,
        val source: String?, val time: String?, val address: Address)
    private data class Binding(val id: String, val transaction: String, val key: SourceBindingKey,
        val stableEvidence: String?, val parser: String, val address: Address)
    private data class Component(val id: String, val transaction: String, val ordinal: String, val address: Address)
    private data class EmptyPage(val namespace: Triple<String, String, String>, val address: Address)

    private val transactions = mutableListOf<Transaction>()
    private val bindings = mutableListOf<Binding>()
    private val components = mutableListOf<Component>()
    private val emptyPages = mutableListOf<EmptyPage>()
    private val pending = mutableListOf<String>()
    private var pendingSize = 2
    private var blockCount = 0
    private var currentBlock = -1
    private var currentRows: List<JsonElement> = emptyList()
    private val codec = Json { ignoreUnknownKeys = true }
    var maximumRowsPerBlock = 0
        private set
    var maximumHydratedRows = 0
        private set
    var retainedResultTransactions = 0
        private set
    val indexedRows get() = transactions.size + bindings.size + components.size + emptyPages.size

    fun accept(fact: Any?, raw: JsonElement) {
        requireActive()
        when (fact) {
            is LedgerCashTransactionFactDto -> transactions += Transaction(fact.id, fact.deletedAt == null,
                fact.recordOrigin, fact.sourceType, fact.occurredAt, stage(raw))
            is LedgerSourceBindingFactDto -> bindings += Binding(fact.id, fact.transactionId, fact.key(),
                fact.stableEvidenceKey, fact.strategyVersion, stage(raw))
            is LedgerCashComponentFactDto -> components += Component(fact.id, fact.cashTransactionId, fact.ordinal, stage(raw))
            is LedgerSourceEmptyPageFactDto -> emptyPages += EmptyPage(
                Triple(fact.sourceType, fact.parserVersion, fact.documentKey), stage(raw))
        }
    }

    private fun stage(raw: JsonElement): Address {
        val text = raw.toString()
        if (pending.isNotEmpty() && (pending.size == 16 || pendingSize + text.length + 1 > 32 * 1024)) flush()
        val address = Address(blockCount, pending.size)
        pending += text
        pendingSize += text.length + 1
        return address
    }

    private fun flush() {
        if (pending.isEmpty()) return
        maximumRowsPerBlock = maxOf(maximumRowsPerBlock, pending.size)
        check(workspace.write(pending.joinToString(",", "[", "]")) == blockCount)
        blockCount++
        pending.clear()
        pendingSize = 2
    }

    fun finish() = flush()

    fun authenticate() {
        for (index in 0 until blockCount) {
            requireActive()
            workspace.read(index)
        }
    }

    private fun <T> read(address: Address, serializer: KSerializer<T>): T {
        requireActive()
        if (currentBlock != address.block) {
            currentRows = emptyList()
            currentRows = Json.parseToJsonElement(workspace.read(address.block)).jsonArray
            currentBlock = address.block
        }
        return codec.decodeFromJsonElement(serializer, currentRows[address.offset])
    }

    private fun readBinding(value: Binding) = read(value.address, LedgerSourceBindingFactDto.serializer())

    fun prepare(files: List<ParsedImportFile>): PreparedCashSourcePlan {
        val sortedBindings = bindings.sortedBy { it.id.toLong() }
        val byTransaction = sortedBindings.groupBy { it.transaction }
        val sortedComponents = components.sortedWith(compareBy({ it.transaction.toLong() },
            { it.ordinal.toLong() }, { it.id.toLong() })).groupBy { it.transaction }
        val alive = transactions.filter { it.alive }.map { it.id }.toSet()
        return CashImportSourcePlanningRules({ rows ->
            if (rows.isEmpty()) emptyList() else {
                val keys = rows.flatMap { it.bindingSpecs }.toSet()
                val evidence = rows.mapNotNull { it.stableEvidenceBindingKey }.toSet()
                val direct = sortedBindings.filter { it.key in keys || it.stableEvidence in evidence }
                    .onEach { readBinding(it).coverage() }.map { it.transaction }.distinct().sortedBy { it.toLong() }
                val types = rows.map { it.sourceType }.toSet()
                val timeSources = rows.filter { it.sourceType != "wechat" }.map { it.sourceType }.toSet()
                val times = rows.filter { it.sourceType != "wechat" }.mapNotNull { occurredAt(it.fields) }.distinct().sorted()
                if (direct.isEmpty() && times.isEmpty()) emptyList() else {
                    val eligible = transactions.filter { it.alive && it.origin in setOf("import", "legacy") && it.source in types }
                    val byId = eligible.associateBy { it.id }
                    val byTime = eligible.mapNotNull { tx -> tx.time?.let {
                        (tx.source to parsePythonCashTimestamp(it)) to tx
                    } }.groupBy({ it.first }, { it.second })
                    val selected = linkedMapOf<String, Transaction>()
                    var offset = 0
                    while (offset < maxOf(direct.size, times.size)) {
                        requireActive()
                        val candidates = direct.drop(offset).take(250).mapNotNull { byId[it] } +
                            times.drop(offset).take(250).flatMap { time -> timeSources.flatMap { byTime[it to time].orEmpty() } }
                        candidates.distinctBy { it.id }.sortedBy { it.id.toLong() }.forEach { selected[it.id] = it }
                        offset += 250
                    }
                    retainedResultTransactions = selected.size
                    selected.values.map { tx ->
                        val aliases = byTransaction[tx.id].orEmpty().map(::readBinding)
                        val children = sortedComponents[tx.id].orEmpty().map { read(it.address, LedgerCashComponentFactDto.serializer()) }
                        maximumHydratedRows = maxOf(maximumHydratedRows, 1 + aliases.size + children.size)
                        buildSourceSnapshotRecord(read(tx.address, LedgerCashTransactionFactDto.serializer()), aliases, children)
                    }
                }
            }
        }, { input, candidateEvidence ->
            val namespaces = (CashSourceRows.fileDocumentEvidence(input) + candidateEvidence)
                .mapNotNull { it.coverage.documentKey?.let { _ -> it.namespace } }.distinct()
                .sortedWith(compareBy({ it.sourceType }, { it.parserVersion }, { it.documentKey ?: "" }))
            val result = mutableListOf<SourceDocumentEvidence>()
            for (batch in namespaces.chunked(150)) {
                requireActive()
                val scopes = batch.map { Triple(it.sourceType, it.parserVersion,
                    localCashSourceDigest(listOf("source-document-v1", it.sourceType, it.parserVersion, it.documentKey))) }.toSet()
                sortedBindings.filter { it.transaction in alive && it.key.scopeKind == "file_local" &&
                    it.key.identityKind == "file_occurrence" && Triple(it.key.sourceType, it.parser, it.key.scopeKey) in scopes }
                    .forEach { result += SourceDocumentEvidence(it.key.sourceType, it.parser, readBinding(it).coverage()) }
                val documents = batch.map { Triple(it.sourceType, it.parserVersion, it.documentKey ?: "") }.toSet()
                emptyPages.filter { it.namespace in documents }.forEach {
                    val page = read(it.address, LedgerSourceEmptyPageFactDto.serializer())
                    result += SourceDocumentEvidence(page.sourceType, page.parserVersion, decodeStoredCashSourceCoverage(page.coverage))
                }
            }
            result
        }, ::resolveLocalCashSourceBatch).prepare(files).also { requireActive() }
    }
}
