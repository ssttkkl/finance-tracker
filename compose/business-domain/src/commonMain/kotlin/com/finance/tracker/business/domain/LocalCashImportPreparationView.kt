package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

/** File and account preparation from one committed snapshot; no TTL, executable plan or side effects. */
fun prepareLocalCashImportView(batchId: String, parsed: List<ParsedImportFile>,
    source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto {
    val groups = scanLocalCashFunding(parsed).groups
    return preparationView(batchId, { buildLocalCashImportContextFiles(parsed) }, groups, CashImportPreparationFacts(source.facts), review,
        parsed.any { it.document != null }) { it.rowRefs.size }
}

class LocalCashImportPreparation {
    private val fileRefs = mutableSetOf<String>()
    private var repeatedRef = false
    private val files = mutableListOf<CashImportContextFileDto>()
    private val groups = linkedMapOf<String, CashFundingGroup>()
    private val counts = mutableMapOf<String, Int>()
    private var canPreview = false
    private var fundingFailure: Throwable? = null
    private var viewFailure: Throwable? = null

    fun add(file: ParsedImportFile) {
        if (!fileRefs.add(file.fileRef)) repeatedRef = true
        if (fundingFailure == null) {
            try {
                mergeFunding(localCashFundingScan.groupsForPreparation(file).map {
                    it.copy(rowRefs = emptyList()) to it.rowRefs.size
                })
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                fundingFailure = failure
            }
        }
        if (viewFailure == null) {
            try { files.add(buildLocalCashImportContextFile(file)) }
            catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                viewFailure = failure
            }
        }
        canPreview = canPreview || file.document != null
    }

    fun add(file: LocalCashImportFilePreparation) {
        if (!fileRefs.add(file.ref)) repeatedRef = true
        if (fundingFailure == null) {
            val failure = file.funding.exceptionOrNull()
            if (failure != null) fundingFailure = failure
            else mergeFunding(file.funding.getOrThrow())
        }
        if (viewFailure == null) {
            val failure = file.view.exceptionOrNull()
            if (failure != null) viewFailure = failure
            else files.add(file.view.getOrThrow())
        }
        canPreview = canPreview || file.parsed
    }

    private fun mergeFunding(next: List<Pair<CashFundingGroup, Int>>) {
        for ((group, count) in next) {
            val ref = group.sourceAccountRef
            val current = groups[ref]
            groups[ref] = if (current == null) group else current.copy(
                currencies = (current.currencies + group.currencies).distinct().sortedWith(::pythonStringOrder),
            )
            counts[ref] = (counts[ref] ?: 0) + count
        }
    }

    fun build(batchId: String, source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto =
        build(batchId, CashImportPreparationFacts(source.facts), review)

    fun build(batchId: String, source: CashImportPreparationFacts, review: LocalCashImportReview?): CashImportSessionDto {
        if (repeatedRef) throw CashFundingInputError()
        fundingFailure?.let { throw it }
        return preparationView(batchId, {
            viewFailure?.let { throw it }
            files.toList()
        }, groups.values.toList(), source, review, canPreview) { counts.getValue(it.sourceAccountRef) }
    }
}

/** One file's preparation display, without captured bytes, rows or ledger-derived suggestions. */
class LocalCashImportFilePreparation private constructor(
    internal val ref: String,
    internal val parsed: Boolean,
    internal val funding: Result<List<Pair<CashFundingGroup, Int>>>,
    internal val view: Result<CashImportContextFileDto>,
) {
    fun encode(): String? {
        val accountGroups = funding.getOrNull() ?: return null
        val file = view.getOrNull() ?: return null
        if (!parsed) return null
        var remaining = 9_000
        for ((group, count) in accountGroups) {
            if (count <= 0) return null
            val members = listOf(group.sourceAccountRef, group.sourceType, group.identityKind, group.originKey,
                group.identityKey, group.displayName, group.sessionLabel.orEmpty()) + group.currencies
            remaining -= 128
            for (member in members) {
                if (member.length > remaining) return null
                remaining -= member.length
            }
        }
        return preparationJson.encodeToString(PreparationFile(file, accountGroups.map { (group, count) ->
            PreparationGroup(group.sourceAccountRef, group.sourceType, group.identityKind, group.originKey,
                group.identityKey, group.displayName, group.sessionLabel, group.currencies, count)
        }))
    }

    companion object {
        fun decode(ref: String, text: String): LocalCashImportFilePreparation? {
            val file = try { preparationJson.decodeFromString<PreparationFile>(text) }
                catch (_: IllegalArgumentException) { return null }
            if (file.view.clientFileRef != ref || file.view.status !in setOf("ready", "partial") ||
                file.groups.any { it.count <= 0 } || file.groups.distinctBy { it.ref }.size != file.groups.size) return null
            return LocalCashImportFilePreparation(ref, true, Result.success(file.groups.map {
                CashFundingGroup(it.ref, it.source, it.kind, it.origin, it.key, it.label, it.sessionLabel,
                    it.currencies, emptyList()) to it.count
            }), Result.success(file.view))
        }

        internal fun observed(file: ParsedImportFile, funding: Result<List<Pair<CashFundingGroup, Int>>>,
            rowIssues: List<String>): LocalCashImportFilePreparation =
            LocalCashImportFilePreparation(file.fileRef, file.document != null, funding, preparationResult {
                buildLocalCashImportContextFile(file, rowIssues)
            })

        private inline fun <T> preparationResult(read: () -> T): Result<T> =
            try { Result.success(read()) } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Result.failure(failure)
            }
    }
}

