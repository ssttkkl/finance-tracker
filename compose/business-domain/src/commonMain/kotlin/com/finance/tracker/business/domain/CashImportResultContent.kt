package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.CashMutationResultDto
import com.finance.tracker.business.contracts.CashImportArchiveSummary
import com.finance.tracker.business.contracts.StoredResult
import com.finance.tracker.business.contracts.decodeArchivedCashMutationReceipt
import kotlinx.serialization.json.*

/** Raw authority and local omissions stay separate; the composed receipt is only a result view. */
class CashImportResultContent private constructor(
    val batchId: String,
    val submissionKey: String,
    val receiptBody: String,
    val input: LocalCashImportResultInput,
    private val items: List<CashMutationResultDto>? = null,
) {
    val hasServerItems: Boolean get() = items != null
    fun serverItems(): List<CashMutationResultDto>? = items
    fun baseEncoding(): String = encodeCashImportArchiveBase(batchId, submissionKey, receiptBody, input.encode())
    private val authority by lazy { decodeArchivedCashMutationReceipt(receiptBody) }
    fun authoritativeReceipt(): CashMutationReceiptDto = authority
    fun archiveSummary(): CashImportArchiveSummary {
        val display = displayReceipt()
        return CashImportArchiveSummary(batchId, submissionKey, display.receiptId, hasServerItems, display.status, display.summary, skippedByReason(), createdDraftCount)
    }
    private data class Omissions(val duplicates: Int, val skipped: Int, val failedRelations: Int, val hasProblems: Boolean,
        val skippedByReason: Map<String, Long>)

    private val omissions by lazy {
        val local = input.content()
        val reasons = linkedMapOf<String, Long>()
        var skipped = 0
        var duplicates = 0
        val failures = local.getValue("relation_failures").jsonArray.size
        var hasProblems = failures != 0 ||
            local.getValue("files").jsonArray.any { it.jsonObject.text("status") in setOf("failed", "password_required") }
        for (value in local.getValue("rows").jsonArray) {
            val row = value.jsonObject
            when (row.text("planned_action")) {
                "skip" -> {
                    skipped++
                    val code = row.optionalText("code")
                    if (code != null) reasons[code] = reasons.getOrElse(code) { 0L } + 1
                    if (code !in normalSkips) hasProblems = true
                }
                "duplicate", "duplicate_in_batch" -> duplicates++
            }
        }
        Omissions(duplicates, skipped, failures, hasProblems, reasons)
    }

    fun skippedByReason(): Map<String, Long> = omissions.skippedByReason

    val createdDraftCount: Long? by lazy {
        val counts = authoritativeReceipt().summary
        val savedDrafts = counts["saved_draft"] ?: 0L
        if (savedDrafts == 0L) return@lazy 0L
        val createdPosted = counts["created_posted"] ?: 0L
        val updatedPosted = counts["updated_posted"] ?: 0L
        val finalizedDrafts = counts["finalized_draft"] ?: 0L
        if (minOf(savedDrafts, createdPosted, updatedPosted, finalizedDrafts) < 0L) return@lazy null
        val serverItems = items ?: return@lazy null
        var created = 0L
        var updated = 0L
        for (item in serverItems) {
            if (item.resultKind != "row") continue
            when (item.outcome) {
                "created" -> created++
                "updated" -> updated++
            }
        }
        if (createdPosted > created || updatedPosted > updated || finalizedDrafts > updated - updatedPosted) return@lazy null
        val newDrafts = created - createdPosted
        val changedDrafts = updated - updatedPosted - finalizedDrafts
        newDrafts.takeIf { newDrafts + changedDrafts == savedDrafts }
    }

    fun displayReceipt(actual: CashMutationReceiptDto = authoritativeReceipt()): CashMutationReceiptDto {
        val summary = actual.summary.toMutableMap()
        fun add(key: String, count: Int) {
            if (count == 0) return
            val old = summary[key] ?: 0L
            check(old >= 0 && old <= Long.MAX_VALUE - count) { "cash_import_result_count_invalid" }
            summary[key] = old + count
        }
        add("duplicate", omissions.duplicates)
        add("skipped", omissions.skipped)
        add("relations_failed", omissions.failedRelations)
        val succeeded = summary.any { (key, value) -> value > 0 && key in successfulCounts }
        val status = if (omissions.hasProblems && succeeded) "partial" else if (omissions.hasProblems) "failed" else actual.status
        return actual.copy(status = status, summary = summary)
    }
    fun rows(): JsonArray {
        val identities = checkNotNull(authoritativeReceipt().writeSetResult).transactions.map { it.id }
        return JsonArray(input.content().getValue("rows").jsonArray.map { raw ->
            val row = raw.jsonObject
            val index = row["operation_index"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.int
            if (index == null) row else JsonObject(row + ("transaction_id" to JsonPrimitive(identities[index])))
        })
    }
    fun relationFailures(): JsonArray {
        val identities = checkNotNull(authoritativeReceipt().writeSetResult).transactions.map { it.id }
        return JsonArray(input.content().getValue("relation_failures").jsonArray.map { raw ->
            val failure = raw.jsonObject
            JsonObject((failure - "parents") + ("parent_ids" to JsonArray(failure.getValue("parents").jsonArray.map { rawRef ->
                val ref = rawRef.jsonObject
                ref["transaction_id"] ?: JsonPrimitive(identities[ref.getValue("operation_index").jsonPrimitive.int])
            })))
        })
    }
    private fun validateLinks() {
        val count = checkNotNull(authoritativeReceipt().writeSetResult).transactions.size
        fun validate(index: JsonElement?) {
            if (index == null || index == JsonNull) return
            check(index.jsonPrimitive.int in 0 until count) { "cash_import_result_reference_invalid" }
        }
        val local = input.content()
        local.getValue("rows").jsonArray.forEach { validate(it.jsonObject["operation_index"]) }
        local.getValue("relation_failures").jsonArray.forEach { raw ->
            raw.jsonObject.getValue("parents").jsonArray.forEach { validate(it.jsonObject["operation_index"]) }
        }
    }
    private fun validateArchive() {
        val receipt = authoritativeReceipt()
        requireCashWriteSetReceipt(receipt)
        validateLinks()
        items?.let { validateImportResultItems(receipt, it) }
    }

    fun encode(): String = Json.encodeToString(StoredResult(1, batchId, submissionKey, receiptBody, input.encode(), serverItems()))

    companion object {
        fun assemble(batchId: String, submissionKey: String, receipt: String, input: LocalCashImportResultInput,
            serverItems: List<CashMutationResultDto>?): CashImportResultContent {
            checkIdentity(batchId, submissionKey)
            return CashImportResultContent(batchId, submissionKey, receipt, input, serverItems?.toList()).also { it.validateArchive() }
        }
        fun decode(body: String): CashImportResultContent {
            val stored = Json.decodeFromString<StoredResult>(body)
            check(stored.version == 1) { "cash_import_result_invalid" }
            checkIdentity(stored.batchId, stored.submissionKey)
            return CashImportResultContent(stored.batchId, stored.submissionKey, stored.receipt,
                LocalCashImportResultInput.decode(stored.input), stored.serverItems).also { it.validateArchive() }
        }

        private fun checkIdentity(batchId: String, submissionKey: String) {
            check(batchId.matches(batchIdPattern)) { "cash_import_result_invalid" }
            check(isCashWriteSetKey(submissionKey)) { "cash_import_submission_identity_invalid" }
        }

        private val batchIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
        private val normalSkips = setOf("row_not_selected", "unpaid_closed", "failed_repay", "account_opening")
        private val successfulCounts = setOf("created_posted", "updated_posted", "saved_draft", "finalized_draft", "duplicate", "merged_draft",
            "relations_confirmed", "relations_deferred", "relations_ignored", "relations_duplicate")
    }
}

fun encodeCashImportArchiveBase(batchId: String, key: String, receipt: String, input: String): String =
    Json.encodeToString(StoredResult(1, batchId, key, receipt, input))

private fun JsonObject.text(key: String): String = checkNotNull(optionalText(key)) { "cash_import_result_input_invalid" }
private fun JsonObject.optionalText(key: String): String? = get(key)?.takeUnless { it == JsonNull }?.let {
    check(it is JsonPrimitive && it.isString && it.content.isNotBlank()) { "cash_import_result_input_invalid" }
    it.content
}


fun CashImportResultContent.resultItems(kind: String): List<CashMutationResultDto> {
    val server = checkNotNull(serverItems()) { "cash_import_results_incomplete" }.filter { it.resultKind == kind }
    val local = if (kind == "row") rows() else relationFailures()
    return object : AbstractList<CashMutationResultDto>() {
        override val size = server.size + local.size

        override fun get(index: Int): CashMutationResultDto {
            if (index < server.size) return server[index]
            val localIndex = index - server.size
            val raw = local[localIndex].jsonObject
            val ref = if (kind == "row") "local-row:$localIndex" else "local-relation:$localIndex"
            return if (kind == "row") CashMutationResultDto(ref, kind, raw.text("row_ref"),
                if (raw.text("planned_action") == "skip") "skipped" else "duplicate", raw.optionalText("code"),
                operationRef = raw.optionalText("operation_ref"), transactionId = raw["transaction_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content)
            else CashMutationResultDto(ref, kind, raw.optionalText("suggestion_id") ?: ref, "failed", raw.text("code"))
        }
    }
}

fun CashImportResultContent.page(kind: String, offset: Int, limit: Int): com.finance.tracker.business.contracts.CashImportArchivePage {
    val items = resultItems(kind)
    require(offset in 0..items.size && limit in 1..200) { "import_payload_invalid" }
    val end = offset + minOf(limit, items.size - offset)
    return com.finance.tracker.business.contracts.CashImportArchivePage(items.subList(offset, end).toList(),
        end.takeIf { it < items.size }?.toString())
}
