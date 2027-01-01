// 由 rust/scripts/gen-identity.py 生成，请修改 ft-contracts/cash-ledger.json。
package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class OnlineReceiptRequestDto(
    @SerialName("receipt_id") val receiptId: String?,
    @SerialName("idempotency_key") val idempotencyKey: String?,
) {
    override fun toString(): String = "OnlineReceiptRequestDto(<redacted>)"
}

@Serializable
data class OnlineResultsRequestDto(
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("result_kind") val resultKind: String,
    val after: String,
    val limit: Int,
)

@Serializable
data class OnlineImportResultDto(
    @SerialName("result_id") val resultId: String,
    @SerialName("item_ref") val itemRef: String,
    val outcome: String,
    val code: String?,
    @SerialName("operation_ref") val operationRef: String?,
    @SerialName("transaction_id") val transactionId: String?,
    @SerialName("relation_id") val relationId: String?,
    @SerialName("account_id") val accountId: String?,
)

@Serializable
data class OnlineResultProjectionDto(
    @SerialName("transaction_id") val transactionId: String,
    @SerialName("projection_id") val projectionId: String,
)

@Serializable
data class OnlineResultsPageDto(
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("result_kind") val resultKind: String,
    val items: List<OnlineImportResultDto>,
    @SerialName("next_after") val nextAfter: String?,
    @SerialName("projection_refs") val projectionRefs: List<OnlineResultProjectionDto>,
    @SerialName("projection_version") val projectionVersion: Long,
)

@Serializable
data class ConfirmOnlineImportDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    @SerialName("expected_session_revision") val expectedSessionRevision: Long,
)

@Serializable
data class OnlineImportReceiptDto(
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("session_revision") val sessionRevision: Long,
    @SerialName("plan_id") val planId: String,
    @SerialName("operation_kind") val operationKind: String,
    val committed: Boolean,
    val status: String,
    @SerialName("commit_outcome") val commitOutcome: CashCreationOutcomeDto,
    @SerialName("created_at") val createdAt: String,
    @SerialName("ledger_seq") val ledgerSeq: String,
    @SerialName("posted_count") val postedCount: Int,
    @SerialName("draft_count") val draftCount: Int,
    @SerialName("duplicate_count") val duplicateCount: Int,
    @SerialName("skipped_count") val skippedCount: Int,
    @SerialName("updated_count") val updatedCount: Int,
    @SerialName("deferred_count") val deferredCount: Int,
)

@Serializable
data class OnlineImportResolutionDto(
    val status: String,
    val receipt: OnlineImportReceiptDto?,
)

@Serializable
data class OnlineDetailRequestDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    @SerialName("preview_item_id") val previewItemId: String,
)

@Serializable
data class OnlinePlanComponentDto(
    @SerialName("source_account_ref") val sourceAccountRef: String?,
    val label: String,
    @SerialName("account_id") val accountId: String?,
    val amount: String?,
    val currency: String,
    val ordinal: Int,
)

@Serializable
data class OnlinePlanEntryDto(
    @SerialName("edit_ref") val editRef: String,
    @SerialName("editable_fields") val editableFields: List<String>,
    @SerialName("counterparty_account") val counterpartyAccount: String,
    @SerialName("counterparty_account_attrs") val counterpartyAccountAttrs: List<String>,
    val counterparty: String,
    val note: String,
    @SerialName("category_id") val categoryId: String?,
)

@Serializable
data class OnlineSourceChangeDto(
    val field: String,
    @SerialName("source_field") val sourceField: String?,
    val before: String,
    val after: String,
)

@Serializable
data class OnlineFoldedSourceDto(
    @SerialName("edit_ref") val editRef: String,
    @SerialName("source_note") val sourceNote: String,
    @SerialName("source_counterparty") val sourceCounterparty: String,
    @SerialName("source_payload") val sourcePayload: kotlinx.serialization.json.JsonObject,
)

@Serializable
data class OnlinePlanPeerDto(
    @SerialName("row_ref") val rowRef: String?,
    @SerialName("transaction_id") val transactionId: String?,
    @SerialName("account_id") val accountId: String,
    val amount: String,
    val currency: String,
    @SerialName("occurred_at") val occurredAt: String,
    val counterparty: String,
    val note: String,
    @SerialName("folded_source") val foldedSource: OnlineFoldedSourceDto?,
)

