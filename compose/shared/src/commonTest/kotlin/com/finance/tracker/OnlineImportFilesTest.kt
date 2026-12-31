package com.finance.tracker

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.contracts.CashMonthlySummaryDto
import com.finance.tracker.core.*
import com.finance.tracker.presentation.CashImportTaskViewModel
import com.finance.tracker.presentation.ImportSubmissionState
import com.finance.tracker.presentation.retrySource
import com.finance.tracker.presentation.reviewAmount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.first
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.serialization.json.Json
import kotlin.test.*

class OnlineImportFilesTest {
    private lateinit var root: FinanceApiClient
    private var token = "original"
    private val view = OnlineImportContextDto("session", 2, "expires", "open",
        listOf(OnlineImportFileDto("saved", "f1", "icbc", 1, "ready", null)), emptyList(), false, null, emptyList(), emptyList())
    private val empty = view.copy(sessionRevision = 1, files = emptyList())

    @Test
    fun unrecognizedChannelCanBeRetriedWithoutAPlan() {
        val failed = view.copy(files = listOf(OnlineImportFileDto("saved", "f1", null, 0, "failed", "import_channel_unrecognized")))
        val context = com.finance.tracker.client.validateOnlineImportContext("session", failed).toOnlineImportContext(emptyMap())
        val file = context.files.single()
        assertFalse(context.canPreview)
        assertTrue(file.canRetry)
        assertEquals("import_channel_unrecognized", file.issues.single().code)
        assertEquals("reselect_file", file.issues.single().nextAction)
        val old = File()
        val cached = mapOf(file.clientFileRef to old)
        assertNull(file.retrySource(cached))
        assertNull(file.retrySource(cached, ImportLocalFileFailure(file.clientFileRef, "import_file_too_large")))
        assertSame(old, file.retrySource(cached, ImportLocalFileFailure(file.clientFileRef, "import_internal_error")))
        for (code in listOf("import_password_required", "import_password_invalid")) {
            val blocked = failed.copy(files = listOf(failed.files.single().copy(status = "password_required", issueCode = code)))
            val locked = com.finance.tracker.client.validateOnlineImportContext("session", blocked).toOnlineImportContext(emptyMap()).files.single()
            assertSame(old, locked.retrySource(cached))
            assertNull(locked.retrySource(emptyMap()))
        }
    }

    private class File(
        override val name: String = "private-path/secret.PDF",
        override val size: Long = 4L,
        private val readAction: () -> Unit = {},
    ) : BoundedFileSource {
        override val mediaType: String? = null
        override val lastModifiedAtMillis = 1700000000123L
        override suspend fun read(): ByteArray = error("unbounded")
        override suspend fun readBounded(maxBytes: Int): ByteArray {
            assertEquals(100 * 1024 * 1024, maxBytes)
            readAction()
            return byteArrayOf(1, 2, 3, -1)
        }
    }

    private fun api(handler: MockRequestHandler): FinanceApiClient {
        val origin = "https://api.example.test"
        root = FinanceApiClient({ origin }, object : TokenStore {
            override suspend fun get() = token
            override suspend fun set(value: String) { token = value }
            override suspend fun clear() { token = "" }
        }, MockEngine(handler))
        return root.boundTo(ApiCredentialSnapshot(token, origin), "workspace", "a@example.test")
    }

    private fun prepare(api: FinanceApiClient): CashImportPreparation =
        OnlineImportPreparation(object : CashBusinessOperations {
            override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T =
                action(api)
        }) { "UTC" }

