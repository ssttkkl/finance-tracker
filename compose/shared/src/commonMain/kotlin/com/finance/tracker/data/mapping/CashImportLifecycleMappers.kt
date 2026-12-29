package com.finance.tracker.data

import com.finance.tracker.domain.*

internal fun CashImportIssueDto.toDomain() = ImportIssue(code, message, fieldPath, blockingScope, nextAction, afterImportAction)
internal fun CashPlanMemberRefDto.toDomain() = ImportMemberRef(rowRef, transactionId)
internal fun CashPlanDisplayDto.toDomain() = ImportDisplay(occurredAt, amount, currency, counterparty, note, accounts, categoryId, counterpartyAccount, counterpartyAccountAttrs, recordType, recordSubtype)
internal fun CashPlanItemDto.toDomain() = ImportProjectedItem(previewItemId, confirmationStatus, anticipatedState, display.toDomain(), statisticsEligible,
    memberRefs.map(CashPlanMemberRefDto::toDomain), attentionReasons.map(CashImportIssueDto::toDomain), detailAvailable)
internal fun CashPlanItemPageDto.toDomain() = ImportItemPage(items.map(CashPlanItemDto::toDomain), nextCursor, startIndex, totalCount)
internal fun CashPlanMemberDto.toDomain() = ImportMemberDetail(rowRef, transactionId, plannedAction, fields.toStructuredObject(), editableFields, allowedActions, rowRevision)
internal fun CashPlanRelationSummaryDto.toDomain() = ImportPairRelation(kind, memberRefs.map(CashPlanMemberRefDto::toDomain))
internal fun CashPlanItemDetailDto.toDomain() = ImportItemDetail(previewItemId,
    members.map(CashPlanMemberDto::toDomain),
    fieldDiffs.map { ImportFieldDiff(it.rowRef, it.transactionId, it.field, it.current.toStructuredValue(), it.incoming.toStructuredValue(), it.effective.toStructuredValue(), it.resolution) },
    issues.map(CashImportIssueDto::toDomain),
    relationChoices.map { option -> ImportPairOption(option.suggestionId, option.kind, option.action, option.candidateId,
        option.candidates.map { ImportPairCandidate(it.candidateId, it.display?.toDomain(), it.memberRefs.map(CashPlanMemberRefDto::toDomain), it.code, it.relations.map(CashPlanRelationSummaryDto::toDomain)) },
        option.memberRefs.map(CashPlanMemberRefDto::toDomain), option.allowedActions, option.code,
        option.commonFieldConflicts.mapValues { (_, values) -> values.map { it.toStructuredValue() } }, option.commonFields?.toStructuredObject(), option.inheritCommonFields,
        option.relationIds, option.splitFieldDiffs.map { ImportSplitFieldDiff(it.field, it.current.toStructuredValue(), it.restored.toStructuredValue()) }, option.relations.map(CashPlanRelationSummaryDto::toDomain)) },
    relationEffects.map { ImportPairEffect(it.relationId, it.kind, it.effect, it.memberRefs.map(CashPlanMemberRefDto::toDomain), it.code) },
    entry?.let { ImportEntryFields(it.fields.toStructuredObject(), it.editableFields, it.editRef) }, relationMembers.map(CashPlanMemberDto::toDomain))
internal fun ImportAccountListItemDto.toDomain() = ImportAccountListItem(id, name, type, active, currencies)
internal fun ImportAccountDto.toDomain() = ImportAccount(accountId, name, type, active, currencies, accountRevision, deleted, capabilities, receiptId, committed)
internal fun CashMutationReceiptDto.toDomain() = ImportReceipt(receiptId, planId, operationKind, committed, createdAt, status, summary,
    needsAttentionCount, pendingItemCount, projectionVersion, retainedTransactionId, accountId, accountRevision, account?.toDomain(),
    commitOutcome?.let { ImportCommitOutcome(it.hasNewFailures, it.hasBusinessWrites, it.reasonCodes) },
    ledgerSeq?.let(::checkedReceiptLedgerSequence), pendingTransactionIds)
internal fun checkedReceiptLedgerSequence(text: String): String = text.also {
    check(it.toLongOrNull()?.let { number -> number >= 0 && number.toString() == it } == true) { "ledger_version_invalid" }
}
internal fun CashMutationResultPageDto.toDomain() = ImportResultPage(items.map { ImportResultItem(it.resultId, it.resultKind, it.itemRef, it.outcome, it.code, it.message, it.operationRef, it.transactionId, it.relationId, it.accountId) }, nextAfter,
    projectionRefs.map { ImportProjectionRef(it.transactionId, it.projectionId) }, projectionVersion)
internal fun CashMutationResolveDto.toDomain() = ImportResolveResult(status, receipt?.toDomain())
internal fun ImportCurrencyRequirementResultDto.toDomain(): ImportCurrencyRequirementResult {
    val updated = account
    val failure = error
    return when {
        status == "updated" && updated != null && failure == null ->
            ImportCurrencyRequirementResult(accountId, updated.toDomain(), null)
        status == "failed" && updated == null && failure != null ->
            ImportCurrencyRequirementResult(accountId, null, DomainFailure(failure.code, failure.status,
                if (failure.status in 400..599) FailureCategory.RECOVERABLE else FailureCategory.UNKNOWN,
                receiptId = failure.receiptId, commitState = failure.commitState))
        else -> ImportCurrencyRequirementResult(accountId, null,
            DomainFailure("account_result_invalid", 200, FailureCategory.UNKNOWN, commitState = "unknown"))
    }
}
