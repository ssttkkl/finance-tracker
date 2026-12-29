package com.finance.tracker.domain

data class CashPublicEntry(
    val entryId: String, val revision: Long, val fields: StructuredObject,
    val manualFields: List<String>, val editableFields: List<String>, val supportsTransferEdit: Boolean,
    val originalNote: String = "",
    val originalNoteToken: String = "",
)
data class CashIdentityCandidate(val transactionId: String, val rowRevision: Long, val state: String, val display: ImportDisplay)
data class CashRecordIssue(
    val issueId: String, val revision: Long, val code: String, val message: String,
    val fieldPath: String?, val blockingScope: String, val nextAction: String,
    val allowedResolutions: List<String>, val pendingFields: StructuredObject,
    val pendingSourcePayload: StructuredObject?, val candidates: List<CashIdentityCandidate>, val afterImportAction: String? = null,
    val pendingSourcePayloadPresent: Boolean? = null,
)
data class CashSavedRelation(
    val relationId: String, val kind: String, val state: String,
    val active: Boolean, val rowRevision: Long, val decisionGroupId: String?,
)
data class CashCurrentProjectionRef(val transactionId: String, val projectionId: String, val attentionCount: Long, val projectionVersion: Long)
data class CashCurrentRecord(
    val recordOrigin: String, val entry: CashPublicEntry?, val transactionId: String,
    val state: String, val rowRevision: Long, val confirmationStatus: String,
    val fields: StructuredObject, val editableFields: List<String>, val issues: List<CashRecordIssue>,
    val relations: List<CashSavedRelation>, val projectionRef: CashCurrentProjectionRef?,
    val componentChoices: List<CashAssociationComponentChoice> = emptyList(), val unavailableReason: String? = null,
) {
    val isImported: Boolean get() = recordOrigin == "import"
}
data class CashMemberPatch(val transactionId: String, val patch: StructuredObject)
data class CashIssueResolution(
    val issueId: String, val revision: Long, val resolution: String,
    val targetTransactionId: String? = null, val targetRevision: Long? = null,
)
data class CashRelationDecision(
    val suggestionId: String, val action: String, val candidateId: String? = null,
    val commonFields: StructuredObject? = null, val inheritCommonFields: Boolean? = null,
)
data class CashRelationAddition(val targetTransactionId: String, val expectedTargetRevision: Long,
    val anchorComponentId: String, val targetComponentId: String, val kind: String,
    val commonFields: StructuredObject? = null)
data class CashAssociationComponentChoice(val anchorComponentId: String, val targetComponentId: String)
data class CashAssociationSearch(val query: String = "", val accountId: String? = null, val amount: String? = null,
    val dateFrom: String? = null, val dateTo: String? = null, val cursor: String? = null, val kind: String? = null)
data class CashAssociationPage(val items: List<CashCurrentRecord>, val nextCursor: String?)
data class CashMaintenanceRequest(
    val intent: String, val transactionId: String, val expectedRevision: Long,
    val patch: StructuredObject = StructuredObject(emptyMap()),
    val entryId: String? = null, val expectedEntryRevision: Long? = null,
    val memberPatches: List<CashMemberPatch> = emptyList(), val relationChoices: List<CashRelationDecision> = emptyList(),
    val issueResolutions: List<CashIssueResolution>? = null,
    val editContextId: String? = null, val previousPlanId: String? = null, val expectedPlanRevision: Long? = null,
    val relationAdditions: List<CashRelationAddition> = emptyList(),
    val restoreNoteToken: String? = null,
)
data class CashAdditionalEffect(val kind: String, val reference: String, val field: String? = null)
data class CashMaintenancePlan(
    val planId: String, val editContextId: String, val revision: Long, val expiresAt: String,
    val summary: Map<String, Long>, val itemCounts: Map<String, Long>, val canCommit: Boolean,
    val items: List<ImportProjectedItem>, val nextCursor: String?, val invalidatedChoices: List<ImportInvalidatedChoice>,
    val additionalEffects: List<CashAdditionalEffect>? = null,
)
data class CashDraftSaveResult(val receipt: ImportReceipt, val currentRecordStatus: String, val currentRecord: CashCurrentRecord?)

data class CashSourceComponent(val componentId: String, val amount: String?, val currency: String?, val accountName: String?, val label: String)
data class CashSourceMember(val transactionId: String, val occurredAt: String?, val amount: String?, val currency: String?,
    val counterparty: String, val note: String, val counterpartyAccount: String?, val accountName: String?, val components: List<CashSourceComponent>,
    val sourcePayload: StructuredObject? = null, val fields: StructuredObject = StructuredObject(emptyMap()),
    val relations: List<CashSavedRelation> = emptyList())
data class CashSourceEvidence(val projectionVersion: Long, val projection: CashProjection, val members: List<CashSourceMember>)
data class CashCurrentMember(val transactionId: String, val rowRevision: Long, val confirmationStatus: String)
data class CashCurrentGroup(val projectionVersion: Long, val members: List<CashCurrentMember>)

interface CashMaintenanceRepository {
    suspend fun associationTargets(transactionId: String, search: CashAssociationSearch): CashAssociationPage =
        throw DomainFailure("operation_not_supported", 0, FailureCategory.RECOVERABLE)
    suspend fun currentGroup(projectionId: String): CashCurrentGroup
    suspend fun sources(projectionId: String): CashSourceEvidence
    suspend fun record(transactionId: String): CashCurrentRecord
    suspend fun saveDraft(transactionId: String, revision: Long, patch: StructuredObject, key: String): CashDraftSaveResult
    suspend fun preview(input: CashMaintenanceRequest): CashMaintenancePlan
    suspend fun plan(planId: String): CashMaintenancePlan
    suspend fun currentPlan(contextId: String): CashMaintenancePlan
    suspend fun items(planId: String, cursor: String? = null, confirmationStatus: String = "all"): ImportItemPage
    suspend fun item(planId: String, itemId: String): ImportItemDetail
    suspend fun commit(command: ImportFrozenCommand): ImportReceipt
    suspend fun resolve(command: ImportFrozenCommand): ImportResolveResult
    suspend fun receiptByKey(key: String): ImportReceipt
}
