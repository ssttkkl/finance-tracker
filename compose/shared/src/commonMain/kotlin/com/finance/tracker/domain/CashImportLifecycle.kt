package com.finance.tracker.domain

import com.finance.tracker.business.contracts.CashWriteSetResultDto

enum class ImportContextOrigin { REMOTE, LOCAL }
enum class ImportRowDecision { APPLY, KEEP_EXISTING, DEFER }
enum class ImportPairDecision { ACCEPT, DEFER, IGNORE }
enum class ImportResultKind { ROW, RELATION }
data class ImportFrozenCommand(val planId: String, val revision: Long, val idempotencyKey: String) {
    override fun toString(): String = "ImportFrozenCommand(<redacted>)"
}

/** The ledger has committed; only completion of this original local batch failed. */
internal class ImportCompletionFailure(
    val batchId: String,
    val knownReceipt: ImportReceipt,
    cause: Throwable,
) : Exception("import_completion_failed", cause)

/** The original rejected request has retired; this same batch needs a new review. */
internal class ImportReviewRequired(
    val batchId: String,
    val context: ImportContext?,
    val reason: DomainFailure,
) : Exception("import_review_required", reason)

data class ImportAccountTarget(val accountId: String?, val revision: Long?)
data class ImportAccountSelection(val sourceAccountRef: String, val target: ImportAccountTarget)
data class ImportRecordChoice(val rowRef: String, val action: ImportRowDecision, val patch: StructuredObject = StructuredObject(emptyMap()))
data class ImportPairChoice(val suggestionId: String, val action: ImportPairDecision, val candidateId: String? = null,
    val commonFields: StructuredObject? = null, val inheritCommonFields: Boolean? = null)
data class ImportEntryChoice(val editRef: String, val patch: StructuredObject)
data class ImportChoiceSet(
    val accountSelections: List<ImportAccountSelection> = emptyList(),
    val rows: List<ImportRecordChoice> = emptyList(),
    val relations: List<ImportPairChoice> = emptyList(),
    val entries: List<ImportEntryChoice> = emptyList(),
)
data class ImportIssue(
    val code: String, val message: String, val fieldPath: String?, val blockingScope: String,
    val nextAction: String, val afterImportAction: String? = null,
)
data class ImportContextFile(
    val fileRef: String, val clientFileRef: String, val displayName: String?,
    val sourceType: String?, val status: String,
    val recognizedRowCount: Int?, val issues: List<ImportIssue>, val canRetry: Boolean,
    val diagnostic: ImportDiagnostic? = null,
)
data class ImportSourceAccount(
    val sourceAccountRef: String, val sourceType: String, val displayName: String,
    val currencies: List<String>, val rowCount: Int, val suggestion: ImportAccountTarget?,
    val suggestionBasis: String, val selection: ImportAccountTarget?, val sessionLabel: String? = null,
    val sessionGroupRef: String? = null, val suggestedAccount: ImportAccount? = null,
)
data class ImportContext(
    val sessionId: String, val revision: Long?, val expiresAt: String?, val state: String,
    val files: List<ImportContextFile>, val sourceAccounts: List<ImportSourceAccount>,
    val lastChoices: ImportChoiceSet?, val lastPlanId: String?, val canPreview: Boolean, val receiptId: String?,
    val origin: ImportContextOrigin = ImportContextOrigin.REMOTE,
)

// 密码和平台文件句柄仅留在本次任务内存，不参与默认 data class 诊断输出。
class ImportUpload(
    val clientFileRef: String, val file: FileSource, val password: String? = null,
    val sourceHint: String? = null,
)
data class ImportLocalFileFailure(val clientFileRef: String, val code: String)
data class ImportUploadInterruption(val code: String, val status: Int, val receiptId: String?, val unprocessedFileRefs: List<String>, val diagnostic: ImportDiagnostic? = null)
data class ImportUploadBatch(val context: ImportContext?, val localFailures: List<ImportLocalFileFailure>, val interruption: ImportUploadInterruption?)

