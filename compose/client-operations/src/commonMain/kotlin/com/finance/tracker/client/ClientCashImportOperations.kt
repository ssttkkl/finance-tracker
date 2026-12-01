package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashImportAccountInput
import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.business.contracts.CashImportConfirmationStatus
import com.finance.tracker.business.contracts.CashImportPreviewInput
import com.finance.tracker.business.contracts.CashImportPlanDto
import com.finance.tracker.business.contracts.CashImportSessionDto
import com.finance.tracker.business.contracts.CashPlanItemDetailDto
import com.finance.tracker.business.contracts.CashPlanItemPageDto
import com.finance.tracker.business.contracts.CashPlanProcessingPageDto
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.StoredCashImportSubmission
import com.finance.tracker.business.domain.buildLocalCashImportBusinessPlan
import com.finance.tracker.business.domain.freezeLocalCashImportPreviewPlan
import com.finance.tracker.business.domain.identifyCashImportPreview
import kotlin.time.Clock
import kotlin.time.Instant
import com.finance.tracker.business.domain.CashImportResultContent
import com.finance.tracker.business.domain.CashImportPlanError
import com.finance.tracker.business.domain.CashImportReviewWorkspace
import com.finance.tracker.business.domain.CASH_RULES_VERSION
import com.finance.tracker.business.contracts.CashWriteSetRequestDto
import com.finance.tracker.business.domain.LocalCashImportResultInput
import com.finance.tracker.business.domain.cashWriteSetJson
import com.finance.tracker.business.contracts.StoredCashImportFile
import com.finance.tracker.business.domain.CashStatementFormat
import com.finance.tracker.business.domain.LocalCashImportReview
import com.finance.tracker.business.domain.ParsedCashDocument
import com.finance.tracker.business.domain.StatementDocumentFailure
import com.finance.tracker.business.domain.decodeStoredCashImportFile
import com.finance.tracker.business.domain.toParsedImportFile
import com.finance.tracker.business.domain.LocalCashImportPreparation
import com.finance.tracker.business.domain.LocalCashImportFilePreparation
import com.finance.tracker.business.domain.normalizeLocalCashStatement
import com.finance.tracker.business.domain.parseCashStatementLocally
import com.finance.tracker.business.domain.readLocalCashCsvDocument
import com.finance.tracker.business.domain.readLocalCashXlsxDocument
import com.finance.tracker.business.domain.streamPrepareCashStatement
import com.finance.tracker.business.contracts.CashStatementDocument
import com.finance.tracker.business.domain.ParsedImportFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.Serializable

class CashImportFileInput(
    val ref: String,
    val name: String,
    val modifiedAtMillis: Long?,
    val bytes: ByteArray,
    val source: String? = null,
    val password: String? = null,
    val mediaType: String? = null,
)

class CashImportFileSource(val ref: String, val name: String, val read: suspend () -> CashImportFileInput)

@Serializable
data class ClientCashImportFileRef(val ref: String, val storageId: String)

class ClientCapturedCashImportFile private constructor(
    val storageId: String,
    private val body: String?,
    val pieces: List<String>?,
    val preparation: String?,
) {
    constructor(storageId: String, payload: String) : this(storageId, payload, null, null)
    internal constructor(storageId: String, pieces: List<String>, preparation: String?) : this(storageId, null, pieces, preparation)
    val payload: String get() = body ?: checkNotNull(pieces).joinToString("")
}

interface ClientFusedCashCaptureStore {
    fun readFusedPreparation(session: ClientStoredSession, workspace: String, batch: String, storageId: String, ordinal: Int): String?
}

private class SessionCashStatementParser(val session: ClientSessionOperations) : ClientStatementParser {
    override suspend fun parse(ledger: ClientLedgerRead, format: CashStatementFormat, file: CashImportFileInput) =
        session.parseStatement(ledger, format, file)
}

fun interface ClientStatementParser {
    suspend fun parse(ledger: ClientLedgerRead, format: CashStatementFormat, file: CashImportFileInput): ParsedCashDocument
}

interface ClientCashImportStore {
    suspend fun batches(session: ClientStoredSession, workspaceId: String): List<ClientCashImportListing>
    suspend fun read(session: ClientStoredSession, workspaceId: String, batchId: String): ClientCashImportBatch?
    suspend fun readPreview(session: ClientStoredSession, workspaceId: String, batchId: String): ClientCashImportBatch? =
        read(session, workspaceId, batchId)
    suspend fun pendingConfirmationKey(session: ClientStoredSession, workspaceId: String, batchId: String): String? = null
    suspend fun archivedConfirmation(session: ClientStoredSession, workspaceId: String, batchId: String): CashImportConfirmation? = null
    /** Save local read projections of the verified archive in the same transaction. */
    suspend fun rememberArchivedConfirmation(session: ClientStoredSession, workspaceId: String, archive: CashImportResultContent) {}
    /** Freezing an editable batch must atomically reject associated unresolved account commands. */
    suspend fun compareAndSave(
        session: ClientStoredSession,
        workspaceId: String,
        previous: ClientCashImportBatch?,
        batch: ClientCashImportBatch,
        file: ClientCapturedCashImportFile? = null,
        removedFileIds: List<String> = emptyList(),
    ): Boolean
    suspend fun readFile(session: ClientStoredSession, workspaceId: String, batchId: String, storageId: String): String?
    fun openReviewWorkspace(session: ClientStoredSession, workspaceId: String, batchId: String): CashImportReviewWorkspace? = null
    fun finishReviewWorkspace() {}
    /** The batch and file rows may be cleared only if they still match and no associated account write is unresolved. */
    suspend fun compareAndDelete(session: ClientStoredSession, workspaceId: String, previous: ClientCashImportBatch): Boolean
    /** Commit the stored operation before the first business HTTP request. */
    suspend fun checkpoint()
}

interface ClientAuthenticatedCashImportStore {
    suspend fun readAuthenticatedImport(
        session: ClientStoredSession, workspace: String, batchId: String,
    ): ClientAuthenticatedCashImport?

    suspend fun freezeAuthenticatedImport(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport,
    ): Boolean

    suspend fun saveAuthenticatedImportReceipt(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport, receipt: String,
    ): Boolean

    suspend fun archiveAuthenticatedImport(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport, result: String,
    ): Boolean
}

interface ClientAuthenticatedCashImportRequest : ClientHttpBody.AuthenticatedJson {
    fun discardBytes()
}

class ClientAuthenticatedCashImport(
    val metadata: ClientCashImportBatch,
    val rulesVersion: String,
    val operationKey: String,
    val resultInput: String?,
    val pending: Boolean,
    val receipt: String?,
    val request: ClientAuthenticatedCashImportRequest,
)

interface ClientCashImportDisplayStore {
    fun observeReviewLedgerVersion(session: ClientStoredSession, workspaceId: String, remoteLedgerSeq: String?): Long?