@Serializable
private data class PreparationFile(val view: CashImportContextFileDto, val groups: List<PreparationGroup>)

@Serializable
private data class PreparationGroup(
    val ref: String, val source: String, val kind: String, val origin: String, val key: String,
    val label: String, val sessionLabel: String? = null, val currencies: List<String>, val count: Int,
)

private fun preparationView(batchId: String, files: () -> List<CashImportContextFileDto>,
    groups: List<CashFundingGroup>, source: CashImportPreparationFacts, review: LocalCashImportReview?,
    canPreview: Boolean, rowCount: (CashFundingGroup) -> Int): CashImportSessionDto {
    val suggestions = suggestLocalCashFundingAccounts(groups, source)
    val input = review?.inputJson()
    val selections = input?.getValue("account_selections")?.jsonArray.orEmpty().map {
        preparationJson.decodeFromJsonElement<CashImportAccountInput>(it)
    }.associateBy { it.sourceAccountRef }
    return CashImportSessionDto(batchId, state = "open", files = files(), sourceAccounts = groups.map { group ->
        val suggestion = suggestions.getValue(group.sourceAccountRef)
        val selection = selections[group.sourceAccountRef]
        CashImportSourceAccountDto(group.sourceAccountRef, group.sourceType, group.displayName, group.sessionLabel,
            if (group.sourceType in setOf("wechat", "alipay")) localCashImportDigest(listOf("cash-import-session-account-group-v1",
                batchId, group.sourceType, group.originKey)) else null,
            group.currencies, rowCount(group),
            CashImportAccountSuggestionDto(suggestion.accountId, suggestion.expectedAccountRevision, suggestion.basis),
            selection?.let { CashImportAccountSelectionDto(it.accountId, it.expectedAccountRevision) })
    }, lastPreviewInput = input, canPreview = canPreview)
}

fun buildLocalCashImportContextFiles(files: List<ParsedImportFile>): List<CashImportContextFileDto> =
    files.map(::buildLocalCashImportContextFile)

private fun buildLocalCashImportContextFile(file: ParsedImportFile, rowIssues: List<String>? = null): CashImportContextFileDto {
    val named = file.copy(filename = importDisplayFilename(file.filename))
    val view = if (rowIssues == null) cashImportFileView(named) { it }
        else cashImportFileView(named, rowIssues) { it }
    return preparationJson.decodeFromJsonElement<CashImportContextFileDto>(encodeLocalCashValue(view + ("recognized_row_count" to file.document?.observedCount?.toLong())))
}

private fun importDisplayFilename(filename: String): String {
    val name = filename.replace('\\', '/').substringAfterLast('/').ifEmpty { "账单" }
    var index = 0
    var count = 0
    while (index < name.length && count < 255) {
        val first = name[index++]
        if (first.isHighSurrogate() && index < name.length && name[index].isLowSurrogate()) index++
        count++
    }
    return name.substring(0, index)
}

private val preparationJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