data class ImportMemberRef(val rowRef: String?, val transactionId: String?)
data class ImportDisplay(
    val occurredAt: String?, val amount: String?, val currency: String?, val counterparty: String?,
    val note: String?, val accounts: List<String>,
    val categoryId: String? = null, val counterpartyAccount: String? = null, val counterpartyAccountAttrs: List<String>? = null,
    val recordType: String? = null, val recordSubtype: String? = null,
)
data class ImportProjectedItem(
    val itemId: String, val confirmationStatus: String, val anticipatedState: String, val display: ImportDisplay,
    val statisticsEligible: Boolean, val members: List<ImportMemberRef>, val attentionReasons: List<ImportIssue>, val detailAvailable: Boolean,
    val fileRef: String? = null,
)
data class ImportPlanFile(
    val fileRef: String, val displayName: String?, val status: String, val recognizedRowCount: Int?,
    val issues: List<ImportIssue>, val code: String?, val canRetry: Boolean,
    val diagnostic: ImportDiagnostic? = null, val sourceType: String? = null,
)
data class ImportInvalidatedChoice(val kind: String, val reference: String, val code: String)
data class ImportPlan(
    val planId: String, val sessionId: String, val sessionRevision: Long, val expiresAt: String?,
    val summary: Map<String, Long>, val itemCounts: Map<String, Long>, val canCommit: Boolean,
    val items: List<ImportProjectedItem>, val files: List<ImportPlanFile>, val nextCursor: String?,
    val invalidatedChoices: List<ImportInvalidatedChoice>,
    val monthlySummaries: Map<String, List<CashMonthlySummary>> = emptyMap(),
)
data class ImportItemPage(
    val items: List<ImportProjectedItem>, val nextCursor: String?,
    val startIndex: Int? = null, val totalCount: Int? = null,
)
data class ImportProcessingDetail(
    val rowRef: String?, val transactionId: String?, val fileRef: String?, val plannedAction: String,
    val operationRef: String?, val duplicateOf: String?, val code: String?, val message: String?,
    val fieldPath: String?, val blockingScope: String?, val nextAction: String?,
)
data class ImportProcessingPage(val items: List<ImportProcessingDetail>, val nextCursor: String?)
data class ImportMemberDetail(
    val rowRef: String?, val transactionId: String?, val plannedAction: String, val fields: StructuredObject,
    val editableFields: List<String>, val allowedActions: List<String>, val rowRevision: Long?,
)
data class ImportFieldDiff(
    val rowRef: String?, val transactionId: String?, val field: String, val current: StructuredValue,
    val incoming: StructuredValue, val effective: StructuredValue, val resolution: String,
)
data class ImportPairRelation(val kind: String, val members: List<ImportMemberRef>)
data class ImportPairCandidate(val candidateId: String, val display: ImportDisplay?, val members: List<ImportMemberRef>, val code: String?,
    val relations: List<ImportPairRelation> = emptyList())
data class ImportSplitFieldDiff(val field: String, val current: StructuredValue, val restored: StructuredValue)
data class ImportPairOption(
    val suggestionId: String, val kind: String?, val action: String, val candidateId: String?,
    val candidates: List<ImportPairCandidate>, val members: List<ImportMemberRef>, val allowedActions: List<String>, val code: String?,
    val commonFieldConflicts: Map<String, List<StructuredValue>> = emptyMap(),
    val commonFields: StructuredObject? = null, val inheritCommonFields: Boolean? = null,
    val relationIds: List<String> = emptyList(), val splitFieldDiffs: List<ImportSplitFieldDiff> = emptyList(),
    val relations: List<ImportPairRelation> = emptyList(),
)
data class ImportPairEffect(val relationId: String, val kind: String, val effect: String, val members: List<ImportMemberRef>, val code: String?)
data class ImportEntryFields(val fields: StructuredObject, val editableFields: List<String>, val editRef: String? = null)
data class ImportItemDetail(
    val itemId: String, val members: List<ImportMemberDetail>, val fieldDiffs: List<ImportFieldDiff>,
    val issues: List<ImportIssue>, val relationChoices: List<ImportPairOption>, val relationEffects: List<ImportPairEffect>,
    val entry: ImportEntryFields? = null,
    val relationMembers: List<ImportMemberDetail> = emptyList(),
)
data class ImportAccountListItem(val id: String, val name: String, val type: String, val active: Boolean, val currencies: List<String>?)
data class ImportAccount(
    val accountId: String, val name: String, val type: String, val active: Boolean, val currencies: List<String>,
    val revision: Long, val deleted: Boolean, val capabilities: Map<String, Boolean>, val receiptId: String?, val committed: Boolean?,
)
data class ImportCommitOutcome(val hasNewFailures: Boolean, val hasBusinessWrites: Boolean, val reasonCodes: List<String>)
data class ImportReceipt(
    val receiptId: String, val planId: String?, val operationKind: String, val committed: Boolean,
    val createdAt: String, val status: String?, val summary: Map<String, Long>, val legacyByAccount: Map<String, Long>,
    val needsAttentionCount: Long?, val pendingItemCount: Long?, val projectionVersion: Long?,
    val retainedTransactionId: String?,
    val accountId: String?, val accountRevision: Long?, val account: ImportAccount?,
    val commitOutcome: ImportCommitOutcome? = null,
    val ledgerSeq: String? = null,
    val writeSetResult: CashWriteSetResultDto? = null,
    val pendingTransactionIds: List<String>? = null,
    val importSessionId: String? = null,
    val importSessionRevision: Long? = null,
)
internal fun ImportReceipt.pendingCashFilters() = CashFilters(
    confirmationStatus = "pending",
    hideZeroAmount = false,
    importReceiptId = receiptId.takeIf { importSessionId != null },
    importTransactionIds = pendingTransactionIds?.toSet()?.takeIf { importSessionId == null },
)

