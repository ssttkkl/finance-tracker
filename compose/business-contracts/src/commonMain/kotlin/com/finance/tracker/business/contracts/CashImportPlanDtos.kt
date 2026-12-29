package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class CashPlanMemberRefDto(
    @SerialName("row_ref") val rowRef: String? = null,
    @SerialName("transaction_id") val transactionId: String? = null,
)

@Serializable
data class CashPlanItemDto(
    @SerialName("preview_item_id") val previewItemId: String,
    @SerialName("confirmation_status") val confirmationStatus: String,
    @SerialName("anticipated_state") val anticipatedState: String,
    val display: CashPlanDisplayDto,
    @SerialName("statistics_eligible") val statisticsEligible: Boolean,
    @SerialName("member_refs") val memberRefs: List<CashPlanMemberRefDto>,
    @SerialName("attention_reasons") val attentionReasons: List<CashImportIssueDto>,
    @SerialName("detail_available") val detailAvailable: Boolean,
)
@Serializable
data class CashInvalidatedChoiceDto(val kind: String, val reference: String, val code: String)
@Serializable
data class CashPlanItemPageDto(
    val items: List<CashPlanItemDto>, @SerialName("next_cursor") val nextCursor: String?,
    @SerialName("start_index") val startIndex: Int? = null,
    @SerialName("total_count") val totalCount: Int? = null,
)
@Serializable
data class CashPlanMemberDto(
    @SerialName("row_ref") val rowRef: String? = null,
    @SerialName("transaction_id") val transactionId: String? = null,
    @SerialName("planned_action") val plannedAction: String,
    val fields: JsonObject,
    @SerialName("editable_fields") val editableFields: List<String>,
    @SerialName("allowed_actions") val allowedActions: List<String>,
    @SerialName("row_revision") val rowRevision: Long? = null,
)
@Serializable
data class CashPlanFieldDiffDto(
    @SerialName("row_ref") val rowRef: String? = null,
    @SerialName("transaction_id") val transactionId: String? = null,
    val field: String, val current: JsonElement, val incoming: JsonElement, val effective: JsonElement, val resolution: String,
)
@Serializable
data class CashPlanRelationSummaryDto(
    val kind: String,
    @SerialName("member_refs") val memberRefs: List<CashPlanMemberRefDto>,
)
@Serializable
data class CashPlanRelationCandidateDto(
    @SerialName("candidate_id") val candidateId: String,
    val display: CashPlanDisplayDto? = null,
    @SerialName("member_refs") val memberRefs: List<CashPlanMemberRefDto> = emptyList(),
    val code: String? = null,
    val relations: List<CashPlanRelationSummaryDto> = emptyList(),
)
@Serializable
data class CashSplitFieldDiffDto(val field: String, val current: JsonElement, val restored: JsonElement)
@Serializable
data class CashPlanRelationChoiceDto(
    @SerialName("suggestion_id") val suggestionId: String,
    val kind: String? = null, val action: String,
    @SerialName("candidate_id") val candidateId: String? = null,
    val candidates: List<CashPlanRelationCandidateDto>,
    @SerialName("member_refs") val memberRefs: List<CashPlanMemberRefDto>,
    @SerialName("allowed_actions") val allowedActions: List<String>, val code: String? = null,
    @SerialName("common_field_conflicts") val commonFieldConflicts: Map<String, List<JsonElement>> = emptyMap(),
    @SerialName("common_fields") val commonFields: JsonObject? = null,
    @SerialName("inherit_common_fields") val inheritCommonFields: Boolean? = null,
    @SerialName("relation_ids") val relationIds: List<String> = emptyList(),
    @SerialName("split_field_diffs") val splitFieldDiffs: List<CashSplitFieldDiffDto> = emptyList(),
    val relations: List<CashPlanRelationSummaryDto> = emptyList(),
)
@Serializable
data class CashPlanRelationEffectDto(
    @SerialName("relation_id") val relationId: String,
    val kind: String, val effect: String,
    @SerialName("member_refs") val memberRefs: List<CashPlanMemberRefDto>, val code: String? = null,
)
@Serializable
data class CashPlanEntryDto(val fields: JsonObject, @SerialName("editable_fields") val editableFields: List<String>,
    @SerialName("edit_ref") val editRef: String? = null)
@Serializable
data class CashPlanItemDetailDto(
    @SerialName("preview_item_id") val previewItemId: String,
    val members: List<CashPlanMemberDto>,
    @SerialName("field_diffs") val fieldDiffs: List<CashPlanFieldDiffDto>,
    val issues: List<CashImportIssueDto>,
    @SerialName("relation_choices") val relationChoices: List<CashPlanRelationChoiceDto>,
    @SerialName("relation_effects") val relationEffects: List<CashPlanRelationEffectDto>,
    val entry: CashPlanEntryDto? = null,
    @SerialName("relation_members") val relationMembers: List<CashPlanMemberDto> = emptyList(),
)
