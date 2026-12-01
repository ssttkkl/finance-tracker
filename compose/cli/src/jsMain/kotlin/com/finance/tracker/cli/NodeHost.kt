package com.finance.tracker.cli

import com.finance.tracker.client.CashLedgerCalendar
import com.finance.tracker.client.CashImportFileInput
import com.finance.tracker.client.CashImportFileSource
import com.finance.tracker.client.ClientCapturedCashImportFile
import com.finance.tracker.client.ClientFusedCashCaptureStore
import com.finance.tracker.client.ClientAuthenticatedCashImport
import com.finance.tracker.client.ClientAuthenticatedCashImportRequest
import com.finance.tracker.client.ClientAuthenticatedCashImportStore
import com.finance.tracker.client.ClientCashImportBatch
import com.finance.tracker.client.ClientCashImportListing
import com.finance.tracker.client.ClientCashImportOperations
import com.finance.tracker.client.ClientCashImportReviewedCommand
import com.finance.tracker.client.ClientCashImportStore
import com.finance.tracker.client.ClientCashImportDisplayPublication
import com.finance.tracker.client.ClientCashImportDisplayStore
import com.finance.tracker.client.CashImportReviewView
import com.finance.tracker.client.ClientImportAccountOperations
import com.finance.tracker.client.ClientCashCommandStore
import com.finance.tracker.client.ClientCashWriteOperations
import com.finance.tracker.client.ClientPendingCommand
import com.finance.tracker.client.ClientCashMaintenanceOperations
import com.finance.tracker.business.contracts.StoredCashImportSubmission
import com.finance.tracker.business.contracts.CASH_IMPORT_RECEIPT_PAGE_MAX_BYTES
import com.finance.tracker.business.contracts.CASH_IMPORT_RECEIPT_PAGE_PATH
import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.LEDGER_CHANGES_MAX_BYTES
import com.finance.tracker.business.contracts.LEDGER_CHANGES_PATH
import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.LedgerCashComponentFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryMemberFactDto
import com.finance.tracker.business.contracts.LedgerCashIssueFactDto
import com.finance.tracker.business.contracts.LedgerCashRelationFactDto
import com.finance.tracker.business.contracts.LedgerCashTransactionFactDto
import com.finance.tracker.business.contracts.CategoryDirectoryDto
import com.finance.tracker.business.contracts.LedgerCategoryFactDto
import com.finance.tracker.business.contracts.LedgerChangeVersionDto
import com.finance.tracker.business.contracts.LedgerChangesDto
import com.finance.tracker.business.contracts.LedgerFactsDto
import com.finance.tracker.business.contracts.LedgerInvestmentFundingFactDto
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.contracts.LedgerSnapshotSection.*
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import com.finance.tracker.business.domain.buildLocalCashCategoryDirectory
import com.finance.tracker.business.domain.CashImportPreparationFacts
import com.finance.tracker.business.domain.CashLedgerReadFacts
import com.finance.tracker.business.domain.CashProjectionDomainFailure
import com.finance.tracker.business.domain.DiagnosticCashListDirectory
import com.finance.tracker.business.domain.LocalCashLedgerQuery
import com.finance.tracker.business.domain.normalizeLocalCashLedgerQueryInput
import com.finance.tracker.business.domain.CASH_PROJECTION_RULES_VERSION
import com.finance.tracker.business.domain.CASH_RULES_VERSION
import com.finance.tracker.business.domain.CASH_WRITE_SET_MAX_BYTES
import com.finance.tracker.business.domain.CachedCashFirstPage
import com.finance.tracker.business.domain.DiagnosticCashFirstPage
import com.finance.tracker.business.domain.LocalCashLedgerQueryInput
import com.finance.tracker.business.domain.readDiagnosticCashFirstPage
import com.finance.tracker.business.domain.readDiagnosticCashList
import com.finance.tracker.business.contracts.CashImportConfirmationStatus
import com.finance.tracker.business.contracts.COMPATIBLE_READ_PAGES_VERSION
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_MAX_BYTES
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_PATH
import com.finance.tracker.business.domain.CASH_STATEMENT_MAX_BYTES
import com.finance.tracker.business.domain.CashImportReviewWorkspace
import com.finance.tracker.business.domain.CashImportResultContent
import com.finance.tracker.client.ClientHttp
import com.finance.tracker.client.ClientCashLedgerSectionsStore
import com.finance.tracker.client.ClientLedgerSectionSource
import com.finance.tracker.client.ClientCashLedgerRefresh
import com.finance.tracker.client.ClientHttpBody
import com.finance.tracker.client.ClientHttpResponse
import com.finance.tracker.client.ClientAccessOperations
import com.finance.tracker.client.ClientLedgerState
import com.finance.tracker.client.ClientLedgerCacheVersion
import com.finance.tracker.client.ClientLedgerRead
import com.finance.tracker.client.ClientNetworkUnavailable
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.ClientSessionOperations
import com.finance.tracker.client.ClientSessionStore
import com.finance.tracker.client.ClientAccountDirectorySnapshotStore
import com.finance.tracker.client.ClientImportPreparationSnapshotStore
import com.finance.tracker.client.ClientStoredLedger
import com.finance.tracker.client.ClientStoredSession
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.js.Date
import kotlin.js.Promise

@JsModule("./host.mjs")
private external object NodeHost {
    fun traceCashPhase(phase: String, count: Int?)
    fun traceCashColumn(phase: String, ms: Double, count: Int)
    fun serverOrigin(value: String): String?
    fun request(origin: String, method: String, path: String, token: String?, body: dynamic, headers: dynamic,
        maxResponseBytes: Int): Promise<dynamic>
    fun statementBody(metadata: String, ref: String, name: String, mediaType: String, bytes: ByteArray): dynamic
    fun timeZoneExists(zone: String): Boolean
    fun timeZoneOffset(epochSeconds: String, zone: String): Int
    fun startOfDay(date: String, zone: String): String
    fun openStore(origin: String, createKey: Boolean): dynamic
    fun bindReviewedWire(source: dynamic, token: String, workspace: String, operationKey: String)
    fun splitLargeImportRequest(text: String, field: String, threshold: Int): dynamic
    fun readStatement(path: String, limit: Int): dynamic
}

internal val nodeCalendar = CashLedgerCalendar(
    NodeHost::timeZoneExists, NodeHost::timeZoneOffset,
    { date, zone -> Instant.parse(NodeHost.startOfDay(date, zone)) },
)

private suspend fun <T> Promise<T>.await(): T = suspendCoroutine { continuation ->
    then({ continuation.resume(it) }, { continuation.resumeWithException(it) })
}

internal suspend fun <T> withClient(
    server: String?,
    createKey: Boolean = false,
    action: suspend (ClientSessionOperations) -> T,
): T {
    return withHost(server, createKey) { session, _ -> action(session) }
}

internal suspend fun <T> withCategoryDirectory(server: String?, workspace: String?,
    action: (CategoryDirectoryDto) -> T): T = withHost(server, false) { session, store ->
    val directory = session.withAuthenticatedCachedLedger(workspace, store::authenticatedCategoryDirectory) {
        val facts = it.ledger.snapshot.facts
        buildLocalCashCategoryDirectory(facts.cashCategories, facts.categoryDirectoryRevision)
    }
    action(directory)
}

internal suspend fun <T> withCashImport(
    server: String?, reportProgress: Boolean = false, confirming: Boolean = false,
    action: suspend (ClientCashImportOperations) -> T,
): T = withHost(server, false, confirmingCashImport = confirming) { session, store ->
        action(ClientCashImportOperations(session, store, nodeCalendar, ::newReference, progress = { stage ->
            if (reportProgress) process.stderr.write("ft import: $stage\n")
        }))
    }

internal suspend fun withCashImportResult(
    server: String?, workspace: String?, batch: String, range: () -> ImportResultRange,
): TerminalResult = withHost(server, false) { session, store ->
    ClientCashImportOperations(session, store, nodeCalendar, ::newReference).result(workspace, batch,
        readArchived = { binding, workspaceId -> store.archivedResult(binding, workspaceId, batch, range) },
        render = { content ->
            val (kind, offset, limit) = range()
            importResult(content, kind, offset, limit)
        })
}

internal suspend fun <T> withImportAccounts(server: String?, action: suspend (ClientImportAccountOperations) -> T): T =
    withHost(server, false) { session, store ->
        val imports = ClientCashImportOperations(session, store, nodeCalendar, ::newReference)
        val writes = ClientCashWriteOperations(session, store, ::newReference)
        action(ClientImportAccountOperations(imports, writes, session))
    }

internal suspend fun <T> withCashWrites(server: String?, action: suspend (ClientCashWriteOperations) -> T): T =
    withHost(server, false) { session, store -> action(ClientCashWriteOperations(session, store, ::newReference)) }

internal suspend fun <T> withMaintenance(server: String?, action: suspend (ClientCashMaintenanceOperations) -> T): T =
    withClient(server) { action(ClientCashMaintenanceOperations(it)) }

private suspend fun <T> withHost(
    server: String?,
    createKey: Boolean,
    releaseDuringRequests: Boolean = false,
    confirmingCashImport: Boolean = false,
    action: suspend (ClientSessionOperations, NodeSessionStore) -> T,
): T {
    val origin = requireServerOrigin(server)
    val database = try {
        NodeHost.openStore(origin, createKey)
    } catch (failure: Throwable) {
        throw ClientOperationFailure("local_state_unreadable", cause = failure)
    }
    (database.error as String?)?.let { throw ClientOperationFailure(it) }

    val store = NodeSessionStore(database, confirmingCashImport)
    val transport = nodeTransport(origin)
    val http = if (releaseDuringRequests) ClientHttp { request ->
        store.withoutLedgerWriteLock(request.path == "/api/v1/auth/session") { transport.request(request) }
    } else transport
    val operations = ClientSessionOperations(http, store, ::encodeUrlComponent, { Date().toISOString() })
    var committed = false
    try {
        return action(operations, store).also { committed = true }
    } catch (failure: ClientOperationFailure) {
        // A checked operation can have verified loss of access. Persist its local invalidation before reporting it.
        committed = true
        throw failure
    } catch (failure: ClientNetworkUnavailable) {
        committed = true
        throw failure
    } finally {
        database.close(committed || store.accessInvalidated)
    }
}

internal data class CashListRead(
    val workspace: String, val ledgerSeq: String, val syncedAt: String, val offline: Boolean, val page: CashPageDto,
)

internal suspend fun defaultCashPage(
    server: String?, expectedWorkspace: String?, limit: Int,
): CashListRead = withHost(server, false, releaseDuringRequests = true) { operations, store ->
    val bounds = nodeCalendar.bounds(null, null, null)
    val input = normalizeLocalCashLedgerQueryInput(CashFiltersDto(), bounds.timeZoneId) { _, _, _ -> bounds }
    operations.withCashLedgerRefresh(expectedWorkspace) { refresh ->
        store.defaultLedgerPage(refresh, input, limit)
    }
}

