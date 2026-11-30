package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashImportAccountInput
import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.business.contracts.CashImportConfirmationStatus
import com.finance.tracker.business.contracts.CashImportPreviewInput
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.CashMutationResultDto
import com.finance.tracker.business.contracts.CashMutationResultPageDto
import com.finance.tracker.business.contracts.CashWriteSetResultDto
import com.finance.tracker.business.contracts.CashWriteSetTransactionResultDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.StoredCashImportFile
import com.finance.tracker.business.contracts.StoredCashImportSubmission
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.business.domain.cashWriteSetJson
import com.finance.tracker.business.domain.CashImportCaptureStagingApi
import com.finance.tracker.business.domain.CashImportReviewWorkspace
import com.finance.tracker.business.domain.page
import java.nio.charset.Charset
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(CashImportCaptureStagingApi::class)
class CashImportRecoveryEntryParityTest {
    @Test
    fun aConfirmedSizeRefusalCanRetireOnlyAfterASecondAuthoritativeReceiptRead() = runBlocking {
        val receipt = CashMutationReceiptDto("synthetic-receipt", operationKind = "cash_write_set", committed = true,
            createdAt = "2026-11-26T01:00:00Z", ledgerSeq = "2", writeSetResult = CashWriteSetResultDto(
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            ))
        for (duringLookup in listOf("missing", "unavailable", "committed")) {
            val attempt = StoredCashImportSubmission("historical-frozen-batch", "{}")
            val events = mutableListOf<String>()
            val host = object : ClientImportSubmissionHost<CashMutationReceiptDto> {
                override suspend fun current() = ClientImportSubmissionState.Pending(attempt)
                override suspend fun status(key: String): CashImportConfirmation? {
                    assertEquals(attempt.key, key)
                    events += "lookup"
                    return null
                }
                override suspend fun receipt(key: String): CashMutationReceiptDto? {
                    assertEquals(attempt.key, key)
                    events += "lookup"
                    return when (duringLookup) {
                        "unavailable" -> throw ClientNetworkUnavailable()
                        "committed" -> receipt
                        else -> null
                    }
                }
                override suspend fun submit(attempt: StoredCashImportSubmission): Nothing {
                    events += "submit"
                    throw ClientOperationFailure("payload_too_large", 413, commitState = "not_committed")
                }
                override suspend fun recordBaseRejection(attempt: StoredCashImportSubmission, reason: ClientOperationFailure) = error("Unused")
                override suspend fun rebase(attempt: StoredCashImportSubmission, reason: ClientOperationFailure) = error("Unused")
                override suspend fun discardRejectedAttempt(attempt: StoredCashImportSubmission, reason: ClientOperationFailure) {
                    events += "retire"
                }
                override suspend fun complete(attempt: StoredCashImportSubmission, receipt: CashMutationReceiptDto): CashMutationReceiptDto {
                    events += "complete"
                    return receipt
                }
            }
            if (duringLookup == "committed") {
                assertEquals(receipt, resumeCashImportSubmission(host))
                assertEquals(listOf("lookup", "submit", "lookup", "complete"), events)
            } else {
                val failure = assertFailsWith<ClientOperationFailure> { resumeCashImportSubmission(host) }
                if (duringLookup == "unavailable") {
                    assertEquals("unknown", failure.commitState)
                    assertEquals(listOf("lookup", "submit", "lookup"), events)
                } else {
                    assertEquals("not_committed", failure.commitState)
                    assertEquals(listOf("lookup", "submit", "lookup", "retire"), events)
                }
            }
        }
    }

    @Test
    fun aLaterUnreadableCaptureTakesPrecedenceOverInvalidFundingInAnEarlierFile() =
        lateUnreadableCapture(requireEarlyStaging = false)

    @Test
    fun terminalReviewStagesTheFirstCaptureBeforeReadingTheNextAndPreservesTheOldBatchOnFailure() =
        lateUnreadableCapture(requireEarlyStaging = true)