    suspend fun readReviewedDisplay(
        session: ClientStoredSession, workspaceId: String, batchId: String, remoteLedgerSeq: String?, minimumLedgerSeq: Long?,
    ): CashImportReviewView?

    fun beginReviewDisplay(
        session: ClientStoredSession, workspaceId: String, batch: ClientCashImportBatch, ledgerSeq: String,
    ): ClientCashImportDisplayPublication
}

interface ClientCashImportDisplayPublication {
    val previousEvaluation: Instant?
    val outdatedRules: Boolean

    fun stage(view: CashImportReviewView, workspace: CashImportReviewWorkspace?)

    suspend fun publish(update: ClientCashImportBatch?, evaluatedAt: Instant): Boolean
}

data class ClientCashImportCancellation(
    val operation: CashImportConfirmation,
    val receipt: CashMutationReceiptDto?,
)

@Serializable
data class ClientCashImportBatch(
    val id: String,
    val revision: Long,
    val files: List<ClientCashImportFileRef>,
    val planId: String? = null,
    val ledgerSeq: String? = null,
    val review: String? = null,
    val submission: StoredCashImportSubmission? = null,
    val result: String? = null,
    val attempt: Int = 0,
    val reviewed: ClientCashImportReviewedCommand? = null,
) {
    override fun toString(): String = "ClientCashImportBatch(id=$id, revision=$revision)"

    fun listing(): ClientCashImportListing = ClientCashImportListing(id, revision.toString(), when {
        result != null -> "committed"
        submission?.receipt != null -> "committed_details_pending"
        submission != null -> "result_pending"
        else -> "open"
    }, files.size)
}

@Serializable
data class ClientCashImportReviewedCommand(val rulesVersion: String, val request: String, val resultInput: String) {
    override fun toString(): String = "ClientCashImportReviewedCommand(rulesVersion=$rulesVersion)"
}

@Serializable
data class CashImportPreparedFile(
    val ref: String,
    val name: String,
    val status: String,
    val code: String?,
)

data class PreparedCashImport(
    val batchId: String, val revision: Long, val files: List<CashImportPreparedFile>, val context: CashImportSessionDto,
    val interruption: String? = null, val remainingFiles: List<String> = emptyList(),
)

@Serializable
data class ClientCashImportListing(
    @kotlinx.serialization.SerialName("batch_id") val batchId: String,
    val revision: String,
    val status: String,
    @kotlinx.serialization.SerialName("file_count") val fileCount: Int,
)

sealed interface ClientCashImportResume {
    data class Editable(val preparation: PreparedCashImport) : ClientCashImportResume
    data class Committed(val result: CashImportResultContent) : ClientCashImportResume
}

internal class EditableImportBatch(val scope: ClientImportWorkspace, val batch: ClientCashImportBatch) {
    val workspaceId: String get() = scope.id
}

