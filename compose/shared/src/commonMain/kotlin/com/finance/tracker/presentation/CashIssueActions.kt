package com.finance.tracker.presentation

import com.finance.tracker.domain.*

internal fun cashDraftEditingIssues(record: CashCurrentRecord): List<CashRecordIssue> {
    if (record.state != "draft") return emptyList()
    val fields = record.fields.fields
    val issues = record.issues.filter { it.nextAction == "edit" }.flatMap { issue ->
        // 旧草稿不一定标明缺项，只从实际空白的字段还原提示。
        if (issue.code != "incomplete_record" || issue.fieldPath != null) return@flatMap listOf(issue)
        val type = if (fields["record_type"].cashText().isNullOrBlank()) "record_type" else "record_subtype"
        listOf("amount", "currency", "occurred_at", type)
            .filter { it in fields && fields[it].cashText().isNullOrBlank() }
            .map { issue.copy(fieldPath = it) }.ifEmpty { listOf(issue) }
    }
    val specific = issues.filter { it.fieldPath != null || it.code !in setOf("incomplete_record", "posting_incomplete") }
    return specific.ifEmpty { issues }.distinctBy { it.code to it.fieldPath }
}

internal fun CashCurrentRecord.canEditDraft(canSave: Boolean): Boolean =
    canSave && state == "draft" && editableFields.isNotEmpty()

internal fun CashCurrentRecord.firstDraftField(): String? {
    val split = fields.fields["cash_granularity"].cashText() == "aggregate"
    return cashDraftEditingIssues(this).firstNotNullOfOrNull { issue ->
        val field = when (issue.code) {
            "account_missing", "funding_unrecognized" -> if (split) "components" else "account_id"
            "allocation_missing", "allocation_amount_missing", "allocation_amount_mismatch" -> "components"
            else -> issue.fieldPath?.substringBefore('[')?.substringBefore('.')
        }
        field?.takeIf { it in editableFields }
    }
}

internal fun CashRecordIssue.canPreviewStatement(record: CashCurrentRecord): Boolean =
    record.state == "posted" && code == "source_update_pending" &&
        "apply_source" in allowedResolutions && "keep_existing" in allowedResolutions

internal fun CashMaintenanceRequest.statementUpdate(record: CashCurrentRecord): CashRecordIssue? {
    if (intent != "resolve_issue" || transactionId != record.transactionId || patch.fields.isNotEmpty()) return null
    val choice = issueResolutions?.singleOrNull()?.takeIf { it.resolution == "apply_source" } ?: return null
    return record.issues.singleOrNull { it.issueId == choice.issueId && it.canPreviewStatement(record) }
}

internal fun cashIssueRequest(record: CashCurrentRecord, issueId: String, resolution: String, targetId: String? = null,
    patch: StructuredObject = StructuredObject(emptyMap())): CashMaintenanceRequest {
    fun invalid(): Nothing = throw DomainFailure("choice_invalid", 0, FailureCategory.RECOVERABLE)
    val issue = record.issues.singleOrNull { it.issueId == issueId } ?: invalid()
    if (patch.fields.keys.any { it !in record.editableFields }) invalid()
    if (resolution !in issue.allowedResolutions) invalid()
    val target = if (resolution == "merge_into") issue.candidates.singleOrNull { it.transactionId == targetId } ?: invalid()
        else null.also { if (targetId != null) invalid() }
    return CashMaintenanceRequest("resolve_issue", record.transactionId, record.rowRevision, patch,
        issueResolutions = listOf(CashIssueResolution(issue.issueId, issue.revision, resolution, target?.transactionId, target?.rowRevision)))
}