internal suspend fun defaultCashPositionPage(
    server: String?, expectedWorkspace: String?, limit: Int,
): CashListRead = withHost(server, false) { operations, store ->
    val bounds = nodeCalendar.bounds(null, null, null)
    val input = normalizeLocalCashLedgerQueryInput(CashFiltersDto(), bounds.timeZoneId) { _, _, _ -> bounds }
    operations.withAuthenticatedCachedLedger(expectedWorkspace, { binding, workspace ->
        store.authenticatedCashPositionPage(binding, workspace, input, limit)
    }) { current ->
        val snapshot = current.ledger.snapshot
        traceCashPhase("ledger_graph_start")
        val first = LocalCashLedgerQuery(snapshot, nodeCalendar::monthAt, ::traceCashPhase).cacheFirstPage(input, limit)
        if (!current.offline && snapshot.rulesVersion == CASH_RULES_VERSION) {
            store.cacheAuthenticatedCashPositionPage(current.ledger, first)
        }
        CashListRead(snapshot.workspaceId, snapshot.ledgerSeq, current.ledger.syncedAt, current.offline, first.page)
    }
}

internal suspend fun diagnosticCashPage(
    server: String?, expectedWorkspace: String?, mode: String, filters: CashFiltersDto, zone: String?,
    cursor: String?, startIndex: Int?, expectedSeq: Long?, limit: Int,
): CashListRead = withHost(server, false) { operations, store ->
    fun input() = nodeCalendar.bounds(filters.dateFrom, filters.dateTo, zone).let { bounds ->
        normalizeLocalCashLedgerQueryInput(filters, bounds.timeZoneId) { _, _, _ -> bounds }
    }
    val defaultInput = if (process.env.FT_DIAGNOSTIC_CASH_DEFAULT == "1" && mode in setOf("strict", "build")) {
        val bounds = nodeCalendar.bounds(null, null, null)
        normalizeLocalCashLedgerQueryInput(CashFiltersDto(), bounds.timeZoneId) { _, _, _ -> bounds }
    } else null
    val calculate: suspend (ClientLedgerRead) -> CashListRead = { current ->
        val snapshot = current.ledger.snapshot
        val query = LocalCashLedgerQuery(snapshot, nodeCalendar::monthAt, { stage, count -> traceCashPhase(stage, count) })
        val page = query.page(input(), cursor, startIndex, expectedSeq, limit)
        store.diagnosticListBuild(snapshot.workspaceId, snapshot.rulesVersion, current.ledger.syncedAt, query, defaultInput)
        CashListRead(snapshot.workspaceId, snapshot.ledgerSeq, current.ledger.syncedAt, current.offline, page)
    }
    if (mode == "build") calculate(operations.ledger(expectedWorkspace))
    else operations.withCachedLedger(expectedWorkspace, { workspace, seq, offline ->
        val hit = store.diagnosticListRead(workspace, seq, mode == "strict") { header, read, readFirst ->
            val queryInput = input()
            if (defaultInput != null && cursor == null && startIndex == null && expectedSeq == null &&
                queryInput.filters == defaultInput.filters && queryInput.start == null && queryInput.end == null) {
                val first = readFirst()
                if (first != null) readDiagnosticCashFirstPage(header.directory, first, read, queryInput, limit)?.let {
                    traceCashPhase("diagnostic_default_first_hit")
                    return@diagnosticListRead it
                }
            }
            val probe = if (process.env.FT_DIAGNOSTIC_COLUMN_EVIDENCE != null) NodeHost::traceCashColumn else null
            readDiagnosticCashList(header.directory, read, nodeCalendar::monthAt, queryInput, cursor, startIndex, expectedSeq, limit,
                columnProbe = probe, splitDecode = process.env.FT_DIAGNOSTIC_COLUMN_SPLIT == "1",
                scopeColumn = process.env.FT_DIAGNOSTIC_COLUMN_SCOPE == "1") { traceCashPhase(it) }
        }
        hit?.let { CashListRead(workspace, it.first.directory.ledgerSeq, it.first.syncedAt, offline, it.second) }
    }, calculate)
}

@Serializable
private data class DiagnosticStoredCashList(
    val stamp: String, val generation: String, val rules: String, val syncedAt: String, val directory: DiagnosticCashListDirectory,
)

@Serializable
private data class DiagnosticStoredCashFirstPage(
    val projectionRules: String, val columnDigest: String, val page: DiagnosticCashFirstPage,
)

@Serializable
private data class StoredCashFirstPage(
    val generation: String, val stamp: String, val ledgerRules: String, val projectionRules: String, val first: CachedCashFirstPage,
)

private class PublishedLedgerSections(val manifest: dynamic, val first: CachedCashFirstPage?)

internal suspend fun previewInvitation(server: String?, token: String) =
    ClientAccessOperations(nodeTransport(requireServerOrigin(server)), ::encodeUrlComponent).previewInvitation(token)

private fun requireServerOrigin(server: String?): String {
    val address = server ?: (process.env.FT_CLI_SERVER as String?) ?: throw CliFailure("missing_parameter", "--server")
    return NodeHost.serverOrigin(address) ?: throw CliFailure("invalid_parameter", "--server")
}

private class NodeReviewedRequest(var handle: dynamic) : ClientAuthenticatedCashImportRequest {
    override fun discardBytes() { handle = null }
}

private fun nodeTransport(origin: String) = ClientHttp { request ->
        val headers = js("Object.create(null)")
        for ((key, value) in request.headers) headers[key] = value
        val body = when (val input = request.body) {
            is ClientHttpBody.AuthenticatedJson -> {
                headers["Content-Type"] = "application/json"
                val source = (input as NodeReviewedRequest).handle
                check(source != null)
                source
            }
            is ClientHttpBody.Json -> input.text.also { headers["Content-Type"] = "application/json" }
            is ClientHttpBody.Statement -> NodeHost.statementBody(input.metadata, input.ref, input.name, input.mediaType, input.bytes)
            null -> null
        }
        val maxResponseBytes = when (request.path.substringBefore('?')) {
            LEDGER_CHANGES_PATH -> LEDGER_CHANGES_MAX_BYTES
            LEDGER_SNAPSHOT_PAGE_PATH -> LEDGER_SNAPSHOT_PAGE_MAX_BYTES
            CASH_IMPORT_RECEIPT_PAGE_PATH -> CASH_IMPORT_RECEIPT_PAGE_MAX_BYTES
            else -> 0
        }
        if (maxResponseBytes != 0) headers["Accept-Encoding"] = "gzip, identity"
        val result = NodeHost.request(origin, request.method, request.path, request.token, body, headers, maxResponseBytes).await()
        val status = result.status as Int
        if (status == 0) throw ClientNetworkUnavailable(IllegalStateException(result.diagnostic as String))
        if (status == -1) throw ClientOperationFailure("transport_error", cause = IllegalStateException(result.diagnostic as String))
        if (status == -2) throw ClientOperationFailure("protocol_error")
        ClientHttpResponse(status, result.body as String, (result.readPages as String?) == COMPATIBLE_READ_PAGES_VERSION)
    }
private const val largeImportRequestLength = 1024 * 1024