class ClientCashImportOperations(
    private val session: ClientSessionOperations,
    private val store: ClientCashImportStore,
    private val calendar: CashLedgerCalendar,
    private val nextId: () -> String,
    private val remoteParser: ClientStatementParser = SessionCashStatementParser(session),
    private val progress: (String) -> Unit = {},
) {
    suspend fun batches(workspaceId: String?): List<ClientCashImportListing> {
        val (binding, workspace) = session.localImportWorkspace(workspaceId)
        val batches = store.batches(binding, workspace)
        session.requireCurrent(binding)
        return batches
    }

    suspend fun prepare(workspaceId: String?, files: List<CashImportFileSource>): PreparedCashImport {
        validateFiles(files)
        val ledger = preparationLedger(workspaceId)
        val batch = ClientCashImportBatch(nextId(), 1, emptyList())
        save(ledger.scope, null, batch)
        return appendFiles(ledger, batch, files)
    }

    private suspend fun preparationLedger(workspaceId: String?): ClientImportPreparationLedger =
        if (remoteParser is SessionCashStatementParser) session.importPreparationLedger(workspaceId)
        else ClientImportPreparationLedger(session.ledger(workspaceId), customParser = true)

    suspend fun addFiles(workspaceId: String?, batchId: String, revision: Long, files: List<CashImportFileSource>): PreparedCashImport {
        validateFiles(files)
        val ledger = preparationLedger(workspaceId)
        val batch = batch(ledger.scope.binding, ledger.scope.id, batchId)
        requireEditable(batch, revision)
        if (batch.files.size + files.size > 20 || files.any { file -> batch.files.any { it.ref == file.ref } })
            throw ClientOperationFailure("import_payload_invalid")
        return appendFiles(ledger, batch, files)
    }

    private fun validateFiles(files: List<CashImportFileSource>) {
        if (!validCashImportFileSelection(files.map { it.ref })) throw ClientOperationFailure("import_payload_invalid")
    }

    private suspend fun appendFiles(
        ledger: ClientImportPreparationLedger, original: ClientCashImportBatch, sources: List<CashImportFileSource>,
    ): PreparedCashImport {
        var batch = original
        val failures = mutableListOf<CashImportPreparedFile>()
        val fused = store as? ClientFusedCashCaptureStore
        for ((index, source) in sources.withIndex()) {
            val captured = try {
                val input = source.read().also { check(it.ref == source.ref) }
                capture(ledger, input, prepareRows = fused != null)
            } catch (failure: ClientNetworkUnavailable) {
                return prepared(ledger, batch).let {
                    it.copy(files = it.files + failures, interruption = "network_unavailable",
                        remainingFiles = sources.drop(index).map { pending -> pending.name })
                }
            } catch (failure: ClientOperationFailure) {
                if (failure.code == "online_required") return prepared(ledger, batch).let {
                    it.copy(files = it.files + failures, interruption = failure.code,
                        remainingFiles = sources.drop(index).map { pending -> pending.name })
                }
                if (failure.code !in setOf("import_file_read_failed", "import_file_too_large")) throw failure
                failures += CashImportPreparedFile(source.ref, source.name, "failed", failure.code)
                continue
            }
            val file = when (captured) {
                is AppendCapture.Original -> capturePayload(captured.value)
                is AppendCapture.Fused -> {
                    // A UTF-16 unit can need six bytes when escaped. Leave room for the contribution
                    // and its storage envelope before constructing an optional summary.
                    val summary = if (source.ref.length.toLong() + captured.filename.length <= 4 * 1024) {
                        captured.preparation.encode()?.let {
                            clientJson.encodeToString(StoredFilePreparation(
                                CashImportPreparedFile(source.ref, captured.filename, "parsed", null), it))
                        }
                    } else null
                    ClientCapturedCashImportFile(nextId(), captured.takePieces(), summary)
                }
            }
            val selection = changeCashImportFiles(batch.files, source.ref, CashImportFileEdit.ADD,
                ClientCashImportFileRef(source.ref, file.storageId), ClientCashImportFileRef::ref)
            val next = invalidateFileReview(batch, selection.selected, null)
            save(ledger.scope, batch, next, file)
            store.checkpoint()
            batch = next
        }
        val prepared = prepared(ledger, batch)
        return prepared.copy(files = prepared.files + failures)
    }

    suspend fun replaceFile(workspaceId: String?, batchId: String, revision: Long, source: CashImportFileSource): PreparedCashImport {
        val ledger = preparationLedger(workspaceId)
        val batch = batch(ledger.scope.binding, ledger.scope.id, batchId)
        requireEditable(batch, revision)
        val old = batch.files.singleOrNull { it.ref == source.ref } ?: throw ClientOperationFailure("file_not_found", 404)
        val capture = capture(ledger, source.read().also { check(it.ref == old.ref) }, prepareRows = false)
        val file = capturePayload((capture as AppendCapture.Original).value)
        val selection = changeCashImportFiles(batch.files, old.ref, CashImportFileEdit.REPLACE,
            ClientCashImportFileRef(old.ref, file.storageId), ClientCashImportFileRef::ref)
        val next = invalidateFileReview(batch, selection.selected, old.ref)
        save(ledger.scope, batch, next, file, listOf(old.storageId))
        return prepared(ledger, next)
    }

    suspend fun removeFile(workspaceId: String?, batchId: String, revision: Long, fileRef: String): PreparedCashImport {
        val ledger = preparationLedger(workspaceId)
        val batch = batch(ledger.scope.binding, ledger.scope.id, batchId)
        requireEditable(batch, revision)
        val selection = try { changeCashImportFiles(batch.files, fileRef, CashImportFileEdit.REMOVE, fileRef = ClientCashImportFileRef::ref) }
        catch (failure: CashImportPlanError) { throw ClientOperationFailure(failure.code, 404, failure) }
        val old = checkNotNull(selection.previous)
        val next = invalidateFileReview(batch, selection.selected, old.ref)
        save(ledger.scope, batch, next, removedFileIds = listOf(old.storageId))
        return prepared(ledger, next)
    }

    private fun invalidateFileReview(
        batch: ClientCashImportBatch, files: List<ClientCashImportFileRef>, obsoleteRef: String?,
    ): ClientCashImportBatch {
        val retained = batch.review?.let(LocalCashImportReview::decode)?.afterFilesChanged(setOfNotNull(obsoleteRef))
        return batch.copy(revision = nextRevision(batch), files = files, planId = null, ledgerSeq = null,
            review = retained?.encode(), reviewed = null)
    }

    private fun capturePayload(file: StoredCashImportFile): ClientCapturedCashImportFile =
        ClientCapturedCashImportFile(nextId(), clientJson.encodeToString(StoredCashImportFile.serializer(), file))

    internal suspend fun editable(workspace: String?, id: String, revision: Long): EditableImportBatch =
        editable(session.ledgerScope(workspace), id, revision)

    private suspend fun editable(scope: ClientImportWorkspace, id: String, revision: Long): EditableImportBatch {
        val batch = batch(scope.binding, scope.id, id)
        requireEditable(batch, revision)
        return EditableImportBatch(scope, batch)
    }

    suspend fun cancel(workspaceId: String?, batchId: String, revision: Long) =
        cancel(editable(workspaceId, batchId, revision))

    internal suspend fun cancel(editable: EditableImportBatch) {
        val binding = editable.scope.binding
        val batch = editable.batch
        session.requireCurrent(binding)
        cancelPreparedCashImport(batch.submission != null, batch.result != null) {
            if (!store.compareAndDelete(binding, editable.workspaceId, batch))
                throw ClientOperationFailure("plan_changed", 409)
        }
    }

    suspend fun mapAccounts(
        workspaceId: String?, batchId: String, revision: Long, choices: List<CashImportAccountInput>, timezone: String,
    ): CashImportReviewOperations.Review {
        val ledger = ledgerForReview(workspaceId)
        val batch = batch(ledger, batchId)
        requireEditable(batch, revision)
        val retained = choices(batch)
        val mappings = (retained.accountSelections + choices).associateBy { it.sourceAccountRef }.values.toList()
        return review(ledger, batch, timezone, retained.copy(accountSelections = mappings), captureDisplay = true)
    }

    private suspend fun ledgerForReview(workspaceId: String?): ClientLedgerRead =
        if (store is ClientCashImportDisplayStore) withReviewLedger(store, workspaceId, { _, _, _ -> null }, { it })
        else session.ledger(workspaceId)

    private suspend fun <T : Any> withReviewLedger(
        display: ClientCashImportDisplayStore, workspaceId: String?,
        cached: suspend (ClientImportWorkspace, String?, Long?) -> T?, read: suspend (ClientLedgerRead) -> T,
    ): T {
        var minimum: Long? = null
        return session.withVerifiedLedgerScope(workspaceId, { scope, seq ->
            val observed = display.observeReviewLedgerVersion(scope.binding, scope.id, seq)
            minimum = observed
            cached(scope, seq, observed)
        }, read, requiredRules = CASH_RULES_VERSION, knownMinimum = { minimum })
    }

    private fun requireEditable(batch: ClientCashImportBatch, revision: Long) {
        if (batch.revision != revision || batch.submission != null || batch.result != null)
            throw ClientOperationFailure("plan_changed", 409)
    }

    private fun nextRevision(batch: ClientCashImportBatch): Long {
        check(batch.revision < Long.MAX_VALUE) { "cash_import_revision_exhausted" }
        return batch.revision + 1
    }

    @Serializable
    private data class StoredFilePreparation(val file: CashImportPreparedFile, val contribution: String)

    private suspend fun prepared(ledger: ClientLedgerRead, batch: ClientCashImportBatch): PreparedCashImport =
        prepared(ClientImportPreparationLedger(ledger, customParser = false), batch)

    private suspend fun prepared(ledger: ClientImportPreparationLedger, batch: ClientCashImportBatch): PreparedCashImport {
        val items = mutableListOf<CashImportPreparedFile>()
        val preparation = LocalCashImportPreparation()
        val fused = store as? ClientFusedCashCaptureStore
        val workspace = ledger.scope.id
        for ((ordinal, ref) in batch.files.withIndex()) {
            val saved = fused?.readFusedPreparation(ledger.scope.binding, workspace, batch.id, ref.storageId, ordinal)?.let {
                try { clientJson.decodeFromString<StoredFilePreparation>(it) }
                catch (_: IllegalArgumentException) { null }
            }
            val summary = if (saved != null && saved.file.ref == ref.ref && saved.file.status == "parsed")
                LocalCashImportFilePreparation.decode(ref.ref, saved.contribution) else null
            if (summary != null && saved != null) {
                items += saved.file
                preparation.add(summary)
            } else {
                val file = loadFile(ledger.scope, batch, ref)
                items += CashImportPreparedFile(file.clientFileRef, file.filename, file.status, file.errorCode)
                preparation.add(file.toParsedImportFile())
            }
        }
        val context = preparation.build(batch.id, ledger.facts, batch.review?.let(LocalCashImportReview::decode))
            .copy(sessionRevision = batch.revision, lastPlanId = batch.planId)
        return PreparedCashImport(batch.id, batch.revision, items, context)
    }

    private suspend fun loadFile(scope: ClientImportWorkspace, batch: ClientCashImportBatch, ref: ClientCashImportFileRef): StoredCashImportFile {
        val value = store.readFile(scope.binding, scope.id, batch.id, ref.storageId)
            ?: throw ClientOperationFailure("local_state_unreadable")
        return decodeStoredCashImportFile(value).also {
            if (it.clientFileRef != ref.ref) throw ClientOperationFailure("local_state_unreadable")
        }
    }

    private suspend fun parsedFiles(ledger: ClientLedgerRead, batch: ClientCashImportBatch): List<ParsedImportFile> =
        batch.files.map { loadFile(ledger.importWorkspace, batch, it).toParsedImportFile() }

    suspend fun review(
        workspaceId: String?,
        batchId: String,
        timezone: String,
        updatedChoices: CashImportPreviewInput? = null,
    ): CashImportReviewOperations.Review {
        val ledger = ledgerForReview(workspaceId)
        return review(ledger, batch(ledger, batchId), timezone, updatedChoices, captureDisplay = true)
    }

    /** Convert a workspace-backed review into its terminal output while all blocks are available. */
    suspend fun <T> reviewForOutput(
        workspaceId: String?, batchId: String, timezone: String, updatedChoices: CashImportPreviewInput?,
        render: (String, CashImportPlanDto, String) -> T,
    ): T {
        val ledger = ledgerForReview(workspaceId)
        return reviewWithinWorkspace(ledger, batch(ledger, batchId), timezone, updatedChoices, true, captureDisplay = true) {
            render(it.workspaceId, it.plan, it.calculation.request.baseLedgerSeq)
        }
    }

    suspend fun reviewView(workspaceId: String?, batchId: String, timezone: String): CashImportReviewView {
        val ledger = session.ledger(workspaceId)
        val snapshot = ledger.ledger.snapshot
        session.requireCurrent(ledger.binding)
        val batch = store.readPreview(ledger.binding, snapshot.workspaceId, batchId)
            ?: throw ClientOperationFailure("batch_not_found", 404)
        session.requireCurrent(ledger.binding)
        val planId = batch.planId
        val reusable = batch.submission == null && batch.result == null && planId != null &&
            batch.ledgerSeq == snapshot.ledgerSeq && snapshot.rulesVersion == CASH_RULES_VERSION
        val previous = if (reusable) batch.review?.let(LocalCashImportReview::decode) else null
        if (planId == null || previous?.conclusion() == null) {
            return review(ledger, batch(ledger, batchId), timezone, updatedChoices = null).reads
        }
        calendar.validateImportZone(timezone)
        val frozenChoices = freezeCashImportChoices(previous.inputJson())
        val plan = buildLocalCashImportBusinessPlan(
            parsedFiles(ledger, batch), snapshot, frozenChoices, previous.previousPlan(), previous.recordIds(),
            requireActive = {}, now = Clock.System::now,
        )
        val reader = cashImportPlanReader(
            identifyCashImportPreview(freezeLocalCashImportPreviewPlan(plan), planId, batchId, batch.revision), calendar,
        )
        reader.validateReadable()
        session.requireCurrent(ledger.binding)
        return CashImportReviewView(reader)
    }

    suspend fun reviewItems(workspaceId: String?, batchId: String, timezone: String, cursor: String?,
        limit: Int, status: String): CashPlanItemPageDto =
        readReview(workspaceId, batchId, timezone) { it.items(cursor, limit, status) }

    suspend fun reviewItem(workspaceId: String?, batchId: String, timezone: String, id: String): CashPlanItemDetailDto =
        readReview(workspaceId, batchId, timezone) { it.item(id) }

    suspend fun reviewProcessing(workspaceId: String?, batchId: String, timezone: String, cursor: String?,
        limit: Int): CashPlanProcessingPageDto =
        readReview(workspaceId, batchId, timezone) { it.processing(cursor, limit) }

    private suspend fun <T : Any> readReview(
        workspaceId: String?, batchId: String, timezone: String, select: (CashImportReviewView) -> T,
    ): T {
        val displayStore = store as? ClientCashImportDisplayStore
            ?: return select(reviewView(workspaceId, batchId, timezone))
        return withReviewLedger(displayStore, workspaceId, { scope, seq, minimum ->
            displayStore.readReviewedDisplay(scope.binding, scope.id, batchId, seq, minimum)?.let { view ->
                calendar.validateImportZone(timezone)
                select(view)
            }
        }, { ledger ->
            reviewWithinWorkspace(ledger, batch(ledger, batchId), timezone, null, true, captureDisplay = true) { select(it.reads) }
        })
    }

    private suspend fun review(
        ledger: ClientLedgerRead, batch: ClientCashImportBatch,
        timezone: String, updatedChoices: CashImportPreviewInput?, captureDisplay: Boolean = false,
    ): CashImportReviewOperations.Review =
        reviewWithinWorkspace(ledger, batch, timezone, updatedChoices, false, captureDisplay) { it }

    private suspend fun <T> reviewWithinWorkspace(
        ledger: ClientLedgerRead, batch: ClientCashImportBatch,
        timezone: String, updatedChoices: CashImportPreviewInput?, useWorkspace: Boolean, captureDisplay: Boolean,
        render: (CashImportReviewOperations.Review) -> T,
    ): T {
        val snapshot = ledger.ledger.snapshot
        if (batch.submission != null || batch.result != null) throw ClientOperationFailure("plan_changed", 409)
        if (updatedChoices != null && (updatedChoices.expectedSessionRevision != batch.revision ||
                updatedChoices.previousPlanId != batch.planId)) throw ClientOperationFailure("plan_changed", 409)
        val retained = choices(batch)
        if (updatedChoices != null) {
            val previousSelections = retained.accountSelections.associateBy { it.sourceAccountRef }
            for (selection in updatedChoices.accountSelections) {
                if (selection == previousSelections[selection.sourceAccountRef]) continue
                val accountId = selection.accountId ?: continue
                val fact = cashAccountFact(snapshot.facts.accounts, accountId) ?: throw ClientOperationFailure("account_not_found", 404)
                val account = cashAccountSelection(fact, canWrite = false)
                if (!isSelectableCashAccount(account)) throw ClientOperationFailure("account_unavailable")
                if (account.accountRevision != selection.expectedAccountRevision) throw ClientOperationFailure("account_changed", 409)
            }
        }

        val display = (store as? ClientCashImportDisplayStore)?.takeIf { captureDisplay }?.beginReviewDisplay(
            ledger.binding, snapshot.workspaceId, batch, snapshot.ledgerSeq,
        )
        var reusable = updatedChoices == null && batch.planId != null && batch.ledgerSeq == snapshot.ledgerSeq &&
            (display == null || !display.outdatedRules && (batch.reviewed == null || batch.reviewed.rulesVersion == snapshot.rulesVersion))
        val evaluatedAt = display?.previousEvaluation?.takeIf { reusable } ?: Clock.System.now()
        var revision = if (reusable) batch.revision else nextRevision(batch)
        var planId = if (reusable) checkNotNull(batch.planId) else nextId()
        val previous = batch.review?.let(LocalCashImportReview::decode)
        progress("read_files")
        val files = parsedFiles(ledger, batch)
        val workspace = if (useWorkspace) store.openReviewWorkspace(ledger.binding, snapshot.workspaceId, batch.id) else null
        val operations = CashImportReviewOperations(snapshot.workspaceId, calendar)
        fun calculate(): CashImportReviewOperations.Review {
            val choices = (updatedChoices ?: retained).copy(expectedSessionRevision = revision, timezoneName = timezone)
            return operations.review(snapshot, batch.id, planId, revision, files, choices, previous,
                progress = { progress(it.name.lowercase()) }, requireActive = {}, workspace = workspace,
                evaluatedAt = display?.let { evaluatedAt })
        }
        var review = calculate()
        val priorConclusion = previous?.conclusion()
        if (display != null && reusable && display.previousEvaluation == null && priorConclusion != null &&
            priorConclusion != review.calculation.review.conclusion()) {
            reusable = false
            revision = nextRevision(batch)
            planId = nextId()
            review = calculate()
        }
        val publish = !reusable || (batch.reviewed == null && review.calculation.requestBody != null &&
            priorConclusion == review.calculation.review.conclusion())
        val reviewed = review.calculation.requestBody?.takeIf { publish }?.let { body ->
            ClientCashImportReviewedCommand(CASH_RULES_VERSION, body, review.resultInput().encode())
        }
        val rendered = render(review)
        val publishDisplay = display != null && (publish || display.previousEvaluation == null)
        if (publishDisplay) checkNotNull(display).stage(review.reads, workspace)
        if (workspace != null) store.finishReviewWorkspace()
        session.requireCurrent(ledger.binding)
        val next = if (publish) {
            progress("save_review")
            batch.copy(revision = revision, planId = planId, ledgerSeq = snapshot.ledgerSeq,
                review = review.calculation.review.encode(), reviewed = reviewed)
        } else null
        if (publishDisplay) {
            if (!checkNotNull(display).publish(next, evaluatedAt)) throw ClientOperationFailure("plan_changed", 409)
        } else if (next != null) save(ledger, batch, next)
        return rendered
    }

    private fun choices(batch: ClientCashImportBatch): CashImportPreviewInput {
        val input = batch.review?.let(LocalCashImportReview::decode)?.inputJson()
            ?: return CashImportPreviewInput(batch.revision, batch.planId, emptyList(), emptyList(), emptyList())
        val metadata = buildJsonObject {
            put("expected_session_revision", JsonPrimitive(batch.revision))
            put("previous_plan_id", batch.planId?.let(::JsonPrimitive) ?: JsonNull)
        }
        return clientJson.decodeFromJsonElement(CashImportPreviewInput.serializer(), JsonObject(input + metadata))
    }

    suspend fun confirm(workspaceId: String?, batchId: String, revision: Long): CashImportResultContent =
        completedImport(confirmOperation(workspaceId, batchId, revision, waitForReceipt = true))

    suspend fun acceptConfirmation(workspaceId: String?, batchId: String, revision: Long): ClientImportConfirmationOutcome<CashImportResultContent> =
        confirmOperation(workspaceId, batchId, revision, waitForReceipt = false)

    private suspend fun confirmOperation(workspaceId: String?, batchId: String, revision: Long,
        waitForReceipt: Boolean): ClientImportConfirmationOutcome<CashImportResultContent> {
        val ledger = session.ledger(workspaceId)
        val rawStore = store as? ClientAuthenticatedCashImportStore
        if (rawStore != null) {
            val scope = ledger.importWorkspace
            val authenticated = authenticatedBatch(rawStore, scope, batchId)
            if (authenticated != null) {
                val stored = authenticated.metadata
                if (stored.revision != revision || stored.planId == null) throw ClientOperationFailure("plan_changed", 409)
                session.requireOnlineWriter(ledger)
                if (authenticated.pending) {
                    return continueAuthenticatedImport(rawStore, scope, authenticated, waitForReceipt)
                }
                val snapshot = ledger.ledger.snapshot
                if (snapshot.rulesVersion != CASH_RULES_VERSION) throw ClientOperationFailure("rules_version_changed", 409,
                    commitState = "not_committed")
                if (authenticated.rulesVersion == snapshot.rulesVersion && stored.ledgerSeq == snapshot.ledgerSeq) {
                    if (!rawStore.freezeAuthenticatedImport(scope.binding, scope.id, authenticated))
                        throw ClientOperationFailure("plan_changed", 409)
                    store.checkpoint()
                    val pending = authenticatedBatch(rawStore, scope, batchId)
                    if (pending != null) return continueAuthenticatedImport(rawStore, scope, pending, waitForReceipt)
                    val durable = batch(ledger, batchId)
                    result(durable)?.let { return ClientImportConfirmationOutcome.Complete(it) }
                    return continueCashImportSubmission(finishHost(scope, durable), waitForReceipt)
                }
            }
        }
        val batch = batch(ledger, batchId)
        if (batch.revision != revision || batch.planId == null) throw ClientOperationFailure("plan_changed", 409)
        result(batch)?.let { return ClientImportConfirmationOutcome.Complete(it) }
        session.requireOnlineWriter(ledger)
        if (batch.submission != null) return continueCashImportSubmission(finishHost(ledger.importWorkspace, batch), waitForReceipt)
        val key = attemptKey(batch.id, batch.attempt)
        val snapshot = ledger.ledger.snapshot
        if (snapshot.rulesVersion != CASH_RULES_VERSION) throw ClientOperationFailure("rules_version_changed", 409,
            commitState = "not_committed")
        val reviewed = batch.reviewed?.takeIf {
            it.rulesVersion == snapshot.rulesVersion && batch.ledgerSeq == snapshot.ledgerSeq
        }
        val frozen = if (reviewed != null) {
            StoredCashImportSubmission(key, reviewed.request, resultInput = reviewed.resultInput)
        } else {
            val review = review(ledger, batch, "UTC", updatedChoices = null)
            val expected = checkNotNull(batch.review).let(LocalCashImportReview::decode)
            if (review.plan.sessionRevision != revision || !review.plan.canCommit ||
                expected.conclusion() != review.calculation.review.conclusion() ||
                ledger.ledger.snapshot.ledgerSeq != review.calculation.request.baseLedgerSeq)
                throw ClientOperationFailure("plan_changed", 409)
            freezeCashImportConfirmation(key, review.plan.canCommit, review.calculation.request, review.calculation.plan)
        }
        save(ledger, batch, batch.copy(submission = frozen, reviewed = null))
        store.checkpoint()
        val durable = batch(ledger, batchId)
        result(durable)?.let { return ClientImportConfirmationOutcome.Complete(it) }
        return continueCashImportSubmission(finishHost(ledger.importWorkspace, durable), waitForReceipt)
    }

    suspend fun resume(workspaceId: String?, batchId: String): ClientCashImportResume {
        var scope = session.localImportWorkspace(workspaceId)
        val rawStore = store as? ClientAuthenticatedCashImportStore
        if (rawStore != null) {
            val authenticated = authenticatedBatch(rawStore, scope, batchId)
            if (authenticated?.pending == true) {
                if (scope.offline && authenticated.receipt == null)
                    throw ClientOperationFailure("result_unknown", commitState = "unknown")
                return ClientCashImportResume.Committed(completedImport(
                    continueAuthenticatedImport(rawStore, scope, authenticated, waitForReceipt = true)))
            }
        }
        var batch = batch(scope.binding, scope.id, batchId)
        result(batch)?.let { return ClientCashImportResume.Committed(it) }
        if (batch.submission == null) {
            val ledger = session.refreshLedger(scope)
            scope = ledger.importWorkspace
            batch = batch(ledger, batchId)
            result(batch)?.let { return ClientCashImportResume.Committed(it) }
            if (batch.submission == null) return ClientCashImportResume.Editable(prepared(ledger, batch))
        }
        if (scope.offline && checkNotNull(batch.submission).receipt == null)
            throw ClientOperationFailure("result_unknown", commitState = "unknown")
        return ClientCashImportResume.Committed(resumeCashImportSubmission(finishHost(scope, batch)))
    }

    suspend fun result(workspaceId: String?, batchId: String): CashImportResultContent {
        val (binding, workspace) = session.localImportWorkspace(workspaceId)
        return savedResult(binding, workspace, batchId)
    }

    suspend fun <T : Any> result(
        workspaceId: String?, batchId: String,
        readArchived: suspend (ClientStoredSession, String) -> T?,
        render: (CashImportResultContent) -> T,
    ): T {
        val (binding, workspace) = session.localImportWorkspace(workspaceId)
        session.requireCurrent(binding)
        readArchived(binding, workspace)?.let {
            session.requireCurrent(binding)
            return it
        }
        return render(savedResult(binding, workspace, batchId))
    }

    private suspend fun savedResult(binding: ClientStoredSession, workspace: String, batchId: String): CashImportResultContent {
        val batch = batch(binding, workspace, batchId)
        return result(batch) ?: batch.submission?.receipt?.let { provisionalResult(batch) }
            ?: throw ClientOperationFailure("result_not_available")
    }

    suspend fun confirmationStatus(workspaceId: String?, batchId: String): CashImportConfirmation =
        observeConfirmation(workspaceId, batchId, cancel = false).operation

    suspend fun cancelConfirmation(workspaceId: String?, batchId: String): ClientCashImportCancellation =
        observeConfirmation(workspaceId, batchId, cancel = true)

    private suspend fun observeConfirmation(workspaceId: String?, batchId: String, cancel: Boolean): ClientCashImportCancellation {
        val (binding, workspace) = session.cashImportWorkspace(workspaceId)
        session.requireCurrent(binding)
        store.pendingConfirmationKey(binding, workspace, batchId)?.let { key ->
            return observePendingConfirmation(binding, workspace, key, cancel)
        }
        if (!cancel) store.archivedConfirmation(binding, workspace, batchId)?.let {
            session.requireCurrent(binding)
            return ClientCashImportCancellation(it, null)
        }
        val batch = batch(binding, workspace, batchId)
        val outcome = result(batch)
        val key = batch.submission?.key ?: attemptKey(batch.id, batch.attempt)
        if (outcome != null) {
            val receipt = outcome.authoritativeReceipt()
            val operation = CashImportConfirmation(outcome.submissionKey, CashImportConfirmationStatus.COMMITTED, receipt.receiptId)
            return ClientCashImportCancellation(operation, receipt.takeIf { cancel })
        }
        if (batch.submission == null) throw ClientOperationFailure("import_confirmation_not_found", 404)
        return observePendingConfirmation(binding, workspace, key, cancel)
    }

    private suspend fun observePendingConfirmation(
        binding: ClientStoredSession, workspace: String, key: String, cancel: Boolean,
    ): ClientCashImportCancellation {
        val operation = session.cashImportConfirmation(binding, workspace, key, cancel)
            ?: throw ClientOperationFailure("import_confirmation_not_found", 404)
        val receipt = if (cancel && operation.status == CashImportConfirmationStatus.COMMITTED)
            receiptForConfirmation(operation) { session.cashImportReceipt(binding, workspace, key) }
        else null
        return ClientCashImportCancellation(operation, receipt)
    }

    private suspend fun authenticatedBatch(
        raw: ClientAuthenticatedCashImportStore, scope: ClientImportWorkspace, batchId: String,
    ): ClientAuthenticatedCashImport? {
        session.requireCurrent(scope.binding)
        val stored = raw.readAuthenticatedImport(scope.binding, scope.id, batchId)
        session.requireCurrent(scope.binding)
        return stored
    }

    private suspend fun continueAuthenticatedImport(
        raw: ClientAuthenticatedCashImportStore, scope: ClientImportWorkspace, initial: ClientAuthenticatedCashImport,
        waitForReceipt: Boolean,
    ): ClientImportConfirmationOutcome<CashImportResultContent> = continueCashImportSubmission(
        object : FrozenImportHost<StoredCashImportSubmission?, CashImportResultContent> {
            private var fallback: ClientImportSubmissionHost<CashImportResultContent>? = null

            private suspend fun legacy() = fallback ?: finishHost(scope, batch(scope.binding, scope.id, initial.metadata.id))
                .also { fallback = it; initial.request.discardBytes() }

            private suspend fun materialize(attempt: FrozenImportAttempt<StoredCashImportSubmission?>): StoredCashImportSubmission =
                attempt.body ?: (legacy().current() as ClientImportSubmissionState.Pending).attempt

            override suspend fun current(): FrozenImportState<StoredCashImportSubmission?, CashImportResultContent> =
                when (val current = fallback?.current()) {
                    null -> FrozenImportState.Pending(FrozenImportAttempt(initial.operationKey, initial.receipt, false, null))
                    is ClientImportSubmissionState.Complete -> FrozenImportState.Complete(current.result)
                    is ClientImportSubmissionState.Pending -> with(current.attempt) {
                        FrozenImportState.Pending(FrozenImportAttempt(key, receipt, baseRejected, this))
                    }
                }

            override suspend fun receipt(key: String): CashMutationReceiptDto? {
                fallback?.let { return it.receipt(key) }
                progress("check_receipt")
                return session.cashImportReceipt(scope.binding, scope.id, key)
            }

            override suspend fun status(key: String): CashImportConfirmation? {
                fallback?.let { return it.status(key) }
                return session.cashImportConfirmation(scope, key)
            }

            override suspend fun submit(attempt: FrozenImportAttempt<StoredCashImportSubmission?>): CashImportConfirmation {
                fallback?.let { return it.submit(materialize(attempt)) }
                progress("submit_write_set")
                return session.submitCashImport(scope, attempt.key, initial.request)
            }

            override suspend fun recordBaseRejection(attempt: FrozenImportAttempt<StoredCashImportSubmission?>, reason: ClientOperationFailure) {
                legacy().recordBaseRejection(materialize(attempt), reason)
            }

            override suspend fun rebase(attempt: FrozenImportAttempt<StoredCashImportSubmission?>, reason: ClientOperationFailure): CashMutationReceiptDto? =
                legacy().rebase(materialize(attempt), reason)

            override suspend fun discardRejectedAttempt(attempt: FrozenImportAttempt<StoredCashImportSubmission?>, reason: ClientOperationFailure) {
                legacy().discardRejectedAttempt(materialize(attempt), reason)
            }

            override suspend fun complete(attempt: FrozenImportAttempt<StoredCashImportSubmission?>, receipt: CashMutationReceiptDto): CashImportResultContent =
                fallback?.let { it.complete(materialize(attempt), receipt) } ?: archiveAuthenticated(raw, scope, initial, receipt)

            override suspend fun awaitNextAttempt(attempt: Int) { fallback?.awaitNextAttempt(attempt) }
            override suspend fun awaitStatusPoll() { fallback?.let { it.awaitStatusPoll(); return }; kotlinx.coroutines.delay(500) }
            override suspend fun observeStatus(operation: CashImportConfirmation) { fallback?.observeStatus(operation) }
            override fun retriesExhausted(reason: ClientOperationFailure): Nothing = fallback?.retriesExhausted(reason) ?: throw reason
        }, waitForReceipt)

    private suspend fun archiveAuthenticated(
        raw: ClientAuthenticatedCashImportStore, scope: ClientImportWorkspace, initial: ClientAuthenticatedCashImport,
        receipt: CashMutationReceiptDto,
    ): CashImportResultContent {
        progress("read_result")
        val id = initial.metadata.id
        val receiptBody = cashWriteSetJson.encodeToString(receipt)
        if (initial.receipt != receiptBody) {
            session.requireCurrent(scope.binding)
            if (!raw.saveAuthenticatedImportReceipt(scope.binding, scope.id, initial, receiptBody))
                throw ClientOperationFailure("plan_changed", 409)
            store.checkpoint()
        }
        initial.request.discardBytes()
        val current = authenticatedBatch(raw, scope, id) ?: return checkNotNull(result(batch(scope.binding, scope.id, id)))
        current.request.discardBytes()
        val serverItems = archiveItems(scope, receipt.receiptId)
        val content = CashImportResultContent.assemble(id, current.operationKey, checkNotNull(current.receipt),
            LocalCashImportResultInput.decode(checkNotNull(current.resultInput)), serverItems)
        if (serverItems != null) {
            session.requireCurrent(scope.binding)
            if (!raw.archiveAuthenticatedImport(scope.binding, scope.id, current, content.encode()))
                throw ClientOperationFailure("plan_changed", 409)
            store.rememberArchivedConfirmation(scope.binding, scope.id, content)
        }
        return content
    }

    private fun finishHost(initialScope: ClientImportWorkspace, initialBatch: ClientCashImportBatch) =
        object : ClientImportSubmissionHost<CashImportResultContent> {
            private var scope = initialScope
            private var batch = initialBatch

            override suspend fun current(): ClientImportSubmissionState<CashImportResultContent> =
                result(batch)?.let { ClientImportSubmissionState.Complete(it) }
                    ?: ClientImportSubmissionState.Pending(batch.submission ?: throw ClientOperationFailure("plan_changed", 409))

            override suspend fun receipt(key: String): CashMutationReceiptDto? {
                progress("check_receipt")
                return session.cashImportReceipt(scope.binding, scope.id, key)
            }

            override suspend fun status(key: String): CashImportConfirmation? =
                session.cashImportConfirmation(scope, key)

            override suspend fun submit(attempt: StoredCashImportSubmission): CashImportConfirmation {
                progress("submit_write_set")
                return session.submitCashImport(scope, attempt.key, attempt.request)
            }

            override suspend fun recordBaseRejection(attempt: StoredCashImportSubmission, reason: ClientOperationFailure) {
                val closed = batch.copy(submission = attempt.copy(baseRejected = true))
                if (closed == batch) return
                save(scope, batch, closed)
                store.checkpoint()
                batch = closed
            }

            override suspend fun rebase(attempt: StoredCashImportSubmission, reason: ClientOperationFailure): CashMutationReceiptDto? {
                val ledger = session.refreshLedgerForRebase(scope)
                scope = ledger.importWorkspace
                batch = batch(ledger, batch.id)
                val rejected = attempt.copy(baseRejected = true)
                if (batch.submission != rejected) return null
                if (ledger.offline) throw reason
                val before = cashWriteSetJson.decodeFromString<CashWriteSetRequestDto>(attempt.request).baseLedgerSeq
                val snapshot = ledger.ledger.snapshot
                val nextAttempt = nextAttempt(batch.attempt)
                return try {
                    rebaseRejectedCashImport(before, snapshot.ledgerSeq, reason, { receipt(attempt.key) }, calculate = {
                        val original = checkNotNull(batch.review).let(LocalCashImportReview::decode)
                        encodeCashImportRequest(rebaseCashImportReview(parsedFiles(ledger, batch), snapshot, original) {})
                    }, retire = { replacement ->
                        val next = if (replacement == null) {
                            batch.copy(revision = nextRevision(batch), planId = null, ledgerSeq = null, submission = null, attempt = nextAttempt)
                        } else {
                            batch.copy(attempt = nextAttempt, submission = rejected.copy(
                                key = attemptKey(batch.id, nextAttempt), request = replacement,
                                baseRejected = false, transport = null,
                            ))
                        }
                        save(ledger, batch, next)
                        store.checkpoint()
                        batch = batch(ledger, batch.id)
                    })
                } catch (changed: CashImportPlanError) {
                    throw ClientOperationFailure(changed.code, 409, changed, "not_committed")
                }
            }

            override suspend fun discardRejectedAttempt(attempt: StoredCashImportSubmission, reason: ClientOperationFailure) {
                save(scope, batch, batch.copy(revision = nextRevision(batch), planId = null, ledgerSeq = null, submission = null,
                    attempt = nextAttempt(batch.attempt)))
                store.checkpoint()
            }

            override suspend fun complete(attempt: StoredCashImportSubmission, receipt: CashMutationReceiptDto) =
                archive(scope, batch, receipt)
        }

    private fun nextAttempt(attempt: Int): Int {
        check(attempt < Int.MAX_VALUE) { "cash_import_attempt_exhausted" }
        return attempt + 1
    }

    private fun attemptKey(id: String, attempt: Int): String = if (attempt == 0) id else "$id:attempt:$attempt"

    private suspend fun archive(scope: ClientImportWorkspace, batch: ClientCashImportBatch, receipt: CashMutationReceiptDto): CashImportResultContent {
        progress("read_result")
        val submission = checkNotNull(batch.submission)
        val receiptBody = cashWriteSetJson.encodeToString(receipt)
        val known = batch.copy(submission = submission.copy(receipt = receiptBody, baseRejected = false))
        if (batch != known) {
            save(scope, batch, known)
            store.checkpoint()
        }
        val current = batch(scope.binding, scope.id, batch.id)
        result(current)?.let { return it }
        val raw = checkNotNull(current.submission)
        val serverItems = archiveItems(scope, receipt.receiptId) ?: return provisionalResult(current)
        val content = CashImportResultContent.assemble(batch.id, raw.key, checkNotNull(raw.receipt),
            LocalCashImportResultInput.decode(checkNotNull(raw.resultInput)), serverItems)
        save(scope, current, current.copy(files = emptyList(), review = null, submission = null, result = content.encode()),
            removedFileIds = current.files.map { it.storageId })
        store.rememberArchivedConfirmation(scope.binding, scope.id, content)
        return content
    }

    private suspend fun archiveItems(scope: ClientImportWorkspace, receiptId: String) =
        try {
            session.cashImportResultItems(scope, receiptId)
        } catch (_: ClientNetworkUnavailable) {
            session.requireCurrent(scope.binding)
            null
        } catch (failure: ClientOperationFailure) {
            if (failure.status in setOf(401, 403) || failure.status == null && failure.code == "workspace_conflict")
                throw failure
            session.requireCurrent(scope.binding)
            null
        }

    private suspend fun batch(ledger: ClientLedgerRead, id: String): ClientCashImportBatch =
        batch(ledger.binding, ledger.ledger.snapshot.workspaceId, id)

    private suspend fun batch(binding: ClientStoredSession, workspace: String, id: String): ClientCashImportBatch {
        session.requireCurrent(binding)
        val batch = store.read(binding, workspace, id)
        session.requireCurrent(binding)
        return batch ?: throw ClientOperationFailure("batch_not_found", 404)
    }

    private fun provisionalResult(batch: ClientCashImportBatch): CashImportResultContent {
        val original = checkNotNull(batch.submission)
        return CashImportResultContent.assemble(batch.id, original.key, checkNotNull(original.receipt),
            LocalCashImportResultInput.decode(checkNotNull(original.resultInput)), null)
    }

    private fun result(batch: ClientCashImportBatch): CashImportResultContent? =
        batch.result?.let(CashImportResultContent::decode)

    private sealed interface AppendCapture {
        class Original(val value: StoredCashImportFile) : AppendCapture
        class Fused(val filename: String, pieces: List<String>, val preparation: LocalCashImportFilePreparation) : AppendCapture {
            private var parts: List<String>? = pieces
            fun takePieces(): List<String> = checkNotNull(parts).also { parts = null }
        }
    }

    private suspend fun capture(ledger: ClientImportPreparationLedger, source: CashImportFileInput, prepareRows: Boolean): AppendCapture {
        val file = CashImportFileInput(source.ref, source.name, source.modifiedAtMillis, source.bytes.copyOf(),
            source.source?.replace('-', '_'), source.password, source.mediaType)
        fun consumed(document: CashStatementDocument): AppendCapture {
            val captured = streamPrepareCashStatement(file.ref, file.name, file.mediaType, file.modifiedAtMillis,
                file.source, file.bytes, document)
            return if (captured == null) AppendCapture.Original(completeCashImportFile(file, normalizeLocalCashStatement(document)))
                else AppendCapture.Fused(file.name, captured.pieces, captured.preparation)
        }
        return routeCashImportFile(file, true, AppendCapture::Original, remote = { format ->
            if (ledger.scope.offline) throw ClientOperationFailure("online_required")
            try {
                if (prepareRows && format == CashStatementFormat.XLS && remoteParser is SessionCashStatementParser)
                    remoteParser.session.parseStatement(ledger.scope, format, file, ::consumed) { error("statement_xls_expected") }
                else {
                    val document = if (remoteParser is SessionCashStatementParser)
                        remoteParser.session.parseStatement(ledger.scope, format, file)
                    else remoteParser.parse(checkNotNull(ledger.customParserLedger), format, file)
                    AppendCapture.Original(completeCashImportFile(file, document))
                }
            } catch (failure: StatementDocumentFailure) {
                AppendCapture.Original(retainCashImportFileFailure(file, true, failure.code) ?: throw failure)
            } catch (failure: ClientOperationFailure) {
                AppendCapture.Original(retainCashImportFileFailure(file, true, failure.code, failure.status ?: 0) ?: throw failure)
            }
        }) { format ->
            when {
                prepareRows && format == CashStatementFormat.CSV -> consumed(readLocalCashCsvDocument(file.bytes, file.source))
                prepareRows && format == CashStatementFormat.XLSX -> consumed(readLocalCashXlsxDocument(file.bytes, file.source))
                else -> AppendCapture.Original(completeCashImportFile(file, parseCashStatementLocally(format, file.bytes, file.source)))
            }
        }
    }

    private suspend fun save(
        ledger: ClientLedgerRead, previous: ClientCashImportBatch?, batch: ClientCashImportBatch,
        file: ClientCapturedCashImportFile? = null, removedFileIds: List<String> = emptyList(),
    ) = save(ledger.importWorkspace, previous, batch, file, removedFileIds)

    private suspend fun save(
        scope: ClientImportWorkspace, previous: ClientCashImportBatch?, batch: ClientCashImportBatch,
        file: ClientCapturedCashImportFile? = null, removedFileIds: List<String> = emptyList(),
    ) {
        session.requireCurrent(scope.binding)
        if (!store.compareAndSave(scope.binding, scope.id, previous, batch, file, removedFileIds))
            throw ClientOperationFailure("plan_changed", 409)
    }
}
