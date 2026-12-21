package com.finance.tracker.data

import com.finance.tracker.domain.*
import com.finance.tracker.core.LocalCashSourceRecords
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class KtorCashMaintenanceRepository(private val api: FinanceApiClient) : CashMaintenanceRepository {
    private var operations: CashBusinessOperations? = null
    internal constructor(api: FinanceApiClient, operations: CashBusinessOperations) : this(api) { this.operations = operations }

    override suspend fun associationTargets(transactionId: String, search: CashAssociationSearch) = guarded { api ->
        val value = api.readCashAssociationTargets(transactionId, search)
        CashAssociationPage(value.items.map { it.toDomain() }, value.nextCursor)
    }
    override suspend fun currentGroup(projectionId: String): CashCurrentGroup = guarded { api ->
        val group = api.onlineCashMembers(projectionId)
        CashCurrentGroup(group.projectionVersion, group.members.map {
            CashCurrentMember(it.transactionId, it.rowRevision, it.confirmationStatus)
        })
    }
    override suspend fun sources(projectionId: String): CashSourceEvidence = guarded { api ->
        val result = api.onlineCashSources(projectionId)
        CashSourceEvidence(result.projectionVersion, result.projection.toDomain(), result.members.map { member ->
            val fields = member.fields
            fun text(key: String) = (fields[key] as? JsonPrimitive)?.contentOrNull
            CashSourceMember(member.id, text("occurred_at"), text("amount"), text("currency"),
                text("counterparty") ?: throw ApiFailure("protocol_error", 200),
                text("note") ?: throw ApiFailure("protocol_error", 200),
                text("counterparty_account"), member.accountName, member.components.map {
                    CashSourceComponent(it.id, it.amount, it.currency, it.accountName, it.label)
                }, fields["source_payload"]?.toStructuredValue() as? StructuredObject, fields.toStructuredObject(),
                member.relations.map { CashSavedRelation(it.relationId, it.kind, it.state, it.active, it.rowRevision, it.decisionGroupId) })
        })
    }
    override suspend fun record(transactionId: String) = guarded { api -> api.onlineCashRecord(transactionId).toDomain() }
    override suspend fun saveDraft(transactionId: String, revision: Long, patch: StructuredObject, key: String): CashDraftSaveResult {
        val frozen = patch.toJsonObject()
        return guarded(write = true) { api ->
            val result = api.saveCashDraft(transactionId, revision, frozen, key)
            CashDraftSaveResult(result.receipt.toDomain(), result.currentRecordStatus, result.currentRecord?.toDomain())
        }
    }
    override suspend fun preview(input: CashMaintenanceRequest): CashMaintenancePlan {
        val frozen = input.toDto()
        return guarded { api -> api.previewCashMaintenance(frozen).toDomain() }
    }
    override suspend fun plan(planId: String) = guarded { api -> api.readCashMaintenancePlan(planId).toDomain() }
    override suspend fun currentPlan(contextId: String) = guarded { api -> api.readCurrentCashMaintenancePlan(contextId).toDomain() }
    override suspend fun items(planId: String, cursor: String?, confirmationStatus: String) = guarded { api ->
        api.readCashMaintenanceItems(planId, cursor, confirmationStatus = confirmationStatus).toDomain()
    }
    override suspend fun item(planId: String, itemId: String) = guarded { api -> api.readCashMaintenanceItem(planId, itemId).toDomain() }
    override suspend fun commit(command: ImportFrozenCommand) = guarded(write = true) { api ->
        api.commitCashMaintenance(command.planId, command.revision, command.idempotencyKey).toDomain()
    }
    override suspend fun resolve(command: ImportFrozenCommand) = guarded { api ->
        api.resolveCashMutation(command.planId, command.idempotencyKey).toDomain()
    }
    override suspend fun receiptByKey(key: String) = guarded { api ->
        api.readCashMutationReceiptByKey(key).toDomain()
    }
    private suspend fun <T> guarded(write: Boolean = false, action: suspend (FinanceApiClient) -> T): T = try {
        val bound = operations
        if (bound == null) action(api) else bound.run(write, action)
    }
    catch (error: CancellationException) { throw error }
    catch (error: Exception) { throw error.toDomainFailure() }
}
internal fun CashCurrentRecordDto.toDomain() = CashCurrentRecord(recordOrigin,
    entry?.let { CashPublicEntry(it.entryId, it.revision, it.fields.toStructuredObject(), it.manualFields, it.editableFields, it.supportsTransferEdit, it.originalNote, it.originalNoteToken) },
    transactionId, state, rowRevision, confirmationStatus, fields.toStructuredObject(), editableFields,
    issues.map { issue -> CashRecordIssue(issue.issueId, issue.revision, issue.code, issue.message, issue.fieldPath, issue.blockingScope, issue.nextAction,
        issue.allowedResolutions, issue.pendingFields.toStructuredObject(), issue.pendingSourcePayload?.toStructuredObject(),
        issue.candidates.map { CashIdentityCandidate(it.transactionId, it.rowRevision, it.state, it.display.toDomain()) }, issue.afterImportAction, issue.pendingSourcePayloadPresent) },
    relations.map { CashSavedRelation(it.relationId, it.kind, it.state, it.active, it.rowRevision, it.decisionGroupId) },
    projectionRef?.let { CashCurrentProjectionRef(it.transactionId, it.projectionId, it.attentionCount, it.projectionVersion) },
    componentChoices.map { CashAssociationComponentChoice(it.anchorComponentId, it.targetComponentId) }, unavailableReason)
