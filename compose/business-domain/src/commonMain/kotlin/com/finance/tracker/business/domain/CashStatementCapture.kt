package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashStatementDocument
import com.finance.tracker.business.contracts.NormalizedCashRowDto
import com.finance.tracker.business.contracts.StoredCashImportFile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

const val CASH_STATEMENT_MAX_BYTES = 100 * 1024 * 1024

fun parseCashStatementLocally(format: CashStatementFormat, bytes: ByteArray, source: String?): ParsedCashDocument = when (format) {
    CashStatementFormat.CSV -> parseLocalCashCsvStatement(bytes, source)
    CashStatementFormat.XLSX -> parseLocalCashXlsxStatement(bytes, source)
    CashStatementFormat.ICBC_ASIA -> parseLocalIcbcAsiaStatement(bytes, source)
    CashStatementFormat.PDF, CashStatementFormat.XLS -> error("statement_remote_format")
}

fun captureCashStatement(fileRef: String, filename: String, mediaType: String?, lastModified: Long?, source: String?,
    bytes: ByteArray, document: ParsedCashDocument?, failure: String? = null): StoredCashImportFile {
    val digest = sha256Hex(bytes)
    if (document != null) {
        require(failure == null)
        return capturedStatement(fileRef, filename, mediaType, lastModified, source, bytes, digest, document)
    }
    require(failure in localCashImportFailureCodes || failure in localCashImportPasswordCodes)
    return StoredCashImportFile(2, fileRef, filename, mediaType, lastModified, source, bytes.size.toLong(), digest,
        null, null, if (failure in localCashImportPasswordCodes) "needs_password" else "failed", failure)
}

private fun capturedStatement(fileRef: String, filename: String, mediaType: String?, lastModified: Long?,
    source: String?, bytes: ByteArray, digest: String, document: ParsedCashDocument): StoredCashImportFile =
    StoredCashImportFile(1, fileRef, filename, mediaType, lastModified, source, bytes.size.toLong(), digest,
        Base64.encode(bytes), normalizedCashDocumentWire(document) { storedCashValue(it).jsonObject })

class FusedCashCapture(val pieces: List<String>, val preparation: LocalCashImportFilePreparation)

fun streamPrepareCashStatement(fileRef: String, filename: String, mediaType: String?, lastModified: Long?,
    source: String?, bytes: ByteArray, raw: CashStatementDocument): FusedCashCapture? {
    if (raw.sourceType !in setOf("alipay", "wechat", "ccb_debit") || bytes.size > 1024 * 1024 ||
        !fitsRawCapture(raw)) return null
    val digest = sha256Hex(bytes)
    val metadata = ParsedCashDocument(raw.sourceType, raw.tableKey, raw.parserVersion + "+native-v1", emptyList(),
        raw.sourceAccountIdentifier, raw.sourceAccountLabel, raw.coverage, raw.declaredCount, raw.observedCount, raw.sourceNickname)
    val viewSource = ParsedImportFile(fileRef, digest, "parsed", metadata,
        lastModifiedAtMs = lastModified, filename = filename, size = bytes.size.toLong())
    val (fundRow, cashGroups) = localCashFundingScan.prepareRows(viewSource)
    val issues = mutableListOf<String>()
    val segments = mutableListOf<String>()
    var segment = StringBuilder()
    var units = 0
    var seenRow = false
    var fundingFailure: Exception? = null

    fun consume(row: ParsedCashRow) {
        if (!fitsCaptureRow(row)) throw CashCaptureFallback()
        val text = try {
            streamedCaptureJson.encodeToString(NormalizedCashRowDto.serializer(),
                normalizedCashRowWire(row) { storedCashValue(it).jsonObject })
        } catch (_: InvalidCashValue) {
            throw CashCaptureFallback()
        } catch (_: IllegalArgumentException) {
            throw CashCaptureFallback()
        }
        if (text.length >= 64 * 1024 || text.length + 1 > 4 * 1024 * 1024 - units)
            throw CashCaptureFallback()
        if (segment.length + text.length + 1 > 64 * 1024) {
            segments.add(segment.toString())
            segment = StringBuilder()
        }
        if (seenRow) segment.append(',')
        segment.append(text)
        seenRow = true
        units += text.length + 1
        if (fundingFailure == null) {
            try { fundRow(row) }
            catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                fundingFailure = failure
            }
        }
        if (row.disposition != "skipped" && issues.size < 16) {
            for (code in row.issueCodes + listOfNotNull(row.errorCode)) {
                if (issues.size == 16) break
                if (code !in issues) issues.add(code)
            }
        }
    }

    val header = try {
        if (raw.sourceType == "ccb_debit") localCashStatementRules.normalizeBankInto(raw, ::consume)
        else localCashStatementRules.normalizePlatformInto(raw, reuseAlipayEvidence = true, consume = ::consume)
    } catch (_: CashCaptureFallback) {
        return null
    }
    if (segment.isNotEmpty()) segments.add(segment.toString())
    val template = streamedCaptureJson.encodeToString(StoredCashImportFile.serializer(),
        capturedStatement(fileRef, filename, mediaType, lastModified, source, bytes, digest, header))
    val token = "\"rows\":[]"
    val insertion = template.indexOf(token)
    if (insertion <= template.indexOf("\"document\":{") || insertion != template.lastIndexOf(token)) return null
    val cut = insertion + token.length - 1
    val parts = buildList(segments.size + 2) {
        add(template.substring(0, cut))
        addAll(segments)
        add(template.substring(cut))
    }
    val funding = fundingFailure?.let { Result.failure(it) } ?: Result.success(cashGroups())
    return FusedCashCapture(parts, LocalCashImportFilePreparation.observed(
        viewSource.copy(document = header), funding, issues))
}

