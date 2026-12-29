package com.finance.tracker.client

import com.finance.tracker.business.contracts.CreateOnlinePlanDto
import com.finance.tracker.business.contracts.OnlinePlanRefDto
import com.finance.tracker.business.contracts.ClosedImportDto
import com.finance.tracker.business.contracts.OnlineImportContextDto
import kotlinx.serialization.json.*

@kotlinx.serialization.Serializable
private data class PreviewJob(@kotlinx.serialization.SerialName("job_id") val id: String)

private val jobId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal suspend fun awaitPreview(
    http: ClientHttp, token: String, workspaceId: String, initial: ClientHttpResponse,
): ClientHttpResponse {
    var response = initial
    var expected: PreviewJob? = null
    while (response.status == 202) {
        val job = readClientResponse(PreviewJob.serializer(), response)
        if (!jobId.matches(job.id) || (expected != null && job != expected))
            throw ClientOperationFailure("protocol_error")
        expected = job
        kotlinx.coroutines.delay(250)
        response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/preview-jobs", token,
                ClientHttpBody.Json(clientJson.encodeToString(PreviewJob.serializer(), job)),
                mapOf("x-ft-workspace-id" to workspaceId)),
        )
    }
    return response
}

internal fun readOnlinePlan(input: CreateOnlinePlanDto, response: ClientHttpResponse): OnlinePlanRefDto {
    val plan = readClientResponse(OnlinePlanRefDto.serializer(), response)
    if (plan.sessionId != input.sessionId || plan.sessionId.isBlank() || plan.sessionRevision < 2 ||
        plan.sessionRevision != input.expectedSessionRevision + 1 || plan.planId.isBlank() ||
        plan.planId == input.previousPlanId || plan.expiresAt.isBlank() ||
        plan.postedCount < 0 || plan.draftCount < 0 || plan.processingCount < plan.postedCount.toLong() + plan.draftCount)
        throw ClientOperationFailure("protocol_error")
    return plan
}

internal fun readClosedImport(sessionId: String, response: ClientHttpResponse): ClosedImportDto {
    val closed = readClientResponse(ClosedImportDto.serializer(), response)
    if (sessionId.isBlank() || closed.sessionId != sessionId || closed.sessionRevision < 2 || closed.state != "closed")
        throw ClientOperationFailure("protocol_error")
    return closed
}

internal fun readOnlineImportContext(sessionId: String, response: ClientHttpResponse): OnlineImportContextDto {
    return validateOnlineImportContext(sessionId, readClientResponse(OnlineImportContextDto.serializer(), response))
}

fun validateOnlineImportContext(sessionId: String, view: OnlineImportContextDto): OnlineImportContextDto {
    fun invalid(): Nothing = throw ClientOperationFailure("protocol_error")
    if (view.sessionId != sessionId || sessionId.isBlank() || view.sessionRevision <= 0 || view.state != "open" ||
        view.expiresAt.isBlank() || view.lastPlanId?.isBlank() == true ||
        view.canPreview && view.files.none { it.recognizedRowCount > 0 }) invalid()
    val files = mutableSetOf<String>()
    val clientFiles = mutableSetOf<String>()
    for (file in view.files) {
        when (file.status) {
            "ready" -> if (file.sourceType.isNullOrBlank() || file.issueCode != null) invalid()
            "password_required", "failed" -> {
                if (view.canPreview || view.lastPlanId != null || file.recognizedRowCount != 0 || file.sourceType != null) invalid()
                val allowed = if (file.status == "password_required") setOf("import_password_required", "import_password_invalid")
                    else setOf("statement_unreadable", "import_channel_unrecognized", "import_source_account_invalid")
                if (file.issueCode !in allowed) invalid()
            }
            else -> invalid()
        }
        if (file.fileRef.isBlank() || file.clientFileRef.isBlank() || file.recognizedRowCount < 0 ||
            !files.add(file.fileRef) || !clientFiles.add(file.clientFileRef)) invalid()
    }
    val sources = mutableSetOf<String>()
    for (source in view.sourceAccounts) {
        if (source.sourceAccountRef.isBlank() || !sources.add(source.sourceAccountRef) || source.rowCount <= 0) invalid()
        val id = source.suggestedAccountId
        val revision = source.expectedAccountRevision
        if (id == null) {
            if (revision != null || source.basis != "none") invalid()
        } else if ((id.toLongOrNull() ?: 0) <= 0 || (revision ?: 0) <= 0 ||
            source.basis !in setOf("confirmed_mapping", "account_alias")) invalid()
        val selected = source.selectedAccountId
        val selectedRevision = source.selectedAccountRevision
        if ((selected == null) != (selectedRevision == null) ||
            selected != null && (!source.selectionRecorded || (selected.toLongOrNull() ?: 0) <= 0 ||
                (selectedRevision ?: 0) <= 0)) invalid()
    }
    if (view.lastPlanId == null && (view.rowChoices.isNotEmpty() || view.entryChoices.isNotEmpty())) invalid()
    val rows = mutableSetOf<String>()
    for (row in view.rowChoices) {
        if (row.rowRef.isBlank() || !rows.add(row.rowRef) ||
            row.action !in setOf("apply", "defer", "keep_existing") ||
            row.action == "keep_existing" && row.patch.isNotEmpty() ||
            !validRowPatch(row.patch)) invalid()
    }
    val entries = mutableSetOf<String>()
    for (entry in view.entryChoices) {
        if (entry.editRef.isBlank() || !entries.add(entry.editRef) || entry.patch.isEmpty() ||
            entry.patch.any { (field, value) ->
                when (field) {
                    "category_id" -> value != JsonNull && !value.isText()
                    "counterparty_account_attrs" -> value !is JsonArray || value.any { !it.isText() }
                    "note", "counterparty", "counterparty_account" -> !value.isText()
                    else -> true
                }
            }) invalid()
    }
    return view
}

private fun JsonElement?.isText() = this is JsonPrimitive && isString

private fun validRowPatch(patch: JsonObject): Boolean {
    if (patch.isEmpty()) return true
    val parts = patch["components"] as? JsonArray ?: return false
    if (patch.size != 1 || parts.size < 2) return false
    val ordinals = mutableSetOf<Int>()
    for (part in parts) {
        if (part !is JsonObject || !part["currency"].isText()) return false
        val ordinal = part["ordinal"] as? JsonPrimitive ?: return false
        val index = ordinal.intOrNull ?: return false
        if (ordinal.isString || index !in parts.indices || !ordinals.add(index)) return false
        if ("amount" !in part || "account_id" !in part) return false
        for ((key, value) in part) {
            when (key) {
                "ordinal", "currency" -> Unit
                "amount", "account_id", "label", "source_account_ref" ->
                    if (value != JsonNull && !value.isText()) return false
                else -> return false
            }
        }
    }
    return true
}
