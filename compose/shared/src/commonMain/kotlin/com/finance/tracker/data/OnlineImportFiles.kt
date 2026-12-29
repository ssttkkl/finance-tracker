package com.finance.tracker.data

import com.finance.tracker.business.contracts.ImportContextRequestDto
import com.finance.tracker.business.contracts.OnlineImportContextDto
import com.finance.tracker.business.contracts.OnlineImportFileDto
import com.finance.tracker.business.contracts.RemoveImportFileDto
import com.finance.tracker.client.CashLedgerCalls
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.validateOnlineImportContext
import io.ktor.client.request.forms.*
import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
private class CreatedImport(@SerialName("batch_id") val id: String, val status: String)

private suspend fun FinanceApiClient.importContext(
    credentials: ApiCredentialSnapshot, token: String, workspace: String, id: String,
) = CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false, preserveHttpRejectionOnBodyFailure = true))
    .importContext(token, workspace, ImportContextRequestDto(id))

internal suspend fun FinanceApiClient.createOnlineImport() = withOnlineCredentials { credentials, token, workspace ->
    val created = request<CreatedImport>(HttpMethod.Post, "/api/v1/cash-import/batches", buildJsonObject {},
        clearUnauthorizedToken = false, credentials = credentials, requireResponseBody = true,
        preserveHttpRejectionOnBodyFailure = true)
    if (created.status != "created" || created.id.isBlank()) throw ApiFailure("protocol_error", 200)
    checkPageCredentials(credentials)
    importContext(credentials, token, workspace, created.id)
}

internal suspend fun FinanceApiClient.readOnlineImport(id: String) = withOnlineCredentials { credentials, token, workspace ->
    importContext(credentials, token, workspace, id)
}

internal suspend fun FinanceApiClient.uploadOnlineImportFile(
    context: OnlineImportContextDto, input: CashImportUploadInput, replacing: String? = null,
): OnlineImportContextDto = withOnlineCredentials { credentials, _, _ ->
    val target = replacing?.let { context.targetIndex(it) }
    validateCashStatementInput(input, setOf("pdf", "xls", "xlsx", "csv"))
    val extension = input.file.name.substringAfterLast('.').lowercase()
    val metadata = buildJsonObject {
        put("session_id", context.sessionId)
        put("expected_session_revision", context.sessionRevision)
        put("client_file_ref", input.clientFileRef)
        put("extension", extension)
        input.file.lastModifiedAtMillis?.let { put("modified_at_ms", it) }
        input.selectionOrder?.let { put("selection_order", it) }
        replacing?.let { put("replacing_file_ref", it) }
        input.password?.let { put("password", it) }
    }
    val bytes = readCashStatementBytes(input.file)
    checkPageCredentials(credentials)
    val body = MultiPartFormDataContent(formData {
        append("metadata", metadata.toString())
        append("file", bytes, Headers.build {
            append(HttpHeaders.ContentType, "application/octet-stream")
            append(HttpHeaders.ContentDisposition, "filename=statement.$extension")
        })
    })
    val view = request<OnlineImportContextDto>(HttpMethod.Post, "/api/v1/cash-import/files", body,
        bodyContentType = body.contentType, credentials = credentials, clearUnauthorizedToken = false,
        preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true)
    try {
        validateOnlineImportContext(context.sessionId, view)
    } catch (failure: ClientOperationFailure) {
        throw ApiFailure(failure.code, 200)
    }
    val saved = view.files.singleOrNull { it.clientFileRef == input.clientFileRef }
        ?: throw ApiFailure("protocol_error", 200)
    if (target == null) {
        if (view.sessionRevision < context.sessionRevision ||
            view.sessionRevision == context.sessionRevision && view.files != context.files)
            throw ApiFailure("protocol_error", 200)
    } else {
        val original = context.files[target]
        if (saved.fileRef == original.fileRef && saved != original) throw ApiFailure("protocol_error", 200)
        context.requireChange(view, context.files.toMutableList().apply { set(target, saved) })
    }
    view
}

internal suspend fun FinanceApiClient.removeOnlineImportFile(context: OnlineImportContextDto, fileRef: String) =
    withOnlineCredentials { credentials, token, workspace ->
        val target = context.targetIndex(fileRef)
        val calls = CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false, preserveHttpRejectionOnBodyFailure = true))
        val view = calls.removeImportFile(token, workspace, RemoveImportFileDto(context.sessionId, context.sessionRevision, fileRef))
        context.requireChange(view, context.files.toMutableList().apply { removeAt(target) })
        view
    }

private fun OnlineImportContextDto.targetIndex(ref: String): Int =
    files.indexOfFirst { it.fileRef == ref }.takeIf { it >= 0 } ?: throw ApiFailure("import_file_not_found", 404)

private fun OnlineImportContextDto.requireChange(view: OnlineImportContextDto, expected: List<OnlineImportFileDto>) {
    if (view.sessionRevision != sessionRevision + 1 || view.files != expected) throw ApiFailure("protocol_error", 200)
}