@Serializable
data class OnlineMergedRefundDto(
    @SerialName("relation_id") val relationId: String,
    val expense: OnlinePlanPeerDto,
    val refund: OnlinePlanPeerDto,
)

@Serializable
data class OnlinePlanRelationDto(
    @SerialName("suggestion_id") val suggestionId: String,
    val kind: String,
    val action: String,
    @SerialName("is_primary") val isPrimary: Boolean,
    val peer: OnlinePlanPeerDto,
    @SerialName("merged_refund") val mergedRefund: OnlineMergedRefundDto?,
    @SerialName("review_together") val reviewTogether: Boolean? = null,
)

@Serializable
data class OnlinePlanDetailDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    val item: OnlinePlanRowDto,
    val entry: OnlinePlanEntryDto,
    @SerialName("source_note") val sourceNote: String,
    @SerialName("source_counterparty") val sourceCounterparty: String,
    @SerialName("planned_action") val plannedAction: String,
    @SerialName("allowed_actions") val allowedActions: List<String>,
    @SerialName("editable_fields") val editableFields: List<String>,
    @SerialName("source_type") val sourceType: String,
    @SerialName("source_payload") val sourcePayload: kotlinx.serialization.json.JsonObject,
    @SerialName("account_id") val accountId: String?,
    val components: List<OnlinePlanComponentDto>,
    val changes: List<OnlineSourceChangeDto>,
    val relations: List<OnlinePlanRelationDto>,
    @SerialName("source_occurred_at") val sourceOccurredAt: String? = null,
)

@Serializable
data class OnlineSummaryRequestDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    val timezone: String,
)

@Serializable
data class OnlineSummaryGroupDto(
    val count: Int,
    val months: List<CashMonthlySummaryDto>,
)

@Serializable
data class OnlinePlanSummaryDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    val timezone: String,
    val all: OnlineSummaryGroupDto,
    val confirmed: OnlineSummaryGroupDto,
    val pending: OnlineSummaryGroupDto,
    @SerialName("can_commit") val canCommit: Boolean,
    @SerialName("duplicate_count") val duplicateCount: Int,
    @SerialName("skipped_count") val skippedCount: Int,
    @SerialName("updated_count") val updatedCount: Int,
    @SerialName("deferred_count") val deferredCount: Int,
    @SerialName("posted_count") val postedCount: Int,
    @SerialName("draft_count") val draftCount: Int,
    @SerialName("folded_count") val foldedCount: Int,
)

@Serializable
data class OnlineItemsRequestDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    val limit: Int,
    val cursor: String?,
    @SerialName("start_index") val startIndex: Int?,
    @SerialName("confirmation_status") val confirmationStatus: String,
)

@Serializable
data class OnlineProcessingRequestDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    val limit: Int,
    val cursor: String?,
    val group: String? = null,
    @SerialName("start_index") val startIndex: Int? = null,
    @SerialName("original_row_ref") val originalRowRef: String? = null,
)

@Serializable
data class OnlineItemsPageDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    @SerialName("start_index") val startIndex: Int,
    @SerialName("total_count") val totalCount: Int,
    @SerialName("next_cursor") val nextCursor: String?,
    val items: List<OnlinePlanRowDto>,
)

@Serializable
data class OnlineProcessingPageDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("plan_id") val planId: String,
    @SerialName("start_index") val startIndex: Int,
    @SerialName("total_count") val totalCount: Int,
    @SerialName("next_cursor") val nextCursor: String?,
    val items: List<OnlineSkippedRowDto>,
)

@Serializable
data class OnlinePlanRowDto(
    @SerialName("preview_item_id") val previewItemId: String,
    @SerialName("row_ref") val rowRef: String,
    @SerialName("file_ref") val fileRef: String,
    @SerialName("confirmation_status") val confirmationStatus: String,
    @SerialName("anticipated_state") val anticipatedState: String,
    @SerialName("statistics_eligible") val statisticsEligible: Boolean,
    @SerialName("occurred_at") val occurredAt: String,
    @SerialName("record_type") val recordType: String,
    @SerialName("record_subtype") val recordSubtype: String,
    val amount: String,
    val currency: String,
    val counterparty: String,
    val note: String,
    val accounts: List<String>,
    @SerialName("issue_codes") val issueCodes: List<String>,
    @SerialName("category_id") val categoryId: String?,
    @SerialName("is_update") val isUpdate: Boolean,
    @SerialName("net_amount") val netAmount: String?,
)