internal fun CashMaintenancePlanDto.toDomain() = CashMaintenancePlan(planId, editContextId, planRevision, expiresAt, summary, itemCounts, canCommit,
    items.map(CashPlanItemDto::toDomain), pages.items, invalidatedChoices.map { ImportInvalidatedChoice(it.kind, it.reference, it.code) },
    additionalEffects?.map { CashAdditionalEffect(it.kind, it.reference, it.field) })
internal fun CashMaintenanceRequest.toDto() = CashMaintenanceInput(intent, transactionId, expectedRevision, patch.toJsonObject(), entryId, expectedEntryRevision,
    memberPatches.map { CashMemberPatchInput(it.transactionId, it.patch.toJsonObject()) },
    relationChoices.map { CashMaintenanceRelationInput(it.suggestionId, it.action, it.candidateId, it.commonFields?.toJsonObject(), it.inheritCommonFields) },
    issueResolutions?.map { CashIssueResolutionInput(it.issueId, it.revision, it.resolution, it.targetTransactionId, it.targetRevision) },
    editContextId, previousPlanId, expectedPlanRevision,
    relationAdditions.map { CashRelationAdditionInput(it.targetTransactionId, it.expectedTargetRevision, it.anchorComponentId,
        it.targetComponentId, it.kind, it.commonFields?.toJsonObject()) }, restoreNoteToken)

internal fun LocalCashSourceRecords.toDomain() = CashSourceEvidence(evidence.projectionVersion,
    evidence.projection.toDomain().copy(projectionVersion = evidence.projectionVersion), evidence.members.map { member ->
        member.toDomain(records.getValue(member.id), evidence.projection.projectionId, evidence.projectionVersion)
    })

private fun CashSourceMemberDto.toDomain(source: CashCurrentRecordDto, projectionId: String, version: Long): CashSourceMember {
    if (source.transactionId != id || source.rowRevision != rowRevision || source.projectionRef?.projectionId != projectionId ||
        source.projectionRef?.projectionVersion != version) throw ApiFailure("record_changed", 409)
    return CashSourceMember(id, occurredAt, amount, currency, counterparty, note, counterpartyAccount,
        account?.name ?: accountName, components.map { part -> CashSourceComponent(part.id, part.amount, part.currency, part.account?.name ?: part.accountName, part.label) },
        source.fields["source_payload"]?.toStructuredValue() as? StructuredObject,
        source.fields.toStructuredObject(), source.toDomain().relations)
}