data class ImportResultItem(
    val resultId: String, val resultKind: String, val itemRef: String, val outcome: String, val code: String?,
    val message: String?, val operationRef: String?, val transactionId: String?, val relationId: String?, val accountId: String?,
)
data class ImportProjectionRef(val transactionId: String, val projectionId: String)
data class ImportResultPage(val items: List<ImportResultItem>, val nextAfter: String?, val projectionRefs: List<ImportProjectionRef>, val projectionVersion: Long)
data class ImportResolveResult(val status: String, val receipt: ImportReceipt?)
data class ImportCurrencyRequirement(val idempotencyKey: String, val accountId: String, val revision: Long, val currencies: List<String>)
data class ImportCurrencyRequirementResult(val accountId: String, val account: ImportAccount?, val failure: DomainFailure?)

enum class ImportWorkStage { PREPARING, SUBMITTING, RECHECKING, ARCHIVING, REFRESHING, VERIFYING }

interface CashImportPreparation {
    /**
     * Create an empty import session before any file is read. Implementations that
     * still create a session inside upload may return null; the caller then uses
     * the legacy upload path.
     */
    suspend fun createSession(): ImportContext? = null
    /** Upload into an already-created session. */
    suspend fun uploadToSession(sessionId: String, files: List<ImportUpload>, replacingFileRef: String? = null,
        onContext: suspend (ImportContext) -> Unit = {}): ImportUploadBatch =
        upload(files, context(sessionId), replacingFileRef, onContext)
    suspend fun upload(files: List<ImportUpload>, context: ImportContext? = null, replacingFileRef: String? = null, onContext: suspend (ImportContext) -> Unit = {}): ImportUploadBatch
    suspend fun context(sessionId: String): ImportContext
    suspend fun removeFile(sessionId: String, fileRef: String, revision: Long): ImportContext
    suspend fun cancel(sessionId: String): ImportContext
    suspend fun preview(sessionId: String, revision: Long, previousPlanId: String?, choices: ImportChoiceSet): ImportPlan
    suspend fun plan(planId: String): ImportPlan
    suspend fun items(planId: String, cursor: String? = null, limit: Int = 50, confirmationStatus: String = "all", startIndex: Int? = null): ImportItemPage
    suspend fun item(planId: String, itemId: String): ImportItemDetail
    suspend fun processing(planId: String, cursor: String? = null, limit: Int = 50): ImportProcessingPage
}

