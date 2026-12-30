package com.finance.tracker.presentation

import com.finance.tracker.domain.*

internal fun CashCurrentRecord.savedDraftMissingFields(): List<String> {
    if (state != "draft") return emptyList()
    // 旧记录可能只列出部分问题。只检查详情实际提供的字段，保留只读字段的缺项。
    val values = fields.fields.mapValues { it.value.cashText().orEmpty() }
    return draftMissingFields(values, knownDraftAllocations())
}

internal fun draftMissingField(code: String, path: String?): String? = when (code) {
    "account_missing", "funding_unrecognized" -> "account_id"
    "allocation_missing", "allocation_amount_missing" -> "components"
    "incomplete_record", "posting_incomplete" -> path?.substringBefore('[')?.substringBefore('.')
    else -> null
}

private fun CashCurrentRecord.draftControl(field: String): String {
    if (field.startsWith("components.")) return "components"
    if (fields.fields["cash_granularity"].cashText() != "aggregate") return field
    val partCurrency = field == "currency" && !fields.fields["currency"].cashText().isNullOrBlank()
    return if (field == "account_id" || partCurrency) "components" else field
}

internal fun cashDraftEditingIssues(record: CashCurrentRecord): List<CashRecordIssue> {
    if (record.state != "draft") return emptyList()
    val fields = record.fields.fields
    val split = fields["cash_granularity"].cashText() == "aggregate"
    val issues = record.issues.filter { issue ->
        if (issue.nextAction != "edit") return@filter false
        val field = draftMissingField(issue.code, issue.fieldPath)
        // 详情已提供的缺项由当前字段判断。金额不符、账户不可用等独立问题仍按原原因处理。
        when {
            field == null -> issue.code != "posting_incomplete"
            field == "components" || (split && field == "account_id") -> fields["components"] !is StructuredArray
            else -> field !in fields
        }
    }
    val specific = issues.filter { it.fieldPath != null || it.code != "incomplete_record" }
    return specific.ifEmpty { issues }.distinctBy { it.code to it.fieldPath }
}

internal fun CashCurrentRecord.canEditDraft(canSave: Boolean): Boolean =
    canSave && state == "draft" && editableFields.isNotEmpty()

internal fun CashCurrentRecord.firstDraftField(): String? {
    fun editable(field: String) = draftControl(field).takeIf { it in editableFields }
    return savedDraftMissingFields().firstNotNullOfOrNull(::editable)
        ?: cashDraftEditingIssues(this).firstNotNullOfOrNull { issue ->
            val field = draftMissingField(issue.code, issue.fieldPath)
                ?: if (issue.code == "allocation_amount_mismatch") "components"
                else issue.fieldPath?.substringBefore('[')?.substringBefore('.')
            field?.let(::editable)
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