private class NodeSessionStore(
    private val database: dynamic,
    private val confirmingCashImport: Boolean,
) : ClientSessionStore, ClientAccountDirectorySnapshotStore, ClientImportPreparationSnapshotStore, ClientCashLedgerSectionsStore, ClientCashImportStore, ClientFusedCashCaptureStore, ClientCashCommandStore, ClientCashImportDisplayStore, ClientAuthenticatedCashImportStore {
    private data class WireProof(
        val binding: ClientStoredSession, val key: String, val parent: String?, val journal: String?,
        val source: String?, val version: Int, val digest: String, val batch: ClientAuthenticatedCashImport,
    )
    private var wireProof: WireProof? = null
    private var observedLedger: ObservedLedger? = null
    private var observedBatch: ObservedBatch? = null
    private var savedArchive: Pair<String, String>? = null
    private var savedConfirmation: SavedConfirmation? = null
    private var checkpointedConfirmation: SavedConfirmation? = null
    private var reviewRead: ReviewRead? = null
    private var reviewWorkspace: dynamic = null
    private var stagedReviewDisplay = false

    private data class SavedConfirmation(
        val key: String, val stamp: String, val receiptStamp: String?, val reviewedStamp: String?, val batch: ClientCashImportBatch,
    )

    private data class ReviewRead(
        val ledgerSlot: String, val ledgerStamp: String?, val batchSlot: String, val batchStamp: String?, val floor: Long?,
    )

    @Serializable
    private data class StoredReviewDisplayIndex(
        val planId: String, val ledgerSeq: String, val rules: String, val evaluatedAt: String,
        val batchStamp: String, val fileIds: List<String>, val batchDigest: String, val fileDigest: String,
        val blocks: Int, val blockDigest: String, val index: String,
    )

    private data class ObservedLedger(
        val slot: String, val stamp: String, val state: dynamic, val ledger: dynamic, val generation: String?,
    )

    private data class ObservedBatch(
        val key: String, val parentStamp: String?, val reviewedStamp: String?, val receiptStamp: String?,
        val batch: dynamic, val binding: ClientStoredSession, val reviewIdentity: String? = null,
    )

    suspend fun diagnosticListRead(
        workspace: String, remoteSeq: String?, strict: Boolean,
        page: (DiagnosticStoredCashList, (Int, Boolean) -> String, () -> DiagnosticCashFirstPage?) -> CashPageDto,
    ): Pair<DiagnosticStoredCashList, CashPageDto>? {
        val session = session() ?: return null
        val slot = slot(session, workspace)
        val base = "$slot.diagnostic-cash-list."
        val stamp = readLocalState { ledgerStamp(slot) } ?: return null
        val header = try {
            val text = database.read(base + "directory", "diagnostic_read_directory") as String? ?: return null
            Json.decodeFromString<DiagnosticStoredCashList>(text)
        } catch (_: Throwable) { return null }
        if (header.stamp != stamp || header.directory.workspace != workspace ||
            header.rules != com.finance.tracker.business.domain.CASH_RULES_VERSION ||
            remoteSeq != null && remoteSeq != header.directory.ledgerSeq) return null
        readLocalState {
            val manifest = database.readLedgerManifest(slot)
            if (manifest != null) database.verifyLedgerSnapshot(slot, manifest)
            else if (strict) database.authenticateDiagnosticLedger(slot)
            Unit
        }
        val prefix = base + header.generation + "."
        val result = try {
            page(header, { block, detail ->
                val name = if (detail) "details" else "columns"
                requireNotNull(database.read("$prefix$name.$block", "diagnostic_read_$name") as String?)
            }, {
                val text = database.read(prefix + "default-first", "diagnostic_read_default_first") as String?
                text?.let {
                    val first = Json.decodeFromString<DiagnosticStoredCashFirstPage>(it)
                    if (first.projectionRules != CASH_PROJECTION_RULES_VERSION) null
                    else {
                        check(database.verifyDiagnosticColumnDigest(prefix, header.directory.blocks, first.columnDigest) as Boolean)
                        first.page
                    }
                }
            })
        } catch (failure: com.finance.tracker.business.domain.CashProjectionFailure) {
            throw failure
        } catch (_: Throwable) {
            return null
        }
        if (readLocalState { ledgerStamp(slot) } != stamp) throw ClientOperationFailure("read_snapshot_changed")
        traceCashPhase("diagnostic_list_hit")
        return header to result
    }

    suspend fun diagnosticListBuild(
        workspace: String, rules: String, syncedAt: String,
        query: LocalCashLedgerQuery, defaultInput: LocalCashLedgerQueryInput?,
    ) {
        val session = session() ?: return
        val slot = slot(session, workspace)
        val stamp = ledgerStamp(slot) ?: return
        val base = "$slot.diagnostic-cash-list."
        val generation = newReference()
        val prefix = base + generation + "."
        traceCashPhase("diagnostic_list_build_start")
        try {
            val digest = if (defaultInput == null) null else database.diagnosticColumnDigest()
            val (directory, first) = query.writeDiagnosticCashList(defaultInput) { block, details, text ->
                val name = if (details) "details" else "columns"
                database.writeDiagnosticCashBlock("$prefix$name.$block", text, if (details) null else digest)
            }
            if (first != null) {
                val summary = DiagnosticStoredCashFirstPage(CASH_PROJECTION_RULES_VERSION, digest.digest("hex") as String, first)
                val text = Json.encodeToString(summary)
                // Keep the base block format and its largest supported block unchanged. A large calendar
                // summary can always use the complete original query.
                database.writeDiagnosticCashBlock(prefix + "default-first", text, null, true)
            }
            if (ledgerStamp(slot) != stamp) throw ClientOperationFailure("read_snapshot_changed")
            database.writeDiagnosticCashBlock(base + "directory",
                Json.encodeToString(DiagnosticStoredCashList(stamp, generation, rules, syncedAt, directory)))
            for (old in database.slots(base).unsafeCast<Array<String>>()) {
                if (old != base + "directory" && !old.startsWith(prefix)) database.remove(old)
            }
            traceCashPhase("diagnostic_list_build_ready")
        } catch (failure: Throwable) {
            database.removeByPrefix(prefix)
            throw failure
        }
    }

    var accessInvalidated = false
        private set

    override suspend fun session(): ClientStoredSession? = read("session")

    override suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean {
        val current = session()
        if (!sameState(previous, current)) return false
        forgetImportObservations()
        if (current?.token != session.token || current.session.user != session.session.user) database.clear()
        database.write("session", Json.encodeToString(session))
        return true
    }

    override suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession): Boolean {
        if (!sameState(previous, session())) return false
        if (!sameState(previous, session)) forgetImportObservations()
        val retain = session.session.workspaces.map { it.id }.toSet()
        previous.session.workspaces.filter { it.id !in retain }.forEach { forgetWorkspace(previous, it.id) }
        database.write("session", Json.encodeToString(session))
        return true
    }

    private fun sameState(first: ClientStoredSession?, second: ClientStoredSession?): Boolean =
        first?.token == second?.token && first?.session == second?.session

    suspend fun withoutLedgerWriteLock(sessionCheck: Boolean, request: suspend () -> ClientHttpResponse): ClientHttpResponse {
        observedLedger = null
        forgetImportObservations()
        readLocalState { database.releaseImportRead() }
        var denied = false
        try {
            return request().also { denied = it.status == 401 || it.status == 403 }
        } finally {
            readLocalState {
                if (sessionCheck || denied) database.resumeLedgerReadWaitingForLock().unsafeCast<Promise<Unit>>().await()
                else database.resumeImportWrite()
            }
        }
    }

    private fun ledgerStamp(slot: String): String? =
        (database.stateStamp("$slot.snapshot.manifest", true) as String?) ?: stateStamp(slot)

    private fun ledgerManifest(slot: String, workspace: String): dynamic = readLocalState {
        val manifest = database.readLedgerManifest(slot)
        if (manifest != null) check(manifest.workspace == workspace)
        manifest
    }

    override suspend fun indexedLedgerVersion(session: ClientStoredSession, workspaceId: String,
        remoteSeq: String): ClientLedgerCacheVersion? = readAuthenticatedLedgerVersion(session, workspaceId, remoteSeq)

    override suspend fun authenticatedLedgerVersion(session: ClientStoredSession, workspaceId: String): ClientLedgerCacheVersion? =
        readAuthenticatedLedgerVersion(session, workspaceId, skipSeq = null)

    private fun readAuthenticatedLedgerVersion(session: ClientStoredSession, workspaceId: String,
        skipSeq: String?): ClientLedgerCacheVersion? {
        val slot = slot(session, workspaceId)
        val manifest = ledgerManifest(slot, workspaceId) ?: return null
        if (skipSeq != null && manifest.ledgerSeq == skipSeq) return null
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        return ClientLedgerCacheVersion(manifest.generation as String, manifest.ledgerSeq as String)
    }

    override suspend fun ledgerSectionSource(binding: ClientStoredSession, workspace: String,
        verifyAuthority: Boolean): ClientLedgerSectionSource {
        val slot = slot(binding, workspace)
        val stamp = readLocalState { ledgerStamp(slot) }
        val manifest = ledgerManifest(slot, workspace)
        if (manifest?.format == 2 && manifest.rules == CASH_RULES_VERSION) {
            if (verifyAuthority) readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
            return ClientLedgerSectionSource(stamp,
                ClientLedgerCacheVersion(manifest.generation as String, manifest.ledgerSeq as String), manifest.epoch as String)
        }
        if (!verifyAuthority) return ClientLedgerSectionSource(stamp)
        val proof = authenticatedImportAccountLedger(binding, workspace)
        if (proof != null) {
            proof.second()
            return ClientLedgerSectionSource(stamp, proof.first)
        }
        val state = ledgerState(binding, workspace)
        val version = state.ledger?.snapshot?.ledgerSeq?.let { seq ->
            state.generation?.let { ClientLedgerCacheVersion(it, seq) }
        }
        return ClientLedgerSectionSource(stamp, version)
    }

    override suspend fun refreshPendingLedgerSections(binding: ClientStoredSession, source: ClientLedgerSectionSource,
        refresh: ClientCashLedgerRefresh): Boolean {
        val workspace = refresh.workspace
        val slot = slot(binding, workspace)
        if (source.stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
        val remote = refresh.version ?: return source.version != null || refresh.offlineRead().offline
        if (source.version?.ledgerSeq == remote.ledgerSeq && (source.epoch == null || source.epoch == remote.epoch)) return false
        if (source.epoch != null) {
            val manifest = ledgerManifest(slot, workspace)
            val current = try { refreshLedgerSections(binding, slot, manifest, source.stamp, refresh) }
            catch (_: ClientNetworkUnavailable) { return refresh.offlineRead().offline }
            if (current != null) return false
        }
        val changedEpoch = source.epoch != null && source.epoch != remote.epoch
        return refresh.fullRead(changedEpoch, changedEpoch && remote.epoch != null) { session, generation, ledger, epoch ->
            if (source.stamp != readLocalState { ledgerStamp(slot) }) false
            else if (epoch == null || ledger.snapshot.rulesVersion != CASH_RULES_VERSION)
                saveValidatedLedger(session, generation, ledger)
            else saveVersionedLedgerSections(session, generation, ledger, epoch, source.stamp)
        }.offline
    }

    suspend fun defaultLedgerPage(refresh: ClientCashLedgerRefresh, input: LocalCashLedgerQueryInput, limit: Int): CashListRead {
        val binding = session() ?: throw ClientOperationFailure("session_changed")
        val workspace = refresh.workspace
        val slot = slot(binding, workspace)
        val stamp = readLocalState { ledgerStamp(slot) }
        val manifest = ledgerManifest(slot, workspace)
        val remote = refresh.version
        val remoteEpoch = remote?.epoch
        val oldEpoch = manifest?.epoch as String?
        val validEpoch = remote == null || oldEpoch == remoteEpoch
        if (validEpoch) {
            cachedFirstPage(workspace, remote?.ledgerSeq, input, limit)?.let { return it.copy(offline = remote == null) }
            if (manifest?.format == 2 && manifest.rules == CASH_RULES_VERSION &&
                (remote == null || manifest.ledgerSeq == remote.ledgerSeq)) {
                readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
                return firstFromSections(slot, manifest, input, limit, offline = remote == null)
            }
        }
        val next = try { refreshLedgerSections(binding, slot, manifest, stamp, refresh, input) }
        catch (_: ClientNetworkUnavailable) {
            cachedFirstPage(workspace, null, input, limit)?.let { return it.copy(offline = true) }
            return firstFromFull(refresh.offlineRead(), input, limit)
        }
        if (next != null) return withPublishedLedger {
            val first = next.first
            if (first == null) firstFromSections(slot, next.manifest, input, limit, offline = false)
            else {
                traceCashPhase("ledger_first_account_reused")
                writeCachedFirstPage(slot, next.manifest.generation as String, next.manifest.rules as String, first)
                CashListRead(workspace, next.manifest.ledgerSeq as String, next.manifest.syncedAt as String,
                    false, first.firstPage(workspace, input, limit))
            }
        }
        val forceRemote = !validEpoch || remoteEpoch != null && manifest?.rules != CASH_RULES_VERSION
        val resetVersionFloor = remoteEpoch != null && !validEpoch
        val current = refresh.fullRead(forceRemote, resetVersionFloor) { session, generation, ledger, epoch ->
            saveVersionedLedgerSections(session, generation, ledger, epoch, stamp)
        }
        return withPublishedLedger { firstFromFull(current, input, limit) }
    }

    private suspend fun refreshLedgerSections(binding: ClientStoredSession, slot: String, manifest: dynamic,
        stamp: String?, refresh: ClientCashLedgerRefresh, defaultInput: LocalCashLedgerQueryInput? = null): PublishedLedgerSections? {
        val remote = refresh.version ?: return null
        val epoch = remote.epoch ?: return null
        if (manifest?.format != 2 || manifest.rules != CASH_RULES_VERSION || manifest.epoch != epoch) return null
        val base = manifest.ledgerSeq as String
        if (base.toLong() >= remote.ledgerSeq.toLong()) return null
        val patch = refresh.readChanges(base, epoch) ?: return null
        validateLedgerChanges(refresh.workspace, base, remote, patch)
        if (patch.rulesVersion != CASH_RULES_VERSION || patch.changes == null) return null
        if (stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
        return applySectionChanges(binding, slot, manifest, patch, defaultInput)
    }

    private inline fun <T> withPublishedLedger(query: () -> T): T =
        try { query() } catch (failure: CashProjectionDomainFailure) {
            forgetImportObservations()
            database.checkpoint()
            throw failure
        }

    override suspend fun saveVersionedLedgerSections(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger,
        epoch: String?, expectedStamp: String?): Boolean {
        val snapshot = ledger.snapshot
        if (!sameState(binding, session())) return false
        val slot = slot(binding, snapshot.workspaceId)
        if (readLocalState { ledgerStamp(slot) } != expectedStamp) return false
        val previous = ledgerManifest(slot, snapshot.workspaceId)
        val legacyStamp = if (previous == null) {
            val old = read<ClientLedgerState>(slot) ?: ClientLedgerState()
            if (old.generation != generation) return false
            if (old.ledger?.snapshot?.workspaceId?.let { it != snapshot.workspaceId } == true)
                throw ClientOperationFailure("local_state_unreadable")
            if (expectedStamp != null && old.ledger == null) return saveLedger(binding, generation, ledger)
            expectedStamp
        } else {
            if (previous.generation != generation) return false
            null
        }
        if (epoch == null || snapshot.rulesVersion != CASH_RULES_VERSION) {
            if (previous != null) readLocalState { database.verifyLedgerSnapshot(slot, previous) }
            return saveLedger(binding, generation, ledger)
        }
        val meta = sectionMetadata(snapshot.workspaceId, snapshot.ledgerSeq, snapshot.rulesVersion,
            snapshot.facts.categoryDirectoryRevision, ledger.syncedAt, epoch)
        val parts = LedgerSnapshotSection.entries.map { section ->
            newLedgerSection(section.wireName, ledgerCacheSectionText(section, snapshot.facts))
        } + listOf<dynamic>(newLedgerSection(BINDING_ORDER_INDEX, ledgerCacheRows(sourceOrderBindings(snapshot.facts.cashSourceBindings))))
        return publishSections(slot, previous?.generation as String?, meta, parts, legacyStamp)
    }

    private fun validateLedgerChanges(workspace: String, base: String, remote: LedgerChangeVersionDto, patch: LedgerChangesDto) {
        if (patch.workspaceId != workspace || patch.baseLedgerSeq != base || patch.ledgerSeq != remote.ledgerSeq ||
            patch.changes != null && patch.epoch != remote.epoch)
            throw ClientOperationFailure("protocol_error")
    }

    private suspend fun applySectionChanges(binding: ClientStoredSession, slot: String, old: dynamic, delta: LedgerChangesDto,
        defaultInput: LocalCashLedgerQueryInput?): PublishedLedgerSections {
        val sections = checkNotNull(delta.changes)
        val bySection = sections.associateBy { it.section }
        if (bySection.size != sections.size || bySection.keys.any { it !in ledgerDeltaSections } ||
            sections.sumOf { it.rows.size + it.deleted.size } > 512)
            throw ClientOperationFailure("protocol_error")
        val generation = old.generation as String
        val oldIndex = bindingIndex(old)
        var newAccount: String? = null
        val trackAccount: ((String) -> Unit)? =
            if (defaultInput != null && oldIndex != null && bySection.size == 1 && ACCOUNTS.wireName in bySection)
                ({ id: String -> newAccount = id })
            else null
        val parts = LedgerSnapshotSection.entries.map { section ->
            val patch = bySection[section.wireName]
            if (patch == null) reusedLedgerSection(section.wireName, generation)
            else {
                val text = readLocalState { database.readLedgerSection(slot, old, section.wireName) as String }
                newLedgerSection(section.wireName, ledgerSectionChanges(section, text, patch, trackAccount))
            }
        } + if (oldIndex != null) listOf(reusedLedgerSection(BINDING_ORDER_INDEX, generation)) else emptyList()
        val first = newAccount?.let { id ->
            val cached = readCachedFirstPage(slot, old)?.first
            cached?.afterAccountCreation(id, delta.ledgerSeq.toLong())?.takeIf { next ->
                try {
                    next.firstPage(delta.workspaceId, checkNotNull(defaultInput), 50)
                    true
                } catch (_: IllegalStateException) {
                    false
                } catch (_: IllegalArgumentException) {
                    false
                }
            }
        }
        if (!sameState(binding, session())) throw ClientOperationFailure("session_changed")
        val meta = sectionMetadata(delta.workspaceId, delta.ledgerSeq, delta.rulesVersion, old.categoryDirectoryRevision as String,
            Date().toISOString(), checkNotNull(delta.epoch))
        traceCashPhase("ledger_delta_publish_start")
        if (!publishSections(slot, generation, meta, parts)) throw ClientOperationFailure("read_snapshot_changed")
        val current = ledgerManifest(slot, delta.workspaceId) ?: throw ClientOperationFailure("read_snapshot_changed")
        traceCashPhase("ledger_delta_publish_return")
        val canReuse = first != null && current.rules == old.rules && current.categoryDirectoryRevision == old.categoryDirectoryRevision &&
            kotlin.js.JSON.stringify(bindingIndex(current)) == kotlin.js.JSON.stringify(oldIndex)
        return PublishedLedgerSections(current, first.takeIf { canReuse })
    }

    private fun sectionMetadata(workspace: String, seq: String, rules: String, categoryRevision: String,
        syncedAt: String, epoch: String): dynamic {
        val meta = js("Object.create(null)")
        meta.generation = newReference()
        meta.workspace = workspace
        meta.ledgerSeq = seq
        meta.rules = rules
        meta.categoryDirectoryRevision = categoryRevision
        meta.syncedAt = syncedAt
        meta.epoch = epoch
        return meta
    }

    private fun publishSections(slot: String, previous: String?, meta: dynamic, parts: List<dynamic>, legacyStamp: String? = null): Boolean {
        val saved = readLocalState { database.publishLedgerSections(slot, previous, meta, parts.toTypedArray(), legacyStamp) as Boolean }
        if (saved) observedLedger = null
        return saved
    }

    private fun bindingIndex(manifest: dynamic): dynamic =
        (manifest.sections as Array<dynamic>).firstOrNull { it.name == BINDING_ORDER_INDEX }

    private fun hasBindingIndex(manifest: dynamic): Boolean = bindingIndex(manifest) != null

    private fun firstFromSections(slot: String, manifest: dynamic, input: LocalCashLedgerQueryInput,
        limit: Int, offline: Boolean): CashListRead {
        traceCashPhase("ledger_first_from_sections_start")
        val workspace = manifest.workspace as String
        val version = manifest.ledgerSeq as String
        val order = if (hasBindingIndex(manifest)) try {
            Json.decodeFromString<List<List<String>>>(database.readLedgerSection(slot, manifest, BINDING_ORDER_INDEX) as String)
                .takeIf { rows -> rows.all { it.size == 6 } }
        } catch (_: Throwable) { null } else null
        val facts = CashLedgerReadFacts(workspace, version,
            sectionRows<LedgerAccountFactDto>(slot, manifest, ACCOUNTS),
            sectionRows<LedgerCategoryFactDto>(slot, manifest, CASH_CATEGORIES),
            sectionRows<LedgerCashTransactionFactDto>(slot, manifest, CASH_TRANSACTIONS),
            sectionRows<LedgerCashComponentFactDto>(slot, manifest, CASH_TRANSACTION_COMPONENTS),
            sectionRows<LedgerCashRelationFactDto>(slot, manifest, TRANSACTION_RELATIONS),
            sectionRows<LedgerCashIssueFactDto>(slot, manifest, CASH_TRANSACTION_ISSUES),
            sectionRows<LedgerCashEntryFactDto>(slot, manifest, CASH_ENTRIES),
            sectionRows<LedgerCashEntryMemberFactDto>(slot, manifest, CASH_ENTRY_MEMBERS),
            sectionRows<LedgerInvestmentFundingFactDto>(slot, manifest, CASH_INVESTMENT_FUNDING_RELATIONS),
            order ?: sourceOrderBindings(sectionRows<LedgerSourceBindingFactDto>(slot, manifest, CASH_SOURCE_BINDINGS)))
        val first = LocalCashLedgerQuery.cacheDefaultFirstPage(facts, nodeCalendar::monthAt, input, ::traceCashPhase)
        writeCachedFirstPage(slot, manifest.generation as String, manifest.rules as String, first)
        traceCashPhase("ledger_first_from_sections_end")
        return CashListRead(workspace, version, manifest.syncedAt as String, offline, first.firstPage(workspace, input, limit))
    }

    private inline fun <reified T> sectionRows(slot: String, manifest: dynamic, section: LedgerSnapshotSection): List<T> =
        readLocalState { Json.decodeFromString<List<T>>(database.readLedgerSection(slot, manifest, section.wireName) as String) }

    private suspend fun firstFromFull(current: ClientLedgerRead, input: LocalCashLedgerQueryInput, limit: Int): CashListRead {
        val snapshot = current.ledger.snapshot
        val first = LocalCashLedgerQuery.cacheDefaultFirstPage(snapshot, nodeCalendar::monthAt, input, ::traceCashPhase)
        cacheFirstPage(current.ledger, first)
        return CashListRead(snapshot.workspaceId, snapshot.ledgerSeq, current.ledger.syncedAt, current.offline,
            first.firstPage(snapshot.workspaceId, input, limit))
    }

    suspend fun cachedFirstPage(workspace: String, remoteSeq: String?, input: LocalCashLedgerQueryInput,
        limit: Int): CashListRead? {
        val current = session() ?: return null
        val slot = slot(current, workspace)
        val manifest = ledgerManifest(slot, workspace) ?: return null
        val seq = manifest.ledgerSeq as String
        if (remoteSeq != null && seq != remoteSeq) return null
        val cached = readCachedFirstPage(slot, manifest) ?: return null
        val page = try { cached.first.firstPage(workspace, input, limit) } catch (_: Throwable) { return null }
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        traceCashPhase("ledger_snapshot_first_hit")
        return CashListRead(workspace, seq, manifest.syncedAt as String, false, page)
    }

    fun authenticatedCashPositionPage(binding: ClientStoredSession, workspace: String, input: LocalCashLedgerQueryInput,
        limit: Int): Pair<ClientLedgerCacheVersion, (Boolean) -> CashListRead>? {
        val slot = slot(binding, workspace)
        val manifest = ledgerManifest(slot, workspace) ?: return null
        val cached = readCachedFirstPage(slot, manifest, "$slot.snapshot.position-first") ?: return null
        val page = try { cached.first.firstPositionPage(input, limit) } catch (_: IllegalStateException) { return null }
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        val version = ClientLedgerCacheVersion(cached.generation, manifest.ledgerSeq as String)
        val syncedAt = manifest.syncedAt as String
        return version to { offline ->
            if (cached.stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
            traceCashPhase("ledger_snapshot_first_hit")
            CashListRead(workspace, version.ledgerSeq, syncedAt, offline, page)
        }
    }

    private fun readCachedFirstPage(slot: String, manifest: dynamic, derivedSlot: String = "$slot.snapshot.first"): StoredCashFirstPage? {
        val rules = manifest.rules as String
        if (rules != CASH_RULES_VERSION) return null
        val cached = try {
            val text = database.read(derivedSlot, "ledger_snapshot_first_payload") as String?
            text?.let { Json.decodeFromString<StoredCashFirstPage>(it) }
        } catch (_: Throwable) {
            null
        } ?: return null
        if (cached.generation != manifest.generation || cached.stamp != readLocalState { ledgerStamp(slot) } ||
            cached.projectionRules != CASH_PROJECTION_RULES_VERSION ||
            cached.ledgerRules != rules || cached.first.page.projectionVersion.toString() != manifest.ledgerSeq) return null
        return cached
    }

    suspend fun cacheAuthenticatedCashPositionPage(ledger: ClientStoredLedger, first: CachedCashFirstPage) {
        val binding = session() ?: return
        val workspace = ledger.snapshot.workspaceId
        val slot = slot(binding, workspace)
        val observed = observedLedger ?: return
        if (observed.slot != slot || observed.ledger?.deref() !== ledger ||
            observed.stamp != readLocalState { ledgerStamp(slot) }) return
        val manifest = ledgerManifest(slot, workspace) ?: return
        if (manifest.generation != observed.generation) return
        val cached = StoredCashFirstPage(manifest.generation as String, observed.stamp, ledger.snapshot.rulesVersion,
            CASH_PROJECTION_RULES_VERSION, first)
        database.writeCashPositionPage("$slot.snapshot.position-first", Json.encodeToString(cached))
    }

    suspend fun cacheFirstPage(ledger: ClientStoredLedger, first: CachedCashFirstPage) {
        val current = session() ?: throw ClientOperationFailure("session_changed")
        val workspace = ledger.snapshot.workspaceId
        val slot = slot(current, workspace)
        val manifest = readLocalState { database.readLedgerManifest(slot) }
        val generation = if (manifest == null) {
            val observed = observedLedger
            if (observed == null || observed.slot != slot || observed.stamp != readLocalState { ledgerStamp(slot) } ||
                observed.ledger == null || observed.ledger.deref() !== ledger)
                throw ClientOperationFailure("read_snapshot_changed")
            val previousGeneration = observed.generation ?: newReference()
            writeLedgerSnapshot(slot, previousGeneration, ledger)
            observedLedger = null
            previousGeneration
        } else {
            if (manifest.workspace != workspace || manifest.ledgerSeq != ledger.snapshot.ledgerSeq ||
                manifest.rules != ledger.snapshot.rulesVersion)
                throw ClientOperationFailure("read_snapshot_changed")
            manifest.generation as String
        }
        writeCachedFirstPage(slot, generation, ledger.snapshot.rulesVersion, first)
    }

    private fun writeCachedFirstPage(slot: String, generation: String, rules: String, first: CachedCashFirstPage) {
        val stamp = checkNotNull(readLocalState { ledgerStamp(slot) })
        val cached = StoredCashFirstPage(generation, stamp, rules, CASH_PROJECTION_RULES_VERSION,
            first.copy(page = first.page.copy(monthPositions = emptyList())))
        database.writeDiagnosticCashBlock("$slot.snapshot.first", Json.encodeToString(cached), null, true)
    }

    override suspend fun ledgerState(session: ClientStoredSession, workspaceId: String): ClientLedgerState {
        val key = slot(session, workspaceId)
        val stamp = readLocalState { ledgerStamp(key) }
        val previous = observedLedger
        if (previous?.slot == key && previous.stamp == stamp) {
            val cached = previous.state.deref() as ClientLedgerState?
            if (cached != null) return cached
        }
        val state = readLocalState {
            val manifest = database.readLedgerManifest(key)
            if (manifest == null) read<ClientLedgerState>(key) ?: ClientLedgerState()
            else {
                val decoded = Json.decodeFromString<ClientLedgerState>(database.readLedgerSnapshot(key, manifest) as String)
                val ledger = checkNotNull(decoded.ledger)
                check(decoded.generation == manifest.generation && ledger.snapshot.workspaceId == manifest.workspace &&
                    ledger.snapshot.ledgerSeq == manifest.ledgerSeq && ledger.snapshot.rulesVersion == manifest.rules &&
                    ledger.syncedAt == manifest.syncedAt)
                decoded
            }
        }
        traceCashPhase("ledger_cache_decoded")
        if (state.ledger?.snapshot?.workspaceId?.let { it != workspaceId } == true)
            throw ClientOperationFailure("local_state_unreadable")
        observedLedger = stamp?.let { ObservedLedger(key, it, weakReference(state), state.ledger?.let(::weakReference), state.generation) }
        return state
    }

    private class AccountSnapshotProof(val version: ClientLedgerCacheVersion, val accounts: List<LedgerAccountFactDto>,
        val requireGeneration: () -> Unit)

    override fun authenticatedAccountFacts(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, () -> List<LedgerAccountFactDto>>? {
        val proof = accountSnapshotProof(binding, workspace) ?: return null
        return proof.version to {
            proof.requireGeneration()
            proof.accounts
        }
    }

    fun authenticatedCategoryDirectory(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, (Boolean) -> CategoryDirectoryDto>? {
        val slot = slot(binding, workspace)
        val manifest = ledgerManifest(slot, workspace) ?: return null
        if (manifest.rules != CASH_RULES_VERSION) return null
        val cached = when (manifest.format) {
            1 -> {
                val text = readLocalState { database.readCategoryDirectorySidecar(slot, manifest) as String? } ?: return null
                try { Json.decodeFromString<CategoryDirectoryFacts>(text) }
                catch (_: IllegalArgumentException) { return null }
            }
            2 -> {
                val descriptor = (manifest.sections as Array<dynamic>).firstOrNull { it.name == CASH_CATEGORIES.wireName }
                    ?: return null
                if ((descriptor.bytes as Int) !in 1..65_536) return null
                null
            }
            else -> return null
        }
        val stamp = checkNotNull(readLocalState { ledgerStamp(slot) })
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        val version = ClientLedgerCacheVersion(manifest.generation as String, manifest.ledgerSeq as String)
        return version to {
            if (stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
            val facts = cached ?: CategoryDirectoryFacts(manifest.categoryDirectoryRevision as String,
                sectionRows<LedgerCategoryFactDto>(slot, manifest, CASH_CATEGORIES))
            traceCashPhase("category_authenticated_read", facts.categories.size)
            buildLocalCashCategoryDirectory(facts.categories, facts.revision)
        }
    }

    private fun accountSnapshotProof(binding: ClientStoredSession, workspace: String): AccountSnapshotProof? {
        val slot = slot(binding, workspace)
        val manifest = ledgerManifest(slot, workspace) ?: return null
        if (manifest.format != 1) return null
        val text = readLocalState { database.readAccountDirectorySidecar(slot, manifest) as String? } ?: return null
        val accounts = try { Json.decodeFromString<List<LedgerAccountFactDto>>(text) } catch (_: Exception) { return null }
        val stamp = readLocalState { ledgerStamp(slot) } ?: return null
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        return AccountSnapshotProof(ClientLedgerCacheVersion(manifest.generation as String, manifest.ledgerSeq as String), accounts) {
            if (stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
        }
    }

    override fun authenticatedImportPreparation(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, () -> CashImportPreparationFacts>? {
        val slot = slot(binding, workspace)
        val manifest = ledgerManifest(slot, workspace) ?: return null
        if (manifest.format != 1 || manifest.rules != CASH_RULES_VERSION) return null
        val text = readLocalState { database.readImportPreparationSidecar(slot, manifest) as String? } ?: return null
        val facts = try { Json.decodeFromString<CashImportPreparationFacts>(text) }
            catch (_: IllegalArgumentException) { return null }
        val stamp = checkNotNull(readLocalState { ledgerStamp(slot) })
        readLocalState { database.verifyLedgerSnapshot(slot, manifest) }
        return ClientLedgerCacheVersion(manifest.generation as String, manifest.ledgerSeq as String) to {
            if (stamp != readLocalState { ledgerStamp(slot) }) throw ClientOperationFailure("read_snapshot_changed")
            facts
        }
    }

    override suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean =
        saveLedgerState(session, expectedGeneration, ledger, false)

    override suspend fun saveValidatedLedger(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger): Boolean =
        saveLedgerState(binding, generation, ledger, true)

    private suspend fun saveLedgerState(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger,
        proveAccounts: Boolean): Boolean {
        val workspace = ledger.snapshot.workspaceId
        if (!sameState(session, session())) return false
        val slot = slot(session, workspace)
        val manifest = ledgerManifest(slot, workspace)
        val generation = if (manifest == null) ledgerState(session, workspace).generation else manifest.generation as String
        if (generation != expectedGeneration) return false
        writeLedgerSnapshot(slot, newReference(), ledger, proveAccounts)
        observedLedger = null
        return true
    }

    private fun writeLedgerSnapshot(slot: String, generation: String, ledger: ClientStoredLedger,
        proveAccounts: Boolean = false) {
        val accounts = if (proveAccounts && ledger.snapshot.facts.accounts.size <= 256) AccountSectionCopy() else null
        val parts = ledgerCacheText(generation, ledger, accounts?.let { it::collect })
        val meta = js("Object.create(null)")
        meta.generation = generation
        meta.workspace = ledger.snapshot.workspaceId
        meta.ledgerSeq = ledger.snapshot.ledgerSeq
        meta.rules = ledger.snapshot.rulesVersion
        meta.syncedAt = ledger.syncedAt
        val cursorFactory = {
            val cursor = parts.iterator()
            val next: () -> String? = { if (cursor.hasNext()) cursor.next() else null }
            next
        }
        val preparation = if (proveAccounts && ledger.snapshot.rulesVersion == CASH_RULES_VERSION &&
            boundedImportPreparation(ledger.snapshot.facts)) {
            { Json.encodeToString(CashImportPreparationFacts(ledger.snapshot.facts)) }
        } else null
        val categoryFacts = ledger.snapshot.facts.takeIf {
            proveAccounts && ledger.snapshot.rulesVersion == CASH_RULES_VERSION && boundedCategoryDirectory(it)
        }?.let { CategoryDirectoryFacts(it.categoryDirectoryRevision, it.cashCategories) }
        database.writeLedgerSnapshot(slot, meta, cursorFactory, accounts?.let { it::text }, preparation,
            categoryFacts?.let { facts -> { Json.encodeToString(facts) } })
    }

    private fun boundedCategoryDirectory(facts: LedgerFactsDto): Boolean {
        if (facts.cashCategories.size > 256) return false
        var remaining = 8_192 - facts.categoryDirectoryRevision.length
        for (row in facts.cashCategories) {
            for (text in listOf(row.id, row.parentId, row.parentScopeKey, row.name, row.normalizedName, row.description,
                row.categoryPath, row.sortOrder, row.revision, row.createdAt, row.updatedAt)) {
                if ((text?.length ?: 0) > remaining) return false
                remaining -= text?.length ?: 0
            }
        }
        return remaining >= 0
    }

    private fun boundedImportPreparation(facts: LedgerFactsDto): Boolean {
        val accounts = facts.accounts
        val aliases = facts.accountAliases
        val mappings = facts.statementAccountMappings
        if (accounts.size > 256 || aliases.size > 256 || mappings.size > 256) return false
        // JSON escaping needs at most six units per original UTF-16 unit.
        var remaining = 16_384L - 256L * (accounts.size + aliases.size + mappings.size) - 256
        fun fits(vararg fields: String?): Boolean {
            for (field in fields) remaining -= 6L * (field?.length ?: 0)
            return remaining >= 0
        }
        return accounts.all { fits(it.id, it.revision, it.type) } &&
            aliases.all { fits(it.id, it.aliasType, it.aliasValue, it.accountId, it.createdAt, it.updatedAt) } &&
            mappings.all { fits(it.id, it.sourceType, it.identityKind, it.sourceAccountKey, it.accountId,
                it.confirmedBy, it.revision, it.createdAt, it.updatedAt) }
    }

    override suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String) {
        forgetImportObservations()
        val workspaceSlot = slot(session, workspaceId)
        database.write(workspaceSlot, Json.encodeToString(ClientLedgerState(newReference())))
        database.removeByPrefix("$workspaceSlot.")
        accessInvalidated = true
    }

    override suspend fun clear(session: ClientStoredSession) {
        if (session().let { it?.token == session.token && it.session.user == session.session.user }) {
            forgetImportObservations()
            database.clear()
            accessInvalidated = true
        }
    }

    private fun slot(session: ClientStoredSession, workspaceId: String): String =
        database.workspaceSlot(session.token, session.session.user.email, workspaceId) as String

    override suspend fun batches(session: ClientStoredSession, workspaceId: String): List<ClientCashImportListing> {
        val prefix = "${slot(session, workspaceId)}.import."
        return database.slots(prefix).unsafeCast<Array<String>>()
            .filterNot { ".file." in it }.map { key ->
                checkNotNull(readPreviewBatch(key, key.removePrefix(prefix), listing = true)).listing()
            }
    }

    override suspend fun read(session: ClientStoredSession, workspaceId: String, batchId: String): ClientCashImportBatch? {
        val key = "${slot(session, workspaceId)}.import.$batchId"
        val observed = observedBatch
        val previous = observed?.let { it.batch.deref() as ClientCashImportBatch? }
        if (observed != null && previous?.submission?.receipt != null &&
            observed.key == key && sameState(session, observed.binding) &&
            readLocalState { stateStamp(key) == observed.parentStamp &&
                stateStamp(committedReceiptSlot(key)) == observed.receiptStamp &&
                stateStamp(reviewedSlot(key)) == observed.reviewedStamp }) return previous
        observedBatch = null
        val checkpointed = checkpointedConfirmation
        checkpointedConfirmation = null
        if (checkpointed?.key == key && stateStamp(key) == checkpointed.stamp &&
            stateStamp(committedReceiptSlot(key)) == checkpointed.receiptStamp &&
            stateStamp(reviewedSlot(key)) == checkpointed.reviewedStamp)
            return observeBatch(session, key, checkpointed.batch)
        val batch = readPreviewBatch(key, batchId) ?: return null
        if (batch.result != null || batch.planId == null) return batch
        if (batch.submission != null) return observeBatch(session, key, batch)
        val slot = reviewedSlot(key)
        val envelope = if (confirmingCashImport) readReviewedEnvelope(slot) else null
        val review = envelope?.review ?: if (confirmingCashImport) null else readState(slot, ::decodeReviewedCommand)
        if (review == null || review.planId != batch.planId || review.revision != batch.revision ||
            review.ledgerSeq != batch.ledgerSeq) return batch
        return observeBatch(session, key, batch.copy(reviewed = review.command), envelope?.digest)
    }

    private fun reviewDisplaySlot(batch: String): String = "$batch.file.display-v1"

    private fun readReviewDisplayIndex(batch: String): StoredReviewDisplayIndex? {
        val saved = read<StoredReviewDisplayIndex>(reviewDisplaySlot(batch)) ?: return null
        return saved.takeIf { stateStamp(batch) == it.batchStamp }
    }

    private fun reviewDependencies(batch: String, files: List<String>): List<String> =
        files.map { "$batch.file.$it" }

    private fun reviewDigest(slots: List<String>, label: String): String =
        readLocalState { database.reviewCiphertextDigest(slots.toTypedArray(), label) as String }

    private fun displaySlots(root: String, count: Int): List<String> = List(count) { "$root.block.$it" }

    private fun reviewFloorSlot(ledgerSlot: String): String = "$ledgerSlot.snapshot.review-floor"

    private fun reviewFloor(ledgerSlot: String): Long? =
        readLocalState { read<String>(reviewFloorSlot(ledgerSlot))?.toLong() }

    override fun observeReviewLedgerVersion(session: ClientStoredSession, workspaceId: String, remoteLedgerSeq: String?): Long? {
        val ledgerSlot = slot(session, workspaceId)
        val saved = reviewFloor(ledgerSlot)
        val remote = remoteLedgerSeq?.toLong()
        if (remote != null && (saved == null || remote > saved)) {
            database.write(reviewFloorSlot(ledgerSlot), Json.encodeToString(remote.toString()))
            return remote
        }
        return saved
    }

    override suspend fun readReviewedDisplay(
        session: ClientStoredSession, workspaceId: String, batchId: String, remoteLedgerSeq: String?, minimumLedgerSeq: Long?,
    ): CashImportReviewView? {
        val ledgerSlot = slot(session, workspaceId)
        val batch = "$ledgerSlot.import.$batchId"
        val saved = readReviewDisplayIndex(batch) ?: return null
        if (saved.rules != CASH_RULES_VERSION || remoteLedgerSeq != null && saved.ledgerSeq != remoteLedgerSeq ||
            minimumLedgerSeq != null && saved.ledgerSeq.toLong() < minimumLedgerSeq) return null

        val manifest = ledgerManifest(ledgerSlot, workspaceId)
        if (manifest != null) {
            if (manifest.ledgerSeq != saved.ledgerSeq || manifest.rules != saved.rules) return null
            readLocalState { database.verifyLedgerSnapshot(ledgerSlot, manifest) }
        } else {
            val legacy = ledgerState(session, workspaceId).ledger?.snapshot ?: return null
            if (legacy.ledgerSeq != saved.ledgerSeq || legacy.rulesVersion != saved.rules) return null
        }
        val root = reviewDisplaySlot(batch)
        return readLocalState {
            val captured = reviewDependencies(batch, saved.fileIds)
            check(reviewDigest(listOf(batch), "review_display_batch_verified") == saved.batchDigest)
            check(reviewDigest(captured, "review_display_files_verified") == saved.fileDigest)
            check(saved.blocks in 0..100_000)
            check(reviewDigest(displaySlots(root, saved.blocks), "review_display_blocks_verified") == saved.blockDigest)
            traceCashPhase("review_display_hit")
            CashImportReviewView.open(saved.planId, saved.index) { block ->
                check(block in 0 until saved.blocks)
                checkNotNull(database.read("$root.block.$block") as String?)
            }
        }
    }

    override fun beginReviewDisplay(
        session: ClientStoredSession, workspaceId: String, batch: ClientCashImportBatch, ledgerSeq: String,
    ): ClientCashImportDisplayPublication {
        val original = batch
        val batchSlot = "${slot(session, workspaceId)}.import.${batch.id}"
        val root = reviewDisplaySlot(batchSlot)
        val saved = readReviewDisplayIndex(batchSlot)?.takeIf { it.planId == batch.planId && it.ledgerSeq == ledgerSeq }
        return object : ClientCashImportDisplayPublication {
            override val outdatedRules = saved != null && saved.rules != CASH_RULES_VERSION
            override val previousEvaluation = saved?.takeUnless { outdatedRules }?.evaluatedAt?.let(Instant::parse)

            private var staged: () -> Unit = {}
            private var temporary: dynamic = null
            private var count = 0
            private var index = ""
            private val files = batch.files.map { it.storageId }
            private val dependencies = reviewDependencies(batchSlot, files)
            private val captureDigest = reviewDigest(dependencies, "review_display_sources_captured")

            override fun stage(view: CashImportReviewView, workspace: CashImportReviewWorkspace?) {
                if (workspace == null) {
                    val workset = database.openImportWorkset(batchSlot)
                    temporary = workset
                    index = view.writeBlocks { text -> workset.write(count++, text) }
                    staged = { for (block in 0 until count) database.write("$root.block.$block", workset.read(block)) }
                } else {
                    val blocks = mutableListOf<Int>()
                    index = view.writeBlocks { text -> blocks += workspace.write(text) }
                    count = blocks.size
                    stagedReviewDisplay = true
                    staged = { for ((block, temp) in blocks.withIndex()) database.write("$root.block.$block", workspace.read(temp)) }
                }
            }

            override suspend fun publish(update: ClientCashImportBatch?, evaluatedAt: Instant): Boolean {
                val batch = update ?: original
                database.beginReviewPublication()
                var complete = false
                try {
                    if (reviewDigest(dependencies, "review_display_sources_rechecked") != captureDigest) return false
                    if (update == null) {
                        if (!sameState(session, session()) || readPreviewBatch(batchSlot, original.id) != original.copy(reviewed = null))
                            return false
                        database.removeByPrefix("$root.block.")
                    } else if (!compareAndSave(session, workspaceId, original, update, null, emptyList())) return false
                    staged()
                    val stamp = checkNotNull(stateStamp(batchSlot))
                    val batchDigest = reviewDigest(listOf(batchSlot), "review_display_batch_written")
                    val blockDigest = reviewDigest(displaySlots(root, count), "review_display_blocks_written")
                    database.write(root, Json.encodeToString(StoredReviewDisplayIndex(
                        checkNotNull(batch.planId), checkNotNull(batch.ledgerSeq), CASH_RULES_VERSION, evaluatedAt.toString(),
                        stamp, files, batchDigest, captureDigest, count, blockDigest, index,
                    )))
                    complete = true
                    return true
                } finally {
                    if (complete) database.finishReviewPublication() else database.rollbackReviewPublication()
                    temporary?.close()
                    if (stagedReviewDisplay) {
                        reviewWorkspace.close()
                        reviewWorkspace = null
                        stagedReviewDisplay = false
                    }
                }
            }
        }
    }

    private fun observeBatch(binding: ClientStoredSession, key: String, batch: ClientCashImportBatch,
        reviewIdentity: String? = null): ClientCashImportBatch {
        observedBatch = ObservedBatch(key, stateStamp(key), stateStamp(reviewedSlot(key)),
            stateStamp(committedReceiptSlot(key)), weakReference(batch), binding, reviewIdentity)
        return batch
    }

    override suspend fun readPreview(session: ClientStoredSession, workspaceId: String, batchId: String): ClientCashImportBatch? =
        readPreviewBatch("${slot(session, workspaceId)}.import.$batchId", batchId)

    override suspend fun pendingConfirmationKey(session: ClientStoredSession, workspaceId: String, batchId: String): String? {
        val key = "${slot(session, workspaceId)}.import.$batchId"
        val indexed = read<PendingConfirmationIndex>("$key.file.confirmation") ?: return null
        if (indexed.stamp != stateStamp(key)) return null
        if (!com.finance.tracker.business.domain.isCashWriteSetKey(indexed.operationKey))
            throw ClientOperationFailure("local_state_unreadable")
        return indexed.operationKey
    }

    override suspend fun archivedConfirmation(session: ClientStoredSession, workspaceId: String, batchId: String): CashImportConfirmation? {
        val batch = "${slot(session, workspaceId)}.import.$batchId"
        val index = read<ArchivedConfirmationIndex>("$batch.file.archive-status") ?: return null
        if (index.stamp != readLocalState { stateStamp(batch) }) return null
        if (!com.finance.tracker.business.domain.isCashWriteSetKey(index.operationKey) || index.receiptId.isBlank())
            throw ClientOperationFailure("local_state_unreadable")
        return CashImportConfirmation(index.operationKey, CashImportConfirmationStatus.COMMITTED, index.receiptId)
    }

    fun archivedResult(session: ClientStoredSession, workspaceId: String, batchId: String,
        range: () -> ImportResultRange): TerminalResult? =
        readArchivedImportResult(database, "${slot(session, workspaceId)}.import.$batchId", batchId, range)

    override suspend fun rememberArchivedConfirmation(session: ClientStoredSession, workspaceId: String,
        archive: CashImportResultContent) {
        if (!sameState(session, session())) throw ClientOperationFailure("session_changed")
        val batch = "${slot(session, workspaceId)}.import.${archive.batchId}"
        val stamp = checkNotNull(stateStamp(batch))
        database.write("$batch.file.archive-status", Json.encodeToString(ArchivedConfirmationIndex(
            stamp, archive.submissionKey, archive.authoritativeReceipt().receiptId,
        )))
        val fingerprint = checkNotNull(savedArchive?.takeIf { it.first == batch }).second
        savedArchive = null
        writeArchivedImportResult(database, batch, stamp, fingerprint, archive)
    }

    private fun stateStamp(key: String): String? = database.stateStamp(key) as String?

    private fun reviewedSlot(batchSlot: String): String = "$batchSlot.file.reviewed"

    override suspend fun readAuthenticatedImport(
        session: ClientStoredSession, workspace: String, batchId: String,
    ): ClientAuthenticatedCashImport? {
        val key = "${slot(session, workspace)}.import.$batchId"
        wireProof?.takeIf { it.key == key && wireCurrent(session, it) }?.let { return it.batch }
        val sourceStamp = stateStamp(reviewedSlot(key)) ?: return null
        return readState(key) { text ->
            val reference = if (text.startsWith("{\"reviewedReference\":"))
                Json.decodeFromString<StoredReferencedImportBatch>(text) else null
            val metadata = reference?.batch ?: Json.decodeFromString<ClientCashImportBatch>(text)
            if (metadata.result != null || metadata.planId == null || metadata.submission != null) return@readState null
            val source = checkNotNull(database.readReviewedWire(reviewedSlot(key), CASH_WRITE_SET_MAX_BYTES))
            if (source.source == null) return@readState null
            check(source.stamp as String == sourceStamp)
            val review = Json.decodeFromString<StoredReviewedCommand>(source.metadata as String)
            val digest = source.digest as String
            val attempt = if (metadata.attempt == 0) metadata.id else "${metadata.id}:attempt:${metadata.attempt}"
            val binds = metadata.id == batchId && metadata.ledgerSeq == review.ledgerSeq && metadata.planId == review.planId &&
                metadata.revision == review.revision && metadata.reviewed == null && review.command.request.isEmpty()
            if (reference == null && !binds) return@readState null
            if (reference != null)
                check(binds && reference.reviewedReference == ReviewedImportReference(digest, review.command.rulesVersion, attempt))
            val stamp = stateStamp(key)
            val journal = committedReceiptSlot(key)
            val receipt = read<StoredCommittedReceipt>(journal)?.also {
                check(reference != null && it.parentStamp == stamp && it.operationKey == attempt && it.receipt.isNotBlank())
            }?.receipt
            if (reference != null && receipt == null) NodeHost.bindReviewedWire(source.source, session.token, workspace, attempt)
            val request = NodeReviewedRequest(if (receipt == null) source.source else null)
            val value = ClientAuthenticatedCashImport(metadata, review.command.rulesVersion, attempt, review.command.resultInput,
                reference != null, receipt, request)
            wireProof = WireProof(session, key, stamp, stateStamp(journal), source.stamp as String,
                database.dataVersion() as Int, digest, value)
            value
        }
    }

    private fun wireCurrent(binding: ClientStoredSession, proof: WireProof): Boolean =
        sameState(binding, proof.binding) && database.dataVersion() as Int == proof.version &&
            stateStamp(proof.key) == proof.parent && stateStamp(committedReceiptSlot(proof.key)) == proof.journal &&
            stateStamp(reviewedSlot(proof.key)) == proof.source

    private suspend fun matchWire(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport,
    ): WireProof? {
        if (!sameState(session, session())) return null
        val wanted = "${slot(session, workspace)}.import.${current.metadata.id}"
        val old = wireProof?.takeIf { it.key == wanted && it.batch === current } ?: return null
        if (wireCurrent(session, old)) return old
        val fresh = readAuthenticatedImport(session, workspace, current.metadata.id) ?: return null
        return wireProof?.takeIf { it.digest == old.digest && fresh.metadata == current.metadata &&
            fresh.pending == current.pending && fresh.receipt == current.receipt && fresh.operationKey == current.operationKey }
    }

    override suspend fun freezeAuthenticatedImport(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport,
    ): Boolean {
        val proof = matchWire(session, workspace, current) ?: return false
        check(!current.pending)
        if (hasPendingImportAccountCommand(session, workspace, current.metadata.id))
            throw ClientOperationFailure("account_result_unknown", commitState = "unknown")
        val key = proof.key
        val reference = ReviewedImportReference(proof.digest, current.rulesVersion, current.operationKey)
        database.write(key, Json.encodeToString(StoredReferencedImportBatch(reference, current.metadata)))
        val stamp = checkNotNull(stateStamp(key))
        database.remove(committedReceiptSlot(key))
        database.remove(reviewDisplaySlot(key))
        database.removeByPrefix("${reviewDisplaySlot(key)}.block.")
        database.write("$key.file.confirmation", Json.encodeToString(PendingConfirmationIndex(stamp, current.operationKey)))
        val request = proof.batch.request as NodeReviewedRequest
        NodeHost.bindReviewedWire(request.handle, session.token, workspace, current.operationKey)
        wireProof = proof.copy(parent = stamp, journal = null, batch = ClientAuthenticatedCashImport(
            current.metadata, current.rulesVersion, current.operationKey, current.resultInput, true, null, request))
        return true
    }

    override suspend fun saveAuthenticatedImportReceipt(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport, receipt: String,
    ): Boolean {
        val proof = matchWire(session, workspace, current) ?: return false
        val journal = committedReceiptSlot(proof.key)
        check(current.pending && current.receipt == null)
        database.write(journal, Json.encodeToString(StoredCommittedReceipt(checkNotNull(proof.parent), current.operationKey, receipt)))
        wireProof = proof.copy(journal = stateStamp(journal), batch = ClientAuthenticatedCashImport(
            current.metadata, current.rulesVersion, current.operationKey, current.resultInput, true, receipt, proof.batch.request))
        return true
    }

    override suspend fun archiveAuthenticatedImport(
        session: ClientStoredSession, workspace: String, current: ClientAuthenticatedCashImport, result: String,
    ): Boolean {
        val proof = matchWire(session, workspace, current) ?: return false
        check(current.receipt != null)
        val key = proof.key
        writeImportBatch(key, current.metadata.copy(files = emptyList(), review = null, result = result))
        database.remove(committedReceiptSlot(key))
        database.remove(reviewedSlot(key))
        database.remove("$key.file.confirmation")
        current.metadata.files.forEach { database.remove("$key.file.${it.storageId}") }
        wireProof = null
        return true
    }

    private fun readReviewedEnvelope(slot: String): ReviewedEnvelope? = readLocalState {
        val envelope = database.read(slot, null, true) ?: return@readLocalState null
        val stamp = envelope.stamp as String
        check(stamp == stateStamp(slot))
        ReviewedEnvelope(decodeReviewedCommand(envelope.text as String), envelope.digest as String)
    }

    private fun decodeReviewedCommand(text: String): StoredReviewedCommand =
        decodeImportRequest<StoredReviewedCommand>(text, "command") { stored, request ->
            stored.copy(command = stored.command.copy(request = request))
        }

    private fun readPreviewBatch(key: String, batchId: String, listing: Boolean = false): ClientCashImportBatch? = readState(key) { text ->
        val batch = if (text.startsWith("{\"reviewedReference\":")) {
            val stored = Json.decodeFromString<StoredReferencedImportBatch>(text)
            val reference = stored.reviewedReference
            val metadata = stored.batch
            val attemptKey = if (metadata.attempt == 0) metadata.id else "${metadata.id}:attempt:${metadata.attempt}"
            check(metadata.id == batchId && metadata.planId != null && metadata.ledgerSeq != null &&
                metadata.submission == null && metadata.reviewed == null && metadata.result == null &&
                reference.operationKey == attemptKey)
            val source = checkNotNull(readReviewedEnvelope(reviewedSlot(key)))
            val review = source.review
            check(source.digest == reference.digest && review.planId == metadata.planId &&
                review.revision == metadata.revision && review.ledgerSeq == metadata.ledgerSeq &&
                review.command.rulesVersion == reference.rulesVersion)
            metadata.copy(submission = StoredCashImportSubmission(reference.operationKey, review.command.request,
                resultInput = review.command.resultInput))
        } else if (listing) Json.decodeFromString<ClientCashImportBatch>(text)
        else decodeImportRequest<ClientCashImportBatch>(text, "submission") { stored, request ->
            stored.copy(submission = checkNotNull(stored.submission).copy(request = request))
        }
        if (!listing) check(batch.id == batchId)
        withCommittedReceipt(key, batch)
    }

    private fun committedReceiptSlot(batchSlot: String): String = "$batchSlot.file.committed-receipt"

    private fun withCommittedReceipt(batchSlot: String, batch: ClientCashImportBatch): ClientCashImportBatch {
        val saved = read<StoredCommittedReceipt>(committedReceiptSlot(batchSlot)) ?: return batch
        return readLocalState {
            val submission = checkNotNull(batch.submission)
            check(batch.result == null && submission.receipt == null && saved.parentStamp == stateStamp(batchSlot) &&
                saved.operationKey == submission.key && saved.receipt.isNotBlank())
            batch.copy(submission = submission.copy(receipt = saved.receipt, baseRejected = false))
        }
    }

    override fun readFusedPreparation(session: ClientStoredSession, workspace: String, batch: String,
        storageId: String, ordinal: Int): String? = readLocalState {
        database.readFusedPreparation("${slot(session, workspace)}.import.$batch.file.$storageId", ordinal, CASH_RULES_VERSION) as String?
    }

    override suspend fun compareAndSave(
        session: ClientStoredSession,
        workspaceId: String,
        previous: ClientCashImportBatch?,
        batch: ClientCashImportBatch,
        file: ClientCapturedCashImportFile?,
        removedFileIds: List<String>,
    ): Boolean {
        if (!sameState(session, session())) return false
        savedConfirmation = null
        savedArchive = null
        val prefix = "${slot(session, workspaceId)}.import.${batch.id}"
        val observed = observedBatch
        val current = if (observed != null && observed.batch.deref() === previous && observed.key == prefix &&
            sameState(session, observed.binding) && stateStamp(prefix) == observed.parentStamp &&
            stateStamp(committedReceiptSlot(prefix)) == observed.receiptStamp &&
            stateStamp(reviewedSlot(prefix)) == observed.reviewedStamp &&
            (previous.submission != null || batch.submission != null)) previous
            else read(session, workspaceId, batch.id)
        val reviewIdentity = observedBatch?.reviewIdentity
        observedBatch = null
        if (current != previous) return false
        val receiptSlot = committedReceiptSlot(prefix)
        val pending = current?.submission
        val receipt = batch.submission?.receipt
        if (current != null && pending != null && pending.receipt == null && receipt != null && file == null &&
            removedFileIds.isEmpty() && current.result == null &&
            batch == current.copy(submission = pending.copy(receipt = receipt, baseRejected = false))) {
            val stamp = checkNotNull(stateStamp(prefix))
            database.write(receiptSlot, Json.encodeToString(StoredCommittedReceipt(stamp, pending.key, receipt)))
            savedConfirmation = SavedConfirmation(prefix, stamp, stateStamp(receiptSlot), stateStamp(reviewedSlot(prefix)), batch)
            return true
        }
        if (current?.submission == null && batch.submission != null && hasPendingImportAccountCommand(session, workspaceId, batch.id))
            throw ClientOperationFailure("account_result_unknown", commitState = "unknown")
        val submission = batch.submission
        val source = current?.reviewed
        val reference = if (confirmingCashImport && reviewIdentity != null && source != null && submission != null &&
            current.submission == null && file == null && removedFileIds.isEmpty() &&
            submission.request.length >= largeImportRequestLength) {
            val workspaceSlot = slot(session, workspaceId)
            val ledger = observedLedger?.takeIf { it.slot == workspaceSlot && it.stamp == ledgerStamp(workspaceSlot) }
                ?.ledger?.deref() as ClientStoredLedger?
            val snapshot = ledger?.snapshot
            val attemptKey = if (current.attempt == 0) current.id else "${current.id}:attempt:${current.attempt}"
            if (snapshot?.rulesVersion == CASH_RULES_VERSION && snapshot.rulesVersion == source.rulesVersion &&
                snapshot.ledgerSeq == current.ledgerSeq &&
                submission == StoredCashImportSubmission(attemptKey, source.request, resultInput = source.resultInput) &&
                batch == current.copy(submission = submission, reviewed = null))
                ReviewedImportReference(reviewIdentity, source.rulesVersion, submission.key)
            else null
        } else null
        file?.let {
            val key = "$prefix.file.${it.storageId}"
            val pieces = it.pieces
            if (pieces == null) database.write(key, it.payload)
            else {
                val cursor = {
                    var index = 0
                    val next: () -> String? = { pieces.getOrNull(index++) }
                    next
                }
                val ordinal = batch.files.indexOfFirst { ref -> ref.storageId == it.storageId }
                check(ordinal >= 0)
                database.writeFusedCapture(key, cursor, ordinal, CASH_RULES_VERSION, it.preparation)
            }
        }
        if (reference == null) writeImportBatch(prefix, batch)
        else database.write(prefix, Json.encodeToString(StoredReferencedImportBatch(reference, batch.copy(submission = null))))
        database.remove(receiptSlot)
        val oldDisplay = reviewDisplaySlot(prefix)
        database.remove(oldDisplay)
        database.removeByPrefix("$oldDisplay.block.")
        val reviewed = batch.reviewed
        if (reviewed == null) {
            if (reference == null) database.remove(reviewedSlot(prefix))
        } else if (reviewed != current?.reviewed || batch.planId != current.planId || batch.revision != current.revision ||
            batch.ledgerSeq != current.ledgerSeq) {
            val slot = reviewedSlot(prefix)
            val command = StoredReviewedCommand(checkNotNull(batch.planId), batch.revision, checkNotNull(batch.ledgerSeq), reviewed)
            if (reviewed.request.length < largeImportRequestLength) database.write(slot, Json.encodeToString(command))
            else {
                val metadata = Json.encodeToString(command.copy(command = reviewed.copy(request = "")))
                database.writeFrozenImportBatch(slot, metadata, reviewed.request, "command")
            }
        }
        removedFileIds.forEach {
            database.remove("$prefix.file.$it")
            database.remove("$prefix.file.$it.preparation")
        }
        val confirmationSlot = "$prefix.file.confirmation"
        val pendingKey = batch.submission?.key?.takeIf { batch.result == null }
        if (pendingKey == null) database.remove(confirmationSlot)
        else {
            val stamp = checkNotNull(stateStamp(prefix))
            database.write(confirmationSlot, Json.encodeToString(PendingConfirmationIndex(stamp, pendingKey)))
            if (batch.reviewed == null) savedConfirmation = SavedConfirmation(prefix, stamp, null, stateStamp(reviewedSlot(prefix)), batch)
        }
        return true
    }

    override suspend fun readFile(session: ClientStoredSession, workspaceId: String, batchId: String, storageId: String): String? =
        try {
            database.read("${slot(session, workspaceId)}.import.$batchId.file.$storageId") as String?
        } catch (failure: Throwable) {
            throw ClientOperationFailure("local_state_unreadable", cause = failure)
        }

    override fun openReviewWorkspace(session: ClientStoredSession, workspaceId: String, batchId: String): CashImportReviewWorkspace? {
        val key = slot(session, workspaceId)
        val batch = "$key.import.$batchId"
        check(reviewRead == null)
        reviewRead = ReviewRead(key, ledgerStamp(key), batch, stateStamp(batch), reviewFloor(key))
        forgetImportObservations()
        database.releaseImportRead()
        val workset = database.openImportWorkset(batch)
        reviewWorkspace = workset
        traceCashPhase("review_workspace_open")
        return object : CashImportReviewWorkspace {
            private var next = 0
            override fun write(text: String): Int = next.also { workset.write(it, text); next++ }
            override fun read(block: Int): String = workset.read(block) as String
        }
    }

    override fun finishReviewWorkspace() {
        val previous = checkNotNull(reviewRead)
        reviewRead = null
        if (!stagedReviewDisplay) {
            reviewWorkspace.close()
            reviewWorkspace = null
        }
        database.resumeImportWrite()
        if (ledgerStamp(previous.ledgerSlot) != previous.ledgerStamp || stateStamp(previous.batchSlot) != previous.batchStamp ||
            reviewFloor(previous.ledgerSlot) != previous.floor)
            throw ClientOperationFailure("plan_changed", 409, commitState = "not_committed")
    }

    override suspend fun compareAndDelete(session: ClientStoredSession, workspaceId: String, previous: ClientCashImportBatch): Boolean {
        if (!sameState(session, session()) || read(session, workspaceId, previous.id) != previous ||
            hasPendingImportAccountCommand(session, workspaceId, previous.id)) return false
        val prefix = "${slot(session, workspaceId)}.import.${previous.id}"
        database.remove(prefix)
        database.removeByPrefix("$prefix.file.")
        return true
    }

    override suspend fun commands(session: ClientStoredSession, workspaceId: String): List<ClientPendingCommand> =
        workspaceCommands("${slot(session, workspaceId)}.command.")

    private suspend fun hasPendingImportAccountCommand(session: ClientStoredSession, workspaceId: String, batchId: String): Boolean =
        commands(session, workspaceId).any { it.batchId == batchId && it.receipt == null && it.rejection == null }

    private fun workspaceCommands(prefix: String): List<ClientPendingCommand> =
        database.slots(prefix).unsafeCast<Array<String>>().map { slot -> checkNotNull(read<ClientPendingCommand>(slot)) }

    override suspend fun command(session: ClientStoredSession, workspaceId: String, id: String): ClientPendingCommand? =
        read<ClientPendingCommand>("${slot(session, workspaceId)}.command.$id")?.also {
            if (it.id != id) throw ClientOperationFailure("local_state_unreadable")
        }

    override suspend fun saveCommand(
        session: ClientStoredSession, workspaceId: String, previous: ClientPendingCommand?, command: ClientPendingCommand,
        expectedBatch: ClientCashImportBatch?,
    ): Boolean {
        if (!sameState(session, session()) || command(session, workspaceId, command.id) != previous ||
            expectedBatch != null && read(session, workspaceId, expectedBatch.id) != expectedBatch) return false
        database.write("${slot(session, workspaceId)}.command.${command.id}", Json.encodeToString(command))
        return true
    }

    private fun forgetImportObservations() {
        observedBatch = null
        savedConfirmation = null
        checkpointedConfirmation = null
        wireProof = null
    }

    override suspend fun checkpoint() {
        val saved = savedConfirmation
        val raw = wireProof
        forgetImportObservations()
        savedArchive = null
        val version = if (saved != null) database.dataVersion() as Int else null
        observedLedger = null
        database.checkpoint()
        if (saved != null && version == database.dataVersion() as Int) checkpointedConfirmation = saved
        if (raw != null && wireCurrent(raw.binding, raw)) wireProof = raw
    }

    private fun writeImportBatch(slot: String, batch: ClientCashImportBatch) {
        val submission = batch.submission
        val result = batch.result
        if (submission == null && result != null && result.length >= largeImportRequestLength) {
            val metadata = Json.encodeToString(batch.copy(reviewed = null, result = ""))
            savedArchive = slot to (database.writeImportArchive(slot, metadata, result) as String)
            return
        }
        if (submission == null || submission.request.length < largeImportRequestLength) {
            val text = Json.encodeToString(batch.copy(reviewed = null))
            if (batch.result == null) database.write(slot, text)
            else savedArchive = slot to (database.write(slot, text, true) as String)
        } else {
            val metadata = Json.encodeToString(batch.copy(reviewed = null, submission = submission.copy(request = "")))
            database.writeFrozenImportBatch(slot, metadata, submission.request)
        }
    }

    private inline fun <reified T> decodeImportRequest(text: String, field: String, withRequest: (T, String) -> T): T {
        val parts = NodeHost.splitLargeImportRequest(text, field, largeImportRequestLength)
        return if (parts == null) Json.decodeFromString<T>(text)
        else withRequest(Json.decodeFromString<T>(parts.metadata as String), parts.request as String)
    }

    private inline fun <reified T> read(slot: String): T? =
        readState(slot) { Json.decodeFromString<T>(it) }

    private inline fun <T> readState(slot: String, decode: (String) -> T): T? =
        readLocalState { (database.read(slot) as String?)?.let(decode) }

    private inline fun <T> readLocalState(read: () -> T): T = try {
        read()
    } catch (failure: Throwable) {
        throw ClientOperationFailure("local_state_unreadable", cause = failure)
    }
}

@Serializable
private data class CategoryDirectoryFacts(val revision: String, val categories: List<LedgerCategoryFactDto>)

private data class ReviewedEnvelope(val review: StoredReviewedCommand, val digest: String)

@Serializable
private data class ReviewedImportReference(val digest: String, val rulesVersion: String, val operationKey: String)

@Serializable
private data class StoredReferencedImportBatch(
    val reviewedReference: ReviewedImportReference,
    val batch: ClientCashImportBatch,
)

@Serializable
private data class StoredCommittedReceipt(val parentStamp: String, val operationKey: String, val receipt: String)

@Serializable
private data class PendingConfirmationIndex(val stamp: String, val operationKey: String)

@Serializable
private data class ArchivedConfirmationIndex(val stamp: String, val operationKey: String, val receiptId: String)

@Serializable
private data class StoredReviewedCommand(val planId: String, val revision: Long, val ledgerSeq: String,
    val command: ClientCashImportReviewedCommand)

private fun weakReference(value: Any): dynamic = js("new WeakRef(value)")

internal fun traceCashPhase(phase: String, count: Int? = null) = NodeHost.traceCashPhase(phase, count)

private fun encodeUrlComponent(value: String): String = js("encodeURIComponent(value)")

internal fun newReference(): String = process.getBuiltinModule("node:crypto").randomUUID() as String

internal fun readInputText(path: String): String {
    val file = NodeHost.readStatement(path, CASH_STATEMENT_MAX_BYTES)
    (file.code as String?)?.let { throw CliFailure(it, "--input") }
    val bytes = file.bytes.unsafeCast<ByteArray>()
    return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: kotlin.text.CharacterCodingException) {
        throw CliFailure("invalid_parameter", "--input")
    }
}

internal fun statementSource(path: String, source: String?, ref: String = newReference(), password: String? = null): CashImportFileSource {
    val name = process.getBuiltinModule("node:path").basename(path) as String
    return CashImportFileSource(ref, name) {
        val file = NodeHost.readStatement(path, CASH_STATEMENT_MAX_BYTES)
        (file.code as String?)?.let { throw ClientOperationFailure(it) }
        CashImportFileInput(ref, file.name as String, (file.modifiedAt as String).toLong(),
            file.bytes.unsafeCast<ByteArray>(), source, password)
    }
}