@Serializable
data class OnlineSkippedRowDto(
    @SerialName("row_ref") val rowRef: String,
    @SerialName("file_ref") val fileRef: String,
    @SerialName("planned_action") val plannedAction: String,
    val code: String,
    val message: String,
    @SerialName("position_kind") val positionKind: String? = null,
    @SerialName("row_number") val rowNumber: Int? = null,
    @SerialName("occurred_at") val occurredAt: String? = null,
    val counterparty: String? = null,
    val currency: String? = null,
    val amount: String? = null,
    @SerialName("source_payload") val sourcePayload: kotlinx.serialization.json.JsonObject? = null,
)

@Serializable
data class CreateOnlinePlanDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("expected_session_revision") val expectedSessionRevision: Long,
    @SerialName("previous_plan_id") val previousPlanId: String?,
    @SerialName("account_selections") val accountSelections: List<OnlineAccountSelectionDto>,
    @SerialName("entry_choices") val entryChoices: List<OnlineEntryChoiceDto>? = null,
    @SerialName("row_choices") val rowChoices: List<OnlineRowChoiceDto>? = null,
)

@Serializable
data class OnlineRowChoiceDto(
    @SerialName("row_ref") val rowRef: String,
    val action: String,
    val patch: kotlinx.serialization.json.JsonObject,
)

@Serializable
data class OnlineEntryChoiceDto(
    @SerialName("edit_ref") val editRef: String,
    val patch: kotlinx.serialization.json.JsonObject,
)

@Serializable
data class OnlineAccountSelectionDto(
    @SerialName("source_account_ref") val sourceAccountRef: String,
    @SerialName("account_id") val accountId: String?,
    @SerialName("expected_account_revision") val expectedAccountRevision: Long?,
)

@Serializable
data class OnlinePlanRefDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("session_revision") val sessionRevision: Long,
    @SerialName("plan_id") val planId: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("posted_count") val postedCount: Int,
    @SerialName("draft_count") val draftCount: Int,
    @SerialName("processing_count") val processingCount: Int,
)

@Serializable
data class ClosedImportDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("session_revision") val sessionRevision: Long,
    val state: String,
)

@Serializable
data class RemoveImportFileDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("expected_session_revision") val expectedSessionRevision: Long,
    @SerialName("file_ref") val fileRef: String,
)

@Serializable
data class ImportContextRequestDto(
    @SerialName("session_id") val sessionId: String,
)

@Serializable
data class OnlineImportContextDto(
    @SerialName("session_id") val sessionId: String,
    @SerialName("session_revision") val sessionRevision: Long,
    @SerialName("expires_at") val expiresAt: String,
    val state: String,
    val files: List<OnlineImportFileDto>,
    @SerialName("source_accounts") val sourceAccounts: List<OnlineImportSourceDto>,
    @SerialName("can_preview") val canPreview: Boolean,
    @SerialName("last_plan_id") val lastPlanId: String?,
    @SerialName("row_choices") val rowChoices: List<OnlineRowChoiceDto>,
    @SerialName("entry_choices") val entryChoices: List<OnlineEntryChoiceDto>,
)

@Serializable
data class OnlineImportFileDto(
    @SerialName("file_ref") val fileRef: String,
    @SerialName("client_file_ref") val clientFileRef: String,
    @SerialName("source_type") val sourceType: String?,
    @SerialName("recognized_row_count") val recognizedRowCount: Int,
    val status: String,
    @SerialName("issue_code") val issueCode: String?,
    @SerialName("selection_order") val selectionOrder: Long? = null,
)

@Serializable
data class OnlineImportSourceDto(
    @SerialName("source_account_ref") val sourceAccountRef: String,
    @SerialName("source_type") val sourceType: String,
    @SerialName("display_name") val displayName: String,
    val currencies: List<String>,
    @SerialName("row_count") val rowCount: Int,
    @SerialName("suggested_account_id") val suggestedAccountId: String?,
    @SerialName("expected_account_revision") val expectedAccountRevision: Long?,
    val basis: String,
    @SerialName("selection_recorded") val selectionRecorded: Boolean,
    @SerialName("selected_account_id") val selectedAccountId: String?,
    @SerialName("selected_account_revision") val selectedAccountRevision: Long?,
)

