@file:OptIn(kotlin.js.ExperimentalJsExport::class, kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.importworker

import com.finance.tracker.business.contracts.CashMutationResultDto
import com.finance.tracker.business.contracts.CashMutationResultPageDto
import com.finance.tracker.business.domain.CashImportResultContent
import com.finance.tracker.business.domain.LocalCashImportResultInput
import com.finance.tracker.business.domain.cashWriteSetJson
import com.finance.tracker.business.domain.inspectStoredCashImportSubmission
import com.finance.tracker.business.contracts.StoredCashImportSubmission
import com.finance.tracker.business.contracts.StoredImportBatch
import com.finance.tracker.business.domain.decodeStoredImportBatch
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.domain.CashImportPlanError
import com.finance.tracker.business.domain.LocalCashImportReview
import com.finance.tracker.business.domain.prepareLocalCashImportView
import com.finance.tracker.business.domain.page
import com.finance.tracker.client.rebaseCashImportReview
import com.finance.tracker.client.freezeReviewedCashImport
import com.finance.tracker.client.encodeCashImportRequest
import kotlinx.serialization.json.*
import kotlin.js.JsAny
import kotlin.js.JsExport

@JsExport
fun freezeCashImportConfirmation(material: String, body: String?): JsAny {
    val confirmation = Json.parseToJsonElement(material).jsonObject
    val frozen = freezeReviewedCashImport(confirmation.getValue("batchId").jsonPrimitive.content, body,
        confirmation.getValue("resultPlan").jsonObject)
    return confirmationResponse(frozen.request, checkNotNull(frozen.resultInput), confirmation.getValue("base").jsonPrimitive.content)
}

private fun confirmationResponse(body: String, resultInput: String, base: String): JsAny = js("({ body, resultInput, base })")

@JsExport
fun assembleCashImportResult(batchId: String, key: String, receipt: String, input: String, items: String?): JsAny =
    describeArchive(CashImportResultContent.assemble(batchId, key, receipt, LocalCashImportResultInput.decode(input),
        items?.let { Json.decodeFromString<List<CashMutationResultDto>>(it) }))

@JsExport
fun appendCashImportResultPage(text: String, kind: String, after: String, remaining: Int): JsAny {
    val page = apiResponseJson.decodeFromString<CashMutationResultPageDto>(text)
    com.finance.tracker.business.domain.validateImportResultPage(page, kind, after, remaining)
    archiveItems += page.items
    return archiveContinuation(page.items.size, page.nextAfter)
}

// Each result reader owns a dedicated worker, released immediately after assembly or failure.
private val archiveItems = mutableListOf<CashMutationResultDto>()
private fun archiveContinuation(count: Int, next: String?): JsAny = js("({ count, next })")

@JsExport
fun finishCashImportResultPages(batchId: String, key: String, receipt: String, input: String): JsAny =
    describeArchive(CashImportResultContent.assemble(batchId, key, receipt, LocalCashImportResultInput.decode(input), archiveItems))

@JsExport
fun inspectCashImportResult(body: String): JsAny = describeArchive(CashImportResultContent.decode(body))

private fun describeArchive(content: CashImportResultContent): JsAny =
    archiveResponse(content.encode(), content.receiptBody, content.input.encode(), Json.encodeToString(content.archiveSummary()))

private fun archiveResponse(body: String, receipt: String, input: String, summary: String): JsAny =
    js("({ body, receipt, input, summary })")

@JsExport
fun inspectCashImportSubmission(body: String): JsAny = inspectStoredCashImportSubmission(body).let { (stored, base) ->
    submissionResponse(stored.key, stored.request, stored.receipt, stored.baseRejected, stored.resultInput, base, stored.transport)
}

private fun submissionResponse(key: String, request: String, receipt: String?, baseRejected: Boolean,
    resultInput: String?, base: String, transport: String?): JsAny =
    js("({ key, request, receipt, baseRejected, resultInput, base, transport })")

@JsExport
fun encodeCashImportSubmission(key: String, request: String, receipt: String?, rejected: Boolean, resultInput: String?,
    transport: String?): String =
    cashWriteSetJson.encodeToString(StoredCashImportSubmission(key, request, receipt, rejected, resultInput, transport))

@JsExport
fun inspectCashImportBatch(body: String): JsAny = decodeStoredImportBatch(body).let { batch ->
    val files = makeEncodedFiles()
    batch.files.forEachIndexed { index, text -> putEncodedFile(files, index, text) }
    batchResponse(files, batch.review, batch.submission, batch.attempt)
}

@JsExport
fun encodeCashImportBatch(files: JsAny, review: String?, submission: String?, attempt: Int): String =
    Json.encodeToString(StoredImportBatch(1, List(stringArraySize(files)) { stringArrayValue(files, it) }, submission, review, attempt))

private fun makeEncodedFiles(): JsAny = js("[]")
private fun putEncodedFile(files: JsAny, index: Int, text: String): Unit = js("{ files[index] = text; }")
private fun stringArraySize(files: JsAny): Int = js("files.length")
private fun stringArrayValue(files: JsAny, index: Int): String = js("files[index]")
private fun batchResponse(files: JsAny, review: String?, submission: String?, attempt: Int): JsAny =
    js("({ files, review, submission, attempt })")

@JsExport
fun rebaseCashImport(workspace: String, base: String, review: String, files: JsAny, snapshotText: String): JsAny = try {
    val snapshot = Json.decodeFromString<LedgerSnapshotDto>(snapshotText)
    check(snapshot.workspaceId == workspace) { "ledger_snapshot_workspace_mismatch" }
    check(snapshot.ledgerSeq == base) { "cash_import_snapshot_changed" }
    val parsed = readCapturedCashImportFiles(files)
    val request = rebaseCashImportReview(parsed, snapshot, LocalCashImportReview.decode(review)) {}
    rebaseResponse(encodeCashImportRequest(request), null)
} catch (failure: CashImportPlanError) {
    rebaseResponse(null, previewPlanError(failure).toString())
}

private fun rebaseResponse(request: String?, rejection: String?): JsAny = js("({ request, rejection })")

private val apiResponseJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

@JsExport
fun prepareCashImportSnapshot(workspace: String, apiBody: String): JsAny {
    val snapshot = apiResponseJson.decodeFromString<LedgerSnapshotDto>(apiBody)
    check(snapshot.workspaceId == workspace) { "ledger_snapshot_workspace_mismatch" }
    check(snapshot.ledgerSeq.toLongOrNull()?.let { it >= 0 } == true) { "ledger_version_invalid" }
    return snapshotResponse(Json.encodeToString(snapshot), snapshot.workspaceId, snapshot.ledgerSeq)
}

private class SnapshotPageReader(workspace: String) {
    private val assembly = com.finance.tracker.client.LedgerSnapshotAssembly(workspace, 0)

    fun append(text: String): JsAny {
        assembly.decodeDirect(com.finance.tracker.client.ClientHttpResponse(200, text), null).invoke()
        val position = assembly.position
        if (position != null) {
            // Snapshot pins are canonical decimal sequences and section names are protocol constants.
            val query = com.finance.tracker.client.pagePositionQuery(position, "ledger_seq", assembly.ledgerSeq) { it }
            return snapshotContinuation(query)
        }
        val snapshot = assembly.complete()
        return snapshotResponse(Json.encodeToString(snapshot), snapshot.workspaceId, snapshot.ledgerSeq)
    }
}

private var snapshotPageReader: SnapshotPageReader? = null

@JsExport
fun appendSnapshotPage(workspace: String, text: String): JsAny {
    val reader = snapshotPageReader ?: SnapshotPageReader(workspace).also { snapshotPageReader = it }
    return reader.append(text)
}

private fun snapshotContinuation(query: String): JsAny = js("({ query })")

private fun snapshotResponse(body: String, workspaceId: String, version: String): JsAny =
    js("({ body, workspaceId, version })")

@JsExport
fun prepareCashImportAccounts(batch: String, workspace: String, files: JsAny, snapshotText: String, review: String?): String {
    val snapshot = Json.decodeFromString<LedgerSnapshotDto>(snapshotText)
    check(snapshot.workspaceId == workspace) { "ledger_snapshot_workspace_mismatch" }
    return Json.encodeToString(prepareLocalCashImportView(batch, readCapturedCashImportFiles(files),
        snapshot, review?.let(LocalCashImportReview::decode)))
}

@JsExport
fun inspectCapturedCashImportFiles(files: JsAny): String =
    Json.encodeToString(List(stringArraySize(files)) { index ->
        com.finance.tracker.business.domain.decodeStoredCashImportFile(stringArrayValue(files, index)).clientFileRef
    })

@JsExport
fun cashImportArchivePage(body: String, kind: String, offset: Int, limit: Int): JsAny {
    val archive = CashImportResultContent.decode(body)
    return try { archivePageResponse(Json.encodeToString(archive.page(kind, offset, limit)), null) }
    catch (failure: IllegalArgumentException) {
        if (failure.message != "import_payload_invalid") throw failure
        archivePageResponse(null, "import_payload_invalid")
    }
}

private fun archivePageResponse(body: String?, rejection: String?): JsAny = js("({ body, rejection })")

@JsExport
fun encodeInitialCashImportFiles(files: JsAny): String =
    Json.encodeToString(List(stringArraySize(files)) { stringArrayValue(files, it) })

@JsExport
fun summarizeCapturedCashImportFiles(files: JsAny): String =
    Json.encodeToString(com.finance.tracker.business.domain.buildLocalCashImportContextFiles(readCapturedCashImportFiles(files)))
