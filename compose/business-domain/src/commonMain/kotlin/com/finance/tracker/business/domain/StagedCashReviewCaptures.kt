package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.NormalizedCashDocumentDto
import com.finance.tracker.business.contracts.NormalizedCashRowDto
import com.finance.tracker.business.contracts.StoredCashImportFile
import kotlinx.serialization.json.Json

private const val stagedCapturePageUnits = 64 * 1024

@RequiresOptIn(message = "Only for the cash review capture and host integration.")
annotation class CashImportCaptureStagingApi

@CashImportCaptureStagingApi
class StagedCashReviewCaptures(private val workspace: CashImportReviewWorkspace) {
    private var loadedBlock: Int? = null
    private var loadedRows: List<ParsedCashRow> = emptyList()

    fun store(capture: StoredCashImportFile): ParsedImportFile {
        val document = capture.document ?: return capture.toParsedImportFile()
        val header = document.copy(rows = emptyList())
        val file = capture.copy(document = header).toParsedImportFile()
        val rows = ArrayList<ParsedCashRow>(document.rows.size)
        val pending = mutableListOf<NormalizedCashRowDto>()
        val encoded = StringBuilder()
        fun flush() {
            if (pending.isEmpty()) return
            val block = workspace.write("[$encoded]")
            for ((index, row) in pending.withIndex()) rows += reference(header, row, block, index)
            pending.clear()
            encoded.clear()
        }
        for (row in document.rows) {
            val text = Json.encodeToString(NormalizedCashRowDto.serializer(), row)
            if (pending.isNotEmpty() && encoded.length + text.length + 3 > stagedCapturePageUnits) flush()
            if (pending.isNotEmpty()) encoded.append(',')
            encoded.append(text)
            pending += row
        }
        flush()
        return file.copy(document = checkNotNull(file.document).copy(rows = rows))
    }

    private fun reference(header: NormalizedCashDocumentDto, row: NormalizedCashRowDto, block: Int, index: Int): ParsedCashRow {
        fun value(): ParsedCashRow {
            if (loadedBlock != block) {
                loadedBlock = null
                loadedRows = emptyList()
                val stored = Json.decodeFromString<List<NormalizedCashRowDto>>(workspace.read(block))
                loadedRows = localNormalizedCashDocument(header.copy(rows = stored)).rows
                loadedBlock = block
            }
            return loadedRows[index]
        }
        return ParsedCashRow(row.position, row.fields?.let { StagedCaptureFields(workspace, it.keys.toSet()) { checkNotNull(value().fields) } },
            row.paymentMethod, row.providerId, row.issueCodes, row.errorCode, row.disposition, row.sourceAccountIdentifier,
            row.documentPosition, StagedCaptureFields(workspace, row.sourceExplanation.keys.toSet()) { value().sourceExplanation })
    }
}

private class StagedCaptureFields(private val workspace: CashImportReviewWorkspace, override val keys: Set<String>,
    private val read: () -> Map<String, Any?>) : AbstractMap<String, Any?>() {
    fun ownedBy(current: CashImportReviewWorkspace) = workspace === current
    override val size get() = keys.size
    override fun containsKey(key: String): Boolean = key in keys
    override fun get(key: String): Any? = if (key in keys) read()[key] else null
    override val entries: Set<Map.Entry<String, Any?>> get() = if (keys.isEmpty()) emptySet() else read().entries
}

internal fun isStagedCashCapture(fields: Map<String, Any?>, workspace: CashImportReviewWorkspace): Boolean =
    fields is StagedCaptureFields && fields.ownedBy(workspace)