@Serializable
data class CreateCashAccountDto(
    val name: String,
    val type: String,
    val currencies: List<String>,
)

@Serializable
data class UpdateCashAccountDto(
    @SerialName("expected_revision") val expectedRevision: Long,
    val patch: CashAccountPatchDto,
)

@Serializable
data class CashAccountPatchDto(
    val name: String?,
    val active: Boolean?,
    val currencies: List<String>?,
)

@Serializable
data class ImportCurrencyRequirementDto(
    @SerialName("idempotency_key") val idempotencyKey: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("expected_revision") val expectedRevision: Long,
    val currencies: List<String>,
) {
    override fun toString(): String = "ImportCurrencyRequirementDto(<redacted>)"
}

@Serializable
data class CurrencyRequirementsDto(
    val items: List<ImportCurrencyRequirementDto>,
)

@Serializable
data class DeleteCashAccountDto(
    @SerialName("expected_revision") val expectedRevision: Long,
)

@Serializable
data class ManualTransferCommandDto(
    @SerialName("from_account") val fromAccount: String,
    @SerialName("to_account") val toAccount: String,
    val amount: String,
    @SerialName("from_currency") val fromCurrency: String,
    @SerialName("to_currency") val toCurrency: String,
    val date: String,
    val time: String,
    @SerialName("to_amount") val toAmount: String? = null,
    val note: String? = null,
)

@Serializable
data class ManualCashCommandDto(
    @SerialName("account_name") val accountName: String,
    val amount: String,
    val currency: String,
    @SerialName("occurred_at") val occurredAt: String,
    @SerialName("record_type") val recordType: String,
    @SerialName("record_subtype") val recordSubtype: String? = null,
    val counterparty: String? = null,
    @SerialName("counterparty_account") val counterpartyAccount: String? = null,
    @SerialName("counterparty_account_attrs") val counterpartyAccountAttrs: List<String>? = null,
    val note: String? = null,
    @SerialName("category_id") val categoryId: String? = null,
)

@Serializable
data class CashCreationReceiptDto(
    @SerialName("receipt_id") val receiptId: String,
    @SerialName("operation_kind") val operationKind: String,
    val committed: Boolean,
    @SerialName("created_at") val createdAt: String,
    @SerialName("ledger_seq") val ledgerSeq: String,
    @SerialName("retained_transaction_id") val retainedTransactionId: String?,
    val status: String,
    @SerialName("commit_outcome") val commitOutcome: CashCreationOutcomeDto?,
)

@Serializable
data class CashCreationOutcomeDto(
    @SerialName("has_new_failures") val hasNewFailures: Boolean,
    @SerialName("has_business_writes") val hasBusinessWrites: Boolean,
    @SerialName("reason_codes") val reasonCodes: List<String>,
)

@Serializable
data class CashAccountDirectoryDto(
    val items: List<AccountReferenceDto>,
)

@Serializable
data class CashAccountDetailsDto(
    val account: CashAccountViewDto,
    val balances: List<CashAccountBalanceDto>,
)

@Serializable
data class CashAccountViewDto(
    @SerialName("account_id") val accountId: String,
    val name: String,
    val type: String,
    val active: Boolean,
    val currencies: List<String>,
    @SerialName("account_revision") val accountRevision: Long,
    val deleted: Boolean,
    val capabilities: CashAccountCapabilitiesDto,
)

@Serializable
data class CashAccountCapabilitiesDto(
    @SerialName("can_update") val canUpdate: Boolean,
    @SerialName("can_delete") val canDelete: Boolean,
)

@Serializable
data class CashAccountBalanceDto(
    val name: String,
    val type: String,
    val currency: String,
    val active: Boolean,
    val balance: String,
)

@Serializable
data class AccountReferenceDto(
    val id: Long,
    val name: String,
    val type: String,
    val active: Boolean = true,
    val currencies: List<String>? = null,
)

@Serializable
data class CashCategoryPathItemDto(
    val id: String,
    val name: String,
)

