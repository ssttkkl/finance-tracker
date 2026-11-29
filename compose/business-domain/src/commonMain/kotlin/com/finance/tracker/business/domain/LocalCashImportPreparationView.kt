package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

/** File and account preparation from one committed snapshot; no TTL, executable plan or side effects. */
fun prepareLocalCashImportView(batchId: String, parsed: List<ParsedImportFile>,
    source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto {
    val groups = scanLocalCashFunding(parsed).groups
    return preparationView(batchId, { buildLocalCashImportContextFiles(parsed) }, groups, source, review,
        parsed.any { it.document != null }) { it.rowRefs.size }
}

class LocalCashImportPreparation {
    private val fileRefs = mutableSetOf<String>()
    private var repeatedRef = false
    private val files = mutableListOf<CashImportContextFileDto>()
    private val groups = linkedMapOf<String, CashFundingGroup>()
    private val counts = mutableMapOf<String, Int>()
    private var canPreview = false
    private var fundingFailure: Exception? = null
    private var viewFailure: Exception? = null

    fun add(file: ParsedImportFile) {
        if (!fileRefs.add(file.fileRef)) repeatedRef = true
        if (fundingFailure == null) {
            try {
                for (group in localCashFundingScan.groupsForPreparation(file)) {
                    val ref = group.sourceAccountRef
                    val current = groups[ref]
                    groups[ref] = if (current == null) group.copy(rowRefs = emptyList()) else current.copy(
                        currencies = (current.currencies + group.currencies).distinct().sortedWith(::pythonStringOrder),
                    )
                    counts[ref] = (counts[ref] ?: 0) + group.rowRefs.size
                }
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

    fun build(batchId: String, source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto {
        if (repeatedRef) throw CashFundingInputError()
        fundingFailure?.let { throw it }
        return preparationView(batchId, {
            viewFailure?.let { throw it }
            files.toList()
        }, groups.values.toList(), source, review, canPreview) { counts.getValue(it.sourceAccountRef) }
    }
}

private fun preparationView(batchId: String, files: () -> List<CashImportContextFileDto>,
    groups: List<CashFundingGroup>, source: LedgerSnapshotDto, review: LocalCashImportReview?,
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

private fun buildLocalCashImportContextFile(file: ParsedImportFile): CashImportContextFileDto {
    val view = cashImportFileView(file.copy(filename = importDisplayFilename(file.filename))) { it }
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
