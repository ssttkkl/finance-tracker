package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.*
import kotlinx.serialization.json.*

/** File and account preparation from one committed snapshot; no TTL, executable plan or side effects. */
fun prepareLocalCashImportView(batchId: String, parsed: List<ParsedImportFile>,
    source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto {
    return LocalCashImportPreparation().apply { parsed.forEach(::add) }.build(batchId, source, review)
}

class LocalCashImportPreparation {
    private val fileRefs = mutableSetOf<String>()
    private val files = mutableListOf<CashImportContextFileDto>()
    private val groups = linkedMapOf<String, CashFundingGroup>()
    private var canPreview = false

    fun add(file: ParsedImportFile) {
        if (!fileRefs.add(file.fileRef)) throw CashFundingInputError()
        for (group in localCashFundingScan.groupsForPreparation(file)) {
            val current = groups[group.sourceAccountRef]
            groups[group.sourceAccountRef] = if (current == null) group else current.copy(
                currencies = (current.currencies + group.currencies).distinct().sortedWith(::pythonStringOrder),
                rowRefs = current.rowRefs + group.rowRefs,
            )
        }
        files.add(buildLocalCashImportContextFile(file))
        canPreview = canPreview || file.document != null
    }

    fun build(batchId: String, source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto =
        prepareLocalCashImportView(batchId, files.toList(), groups.values.toList(), source, review, canPreview)
}

private fun prepareLocalCashImportView(batchId: String, files: List<CashImportContextFileDto>,
    groups: List<CashFundingGroup>, source: LedgerSnapshotDto, review: LocalCashImportReview?,
    canPreview: Boolean): CashImportSessionDto {
    val suggestions = suggestLocalCashFundingAccounts(groups, source)
    val input = review?.inputJson()
    val selections = input?.getValue("account_selections")?.jsonArray.orEmpty().map {
        preparationJson.decodeFromJsonElement<CashImportAccountInput>(it)
    }.associateBy { it.sourceAccountRef }
    return CashImportSessionDto(batchId, state = "open", files = files, sourceAccounts = groups.map { group ->
        val suggestion = suggestions.getValue(group.sourceAccountRef)
        val selection = selections[group.sourceAccountRef]
        CashImportSourceAccountDto(group.sourceAccountRef, group.sourceType, group.displayName, group.sessionLabel,
            if (group.sourceType in setOf("wechat", "alipay")) localCashImportDigest(listOf("cash-import-session-account-group-v1",
                batchId, group.sourceType, group.originKey)) else null,
            group.currencies, group.rowRefs.size,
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