@Serializable
data class CashCategoryDto(
    val id: String,
    @SerialName("parent_id") val parentId: String? = null,
    val name: String,
    val description: String? = null,
    val path: List<CashCategoryPathItemDto> = emptyList(),
    val depth: Int = 1,
    @SerialName("sort_order") val sortOrder: Int = 0,
    val revision: Long = 0,
)

@Serializable
data class AcceptedRelationSummaryDto(
    val kind: String,
    val count: Int = 0,
)

@Serializable
data class CashTransferDto(
    @SerialName("from_account") val fromAccount: AccountReferenceDto,
    @SerialName("from_amount") val fromAmount: String,
    @SerialName("from_currency") val fromCurrency: String,
    @SerialName("to_account") val toAccount: AccountReferenceDto,
    @SerialName("to_amount") val toAmount: String,
    @SerialName("to_currency") val toCurrency: String,
)

@Serializable
data class CashProjectionDto(
    @SerialName("projection_id") val projectionId: String,
    @SerialName("occurred_at") val occurredAt: String?,
    val account: AccountReferenceDto? = null,
    val counterparty: String = "",
    val category: CashCategoryDto? = null,
    val note: String = "",
    val amount: String?,
    val currency: String?,
    @SerialName("economic_type") val economicType: String?,
    @SerialName("business_label") val businessLabel: String? = null,
    val composition: List<String> = emptyList(),
    @SerialName("member_count") val memberCount: Int = 1,
    @SerialName("accepted_relation_summary") val acceptedRelationSummary: List<AcceptedRelationSummaryDto> = emptyList(),
    @SerialName("source_type") val sourceType: String? = null,
    @SerialName("source_types") val sourceTypes: List<String> = emptyList(),
    @SerialName("record_id") val recordId: String,
    val visible: Boolean = true,
    @SerialName("hidden_reason") val hiddenReason: String? = null,
    val transfer: CashTransferDto? = null,
    val state: String = "posted",
    @SerialName("statistics_eligible") val statisticsEligible: Boolean = true,
    @SerialName("attention_count") val attentionCount: Long = 0,
    @SerialName("confirmation_status") val confirmationStatus: String = "confirmed",
    @SerialName("projection_version") val projectionVersion: Long? = null,
    @SerialName("entry_id") val entryId: String? = null,
    @SerialName("transaction_id") val transactionId: String,
    @SerialName("record_type") val recordType: String? = null,
    @SerialName("record_subtype") val recordSubtype: String? = null,
    @SerialName("attention_codes") val attentionCodes: List<String> = emptyList(),
    @SerialName("component_accounts") val componentAccounts: List<AccountReferenceDto> = emptyList(),
)

@Serializable
data class CashEconomicTypeFilterOptionDto(
    @SerialName("economic_type") val economicType: String,
    @SerialName("business_labels") val businessLabels: List<String> = emptyList(),
)

@Serializable
data class CashFilterOptionsDto(
    val categories: List<CashCategoryDto> = emptyList(),
    val currencies: List<String> = emptyList(),
    @SerialName("economic_types") val economicTypes: List<CashEconomicTypeFilterOptionDto> = emptyList(),
)

@Serializable
data class CashMonthlyCurrencySummaryDto(
    val currency: String,
    val income: String,
    val expense: String,
)

@Serializable
data class CashMonthlySummaryDto(
    val month: String,
    val currencies: List<CashMonthlyCurrencySummaryDto> = emptyList(),
)

@Serializable
data class CashMonthPositionDto(
    val month: String,
    @SerialName("start_index") val startIndex: Int,
    @SerialName("end_index") val endIndex: Int,
)

@Serializable
data class CashPageDto(
    @SerialName("projection_version") val projectionVersion: Long,
    val items: List<CashProjectionDto> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
    @SerialName("page_size") val pageSize: Int = 0,
    val filters: Map<String, String?> = emptyMap(),
    @SerialName("filter_options") val filterOptions: CashFilterOptionsDto = CashFilterOptionsDto(),
    @SerialName("monthly_summaries") val monthlySummaries: List<CashMonthlySummaryDto> = emptyList(),
    @SerialName("pending_item_count") val pendingItemCount: Long = 0,
    @SerialName("pending_relation_count") val pendingRelationCount: Long? = null,
    @SerialName("month_positions") val monthPositions: List<CashMonthPositionDto> = emptyList(),
    @SerialName("start_index") val startIndex: Int? = null,
    @SerialName("total_count") val totalCount: Int? = null,
    @SerialName("items_before") val itemsBefore: Int? = null,
    @SerialName("items_after") val itemsAfter: Int? = null,
    val snapshot: String? = null,
)