interface CashImportWorkflow : CashImportPreparation {
    val requiresResolutionBeforeRetry: Boolean get() = false
    /** Recover only this batch's encrypted request, or return its editable local preparation. */
    suspend fun resumeBatch(batchId: String, onCommitted: suspend (ImportReceipt) -> Unit): ImportContext =
        throw DomainFailure("import_recovery_invalid", 0, FailureCategory.RECOVERABLE)
    suspend fun resumeBatchWithStatus(batchId: String, onStatus: suspend (com.finance.tracker.business.contracts.CashImportConfirmation) -> Unit,
        onStage: suspend (ImportWorkStage) -> Unit = {},
        onCommitted: suspend (ImportReceipt) -> Unit): ImportContext = resumeBatch(batchId, onCommitted)
    suspend fun cancelConfirmation(batchId: String, operationId: String): com.finance.tracker.business.contracts.CashImportConfirmation =
        throw DomainFailure("import_cancel_not_recorded", 409, FailureCategory.RECOVERABLE)
    suspend fun finishCancelledConfirmation(batchId: String, key: String) = Unit
    suspend fun confirm(planId: String, revision: Long, idempotencyKey: String): ImportReceipt
    /** Delivery must finish before a local implementation releases its original recovery inputs. */
    suspend fun confirm(command: ImportFrozenCommand, onCommitted: suspend (ImportReceipt) -> Unit): ImportReceipt =
        confirm(command.planId, command.revision, command.idempotencyKey).also { onCommitted(it) }
    suspend fun confirmWithStatus(command: ImportFrozenCommand, onStatus: suspend (com.finance.tracker.business.contracts.CashImportConfirmation) -> Unit,
        onStage: suspend (ImportWorkStage) -> Unit = {},
        onCommitted: suspend (ImportReceipt) -> Unit): ImportReceipt = confirm(command, onCommitted)
    suspend fun receipt(receiptId: String): ImportReceipt
    suspend fun restoreReceipt(receiptId: String, onCommitted: suspend (ImportReceipt) -> Unit) {
        onCommitted(receipt(receiptId))
    }
    /** Continue local cleanup only when this batch already has a durable positive receipt. */
    suspend fun restoreCommittedBatch(batchId: String, onCommitted: suspend (ImportReceipt) -> Unit) {}
    suspend fun receiptByKey(key: String): ImportReceipt
    suspend fun results(receiptId: String, kind: ImportResultKind, after: String = "0", limit: Int = 50): ImportResultPage
    suspend fun resolve(planId: String, idempotencyKey: String): ImportResolveResult
    suspend fun resolve(command: ImportFrozenCommand, onCommitted: suspend (ImportReceipt) -> Unit): ImportResolveResult =
        resolve(command.planId, command.idempotencyKey).also { result ->
            if (result.status == "committed") result.receipt?.let { onCommitted(it) }
        }
    suspend fun resolveInSession(sessionId: String, command: ImportFrozenCommand,
        onCommitted: suspend (ImportReceipt) -> Unit): ImportResolveResult = resolve(command, onCommitted)
    suspend fun confirmInSession(sessionId: String, command: ImportFrozenCommand,
        onStatus: suspend (com.finance.tracker.business.contracts.CashImportConfirmation) -> Unit,
        onStage: suspend (ImportWorkStage) -> Unit, onCommitted: suspend (ImportReceipt) -> Unit): ImportReceipt =
        confirmWithStatus(command, onStatus, onStage, onCommitted)
}

interface CashImportLifecycleRepository : CashImportWorkflow {
    /** Bind an application's task instance to the authenticated identity and workspace. */
    fun forSession(session: Session): CashImportLifecycleRepository = this
    suspend fun accountReceiptByKey(key: String): ImportReceipt = receiptByKey(key)
    suspend fun accounts(): List<ImportAccountListItem>
    suspend fun refreshAccounts(): List<ImportAccountListItem> = accounts()
    suspend fun selectionAccount(accountId: String): ImportAccount = account(accountId)
    suspend fun account(accountId: String): ImportAccount
    suspend fun createAccount(name: String, type: String, currencies: List<String>, idempotencyKey: String): ImportAccount
    suspend fun updateAccount(accountId: String, revision: Long, patch: StructuredObject, idempotencyKey: String): ImportAccount
    suspend fun ensureAccountCurrencies(requirements: List<ImportCurrencyRequirement>): List<ImportCurrencyRequirementResult>
    suspend fun deleteAccount(accountId: String, revision: Long, idempotencyKey: String): ImportAccount
}