    private fun lateUnreadableCapture(requireEarlyStaging: Boolean) = runBlocking {
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(resource("cash-operation-snapshot.json").decodeToString())
        val workspace = WorkspaceDto(snapshot.workspaceId, "Synthetic", Role.EDITOR)
        val session = ClientStoredSession("test-token", SessionDto(UserDto("synthetic@example.test"), workspace.id, listOf(workspace)))
        val store = if (requireEarlyStaging) StagingMemoryStore(session) else MemoryStore(session)
        val transport = ClientHttp { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> ClientHttpResponse(200, """{"ledger_seq":"${snapshot.ledgerSeq}"}""")
                "/api/v1/ledger/snapshot" -> ClientHttpResponse(200, Json.encodeToString(snapshot))
                else -> error("Unexpected API call")
            }
        }
        val client = ClientSessionOperations(transport, store, { it }, { "2026-11-26T01:00:00Z" })
        val calendar = CashLedgerCalendar({ it == "UTC" }, { _, _ -> 0 }, { _, _ -> error("No dates requested") })
        var ids = 0
        val imports = ClientCashImportOperations(client, store, calendar, { "fixture-${++ids}" })
        val bytes = resource("alipay-01.csv")
        val prepared = imports.prepare(workspace.id, listOf("first", "second").map { ref ->
            CashImportFileSource(ref, "$ref.csv") { CashImportFileInput(ref, "$ref.csv", null, bytes) }
        })
        val refs = checkNotNull(store.batch).files
        val firstKey = refs.first().storageId
        val lateKey = refs.last().storageId
        val previous = checkNotNull(store.batch)
        val captureEvents = mutableListOf<String>()
        if (requireEarlyStaging) {
            store.reviewWorkspaceEnabled = true
            store.onCaptureRead = { captureEvents += it }
            for (stage in listOf("open", "write")) {
                store.failReviewStaging = stage
                val error = assertFailsWith<IllegalStateException> {
                    imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                        error("Failed staging must prevent rendering the review")
                    }
                }
                assertEquals("synthetic review staging failure", error.message)
                assertEquals(listOf(firstKey, lateKey), captureEvents)
                assertEquals(previous, store.batch)
                assertTrue(!store.hasReviewWorkspace)
                captureEvents.clear()
            }
            store.failReviewStaging = "cancel"
            assertFailsWith<CancellationException> {
                imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                    error("Cancelled staging must prevent rendering the review")
                }
            }
            assertEquals(listOf(firstKey), captureEvents)
            assertEquals(previous, store.batch)
            assertTrue(!store.hasReviewWorkspace)
            captureEvents.clear()
            store.failReviewStaging = "deny"
            val denied = assertFailsWith<ClientOperationFailure> {
                imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                    error("Authorization failure must prevent rendering the review")
                }
            }
            assertEquals(403, denied.status)
            assertEquals(listOf(firstKey), captureEvents)
            assertEquals(previous, store.batch)
            assertTrue(!store.hasReviewWorkspace)
            captureEvents.clear()
            store.failReviewStaging = "invariant"
            assertFailsWith<AssertionError> {
                imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                    error("Broken workspace invariants must prevent rendering the review")
                }
            }
            assertEquals(listOf(firstKey), captureEvents)
            assertEquals(previous, store.batch)
            assertTrue(!store.hasReviewWorkspace)
            store.failReviewStaging = null
            captureEvents.clear()
            store.onCaptureRead = null
        }
        val captured = Json.decodeFromString<StoredCashImportFile>(store.files.getValue(firstKey))
        val document = checkNotNull(captured.document)
        val captureMarker = "synthetic-first-capture-row"
        val invalid = document.copy(rows = document.rows.mapIndexed { index, row ->
            row.copy(fields = row.fields?.let { JsonObject(it + ("currency" to JsonPrimitive("invalid"))) },
                sourceExplanation = if (requireEarlyStaging && index == 0) JsonObject(row.sourceExplanation + ("marker" to JsonPrimitive(captureMarker)))
                    else row.sourceExplanation)
        })
        store.files[firstKey] = clientJson.encodeToString(captured.copy(document = invalid))
        val funding = assertFailsWith<IllegalArgumentException> { imports.resume(workspace.id, prepared.batchId) }
        assertEquals("funding_currency_invalid", funding.message)
        store.files.remove(lateKey)
        store.reviewWorkspaceEnabled = true
        store.onCaptureRead = { captureEvents += it }
        store.onLegacyWorkspaceOpen = { captureEvents += "legacy_open" }
        if (requireEarlyStaging) {
            store.onReviewBlockWritten = { if (captureMarker in it) captureEvents += captureMarker }
        }
        val state = assertFailsWith<ClientOperationFailure> {
            imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                error("An unreadable capture must prevent rendering the review")
            }
        }
        assertEquals("local_state_unreadable", state.code)
        assertEquals(previous, store.batch)
        if (!requireEarlyStaging) {
            assertEquals(listOf(firstKey, lateKey), captureEvents)
            assertTrue(!store.hasReviewWorkspace)
        } else {
            assertEquals(listOf(firstKey, captureMarker, lateKey), captureEvents)
            assertTrue(!store.hasReviewWorkspace)
            for (failure in listOf("open", "write")) {
                store.failReviewStaging = failure
                captureEvents.clear()
                val unreadable = assertFailsWith<ClientOperationFailure> {
                    imports.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, _, _ ->
                        error("An unreadable capture must prevent rendering the review")
                    }
                }
                assertEquals("local_state_unreadable", unreadable.code)
                assertEquals(listOf(firstKey, lateKey), captureEvents)
                assertEquals(previous, store.batch)
                assertTrue(!store.hasReviewWorkspace)
            }
        }
    }

    @Test
    fun directKotlinCallerResumesTheOriginalCashImportAfterResponseLoss() = runBlocking {
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(resource("cash-operation-snapshot.json").decodeToString())
        val workspace = WorkspaceDto(snapshot.workspaceId, "Synthetic", Role.EDITOR)
        val other = WorkspaceDto("other-workspace", "Other", Role.EDITOR)
        val session = ClientStoredSession("test-token",
            SessionDto(UserDto("synthetic@example.test"), workspace.id, listOf(workspace, other)))
        val store = StagingMemoryStore(session)
        val lines = resource("alipay-01.csv").toString(Charset.forName("GB18030")).split(Regex("\\r?\\n"))
        val bytes = (lines.take(7) + lines[9] + "").joinToString("\r\n").encodeToByteArray()

        var operationBody: String? = null
        var committed = false
        var posts = 0
        var ids = 0
        val planning = mutableListOf<String>()
        val receipt = CashMutationReceiptDto("synthetic-receipt", operationKind = "cash_write_set", committed = true,
            createdAt = "2026-11-26T01:00:00Z", status = "completed", summary = mapOf("created_posted" to 1L),
            ledgerSeq = "9007199254740996", writeSetResult = CashWriteSetResultDto(
                listOf(CashWriteSetTransactionResultDto("9007199254740992", "1", listOf("7100"))),
                emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            ))
        val item = CashMutationResultDto("1", "row", "row:0", "created", transactionId = "9007199254740992")
        val readPaths = mutableListOf<String>()
        var offline = false
        var liveSession = session.session
        var denyRead: Pair<String, SessionDto>? = null
        val transport = ClientHttp { call ->
            assertEquals(session.token, call.token)
            val path = call.path.substringBefore('?')
            readPaths += path
            if (offline) throw ClientNetworkUnavailable()
            denyRead?.let { (deniedPath, newSession) ->
                if (deniedPath == path) {
                    liveSession = newSession
                    return@ClientHttp ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                }
            }
            when (path) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(liveSession))
                "/api/v1/ledger/version" -> ClientHttpResponse(200, """{"ledger_seq":"${snapshot.ledgerSeq}"}""")
                "/api/v1/ledger/snapshot" -> ClientHttpResponse(200, Json.encodeToString(snapshot))
                "/api/v1/cash-import/write-set/receipt" -> {
                    assertEquals("batch-1", call.headers["Idempotency-Key"])
                    if (committed) ClientHttpResponse(200, cashWriteSetJson.encodeToString(receipt))
                    else ClientHttpResponse(404, """{"error":{"code":"receipt_not_found"}}""")
                }
                "/api/v1/cash-import/write-set/status", "/api/v1/cash-import/write-set/cancel" -> {
                    assertEquals(if (call.path.substringBefore('?').endsWith("/cancel")) "POST" else "GET", call.method)
                    assertEquals("batch-1", call.headers["Idempotency-Key"])
                    if (committed) ClientHttpResponse(200, Json.encodeToString(CashImportConfirmation("batch-1",
                        CashImportConfirmationStatus.COMMITTED, receipt.receiptId)))
                    else ClientHttpResponse(404, """{"error":{"code":"import_confirmation_not_found"}}""")
                }
                "/api/v1/cash-import/write-set" -> {
                    posts++
                    assertEquals("batch-1", call.headers["Idempotency-Key"])
                    assertTrue(store.checkpoints > 0)
                    operationBody = (call.body as ClientHttpBody.Json).text
                    assertEquals(operationBody, store.batch?.submission?.request)
                    committed = true
                    throw ClientNetworkUnavailable()
                }
                "/api/v1/cash-import/write-set/receipt/synthetic-receipt/rows" ->
                    ClientHttpResponse(200, Json.encodeToString(CashMutationResultPageDto(listOf(item), null, emptyList(), 9007199254740996L)))
                "/api/v1/cash-import/write-set/receipt/synthetic-receipt/relations" ->
                    ClientHttpResponse(200, Json.encodeToString(CashMutationResultPageDto(emptyList(), null, emptyList(), 9007199254740996L)))
                else -> error("Unexpected API call")
            }
        }

        fun operations(): ClientCashImportOperations {
            val client = ClientSessionOperations(transport, store, { it }, { "2026-11-26T01:00:00Z" })
            val calendar = CashLedgerCalendar({ it == "UTC" }, { _, _ -> 0 }, { _, _ -> error("No dates requested") })
            return ClientCashImportOperations(client, store, calendar, { "batch-${++ids}" }, progress = { planning += it })
        }

        val start = operations()
        val prepared = start.prepare(workspace.id, listOf(CashImportFileSource("fixture-file", "synthetic.csv") {
            CashImportFileInput("fixture-file", "synthetic.csv", null, bytes)
        }))
        val mappings = prepared.context.sourceAccounts.map { CashImportAccountInput(it.sourceAccountRef, "10", 1) }
        assertEquals(1, mappings.size)
        val review = start.mapAccounts(workspace.id, prepared.batchId, prepared.revision, mappings, "UTC")
        assertTrue(review.plan.canCommit)
        val originalBatch = checkNotNull(store.batch)
        val nextChoices = CashImportPreviewInput(originalBatch.revision, originalBatch.planId, mappings, emptyList(), emptyList())
        store.reviewWorkspaceEnabled = true
        store.failWorkspaceCleanup = true
        var rendered = false
        val cleanup = assertFailsWith<ClientOperationFailure> {
            start.reviewForOutput(workspace.id, prepared.batchId, "UTC", nextChoices) { id, output, seq ->
                assertEquals(workspace.id, id)
                assertEquals(snapshot.ledgerSeq, seq)
                assertTrue(output.canCommit)
                rendered = true
            }
        }
        assertTrue(rendered)
        assertEquals("not_committed", cleanup.commitState)
        assertEquals(originalBatch, store.batch)
        store.failWorkspaceCleanup = false
        val captureReads = mutableListOf<String>()
        var sourcePageReads = 0
        store.onCaptureRead = { captureReads += it }
        store.onReviewBlockRead = { if ("\"source_explanation\":" in it) sourcePageReads++ }
        assertEquals(review.plan, start.reviewForOutput(workspace.id, prepared.batchId, "UTC", null) { _, output, _ -> output })
        assertEquals(originalBatch.files.map { it.storageId }, captureReads)
        assertEquals(1, sourcePageReads)
        assertEquals(originalBatch.reviewed, store.batch?.reviewed)
        assertTrue(!store.hasReviewWorkspace)
        store.reviewWorkspaceEnabled = false
        planning.clear()
        val view = operations().reviewView(workspace.id, prepared.batchId, "UTC")
        val page = review.items(null, 20)
        assertEquals(page, view.items(null, 20))
        assertEquals(review.item(page.items.single().previewItemId), view.item(page.items.single().previewItemId))
        assertEquals(review.processing(null, 20), view.processing(null, 20))
        assertTrue("build_write_set" !in planning)
        assertEquals(review.plan.sessionRevision, store.batch?.revision)
        val failure = assertFailsWith<ClientOperationFailure> {
            start.confirm(workspace.id, prepared.batchId, review.plan.sessionRevision)
        }
        assertEquals("result_unknown", failure.code)
        assertEquals("unknown", failure.commitState)
        assertEquals(cashWriteSetJson.encodeToString(review.calculation.request), operationBody)

        val reopened = operations()
        val priorReads = store.batchReads
        val status = reopened.confirmationStatus(workspace.id, prepared.batchId)
        assertEquals(CashImportConfirmationStatus.COMMITTED, status.status)
        assertEquals("batch-1", status.operationId)
        assertEquals(priorReads, store.batchReads)
        readPaths.clear()
        val cancelled = reopened.cancelConfirmation(workspace.id, prepared.batchId)
        assertEquals(status, cancelled.operation)
        assertEquals(receipt, cancelled.receipt)
        assertEquals(priorReads, store.batchReads)
        assertEquals(1, readPaths.count { it == "/api/v1/cash-import/write-set/cancel" })
        store.useConfirmationIndex = false
        assertEquals(status, reopened.confirmationStatus(workspace.id, prepared.batchId))
        assertEquals(priorReads + 1, store.batchReads)
        readPaths.clear()
        val ledgerReadsBeforeRecovery = store.ledgerStateReads
        val frozen = checkNotNull(store.batch)
        store.batch = frozen.copy(submission = checkNotNull(frozen.submission).copy(
            key = "damaged/key", receipt = cashWriteSetJson.encodeToString(receipt),
        ))
        val invalidArchive = assertFailsWith<IllegalStateException> { reopened.resume(workspace.id, prepared.batchId) }
        assertEquals("cash_import_submission_identity_invalid", invalidArchive.message)
        assertEquals(null, store.batch?.result)
        store.batch = frozen
        readPaths.clear()
        val recovered = assertIs<ClientCashImportResume.Committed>(reopened.resume(workspace.id, prepared.batchId))
        assertEquals(listOf(
            "/api/v1/auth/session",
            "/api/v1/cash-import/write-set/status",
            "/api/v1/cash-import/write-set/receipt",
            "/api/v1/cash-import/write-set/receipt/synthetic-receipt/rows",
            "/api/v1/cash-import/write-set/receipt/synthetic-receipt/relations",
        ), readPaths)
        assertEquals(ledgerReadsBeforeRecovery, store.ledgerStateReads)
        assertEquals(receipt, recovered.result.authoritativeReceipt())
        assertEquals(listOf(item), recovered.result.page("row", 0, 50).items)
        assertEquals(1, posts)
        val initialReads = store.ledgerStateReads
        for (disconnected in listOf(false, true)) {
            offline = disconnected
            readPaths.clear()
            val archived = operations().result(workspace.id, prepared.batchId)
            assertEquals(receipt, archived.authoritativeReceipt())
            assertEquals(listOf(item), archived.page("row", 0, 50).items)
            assertEquals(listOf("/api/v1/auth/session"), readPaths)
            assertEquals(initialReads, store.ledgerStateReads)
            readPaths.clear()
            assertEquals(listOf(prepared.batchId), operations().batches(workspace.id).map { it.batchId })
            assertEquals(listOf("/api/v1/auth/session"), readPaths)
            assertEquals(initialReads, store.ledgerStateReads)
        }
        assertEquals(emptyMap(), store.files)
        offline = false
        for (path in listOf(
            "/api/v1/cash-import/write-set/status",
            "/api/v1/cash-import/write-set/receipt",
            "/api/v1/cash-import/write-set/receipt/synthetic-receipt/rows",
            "/api/v1/cash-import/write-set/receipt/synthetic-receipt/relations",
        )) {
            for (revoked in listOf(false, true)) {
                liveSession = session.session
                store.binding = session
                store.batch = frozen
                store.removedWorkspaces.clear()
                denyRead = path to liveSession.copy(activeWorkspaceId = other.id,
                    workspaces = if (revoked) listOf(other) else liveSession.workspaces)
                readPaths.clear()
                val denied = assertFailsWith<ClientOperationFailure> { reopened.resume(workspace.id, prepared.batchId) }
                assertEquals(if (revoked) "workspace_forbidden" else "workspace_conflict", denied.code, path)
                assertEquals(listOf(path, "/api/v1/auth/session"), readPaths.takeLast(2))
                assertEquals(if (revoked) setOf(workspace.id) else emptySet(), store.removedWorkspaces)
                assertEquals(!revoked, store.batch != null)
            }
        }
        assertEquals(1, posts)
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }

    private open class MemoryStore(var binding: ClientStoredSession) : ClientSessionStore, ClientCashImportStore {
        var checkpoints = 0
        var batch: ClientCashImportBatch? = null
        val files = mutableMapOf<String, String>()
        var state = ClientLedgerState()
        var ledgerStateReads = 0
        var batchReads = 0
        var useConfirmationIndex = true
        var reviewWorkspaceEnabled = false
        var failWorkspaceCleanup = false
        var failReviewStaging: String? = null
        private var workspaceBlocks: MutableList<String>? = null
        var onCaptureRead: ((String) -> Unit)? = null
        var onReviewBlockWritten: ((String) -> Unit)? = null
        var onReviewBlockRead: ((String) -> Unit)? = null
        var onLegacyWorkspaceOpen: (() -> Unit)? = null
        val hasReviewWorkspace: Boolean get() = workspaceBlocks != null
        val removedWorkspaces = mutableSetOf<String>()

        override suspend fun session(): ClientStoredSession = binding
        override suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean = error("Unused")
        override suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession): Boolean {
            if (previous.token != binding.token || previous.session != binding.session) return false
            previous.session.workspaces.filter { it.id !in session.session.workspaces.map(WorkspaceDto::id) }
                .forEach { forgetWorkspace(previous, it.id) }
            binding = session
            return true
        }

        override suspend fun ledgerState(session: ClientStoredSession, workspaceId: String): ClientLedgerState {
            ledgerStateReads++
            return state
        }
        override suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean {
            if (state.generation != expectedGeneration) return false
            state = ClientLedgerState(ledger.snapshot.ledgerSeq, ledger)
            return true
        }

        override suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String) {
            removedWorkspaces += workspaceId
            batch = null
            state = ClientLedgerState()
        }
        override suspend fun clear(session: ClientStoredSession): Unit = error("Unused")

        override suspend fun batches(session: ClientStoredSession, workspaceId: String): List<ClientCashImportListing> =
            listOfNotNull(batch?.listing())

        override suspend fun read(session: ClientStoredSession, workspaceId: String, batchId: String): ClientCashImportBatch? {
            batchReads++
            return batch?.takeIf { it.id == batchId }
        }

        override suspend fun pendingConfirmationKey(session: ClientStoredSession, workspaceId: String, batchId: String): String? =
            batch?.takeIf { useConfirmationIndex && it.id == batchId && it.result == null }?.submission?.key

        override suspend fun compareAndSave(
            session: ClientStoredSession, workspaceId: String, previous: ClientCashImportBatch?, batch: ClientCashImportBatch,
            file: ClientCapturedCashImportFile?, removedFileIds: List<String>,
        ): Boolean {
            if (this.batch != previous) return false
            file?.let { files[it.storageId] = it.payload }
            removedFileIds.forEach(files::remove)
            this.batch = batch
            return true
        }

        override suspend fun readFile(session: ClientStoredSession, workspaceId: String, batchId: String, storageId: String): String? {
            onCaptureRead?.invoke(storageId)
            return files[storageId]
        }

        override fun openReviewWorkspace(session: ClientStoredSession, workspaceId: String, batchId: String): CashImportReviewWorkspace? {
            onLegacyWorkspaceOpen?.invoke()
            return captureWorkset()?.also { it.completeCaptureRead() }
        }

        protected fun captureWorkset(): CashImportCaptureStaging? {
            if (!reviewWorkspaceEnabled) return null
            if (failReviewStaging == "open") throw CashImportCaptureStorageFailure(IllegalStateException("synthetic review staging failure"))
            workspaceBlocks = mutableListOf()
            return object : CashImportCaptureStaging {
                private var readingCaptures = true
                override fun write(text: String): Int {
                    if (failReviewStaging == "cancel") throw CancellationException("synthetic review cancellation")
                    if (failReviewStaging == "deny") throw ClientOperationFailure("workspace_forbidden", 403)
                    if (failReviewStaging == "invariant") throw AssertionError("synthetic workspace invariant")
                    if (failReviewStaging == "write") throw CashImportCaptureStorageFailure(IllegalStateException("synthetic review staging failure"))
                    val blocks = checkNotNull(workspaceBlocks)
                    val index = blocks.size
                    blocks += text
                    onReviewBlockWritten?.invoke(text)
                    return index
                }
                override fun read(block: Int): String {
                    check(!readingCaptures)
                    return checkNotNull(workspaceBlocks)[block].also { onReviewBlockRead?.invoke(it) }
                }
                override fun completeCaptureRead() { readingCaptures = false }
                override fun discardCaptureRead() { workspaceBlocks = null }
            }
        }

        override fun finishReviewWorkspace() {
            workspaceBlocks = null
            if (failWorkspaceCleanup) throw ClientOperationFailure("local_state_unreadable", commitState = "not_committed")
        }

        override suspend fun compareAndDelete(session: ClientStoredSession, workspaceId: String, previous: ClientCashImportBatch): Boolean =
            error("Unused")

        override suspend fun checkpoint() { checkpoints++ }
    }

    private class StagingMemoryStore(binding: ClientStoredSession) : MemoryStore(binding), ClientCashImportCaptureStagingStore {
        override fun openCaptureStaging(session: ClientStoredSession, workspaceId: String, batchId: String) = captureWorkset()
    }
}