private class CashCaptureFallback : RuntimeException()

private fun fitsRawCapture(document: CashStatementDocument): Boolean {
    var remaining = 4 * 1024 * 1024
    for (row in document.rows) {
        var rowRemaining = 64 * 1024
        for ((key, value) in row.payload.orEmpty()) {
            if (key.length > rowRemaining) return false
            rowRemaining -= key.length
            if (value.length > rowRemaining) return false
            rowRemaining -= value.length
        }
        remaining -= 64 * 1024 - rowRemaining
        if (remaining < 0) return false
    }
    return true
}

private fun fitsCaptureRow(row: ParsedCashRow): Boolean {
    // Bound the largest candidate JSON allocation before converting nested source values to JSON.
    var units = 64 * 1024 - 384
    fun text(value: String): Boolean {
        if (value.length > (units - 2) / 6) return false
        units -= 6 * value.length + 2
        return units >= 0
    }
    fun visit(value: Any?, depth: Int): Boolean {
        if (depth > 16 || --units < 0) return false
        return when (value) {
            null, is Boolean, is Int, is Long -> {
                units -= 22
                units >= 0
            }
            is String -> text(value)
            is Map<*, *> -> value.entries.all { (key, child) -> key is String && text(key) && visit(child, depth + 1) }
            is List<*> -> value.all { visit(it, depth + 1) }
            else -> false
        }
    }
    return text(row.paymentMethod) && text(row.providerId.orEmpty()) && text(row.errorCode.orEmpty()) &&
        text(row.disposition) && text(row.sourceAccountIdentifier.orEmpty()) && text(row.documentPosition.orEmpty()) &&
        visit(row.fields, 0) && visit(row.sourceExplanation, 0) && visit(row.issueCodes, 0)
}

private val streamedCaptureJson = Json { encodeDefaults = true }

/** Existing JSON tokens already passed their transport boundary; do not interpret them as Double. */
private fun storedCashValue(value: Any?): JsonElement = when (value) {
    is JsonElement -> value
    is Map<*, *> -> JsonObject(value.entries.associate { (key, item) ->
        (key as? String ?: throw InvalidCashValue()) to storedCashValue(item)
    })
    is List<*> -> JsonArray(value.map(::storedCashValue))
    else -> encodeLocalCashValue(value)
}

val localCashImportPasswordCodes = setOf("password_required", "password_incorrect")
val localCashImportFailureCodes = setOf("import_channel_unrecognized", "statement_source_unsupported",
    "statement_header_not_found", "statement_header_invalid", "statement_rows_too_large", "statement_input_invalid",
    "statement_unreadable", "statement_encoding_unsupported")

/** Read and verify a previously captured statement before using its normalized data. */
fun decodeStoredCashImportFile(encoded: String): StoredCashImportFile {
    val stored = Json.decodeFromString<StoredCashImportFile>(encoded)
    check(stored.version == 1 || stored.version == 2) { "cash_import_file_version_unsupported" }
    require(stored.size in 0..CASH_STATEMENT_MAX_BYTES.toLong()) { "cash_import_file_size_invalid" }
    require(stored.digest.length == 64 && stored.digest.all { it in '0'..'9' || it in 'a'..'f' }) { "cash_import_file_identity_invalid" }
    if (stored.version == 1) {
        require(stored.status == "parsed" && stored.document != null && stored.errorCode == null) { "cash_import_file_state_invalid" }
        val encodedBytes = requireNotNull(stored.bytes) { "cash_import_file_bytes_invalid" }
        require(encodedBytes.length.toLong() == (stored.size + 2) / 3 * 4) { "cash_import_file_bytes_invalid" }
        val bytes = Base64.decode(encodedBytes)
        require(bytes.size.toLong() == stored.size && sha256Hex(bytes) == stored.digest) { "cash_import_file_identity_invalid" }
    } else {
        require(stored.bytes == null && stored.document == null) { "cash_import_file_state_invalid" }
        require((stored.status == "failed" && stored.errorCode in localCashImportFailureCodes) ||
            (stored.status == "needs_password" && stored.errorCode in localCashImportPasswordCodes)) { "cash_import_file_state_invalid" }
    }
    return stored
}

fun StoredCashImportFile.toParsedImportFile(): ParsedImportFile =
    ParsedImportFile(clientFileRef, digest, status,
        document?.let(::localNormalizedCashDocument), lastModifiedAtMs = lastModifiedAtMs,
        filename = filename, size = size,
        sourceType = document?.sourceType ?: sourceHint?.replace('-', '_'), errorCode = errorCode)