@Serializable
data class CashFiltersDto(
    @SerialName("date_from") val dateFrom: String? = null,
    @SerialName("date_to") val dateTo: String? = null,
    @SerialName("account_id") val accountId: String? = null,
    val counterparty: String? = null,
    @SerialName("category_id") val categoryId: String? = null,
    val uncategorized: String? = null,
    val currency: String? = null,
    @SerialName("amount_min") val amountMin: String? = null,
    @SerialName("amount_max") val amountMax: String? = null,
    @SerialName("economic_type") val economicType: String? = null,
    @SerialName("business_label") val businessLabel: String? = null,
    val composition: String? = null,
    val state: String? = null,
    @SerialName("confirmation_status") val confirmationStatus: String? = null,
    @SerialName("hide_zero_amount") val hideZeroAmount: String? = null,
    @SerialName("import_transaction_ids") val importTransactionIds: Set<String>? = null,
    @SerialName("import_receipt_id") val importReceiptId: String? = null,
)

@Serializable
data class CashPageRequestDto(
    val filters: CashFiltersDto,
    val timezone: String,
    val limit: Int,
    val cursor: String? = null,
    @SerialName("start_index") val startIndex: Int? = null,
    @SerialName("expected_snapshot") val expectedSnapshot: String? = null,
    @SerialName("expected_ledger_seq") val expectedLedgerSeq: Long? = null,
)

@Serializable
data class SimpleOptionDto(
    val value: String,
    val label: String,
)

@Serializable
data class RecordTypeOptionDto(
    val value: String,
    val label: String,
    val subtypes: List<SimpleOptionDto> = emptyList(),
)

@Serializable
data class LedgerOptionsDto(
    @SerialName("record_types") val recordTypes: List<RecordTypeOptionDto> = emptyList(),
    @SerialName("relation_types") val relationTypes: List<SimpleOptionDto> = emptyList(),
)

@Serializable
data class CashCatalogDto(
    val accounts: List<AccountReferenceDto>,
    val options: LedgerOptionsDto,
    val categories: CatalogCategoriesDto,
)

@Serializable
data class CatalogCategoryDto(
    val id: String,
    @SerialName("parent_id") val parentId: String?,
    val name: String,
    val description: String?,
    val ancestors: List<CashCategoryPathItemDto>,
    val depth: Int,
    @SerialName("sort_order") val sortOrder: Int,
    val revision: Long,
)

@Serializable
data class CatalogCategoriesDto(
    val revision: Long,
    val items: List<CatalogCategoryDto>,
)

@Serializable
data class OnlineLedgerVersionDto(
    @SerialName("ledger_seq") val ledgerSeq: Long,
    @SerialName("rules_version") val rulesVersion: Int,
)

@Serializable
data class CashMembersRequestDto(
    @SerialName("projection_id") val projectionId: String,
)

@Serializable
data class CashCurrentMemberDto(
    @SerialName("transaction_id") val transactionId: String,
    @SerialName("row_revision") val rowRevision: Long,
    @SerialName("confirmation_status") val confirmationStatus: String,
)

@Serializable
data class CashCurrentMembersDto(
    @SerialName("projection_version") val projectionVersion: Long,
    val members: List<CashCurrentMemberDto>,
)

@Serializable
data class CashRecordRelationViewDto(
    @SerialName("relation_id") val relationId: String,
    val kind: String,
    val state: String,
    val active: Boolean,
    @SerialName("row_revision") val rowRevision: Long,
    @SerialName("decision_group_id") val decisionGroupId: String? = null,
)

@Serializable
data class OnlineSourcePartDto(
    val id: String,
    val amount: String?,
    val currency: String?,
    @SerialName("account_name") val accountName: String,
    val label: String,
)