    @Test fun uploadRejectsInvalidMetadataAndBoundedReadFailuresBeforeSending() = runTest {
        val client = api { error("unexpected upload") }
        val blocked = File { error("unexpected file read") }
        try {
            for ((input, code) in listOf(
                CashImportUploadInput("bad?", blocked) to "import_payload_invalid",
                CashImportUploadInput("f", blocked, "x".repeat(1025)) to "import_payload_invalid",
                CashImportUploadInput("f", File("bill.exe") { error("unsupported file") }) to "import_file_unsupported_type",
                CashImportUploadInput("f", File(size = 100L * 1024 * 1024 + 1) { error("oversize file") }) to "import_file_too_large",
                CashImportUploadInput("f", File { throw FileReadLimitExceeded() }) to "import_file_too_large",
            )) {
                assertEquals(code, assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(empty, input) }.code)
            }
            assertFailsWith<CancellationException> {
                client.uploadOnlineImportFile(empty, CashImportUploadInput("f", File { throw CancellationException() }))
            }
        } finally { root.close() }
    }

    @Test fun preparationKeepsGoodFilesOnLocalAndNetworkFailure() = runTest {
        var sent = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "batches" -> respond("""{"batch_id":"session","status":"created"}""")
                "context" -> respond(wire.encodeToString(empty))
                "files" -> if (++sent == 1) respond(wire.encodeToString(view)) else throw kotlinx.io.IOException("offline")
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val session = task.createSession()
            val accepted = mutableListOf(session)
            val batch = task.upload(listOf(
                ImportUpload("bad",File { throw kotlinx.io.IOException("read") }),
                ImportUpload("f1",File()), ImportUpload("f2",File()), ImportUpload("f3",File())
            ), session) { accepted += it }
            assertEquals(listOf(1L,2L),accepted.mapNotNull { it.revision })
            assertEquals("secret.PDF",batch.context!!.files.single().displayName)
            assertEquals("bad",batch.localFailures.single().clientFileRef)
            assertEquals("import_file_read_failed",batch.localFailures.single().code)
            assertEquals("network_unavailable",batch.interruption?.code)
            assertEquals(listOf("f2","f3"),batch.interruption?.unprocessedFileRefs)
            assertEquals(2,sent)
        } finally { root.close() }
    }

    @Test fun closingAnotherSessionDoesNotInvalidateCreation() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(empty))
                "batches" -> {
                    waiting.complete(Unit)
                    release.await()
                    respond("""{"batch_id":"session","status":"created"}""")
                }
                "cancel" -> respond(wire.encodeToString(ClosedImportDto("old",4,"closed")))
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val creating = async { task.createSession() }
            waiting.await()
            assertEquals("cancelled",task.cancel("old").state)
            release.complete(Unit)
            assertEquals("session",creating.await()?.sessionId)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun cancellingWhileRestoringReleasesTheClosedSession() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(if (++count == 1) empty else empty.copy(sessionId="next")))
                "cancel" -> {
                    waiting.complete(Unit)
                    release.await()
                    respond(wire.encodeToString(ClosedImportDto("session",4,"closed")))
                }
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val closing = async { task.cancel("session") }
            waiting.await()
            task.context("session")
            release.complete(Unit)
            assertEquals("cancelled",closing.await().state)
            assertEquals("next",task.context("next").sessionId)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun interruptedUploadReturnsConcurrentSuccess() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(empty))
                "files" -> if (++count == 1) {
                    waiting.complete(Unit)
                    release.await()
                    throw kotlinx.io.IOException("offline")
                } else respond(wire.encodeToString(view))
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val failed = async { task.upload(listOf(ImportUpload("bad",File())), view.toOnlineImportContext(emptyMap())) }
            waiting.await()
            val success = task.upload(listOf(ImportUpload("f1",File())), view.toOnlineImportContext(emptyMap()))
            release.complete(Unit)
            assertEquals(success.context,failed.await().context)
            assertEquals(listOf("bad"),failed.await().interruption?.unprocessedFileRefs)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun latePageDoesNotSurviveCancellation() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(ready.copy(lastPlanId="new")))
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> {
                    waiting.complete(Unit)
                    release.await()
                    respond(wire.encodeToString(page))
                }
                "cancel" -> respond(wire.encodeToString(ClosedImportDto("session",4,"closed")))
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            task.context("session")
            task.plan("new")
            val result = async { runCatching { task.items("new") } }
            waiting.await()
            assertEquals("cancelled",task.cancel("session").state)
            release.complete(Unit)
            assertTrue(result.await().isFailure)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun slowerCreationCannotReplaceTheNewSession() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "batches" -> {
                    val id = if (++count == 1) { waiting.complete(Unit); release.await(); "old" } else "session"
                    respond("""{"batch_id":"$id","status":"created"}""")
                }
                "context" -> {
                    val id = if ("old" in request.body.toByteArray().decodeToString()) "old" else "session"
                    respond(wire.encodeToString(empty.copy(sessionId=id)))
                }
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val old = async { runCatching { task.createSession() } }
            waiting.await()
            assertEquals("session", task.createSession().sessionId)
            release.complete(Unit)
            assertTrue(old.await().isFailure)
            assertEquals("session",task.context("session").sessionId)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun failedRestoreDoesNotBindAnotherTask() = runTest {
        var calls = 0
        val client = api {
            if (++calls == 1) respond("""{"error":{"code":"import_batch_not_found"}}""", HttpStatusCode.NotFound)
            else respond(wire.encodeToString(empty))
        }
        try {
            val task = prepare(client)
            assertFailsWith<DomainFailure> { task.context("gone") }
            assertEquals("session",task.context("session").sessionId)
        } finally { root.close() }
    }

    @Test fun refreshedReplacementDoesNotShowOldFileNameWhenResponseWasLost() = runTest {
        var current = empty
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(current))
                "files" -> if (current.files.isEmpty()) {
                    current = view
                    respond(wire.encodeToString(current))
                } else {
                    current = view.copy(sessionRevision = 3, files = listOf(view.files.single().copy(fileRef = "replacement")))
                    respond("""{"error":{"code":"import_internal_error"}}""", HttpStatusCode.ServiceUnavailable)
                }
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val first = task.upload(listOf(ImportUpload("f1", File("A.csv"))), empty.toOnlineImportContext(emptyMap())).context!!
            assertEquals("A.csv", task.context("session").files.single().displayName)
            val interrupted = task.upload(listOf(ImportUpload("f1", File("B.csv"))), first, "saved")
            assertNotNull(interrupted.interruption)
            val refreshed = task.context("session").files.single()
            assertEquals("replacement", refreshed.fileRef)
            assertNull(refreshed.displayName)
        } finally { root.close() }
    }

    @Test fun lateFileResponseCannotRevertNewerContext() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        var contextReads = 0
        val both = view.copy(sessionRevision=3, files=view.files + OnlineImportFileDto("other","f2","icbc",1, "ready", null))
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> {
                    contextReads++
                    respond(wire.encodeToString(if (count < 2) empty else both))
                }
                "files" -> if (++count == 1) {
                    firstStarted.complete(Unit)
                    release.await()
                    respond(wire.encodeToString(view))
                } else respond(wire.encodeToString(both))
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val revisions = mutableListOf<Long?>()
            val first = async { task.upload(listOf(ImportUpload("f1",File())), view.toOnlineImportContext(emptyMap())) { revisions += it.revision } }
            firstStarted.await()
            task.upload(listOf(ImportUpload("f2",File())), view.toOnlineImportContext(emptyMap())) { revisions += it.revision }
            release.complete(Unit)
            val final = first.await().context!!
            assertEquals(listOf<Long?>(3L,3L),revisions)
            assertEquals(listOf("secret.PDF","secret.PDF"),final.files.map { it.displayName })
            assertTrue(contextReads <= 3)
        } finally { release.complete(Unit); root.close() }
    }

    @Test fun preparationReopensOnlyTheCurrentPlanAndSendsExplicitClears() = runTest {
        var latest = ready
        var published = 0
        var itemReads = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(latest))
                "plans" -> {
                    published++
                    val sent = wire.decodeFromString<CreateOnlinePlanDto>(request.body.toByteArray().decodeToString())
                    assertEquals(emptyList(),sent.rowChoices)
                    assertEquals(emptyList(),sent.entryChoices)
                    latest = ready.copy(lastPlanId="new",sessionRevision=3)
                    respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                }
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> {
                    itemReads++
                    respond(wire.encodeToString(page))
                }
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            val info = task.context("session")
            assertEquals("plan_changed",assertFailsWith<DomainFailure> {
                task.preview(info.sessionId,1,"prior",choices)
            }.code)
            val created = task.preview(info.sessionId,2,"prior",choices)
            assertEquals(1,published)
            assertTrue(created.canCommit)
            assertEquals("ready", info.files.single().status)
            assertEquals(created,task.plan("new"))
            assertEquals(0, itemReads)
            assertTrue(created.items.isEmpty())
            assertEquals(1,task.items("new", limit = 20, confirmationStatus = "pending", startIndex = 0).items.size)
            assertEquals(1, itemReads)
            assertFailsWith<DomainFailure> { task.plan("prior") }
            val recovered = prepare(client)
            recovered.context("session")
            assertEquals(created,recovered.plan("new"))
            token = "changed"
            assertFailsWith<kotlinx.coroutines.CancellationException> { recovered.items("new") }
        } finally { root.close() }
    }

    private val ready = view.copy(canPreview = true, lastPlanId = "prior",
        files = listOf(view.files.single().copy(recognizedRowCount = 2)))
    private val wire = Json { encodeDefaults = true }
    private val totals = OnlineSummaryGroupDto(1, listOf(CashMonthlySummaryDto("2026-01", emptyList())))
    private val summary = OnlinePlanSummaryDto("session", "new", "UTC", totals, OnlineSummaryGroupDto(0, emptyList()), totals, true, 1, 0, 0, 0, 0, 1, 0)
    private val page = OnlineItemsPageDto("session","new",0,1,null,listOf(
        OnlinePlanRowDto("item","row","saved","pending","draft",false,"2026-01-03T00:00:00Z",
            "consumption","not_applicable","-3","CNY","店","餐费",emptyList(),listOf("account_missing"),null,false,null)))
    private val names = mapOf("saved" to "账单.csv")
    private val choices = ImportChoiceSet(listOf(ImportAccountSelection("src",ImportAccountTarget("42",7))))

    private val frozen = ImportFrozenCommand("new", 3, "stable-key")
    private val receipt = OnlineImportReceiptDto("receipt", "session", 3, "new", "import_confirm",
        true, "completed", CashCreationOutcomeDto(false, true, emptyList()), "2026-01-03T00:00:00Z", "12", 1, 0, 0, 0, 0, 0)

    @Test fun recoveryObjectsDoNotPrintOperationKeys() {
        val key = "private-operation-key"
        assertFalse(key in OnlineReceiptRequestDto(null, key).toString())
        assertFalse(key in frozen.copy(idempotencyKey = key).toString())
    }

    @Test fun restoreRequiresExactReceiptAndKeepsKeysOutOfUrl() = runTest {
        var calls = 0
        val client = api { request ->
            assertEquals("/api/v1/cash-import/receipt", request.url.encodedPath)
            assertTrue(request.url.parameters.isEmpty())
            assertEquals("workspace", request.headers["X-FT-Workspace-ID"])
            val body = request.body.toByteArray().decodeToString()
            if (++calls == 1) assertTrue("original-key" in body) else assertTrue("receipt_id" in body)
            respond(wire.encodeToString(receipt))
        }
        try {
            assertEquals(receipt, client.onlineImportReceiptByKey("original-key"))
            assertEquals(receipt, client.onlineImportReceipt("receipt"))
            assertFailsWith<com.finance.tracker.client.ClientOperationFailure> { client.onlineImportReceipt("other") }
        } finally { root.close() }
    }

    @Test fun committedOrUnresolvedCancellationNeverClearsTheWrongSession() = runTest {
        var calls = 0
        val client = api { request ->
            calls++
            if (request.url.encodedPath.endsWith("/resolve"))
                respond(wire.encodeToString(OnlineImportResolutionDto("committed", receipt)))
            else respond(wire.encodeToString(ClosedImportDto("different", 4, "closed")))
        }
        try {
            assertEquals(OnlineImportExit.Committed(receipt), client.finishOnlineImport("session", frozen))
            assertEquals(1, calls)
            assertFailsWith<com.finance.tracker.client.ClientOperationFailure> { client.finishOnlineImport("session", null) }
            assertEquals(2, calls)
        } finally { root.close() }
    }

    @Test fun closingReplacedPlanDoesNotLoseWinningReceipt() = runTest {
        val routes = mutableListOf<String>()
        val newer = receipt.copy(sessionRevision = 4, planId = "newer")
        val client = api { request ->
            val route = request.url.encodedPath.substringAfterLast('/')
            routes.add(route)
            when (route) {
                "resolve" -> {
                    assertEquals(frozen.idempotencyKey, request.headers["Idempotency-Key"])
                    respond(wire.encodeToString(if (routes.size == 1) OnlineImportResolutionDto("not_committed", null)
                        else OnlineImportResolutionDto("committed", newer)))
                }
                "cancel" -> respond("""{"error":{"code":"import_batch_already_committed"}}""", HttpStatusCode.Conflict)
                else -> error("unexpected write")
            }
        }
        try {
            val result = client.finishOnlineImport("session", frozen)
            assertEquals(newer, (result as OnlineImportExit.Committed).receipt)
            assertEquals(listOf("resolve", "cancel", "resolve"), routes)
        } finally { root.close() }
    }

    @Test fun failedCloseNeverReturnsProofOfCancellation() = runTest {
        var attempts = 0
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "resolve" -> respond(wire.encodeToString(OnlineImportResolutionDto("retryable", null)))
                "cancel" -> if (++attempts == 1) respond("{}", HttpStatusCode.ServiceUnavailable)
                    else respond(wire.encodeToString(ClosedImportDto("session", 4, "closed")))
                else -> error("unexpected write")
            }
        }
        try {
            assertFailsWith<ApiFailure> { client.finishOnlineImport("session", frozen) }
            val result = client.finishOnlineImport("session", frozen)
            assertEquals(4L, (result as OnlineImportExit.Closed).session.sessionRevision)
        } finally { root.close() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val emptyPendingPage = """{"items":[],"projection_version":13,"page_size":1,
                    "filters":{"import_receipt_id":"receipt","confirmation_status":"pending"},
                    "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
                    "monthly_summaries":[],"pending_relation_count":0,"pending_item_count":0,"month_positions":[],"start_index":0,
                    "items_before":0,"items_after":0,"total_count":0,"snapshot":"first"}"""

    @Test fun restoredPreviewChecksResolutionBeforeResubmitting() = runTest {
        val sid = "b22756f7-bdf3-4315-92b3-79fd14a4abd7"
        val pid = "61aae347-16c4-4970-9897-9861c2be53fa"
        val store = ScopedImportRecoveryStore(ImportRecoveryScope("https://api.example.test","a","workspace"),
            InMemoryImportRecoveryStorage())
        val session = ImportRecoveryPointer.Session(sid)
        val next = "55fa18f8-b512-4188-b053-675b1cee869f"
        var planned = pid
        val calls = mutableListOf<String>()
        var missing = false
        var raced = false
        val client = api { request ->
            val path = request.url.encodedPath.substringAfterLast('/')
            calls += path
            when (path) {
                "cancel" -> if (missing) respond("""{"error":{"code":"import_batch_not_found"}}""",HttpStatusCode.NotFound)
                else {
                    raced = true
                    respond("""{"error":{"code":"import_batch_already_committed"}}""",HttpStatusCode.Conflict)
                }
                "context" -> if (missing)
                    respond("""{"error":{"code":"import_batch_not_found"}}""",HttpStatusCode.NotFound)
                else respond(wire.encodeToString(ready.copy(sessionId=sid,lastPlanId=pid,sessionRevision=3)))
                "plans" -> {
                    planned = next
                    respond(wire.encodeToString(OnlinePlanRefDto(sid,4,next,"expires",0,1,2)))
                }
                "summary" -> respond(wire.encodeToString(summary.copy(sessionId=sid,planId=planned,timezone=getLocalTimeZoneId())))
                "items" -> respond(wire.encodeToString(page.copy(sessionId=sid,planId=planned)))
                "confirm" -> {
                    assertEquals(ImportRecoveryPointer.Submission(sid,ImportFrozenCommand(pid,3,"operation")),store.load())
                    respond("""{"error":{"code":"ledger_version_mismatch"},"commit_state":"not_committed"}""",HttpStatusCode.Conflict)
                }
                "resolve" -> if (raced) respond(wire.encodeToString(OnlineImportResolutionDto("committed",
                    receipt.copy(sessionId=sid,planId="another",sessionRevision=4))))
                else respond(wire.encodeToString(OnlineImportResolutionDto("not_committed", null)))
                "page" -> respond(emptyPendingPage)
                else -> error("unexpected route $path")
            }
        }
        val operations = object : CashBusinessOperations {
            override suspend fun <T> run(write:Boolean,action:suspend(FinanceApiClient)->T):T =
                action(client)
        }
        fun restart() = CashImportTaskViewModel(onlineImportRepository(operations),store) { "operation" }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            store.save(session)
            val task = restart()
            task.restore()
            val restored = task.state.first { !it.busy }
            assertNull(restored.context!!.files.single().displayName)
            assertNull(restored.plan!!.files.single().displayName)
            task.markItemsLoaded(pid,restored.filter)
            assertTrue(task.state.value.canConfirm,restored.errorCode)
            task.confirm()
            assertEquals(ImportSubmissionState.UNKNOWN,task.state.first { !it.busy }.submission)
            task.continueSubmission { true }
            assertEquals(ImportSubmissionState.IDLE,task.state.first { !it.busy }.submission)
            assertEquals(listOf("confirm","resolve","context","context","plans","summary"),calls.takeLast(6))
            assertEquals(next,task.state.value.plan?.planId)
            assertFalse(task.state.value.canConfirm)
            assertEquals(ImportRecoveryPointer.Submission(sid,ImportFrozenCommand(pid,3,"operation")),store.load())
            val reopened = restart()
            reopened.restore()
            reopened.state.first { !it.busy }
            reopened.cancel()
            val result = reopened.state.first { !it.busy }
            assertEquals("another",result.receipt?.planId)
            assertNull(result.cancelledTaskId)
            assertEquals(ImportRecoveryPointer.Receipt("receipt"),store.load())
            assertEquals(listOf("cancel","resolve","page"),calls.takeLast(3))
            store.save(session)
            missing = true
            val gone = restart()
            gone.restore()
            gone.state.first { !it.busy }
            gone.cancel()
            gone.state.first { !it.busy }
            assertNull(store.load())
        } finally { Dispatchers.resetMain(); root.close() }
    }

    @Test fun restartResolvesSavedSubmissionBeforeAnyRetry() = runTest {
        val sid = "b22756f7-bdf3-4315-92b3-79fd14a4abd7"
        val pid = "61aae347-16c4-4970-9897-9861c2be53fa"
        val scope = ImportRecoveryScope("https://api.example.test","a@example.test","workspace")
        val memory = InMemoryImportRecoveryStorage()
        fun store() = ScopedImportRecoveryStore(scope,memory)
        val pointer = ImportRecoveryPointer.Submission(sid,ImportFrozenCommand(pid,3,"operation"))
        val calls = mutableListOf<String>()
        var reply = OnlineImportResolutionDto("retryable",null)
        val committed = receipt.copy(sessionId=sid,planId=pid)
        var loseResponse = true
        val client = api { request ->
            val path = request.url.encodedPath.substringAfterLast('/')
            calls += path
            if (path in listOf("resolve","confirm")) {
                assertEquals(pointer,store().load())
                assertEquals("operation",request.headers["Idempotency-Key"])
                assertEquals(ConfirmOnlineImportDto(sid,pid,3),
                    wire.decodeFromString<ConfirmOnlineImportDto>(request.body.toByteArray().decodeToString()))
            }
            when (path) {
                "resolve" -> respond(wire.encodeToString(reply))
                "confirm" -> if (loseResponse) throw kotlinx.io.IOException("connection lost") else respond(wire.encodeToString(committed))
                "receipt" -> respond(wire.encodeToString(committed))
                "page" -> respond(emptyPendingPage)
                else -> error("unexpected route $path")
            }
        }
        val operations = object : CashBusinessOperations {
            override suspend fun <T> run(write:Boolean,action:suspend(FinanceApiClient)->T):T =
                action(client)
        }
        fun restart() = CashImportTaskViewModel(onlineImportRepository(operations),store())
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            store().save(pointer)
            val first = restart()
            first.restore()
            first.state.first { !it.busy }
            assertEquals(listOf("resolve"),calls)
            assertEquals(ImportSubmissionState.RETRY_ORIGINAL,first.state.value.submission)
            first.retryOriginal()
            first.state.first { !it.busy }
            assertEquals(ImportSubmissionState.UNKNOWN,first.state.value.submission)
            assertEquals(pointer,store().load())
            reply = OnlineImportResolutionDto("committed",committed)
            val second = restart()
            second.restore()
            second.state.first { !it.busy }
            assertEquals("receipt",second.state.value.receipt?.receiptId)
            assertEquals(ImportRecoveryPointer.Receipt("receipt"),store().load())
            val third = restart()
            third.restore()
            third.state.first { !it.busy }
            assertEquals(second.state.value.receipt,third.state.value.receipt)
            assertEquals(listOf("resolve","confirm","resolve","page","receipt","page"),calls)
            store().save(pointer)
            reply = OnlineImportResolutionDto("committed",committed.copy(planId="newer",sessionRevision=4))
            val newer = restart()
            newer.restore()
            newer.state.first { !it.busy }
            assertEquals("newer",newer.state.value.receipt?.planId)
            assertEquals(ImportRecoveryPointer.Receipt("receipt"),store().load())
            store().save(pointer)
            reply = OnlineImportResolutionDto("committed",committed.copy(sessionId="another"))
            val wrong = restart()
            wrong.restore()
            wrong.state.first { !it.busy }
            assertNull(wrong.state.value.receipt)
            assertEquals(pointer,store().load())
            reply = OnlineImportResolutionDto("retryable",null)
            loseResponse = false
            val last = restart()
            last.restore()
            last.state.first { !it.busy }
            last.retryOriginal()
            last.state.first { !it.busy }
            assertEquals("receipt",last.state.value.receipt?.receiptId)
            assertEquals(2,calls.count { it == "confirm" })
        } finally { Dispatchers.resetMain(); root.close() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun committedImportKeepsReceiptAndRetriesOnlyThePendingListAfterAReadFailure() = runTest {
        val sid = "b22756f7-bdf3-4315-92b3-79fd14a4abd7"
        val pid = "61aae347-16c4-4970-9897-9861c2be53fa"
        val store = ScopedImportRecoveryStore(ImportRecoveryScope("https://api.example.test","a","workspace"),
            InMemoryImportRecoveryStorage())
        val saved = receipt.copy(sessionId = sid, planId = pid)
        val calls = mutableListOf<String>()
        val client = api { request ->
            val path = request.url.encodedPath.substringAfterLast('/')
            calls += path
            when (path) {
                "resolve" -> respond(wire.encodeToString(OnlineImportResolutionDto("retryable", null)))
                "confirm" -> respond(wire.encodeToString(saved))
                "page" -> when (calls.count { it == "page" }) {
                    1 -> throw kotlinx.io.IOException("connection lost")
                    2 -> respond(emptyPendingPage.replace("projection_version\":13", "projection_version\":11"))
                    else -> respond(emptyPendingPage)
                }
                else -> error("unexpected request $path")
            }
        }
        val operations = object : CashBusinessOperations {
            override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T = action(client)
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            store.save(ImportRecoveryPointer.Submission(sid, ImportFrozenCommand(pid, 3, "operation")))
            val vm = CashImportTaskViewModel(onlineImportRepository(operations), store)
            vm.restore()
            vm.state.first { !it.busy }
            vm.retryOriginal()
            vm.state.first { !it.busy }
            assertEquals("receipt", vm.state.value.receipt?.receiptId, "calls=$calls error=${vm.state.value.errorCode}")
            assertEquals(ImportRecoveryPointer.Receipt("receipt"), store.load())
            assertEquals(ImportSubmissionState.COMPLETE, vm.state.value.submission)
            assertNull(vm.state.value.receipt?.pendingItemCount)
            assertNotNull(vm.state.value.errorCode)
            assertFalse(vm.state.value.canEdit)
            vm.refresh()
            vm.state.first { !it.busy }
            assertEquals(0L, vm.state.value.receipt?.pendingItemCount)
            assertNull(vm.state.value.errorCode)
            assertEquals(listOf("resolve", "confirm", "page", "page", "page"), calls)
        } finally { Dispatchers.resetMain(); root.close() }
    }

    @Test fun resultReadsCurrentPendingCountAndNeverReconfirmsWhileRefreshing() = runTest {
        var calls = 0
        val client = api { request ->
            assertEquals("/api/v1/cash-ledger/page", request.url.encodedPath)
            val body = Json.decodeFromString<CashPageRequestDto>(request.body.toByteArray().decodeToString())
            assertEquals("receipt", body.filters.importReceiptId)
            assertEquals("pending", body.filters.confirmationStatus)
            assertEquals("false", body.filters.hideZeroAmount)
            val version = listOf(11, 13)[calls++]
            respond("""{"items":[],"projection_version":$version,"page_size":1,
                "filters":{"import_receipt_id":"receipt","confirmation_status":"pending"},
                "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
                "monthly_summaries":[],"pending_relation_count":0,"pending_item_count":0,"month_positions":[],"start_index":0,
                "items_before":0,"items_after":0,"total_count":0,"snapshot":"first"}""")
        }
        try {
            val saved = receipt.copy(postedCount = 0, draftCount = 1).savedImportReceipt()
            assertFailsWith<ApiFailure> { client.openOnlineImportResult(saved) }
            val result = client.openOnlineImportResult(saved)
            val pending = result.pendingCashFilters()
            assertEquals("receipt", pending.importReceiptId)
            assertFalse(pending.hideZeroAmount)
            assertTrue(pending.hasImportScope)
            assertEquals(pending, pending.withConfirmationStatus("pending"))
            assertFalse(pending.withConfirmationStatus(null).hasImportScope)
            assertFalse(pending.withConfirmationStatus("confirmed").hasImportScope)
            val demo = result.copy(importSessionId = null, pendingTransactionIds = listOf("id"))
            assertEquals(setOf("id"), demo.pendingCashFilters().importTransactionIds)
            assertNull(demo.pendingCashFilters().importReceiptId)
            assertEquals("completed", result.status)
            assertEquals(1L, result.summary["saved_draft"])
            assertEquals(0L, result.pendingItemCount)
            assertEquals(0L, result.pendingRelationCount)
            assertEquals(13L, result.projectionVersion)
            assertEquals(true, result.commitOutcome?.hasBusinessWrites)
            assertEquals(2, calls)
        } finally { root.close() }
    }

    @Test fun confirmationAndResolutionReuseFrozenCommandAndReadReceiptPage() = runTest {
        val routes = mutableListOf<String>()
        val client = api { request ->
            assertEquals("workspace", request.headers["X-FT-Workspace-ID"])
            assertEquals("Bearer original", request.headers[HttpHeaders.Authorization])
            val body = request.body.toByteArray().decodeToString()
            val route = request.url.encodedPath.removePrefix("/api/v1/cash-import/")
            routes.add(route)
            if (route == "results") {
                assertNull(request.headers["Idempotency-Key"])
                assertEquals(OnlineResultsRequestDto("receipt", "row", "4", 1),
                    Json.decodeFromString<OnlineResultsRequestDto>(body))
                respond(wire.encodeToString(OnlineResultsPageDto("receipt", "row",
                    listOf(OnlineImportResultDto("5", "item", "posted", null, null, "9", null, null)),
                    "5", listOf(OnlineResultProjectionDto("9", "cash-entry:9")), 12)))
            } else {
                assertEquals("stable-key", request.headers["Idempotency-Key"])
                assertEquals(ConfirmOnlineImportDto("session", "new", 3), Json.decodeFromString<ConfirmOnlineImportDto>(body))
                if (route == "plans/confirm") respond(wire.encodeToString(receipt))
                else respond(wire.encodeToString(OnlineImportResolutionDto("committed", receipt)))
            }
        }
        try {
            assertEquals(receipt, client.confirmOnlineImport("session", frozen))
            assertEquals(receipt, client.resolveOnlineImport("session", frozen).receipt)
            val results = client.onlineImportResults("receipt", ImportResultKind.ROW, "4", 1)
            assertEquals("5", results.nextAfter)
            assertEquals("9", results.items.single().transactionId)
            assertEquals(ImportProjectionRef("9", "cash-entry:9"), results.projectionRefs.single())
            assertEquals(12L, results.projectionVersion)
            assertEquals(listOf("plans/confirm", "plans/resolve", "results"), routes)
        } finally { root.close() }
    }

    @Test fun failedConfirmationPreservesCommitStateAndResolutionNeverResubmits() = runTest {
        for ((state, resolution) in listOf("unknown" to "retryable", "not_committed" to "not_committed")) {
            val routes = mutableListOf<String>()
            val client = api { request ->
                val route = request.url.encodedPath.substringAfterLast('/')
                routes.add(route)
                if (route == "confirm") {
                    val unknown = state == "unknown"
                    val code = if (unknown) "result_unknown" else "plan_changed"
                    respond("""{"error":{"code":"$code"},"commit_state":"$state"}""",
                        if (unknown) HttpStatusCode.InternalServerError else HttpStatusCode.Conflict)
                } else respond(wire.encodeToString(OnlineImportResolutionDto(resolution, null)))
            }
            try {
                val failure = assertFailsWith<ApiFailure> { client.confirmOnlineImport("session", frozen) }
                assertEquals(state, failure.commitState)
                assertEquals(listOf("confirm"), routes)
                assertEquals(resolution, client.resolveOnlineImport("session", frozen).status)
                assertEquals(listOf("confirm", "resolve"), routes)
            } finally { root.close() }
        }
    }

    @Test fun passwordAndFileProblemsKeepTheOtherFilesAndSupportReplacement() = runTest {
        val blocked = OnlineImportFileDto("locked","f2",null,0,"password_required","import_password_required")
        val wrong = blocked.copy(fileRef="wrong", issueCode="import_password_invalid")
        val fixed = blocked.copy(fileRef="fixed",sourceType="icbc",recognizedRowCount=1,status="ready",issueCode=null)
        val other = OnlineImportFileDto("other","f3","wechat",1,"ready",null)
        var current = view
        val next = listOf(blocked, other, wrong, fixed).iterator()
        val client = api { request ->
            if (request.url.encodedPath.endsWith("/files")) {
                val file = next.next()
                val files = current.files.filterNot { it.clientFileRef == file.clientFileRef } + file
                current = current.copy(sessionRevision=current.sessionRevision+1,
                    files=files.sortedBy { it.clientFileRef },canPreview=file==fixed)
            }
            respond(wire.encodeToString(current))
        }
        try {
            val task = prepare(client)
            val batch = task.upload(listOf(ImportUpload("f2",File()),ImportUpload("f3",File())), view.toOnlineImportContext(emptyMap()))
            assertNull(batch.interruption)
            val ctx = assertNotNull(batch.context)
            assertEquals(listOf("ready","password_required","ready"),ctx.files.map { it.status })
            assertTrue(ctx.files[1].canRetry)
            assertFalse(ctx.canPreview)
            val retry = assertNotNull(task.upload(listOf(ImportUpload("f2",File(),"bad")),ctx,"locked").context)
            assertEquals("password_incorrect",retry.files[1].issues.single().code)
            val accepted = assertNotNull(task.upload(listOf(ImportUpload("f2",File(),"ok")),retry,"wrong").context)
            assertTrue(accepted.canPreview)
            assertEquals(listOf("saved","fixed","other"),accepted.files.map { it.fileRef })
        } finally { root.close() }
    }

    @Test fun internalFailureCannotBeTurnedIntoAnInvalidStatement() = runTest {
        val client = api { request ->
            if (request.url.encodedPath.endsWith("/context")) respond(wire.encodeToString(ready))
            else respond("""{"error":{"code":"internal_error"}}""", HttpStatusCode.InternalServerError)
        }
        try {
            val task = prepare(client)
            val failure = assertFailsWith<DomainFailure> {
                task.upload(listOf(ImportUpload("f2", File())), view.toOnlineImportContext(emptyMap()))
            }
            assertEquals("internal_error", failure.code)
        } finally { root.close() }
    }

    @Test fun fileAndPlanDiagnosticsReachTheTaskWithoutACommitState() = runTest {
        val id = "0123456789abcdef0123456789abcdef"
        val client = api { request ->
            val path = request.url.encodedPath.substringAfterLast('/')
            when (path) {
                "context" -> respond(wire.encodeToString(ready))
                "files", "plans" -> {
                    val stage = if (path == "files") "file_read" else "row_planning"
                    respond("""{"error":{"code":"import_internal_error","diagnostic":{
                        "error_id":"$id","stage":"$stage","scope":"request","locations":[],
                        "total_locations":0}}}""",HttpStatusCode.InternalServerError)
                }
                else -> error("unexpected route $path")
            }
        }
        try {
            val task = prepare(client)
            val upload = task.upload(listOf(ImportUpload("f2",File())), view.toOnlineImportContext(emptyMap()))
            val interruption = assertNotNull(upload.interruption)
            assertEquals(listOf("f2"),interruption.unprocessedFileRefs)
            assertEquals(id,interruption.diagnostic?.errorId)
            assertEquals("file_read",interruption.diagnostic?.stage)
            val failure = assertFailsWith<DomainFailure> { task.preview("session",2,"prior",choices) }
            assertNull(failure.commitState)
            assertEquals(id,failure.diagnostic?.errorId)
            assertEquals("row_planning",failure.diagnostic?.stage)
        } finally { root.close() }
    }

    @Test fun confirmationFailureRetainsOnlyValidatedLocations() = runTest {
        val client = api {
            respond("""{"error":{"code":"import_internal_error","diagnostic":{
                "error_id":"0123456789abcdef0123456789abcdef","stage":"row_write","scope":"row",
                "locations":[{"row_ref":"row","file_ref":"saved","position_kind":"csv_record","row_number":3}],
                "total_locations":1}},"commit_state":"not_committed"}""", HttpStatusCode.InternalServerError)
        }
        try {
            val failure = assertFailsWith<ApiFailure> { client.confirmOnlineImport("session", frozen) }
            assertEquals("not_committed", failure.commitState)
            val diagnostic = assertNotNull(failure.diagnostic)
            assertEquals("row_write", diagnostic.stage)
            assertEquals(3, diagnostic.locations.single().rowNumber)
            assertEquals("saved", diagnostic.locations.single().fileRef)
        } finally { root.close() }
    }

    @Test fun invalidOperationAndReplacedLoginNeverResubmit() = runTest {
        var calls = 0
        val client = api {
            calls++
            token = "replacement"
            respond(wire.encodeToString(receipt))
        }
        try {
            assertFailsWith<ApiFailure> { client.confirmOnlineImport("session", frozen.copy(idempotencyKey = "")) }
            assertEquals(0, calls)
            assertFailsWith<CancellationException> { client.confirmOnlineImport("session", frozen) }
            assertFailsWith<CancellationException> { client.resolveOnlineImport("session", frozen) }
            assertEquals(1, calls)
        } finally { root.close() }
    }

    @Test fun previewAndReopenUseSamePlanAndNeverUploadAgain() = runTest {
        var created = 0
        val client = api { request ->
            assertEquals("workspace",request.headers["X-FT-Workspace-ID"])
            val body = request.body.toByteArray().decodeToString()
            assertFalse("账单.csv" in body)
            when (request.url.encodedPath.removePrefix("/api/v1/cash-import/")) {
                "plans" -> {
                    created++
                    assertEquals(CreateOnlinePlanDto("session",2,"prior",listOf(OnlineAccountSelectionDto("src","42",7))),
                        Json.decodeFromString<CreateOnlinePlanDto>(body))
                    respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                }
                "plans/summary" -> respond(wire.encodeToString(summary.copy(canCommit = false)))
                "plans/items" -> respond(wire.encodeToString(page))
                "plans/processing" -> respond(wire.encodeToString(OnlineProcessingPageDto("session","new",0,1,null,
                    listOf(OnlineSkippedRowDto("other","saved","duplicate","already_imported","已有流水","worksheet_row",17)))))
                else -> error("unexpected request")
            }
        }
        try {
            val plan = client.previewOnlineImport(ready,choices,"UTC",names)
            assertEquals("new",plan.planId)
            assertFalse(plan.canCommit)
            assertEquals("账单.csv",plan.files.single().displayName)
            assertTrue(plan.items.isEmpty())
            assertEquals(1L,plan.summary["duplicate"])
            assertEquals("2026-01",plan.monthlySummaries["pending"]?.single()?.month)
            assertEquals(plan,client.openOnlineImportPlan(ready.copy(lastPlanId="new",sessionRevision=3),"UTC",names))
            assertEquals(1,created)
            val pending = client.onlineImportItems(plan,null,20,"pending",0).items
            assertEquals("account_missing",pending.single().attentionReasons.single().code)
            assertEquals(ImportProcessingDetail("saved","duplicate","已有流水","worksheet_row",17),
                client.onlineImportProcessing(plan,null,20).items.single())
        } finally { root.close() }
    }

    @Test fun sendsAuthorizedEntryPatchWithoutSendingAccountNames() = runTest {
        val choice = ImportEntryChoice("target", StructuredObject(mapOf("note" to StructuredText("新备注"))))
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "plans" -> {
                    val input = Json.decodeFromString<CreateOnlinePlanDto>(request.body.toByteArray().decodeToString())
                    val edit = input.entryChoices!!.single()
                    assertEquals("target", edit.editRef)
                    assertEquals(kotlinx.serialization.json.JsonPrimitive("新备注"), edit.patch["note"])
                    respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                }
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> respond(wire.encodeToString(page))
                else -> error("unexpected request")
            }
        }
        try {
            client.previewOnlineImport(ready,choices.copy(entries=listOf(choice)),"UTC",names)
        } finally { root.close() }
    }

    @Test fun accountOnlyReplanAndExplicitUndoRemainDistinct() = runTest {
        val requests = mutableListOf<CreateOnlinePlanDto>()
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "plans" -> {
                    requests += Json.decodeFromString<CreateOnlinePlanDto>(request.body.toByteArray().decodeToString())
                    respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                }
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> respond(wire.encodeToString(page))
                else -> error("unexpected request")
            }
        }
        try {
            client.previewOnlineImport(ready,choices,"UTC",names)
            client.previewOnlineImport(ready,choices,"UTC",names, replaceEntryChoices = true)
            assertNull(requests.first().entryChoices)
            assertEquals(emptyList(), requests.last().entryChoices)
            assertNull(requests.last().rowChoices)
            val defer = ImportRecordChoice("row",ImportRowDecision.DEFER)
            client.previewOnlineImport(ready,choices.copy(rows=listOf(defer)),"UTC",names)
            assertEquals(OnlineRowChoiceDto("row","defer",kotlinx.serialization.json.buildJsonObject {}),requests.last().rowChoices!!.single())
            client.previewOnlineImport(ready,choices,"UTC",names,replaceRowChoices = true)
            assertEquals(emptyList(),requests.last().rowChoices)
            val patch = StructuredObject(mapOf("components" to StructuredArray(listOf(StructuredObject(mapOf(
                "ordinal" to StructuredNumber("0"), "amount" to StructuredText("-1.05")))))))
            client.previewOnlineImport(ready,choices.copy(rows=listOf(defer.copy(patch=patch))),"UTC",names)
            val sent = requests.last().rowChoices!!.single().patch
            assertEquals(patch, sent.toStructuredObject())
        } finally { root.close() }
    }

    @Test fun restoredOnlineChoicesPreserveManualSelectionsAndExplicitClears() {
        val source = OnlineImportSourceDto("src","alipay","余额",listOf("CNY"),1,"2",3,"confirmed_mapping",true,"7",5)
        val clear = source.copy(sourceAccountRef="clear",selectedAccountId=null,selectedAccountRevision=null)
        val restored = view.copy(lastPlanId="plan",sourceAccounts=listOf(source,clear),
            rowChoices=listOf(OnlineRowChoiceDto("row","defer",kotlinx.serialization.json.buildJsonObject {})),
            entryChoices=listOf(OnlineEntryChoiceDto("edit",Json.parseToJsonElement("""{"category_id":null}""") as kotlinx.serialization.json.JsonObject)))
            .toOnlineImportContext(mapOf("saved" to "账单.csv"))
        val saved = assertNotNull(restored.lastChoices)
        assertEquals("账单.csv", restored.files.single().displayName)
        assertEquals(listOf(ImportAccountTarget("7",5),ImportAccountTarget(null,null)),saved.accountSelections.map { it.target })
        assertEquals(ImportAccountTarget("2",3), restored.sourceAccounts.first().suggestion)
        assertEquals(ImportRowDecision.DEFER,saved.rows.single().action)
        assertEquals(StructuredNull,saved.entries.single().patch.fields["category_id"])
        assertNull(view.toOnlineImportContext(emptyMap()).lastChoices)
    }

    @Test fun previewDoesNotDropEditsOrCombineDifferentPlans() = runTest {
        var calls = 0
        val client = api {
            calls++
            respond(wire.encodeToString(if (calls == 1) summary else summary.copy(planId="prior")))
        }
        try {
            val edit = choices.copy(rows=listOf(ImportRecordChoice("row",ImportRowDecision.DEFER, StructuredObject(mapOf("x" to StructuredObject(emptyMap()))))))
            assertFailsWith<ApiFailure> { client.previewOnlineImport(ready,edit,"UTC",names) }
            assertEquals(0,calls)
            assertFailsWith<com.finance.tracker.client.ClientOperationFailure> {
                client.openOnlineImportPlan(ready,"UTC",names)
            }
            assertEquals(1,calls)
        } finally { root.close() }
    }

    @Test fun fullRefundShowsOneItemAndKeepsBothSourceNotes() = runTest {
        val row = page.items.single().copy(anticipatedState = "posted", confirmationStatus = "confirmed",
            netAmount = "0", issueCodes = emptyList())
        val combined = summary.copy(confirmed = totals, pending = OnlineSummaryGroupDto(0, emptyList()),
            postedCount = 2, draftCount = 0, duplicateCount = 0, foldedCount = 1)
        val source = OnlineFoldedSourceDto("other-edit", "原始退款", "商户", kotlinx.serialization.json.buildJsonObject {
            put("交易单号", kotlinx.serialization.json.JsonPrimitive("0002"))
        })
        val peer = OnlinePlanPeerDto("refund", null, "42", "3", "CNY", "2026-01-04T00:00:00Z", "店", "退款", source)
        var merged: OnlineMergedRefundDto? = null
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "summary" -> respond(wire.encodeToString(combined))
                "items" -> respond(wire.encodeToString(page.copy(items = listOf(row))))
                "detail" -> respond(wire.encodeToString(OnlinePlanDetailDto("session", "new", row,
                    OnlinePlanEntryDto("edit", listOf("note"), "", emptyList(), "店", "餐费", null),
                    "源备注", "店", "create_posted", listOf("apply", "defer"), emptyList(), "wechat",
                    kotlinx.serialization.json.buildJsonObject {
                        put("交易单号", kotlinx.serialization.json.JsonPrimitive("0001"))
                    }, "42", listOf(OnlinePlanComponentDto("src", "零钱", "42", "-3", "CNY", 0)), emptyList(),
                    listOf(OnlinePlanRelationDto("pair", "refund_offset", "accept", true, peer, merged)))))
                else -> error("unexpected request")
            }
        }
        try {
            val plan = client.openOnlineImportPlan(ready.copy(lastPlanId="new"), "UTC", names)
            assertEquals(2L, plan.summary["create_posted"])
            val item = client.onlineImportItems(plan, null, 20, "all", 0).items.single()
            assertEquals("0", item.netAmount)
            assertEquals("0", item.reviewAmount)
            assertEquals("-3", item.copy(netAmount = null).reviewAmount)
            assertEquals("-3", item.display.amount)
            val detail = client.onlineImportDetail(plan, item)
            assertEquals(StructuredText("原始退款"), detail.members.last().fields.fields["note"])
            assertTrue(detail.relationEffects.isEmpty())
            val saved = peer.copy(rowRef = null, transactionId = "73", foldedSource = null)
            merged = OnlineMergedRefundDto("99", saved.copy(transactionId = "72", amount = "-3"), saved)
            val joint = client.onlineImportDetail(plan, item)
            assertEquals(2, joint.members.size)
            assertEquals(4, joint.relationMembers.size)
            assertEquals(listOf("72", "73"), joint.relationEffects.single().members.map { it.transactionId })
            assertEquals("merge", joint.relationEffects.single().effect)
            assertEquals(StructuredText("退款"), detail.relationMembers.last().fields.fields["note"])
        } finally { client.close() }
    }

    @Test fun pendingPaymentKeepsConfirmedRefundAmountAndFoldedSource() = runTest {
        val row = page.items.single().copy(anticipatedState = "posted", netAmount = "0",
            issueCodes = listOf("relation_pending"))
        val source = OnlineFoldedSourceDto("other-edit", "退款原文", "商户", kotlinx.serialization.json.buildJsonObject {
            put("交易单号", kotlinx.serialization.json.JsonPrimitive("0002"))
        })
        val peer = OnlinePlanPeerDto("refund", null, "42", "3", "CNY", "2026-01-04T00:00:00Z", "店", "退款", source)
        val pending = OnlinePlanRelationDto("payment", "payment_mirror", "defer", true,
            peer.copy(rowRef = "bank", amount = "-3", note = "银行卡", foldedSource = null), null)
        val accepted = OnlinePlanRelationDto("offset", "refund_offset", "accept", true, peer, null)
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "summary" -> respond(wire.encodeToString(summary.copy(postedCount = 2, draftCount = 0, duplicateCount = 0, foldedCount = 1)))
                "items" -> respond(wire.encodeToString(page.copy(items = listOf(row))))
                "detail" -> respond(wire.encodeToString(OnlinePlanDetailDto("session", "new", row,
                    OnlinePlanEntryDto("edit", listOf("note"), "", emptyList(), "店", "餐费", null),
                    "源备注", "店", "create_posted", listOf("apply", "defer"), emptyList(), "wechat",
                    kotlinx.serialization.json.buildJsonObject {
                        put("交易单号", kotlinx.serialization.json.JsonPrimitive("0001"))
                    }, "42", listOf(OnlinePlanComponentDto("src", "零钱", "42", "-3", "CNY", 0)), emptyList(),
                    listOf(pending, accepted))))
                else -> error("unexpected request")
            }
        }
        try {
            val plan = client.openOnlineImportPlan(ready.copy(lastPlanId="new"), "UTC", names)
            val item = client.onlineImportItems(plan, null, 20, "pending", 0).items.single()
            assertEquals("0", item.reviewAmount)
            val detail = client.onlineImportDetail(plan, item)
            assertEquals(2, detail.relationChoices.size)
            assertEquals(3, detail.relationMembers.size)
            assertEquals(2, detail.members.size)
            assertEquals(StructuredText("退款原文"), detail.members.last().fields.fields["note"])
        } finally { client.close() }
    }

    @Test fun pendingRefundRelationKeepsPostedCountAndBothMembers() = runTest {
        val row = page.items.single().copy(anticipatedState = "posted", statisticsEligible = true,
            issueCodes = listOf("relation_pending"))
        val peer = OnlinePlanPeerDto(null, "9007199254740993", "42", "3", "CNY", "2026-01-04T00:00:00Z", "店", "退款", foldedSource = null)
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "summary" -> respond(wire.encodeToString(summary.copy(postedCount = 1, draftCount = 0)))
                "items" -> respond(wire.encodeToString(page.copy(items = listOf(row))))
                "detail" -> respond(wire.encodeToString(OnlinePlanDetailDto("session", "new", row,
                    OnlinePlanEntryDto("edit", listOf("note"), "", emptyList(), "店", "餐费", null),
                    "源备注", "店", "create_posted", listOf("apply", "defer"), emptyList(), "wechat",
                    kotlinx.serialization.json.buildJsonObject {
                        put("交易单号", kotlinx.serialization.json.JsonPrimitive("0001"))
                    }, "42", listOf(OnlinePlanComponentDto("src", "零钱", "42", "-3", "CNY", 0)), emptyList(),
                    listOf(
                        OnlinePlanRelationDto("pair", "refund_offset", "defer", true, peer.copy(amount = "1"), null),
                        OnlinePlanRelationDto("pair2", "refund_offset", "defer", true,
                            peer.copy(amount = "2", transactionId = "9007199254740994"), null)))))
                else -> error("unexpected request")
            }
        }
        try {
            val plan = client.openOnlineImportPlan(ready.copy(lastPlanId="new"), "UTC", names)
            assertEquals(1L, plan.summary["create_posted"])
            assertEquals(0L, plan.summary["save_draft"])
            val detail = client.onlineImportDetail(plan, client.onlineImportItems(plan, null, 20, "all", 0).items.single())
            assertEquals(listOf("defer", "defer"), detail.relationChoices.map { it.action })
            assertEquals(listOf(null, peer.transactionId, "9007199254740994"), detail.relationMembers.map { it.transactionId })
            assertEquals(StructuredText("源备注"), detail.members.single().fields.fields["note"])
            assertEquals(StructuredText("餐费"), detail.relationMembers.first().fields.fields["note"])
        } finally { client.close() }
    }

    @Test fun previewDetailUsesSelectedRowAndPreservesOriginalText() = runTest {
        val missing = page.items.single().copy(recordType = "", recordSubtype = "", issueCodes = listOf("incomplete_record"))
        var row = missing
        val files = view.files + OnlineImportFileDto("second","f2","wechat",1, "ready", null)
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "context" -> respond(wire.encodeToString(ready.copy(lastPlanId="new", files=files)))
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> respond(wire.encodeToString(page.copy(items = listOf(missing))))
                "detail" -> respond(wire.encodeToString(OnlinePlanDetailDto("session","new",row,
                    OnlinePlanEntryDto("edit",listOf("note"),"",emptyList(),"店","餐费",null),"来源说明","原交易方","save_draft",listOf("apply","defer"),listOf("components"),"wechat",
                    kotlinx.serialization.json.buildJsonObject {
                        put("交易单号",kotlinx.serialization.json.JsonPrimitive("00001"))
                    },null,listOf(OnlinePlanComponentDto("src","零钱",null,null,"CNY",0),
                        OnlinePlanComponentDto("src2","银行卡","13","-1.05","CNY",1)),emptyList(),emptyList())))
                else -> error("unexpected request")
            }
        }
        try {
            val task = prepare(client)
            task.context("session")
            task.plan("new")
            val plan = client.openOnlineImportPlan(ready.copy(lastPlanId="new", files = files),"UTC",names)
            val item = task.items("new").items.single()
            val detail = client.onlineImportDetail(plan,item)
            val member = detail.members.single()
            assertEquals(null, item.display.recordType)
            assertEquals("record_type", item.attentionReasons.single().fieldPath)
            assertEquals(StructuredNull,member.fields.fields["record_type"])
            assertEquals(StructuredNull,member.fields.fields["record_subtype"])
            assertEquals(listOf("components"),member.editableFields)
            val parts = (member.fields.fields.getValue("components") as StructuredArray).values.map { (it as StructuredObject).fields }
            assertEquals(StructuredNull,parts.first()["account_id"])
            assertEquals(StructuredNull,parts.first()["amount"])
            assertEquals(StructuredNumber("1"),parts.last()["ordinal"])
            assertEquals(StructuredText("src2"),parts.last()["source_account_ref"])
            assertEquals(StructuredText("-1.05"),parts.last()["amount"])
            assertEquals(StructuredText("CNY"),parts.last()["currency"])
            val original = detail.members.single().fields.fields["source_payload"] as StructuredObject
            assertEquals(StructuredText("00001"),original.fields["交易单号"])
            assertEquals(listOf("apply","defer"),detail.members.single().allowedActions)
            assertEquals("edit",detail.entry?.editRef)
            assertEquals(listOf("note"),detail.entry?.editableFields)
            assertEquals(StructuredText("餐费"),detail.entry?.fields?.fields?.get("note"))
            assertEquals(StructuredText("来源说明"),detail.members.single().fields.fields["note"])
            assertTrue(item.detailAvailable)
            assertEquals(detail,task.item("new",item.itemId))
            row = page.items.single().copy(fileRef = "second")
            assertFailsWith<DomainFailure> { task.item("new",item.itemId) }
            assertFailsWith<ApiFailure> { client.onlineImportDetail(plan,item) }
            row = page.items.single().copy(rowRef = "other")
            assertFailsWith<ApiFailure> { client.onlineImportDetail(plan,item) }
        } finally { root.close() }
    }

    @Test fun createAndReopenRejectTotalsThatExceedRecognizedRows() = runTest {
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "plans" -> respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                "summary" -> respond(wire.encodeToString(summary))
                else -> respond(wire.encodeToString(page))
            }
        }
        try {
            val single = ready.copy(files = view.files)
            assertFailsWith<ApiFailure> { client.previewOnlineImport(single,choices,"UTC",names) }
            assertFailsWith<ApiFailure> {
                client.openOnlineImportPlan(single.copy(lastPlanId = "new", sessionRevision = 3),"UTC",names)
            }
        } finally { root.close() }
    }

    @Test fun changedLoginStopsBeforeFetchingRows() = runTest {
        var calls = 0
        val client = api {
            calls++
            token = "new-login"
            respond(wire.encodeToString(summary))
        }
        try {
            assertFailsWith<CancellationException> {
                client.openOnlineImportPlan(ready.copy(lastPlanId = "new"),"UTC",names)
            }
            assertEquals(1,calls)
        } finally { root.close() }
    }

    @Test fun previewRejectsWrongFileOrInconsistentCount() = runTest {
        var calls = 0
        val client = api { request ->
            if (request.url.encodedPath.endsWith("summary")) respond(wire.encodeToString(summary))
            else {
                calls++
                val other = if (calls == 1) page.copy(items = listOf(page.items.single().copy(fileRef="other")))
                    else page.copy(totalCount = 0, items = emptyList())
                respond(wire.encodeToString(other))
            }
        }
        try {
            repeat(2) {
                assertEquals("protocol_error",assertFailsWith<ApiFailure> {
                    val plan = client.openOnlineImportPlan(ready.copy(lastPlanId = "new"),"UTC",names)
                    client.onlineImportItems(plan, null, 20, "all", 0)
                }.code)
            }
        } finally { root.close() }
    }

    @Test fun createUploadReplaceAndRemove() = runTest {
        val paths = mutableListOf<String>()
        val client = api { request ->
            assertEquals("Bearer original", request.headers[HttpHeaders.Authorization])
            assertEquals("workspace", request.headers["X-FT-Workspace-ID"])
            assertEquals("", request.url.encodedQuery)
            val path = request.url.encodedPath.removePrefix("/api/v1/cash-import/")
            paths += path
            val body = request.body.toByteArray().decodeToString()
            assertFalse("private-path" in body || "secret" in body)
            when (path) {
                "batches" -> respond("{\"batch_id\":\"session\",\"status\":\"created\"}")
                "context" -> respond(Json.encodeToString(empty))
                "files" -> {
                    assertTrue("statement.pdf" in body && "pass-word" in body)
                    assertTrue("\"modified_at_ms\":1700000000123" in body)
                    assertEquals(paths.size == 3, "\"selection_order\":9" in body)
                    assertEquals(paths.size == 4, "replacing_file_ref" in body)
                    respond(Json.encodeToString(if (paths.size == 3) view else view.copy(
                        sessionRevision = 3, files = listOf(OnlineImportFileDto("new", "f2", "icbc", 1, "ready", null)))))
                }
                "files/remove" -> respond(Json.encodeToString(empty.copy(sessionRevision = 4)))
                else -> error(path)
            }
        }
        try {
            assertEquals(empty, client.createOnlineImport())
            assertEquals(view, client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File(), "pass-word", selectionOrder = 9)))
            val replaced = client.uploadOnlineImportFile(view, CashImportUploadInput("f2", File(), "pass-word"), "saved")
            assertEquals(4L, client.removeOnlineImportFile(replaced, "new").sessionRevision)
            assertEquals(listOf("batches", "context", "files", "files", "files/remove"), paths)
        } finally { root.close() }
    }

    @Test fun rejectsImpossibleFileChanges() = runTest {
        val second = OnlineImportFileDto("new", "f2", "icbc", 1, "ready", null)
        val both = view.copy(sessionRevision = 3, files = view.files + second)
        val results = mutableListOf(view.copy(sessionRevision = 1), both, empty.copy(sessionRevision = 4),
            view.copy(sessionRevision = 5), view)
        val client = api { respond(Json.encodeToString(results.removeAt(0))) }
        try {
            assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File())) }
            assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(view, CashImportUploadInput("f2", File()), "saved") }
            repeat(2) { assertFailsWith<ApiFailure> { client.removeOnlineImportFile(both, "new") } }
            assertEquals(view, client.uploadOnlineImportFile(view, CashImportUploadInput("f1", File())))
            assertTrue(results.isEmpty())
        } finally { root.close() }
    }

    @Test fun staleSessionNeverSendsBytes() = runTest {
        var calls = 0
        val client = api { calls++; error("unexpected send") }
        try {
            assertFailsWith<CancellationException> {
                client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File { token = "new" }))
            }
            assertEquals(0, calls)
        } finally { root.close() }
    }

    @Test fun noRetryOrAcceptanceOfUnrelatedFiles() = runTest {
        var calls = 0
        val client = api {
            calls++
            if (calls == 1) respond("{}", HttpStatusCode.Conflict)
            else respond(Json.encodeToString(if (calls == 2) view.copy(sessionId = "other") else empty))
        }
        try {
            repeat(3) {
                assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File())) }
                assertEquals(it + 1, calls)
            }
        } finally { root.close() }
    }
}
