package com.finance.tracker.client

import com.finance.tracker.business.contracts.CreateOnlinePlanDto
import com.finance.tracker.business.contracts.OnlinePlanRefDto
import com.finance.tracker.business.contracts.ClosedImportDto
import com.finance.tracker.business.contracts.OnlineImportContextDto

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
        if (selected != null && (!source.selectionRecorded || (selected.toLongOrNull() ?: 0) <= 0)) invalid()
    }
    return view
}