@Serializable
data class OnlineSourceMemberDto(
    val id: String,
    @SerialName("row_revision") val rowRevision: Long,
    val fields: kotlinx.serialization.json.JsonObject,
    @SerialName("account_name") val accountName: String,
    val components: List<OnlineSourcePartDto>,
    val relations: List<CashRecordRelationViewDto>,
)

@Serializable
data class OnlineCashSourcesDto(
    @SerialName("projection_version") val projectionVersion: Long,
    val projection: CashProjectionDto,
    val members: List<OnlineSourceMemberDto>,
)

@Serializable
data class CashPlanDisplayDto(
    @SerialName("occurred_at") val occurredAt: String?,
    val amount: String?,
    val currency: String?,
    val counterparty: String?,
    val note: String?,
    val accounts: List<String>,
    @SerialName("category_id") val categoryId: String? = null,
    @SerialName("counterparty_account") val counterpartyAccount: String? = null,
    @SerialName("counterparty_account_attrs") val counterpartyAccountAttrs: List<String>? = null,
    @SerialName("record_type") val recordType: String? = null,
    @SerialName("record_subtype") val recordSubtype: String? = null,
)

@Serializable
data class CashEntryViewDto(
    @SerialName("entry_id") val entryId: String,
    val revision: Long,
    val fields: kotlinx.serialization.json.JsonObject,
    @SerialName("manual_fields") val manualFields: List<String>,
    @SerialName("editable_fields") val editableFields: List<String>,
    @SerialName("supports_transfer_edit") val supportsTransferEdit: Boolean,
    @SerialName("original_note") val originalNote: String,
    @SerialName("original_note_token") val originalNoteToken: String,
)

@Serializable
data class CashIdentityCandidateDto(
    @SerialName("transaction_id") val transactionId: String,
    @SerialName("row_revision") val rowRevision: Long,
    val state: String,
    val display: CashPlanDisplayDto,
)

@Serializable
data class CashRecordIssueDto(
    @SerialName("issue_id") val issueId: String,
    val revision: Long,
    val code: String,
    val message: String,
    @SerialName("field_path") val fieldPath: String? = null,
    @SerialName("blocking_scope") val blockingScope: String,
    @SerialName("next_action") val nextAction: String,
    @SerialName("after_import_action") val afterImportAction: String? = null,
    @SerialName("allowed_resolutions") val allowedResolutions: List<String>,
    @SerialName("pending_fields") val pendingFields: kotlinx.serialization.json.JsonObject,
    @SerialName("pending_source_payload") val pendingSourcePayload: kotlinx.serialization.json.JsonObject? = null,
    @SerialName("pending_source_payload_present") val pendingSourcePayloadPresent: Boolean? = null,
    val candidates: List<CashIdentityCandidateDto> = emptyList(),
)

@Serializable
data class CashCurrentProjectionRefDto(
    @SerialName("transaction_id") val transactionId: String,
    @SerialName("projection_id") val projectionId: String,
    @SerialName("attention_count") val attentionCount: Long,
    @SerialName("projection_version") val projectionVersion: Long,
)

@Serializable
data class CashCurrentRecordDto(
    @SerialName("record_origin") val recordOrigin: String,
    val entry: CashEntryViewDto? = null,
    @SerialName("transaction_id") val transactionId: String,
    val state: String,
    @SerialName("row_revision") val rowRevision: Long,
    @SerialName("confirmation_status") val confirmationStatus: String,
    val fields: kotlinx.serialization.json.JsonObject,
    @SerialName("editable_fields") val editableFields: List<String>,
    val issues: List<CashRecordIssueDto>,
    val relations: List<CashRecordRelationViewDto>,
    @SerialName("projection_ref") val projectionRef: CashCurrentProjectionRefDto? = null,
    @SerialName("component_choices") val componentChoices: List<CashAssociationComponentChoiceDto> = emptyList(),
    @SerialName("unavailable_reason") val unavailableReason: String? = null,
    @SerialName("ledger_seq") val ledgerSeq: Long? = null,
)

@Serializable
data class CashAssociationComponentChoiceDto(
    @SerialName("anchor_component_id") val anchorComponentId: String,
    @SerialName("target_component_id") val targetComponentId: String,
)

@Serializable
data class CashRecordRequestDto(
    @SerialName("transaction_id") val transactionId: String,
)
