package com.finance.tracker.client

import com.finance.tracker.business.contracts.CASH_IMPORT_RECEIPT_PAGE_PATH
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_PATH
import com.finance.tracker.business.contracts.LEDGER_CHANGES_PATH
import com.finance.tracker.business.contracts.READ_PAGE_BUNDLE_VERSION
import com.finance.tracker.business.contracts.READ_PAGE_BUNDLE_HEADER
import com.finance.tracker.business.contracts.CashImportReceiptReadPage
import com.finance.tracker.business.contracts.LedgerSnapshotReadPage
import com.finance.tracker.business.contracts.ReadPagePosition
import com.finance.tracker.business.contracts.AccountCommandViewDto
import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.CashImportConfirmation
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.CashMutationResultDto
import com.finance.tracker.business.contracts.CashMutationResultPageDto
import com.finance.tracker.business.contracts.CashStatementDocument
import com.finance.tracker.business.contracts.CashXlsParseResultDto
import com.finance.tracker.business.contracts.CashPdfParseResultDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerVersionDto
import com.finance.tracker.business.contracts.LedgerChangesDto
import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.LedgerChangeVersionDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.WorkspaceMembersDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.business.contracts.SessionDto
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.serializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.SerializationException
import com.finance.tracker.business.domain.CashImportPreparationFacts
import com.finance.tracker.business.domain.CashStatementFormat
import com.finance.tracker.business.domain.ParsedCashDocument
import com.finance.tracker.business.domain.localNormalizedCashDocument
import com.finance.tracker.business.domain.normalizeLocalCashStatement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ClientOperationFailure(
    val code: String,
    val status: Int? = null,
    cause: Throwable? = null,
    val commitState: String? = null,
    val operationId: String? = null,
) : Exception(code, cause)
class ClientNetworkUnavailable(cause: Throwable? = null) : Exception("network_unavailable", cause)

data class ClientHttpResponse(val status: Int, val body: String, val supportsCompatibleReadPages: Boolean = false)

sealed interface ClientHttpBody {
    class Json(val text: String) : ClientHttpBody
    interface AuthenticatedJson : ClientHttpBody
    class Statement(val metadata: String, val ref: String, val name: String, val mediaType: String, val bytes: ByteArray) : ClientHttpBody
}

class ClientHttpRequest(
    val method: String,
    val path: String,
    val token: String?,
    val body: ClientHttpBody?,
    val headers: Map<String, String>,
)

/** A transport bound to one canonical server address by the host. */
fun interface ClientHttp {
    suspend fun request(request: ClientHttpRequest): ClientHttpResponse
}

@Serializable
data class CashAccountBalance(val name: String, val type: String, val currency: String, val active: Boolean, val balance: String)

data class CashAccountDetails(val account: AccountCommandViewDto, val balances: List<CashAccountBalance>)

@Serializable
data class ClientInvitation(
    val token: String,
    val role: Role,
    @SerialName("expires_in_days") val expiresInDays: Int,
)

@Serializable
class ClientStoredSession(
    val token: String,
    val session: SessionDto,
    @Transient internal val supportsCompatibleReadPages: Boolean = false,
)

@Serializable
class ClientStoredLedger(
    val snapshot: LedgerSnapshotDto,
    @SerialName("synced_at") val syncedAt: String,
)

@Serializable
data class ClientLedgerState(val generation: String? = null, val ledger: ClientStoredLedger? = null)

class ClientLedgerCacheVersion(val generation: String, val ledgerSeq: String)

/** A host can attest an account section when this reader has validated the complete fetched snapshot. */
interface ClientAccountDirectorySnapshotStore {
    suspend fun saveValidatedLedger(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger): Boolean
    /** The exact typed account rows of a fully authenticated ledger generation. */
    fun authenticatedAccountFacts(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, () -> List<LedgerAccountFactDto>>? = null

    fun authenticatedAccountDirectory(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, (Boolean) -> List<AccountReferenceDto>>? =
        authenticatedAccountFacts(binding, workspace)?.let { (version, facts) -> version to { cashAccountDirectory(facts()) } }

    /** Returns a validated snapshot version and a check that its generation still owns the workspace. */
    fun authenticatedImportAccountLedger(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, () -> Unit>? =
        authenticatedAccountFacts(binding, workspace)?.let { (version, facts) ->
            version to {
                facts()
                Unit
            }
        }
}

/** Preparation facts issued by the same producer that validated and published the authoritative ledger. */
interface ClientImportPreparationSnapshotStore {
    fun authenticatedImportPreparation(binding: ClientStoredSession, workspace: String):
        Pair<ClientLedgerCacheVersion, () -> CashImportPreparationFacts>?
}

/** Authenticated local generation metadata, shared by the section reader and publisher. */
class ClientLedgerSectionSource(val stamp: String?, val version: ClientLedgerCacheVersion? = null, val epoch: String? = null)

interface ClientCashLedgerSectionsStore {
    /** A metadata-only call requires the caller's complete prior authentication of the same generation. */
    suspend fun ledgerSectionSource(binding: ClientStoredSession, workspace: String, verifyAuthority: Boolean): ClientLedgerSectionSource
    suspend fun refreshPendingLedgerSections(binding: ClientStoredSession, source: ClientLedgerSectionSource,
        refresh: ClientCashLedgerRefresh): Boolean
    suspend fun saveVersionedLedgerSections(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger,
        epoch: String?, expectedStamp: String?): Boolean
}

class ClientCashLedgerRefresh internal constructor(
    val workspace: String,
    val version: LedgerChangeVersionDto?,
    val readChanges: suspend (base: String, epoch: String) -> LedgerChangesDto?,
    val fullRead: suspend (forceRemote: Boolean, resetVersionFloor: Boolean,
        publish: suspend (ClientStoredSession, String?, ClientStoredLedger, String?) -> Boolean) -> ClientLedgerRead,
    val offlineRead: suspend () -> ClientLedgerRead,
)

/** Both stores are scoped to this server. Ledger entries are additionally bound to the exact session and workspace. */
interface ClientSessionStore {
    suspend fun session(): ClientStoredSession?
    suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean
    suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession): Boolean
    suspend fun ledgerState(session: ClientStoredSession, workspaceId: String): ClientLedgerState
    /** Returns an authenticated version only after verifying the complete authoritative source. */
    suspend fun indexedLedgerVersion(session: ClientStoredSession, workspaceId: String, remoteSeq: String): ClientLedgerCacheVersion? = null
    /** Authenticates the complete authoritative source before obtaining its generation and version. */
    suspend fun authenticatedLedgerVersion(session: ClientStoredSession, workspaceId: String): ClientLedgerCacheVersion? = null
    /** Compare both the original active session and the read generation, including prior invalidations. */
    suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean
    suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String)
    suspend fun clear(session: ClientStoredSession)
}

class ClientLedgerRead internal constructor(
    val ledger: ClientStoredLedger,
    val offline: Boolean,
    internal val binding: ClientStoredSession,
) {
    val canWrite: Boolean get() = !offline && binding.session.workspaces.any { it.id == ledger.snapshot.workspaceId && it.role.canWrite }
}

internal val clientJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private val readPageBundlePreference = mapOf(READ_PAGE_BUNDLE_HEADER to READ_PAGE_BUNDLE_VERSION)

internal val ClientLedgerRead.importWorkspace: ClientImportWorkspace
    get() = ClientImportWorkspace(binding, ledger.snapshot.workspaceId, offline)

internal data class ClientImportWorkspace(val binding: ClientStoredSession, val id: String, val offline: Boolean)

internal class ClientImportPreparationLedger(
    val scope: ClientImportWorkspace,
    val facts: CashImportPreparationFacts,
    val customParserLedger: ClientLedgerRead? = null,
) {
    constructor(ledger: ClientLedgerRead, customParser: Boolean) : this(
        ledger.importWorkspace, CashImportPreparationFacts(ledger.ledger.snapshot.facts), if (customParser) ledger else null,
    )
}


private class LedgerReadScope(
    val scope: ClientImportWorkspace,
    val ledgerSeq: String?,
    val offline: Boolean,
) {
    val workspace: String get() = scope.id
}

private sealed interface LedgerReadPlan {
    data object Derived : LedgerReadPlan
    data class Cached(val ledger: ClientStoredLedger) : LedgerReadPlan
    data class Refresh(val generation: String?, val minimumSeq: Long, val proof: LedgerChangeVersionDto? = null,
        val stamp: String? = null) : LedgerReadPlan
}

class ClientSessionOperations(
    private val http: ClientHttp,
    private val store: ClientSessionStore,
    private val encodeComponent: (String) -> String,
    private val now: () -> String,
) : ClientCashWorkspaceTransport {
    private val access = ClientAccessOperations(http, encodeComponent)

    suspend fun login(email: String, password: String): SessionDto =
        authenticate { access.login(email, password) }

    suspend fun register(email: String, password: String): SessionDto =
        authenticate { access.register(email, password) }

    private suspend fun authenticate(request: suspend () -> com.finance.tracker.business.contracts.AuthResponseDto): SessionDto {
        val previous = store.session()
        val response = request()
        val session = response.session()
        if (!store.authenticate(previous, ClientStoredSession(response.accessToken, session)))
            throw ClientOperationFailure("session_changed")
        return session
    }

    suspend fun status(): SessionDto = onlineSession(requireSession()).session

    suspend fun logout() {
        val stored = requireSession()
        access.logout(stored.token) { store.clear(stored) }
    }

    suspend fun selectWorkspace(workspaceId: String): SessionDto = workspaceState { binding ->
        authenticated(binding) { access.selectWorkspace(binding.token, workspaceId) }
    }

    suspend fun currentWorkspace(): WorkspaceDto {
        val session = status()
        return session.workspaces.firstOrNull { it.id == session.activeWorkspaceId }
            ?: throw ClientOperationFailure("workspace_required")
    }

    suspend fun createWorkspace(name: String): SessionDto = workspaceState { binding ->
        authenticated(binding) { access.createWorkspace(binding.token, name) }
    }

    suspend fun renameWorkspace(expected: String?, name: String): SessionDto = workspaceState { binding ->
        val fixed = workspace(binding, expected)
        authenticated(binding) { requireCurrent(binding); access.renameWorkspace(binding.token, fixed, name) }
    }

    suspend fun deleteWorkspace(expected: String?, confirmation: String): SessionDto = workspaceState { binding ->
        val fixed = workspace(binding, expected)
        authenticated(binding) { requireCurrent(binding); access.deleteWorkspace(binding.token, fixed, confirmation) }
    }

    suspend fun members(expected: String?): WorkspaceMembersDto =
        workspaceMemberOperation(expected) { binding, fixed -> access.members(binding.token, fixed) }

    suspend fun setRole(expected: String?, memberId: String, role: Role): WorkspaceMembersDto =
        workspaceMemberOperation(expected) { binding, fixed -> access.setRole(binding.token, fixed, memberId, role) }

    suspend fun removeMember(expected: String?, memberId: String): Boolean =
        workspaceMemberOperation(expected) { binding, fixed -> access.removeMember(binding.token, fixed, memberId) }

    suspend fun createInvitation(expected: String?, role: Role): ClientInvitation =
        workspaceMemberOperation(expected) { binding, fixed -> access.createInvitation(binding.token, fixed, role) }

    private suspend fun <T> workspaceMemberOperation(expected: String?, request: suspend (ClientStoredSession, String) -> T): T {
        val binding = activeSession(expected)
        val fixed = workspace(binding, expected)
        return authenticated(binding) {
            requireCurrent(binding)
            request(binding, fixed).also { requireCurrent(binding) }
        }
    }

    suspend fun acceptInvitation(token: String): SessionDto = workspaceState { binding ->
        authenticated(binding) { access.acceptInvitation(binding.token, token) }
    }

    private suspend fun workspaceState(action: suspend (ClientStoredSession) -> SessionDto): SessionDto {
        val original = requireSession()
        return accept(original, action(original)).session
    }

    private suspend fun activeSession(expected: String?): ClientStoredSession {
        val original = requireSession()
        val workspace = workspace(original, expected)
        val live = onlineSession(original)
        workspace(live, workspace)
        return live
    }

    private fun workspace(binding: ClientStoredSession, expected: String?): String {
        val active = binding.session.activeWorkspaceId ?: throw ClientOperationFailure("workspace_required")
        if (expected != null && active != expected) throw ClientOperationFailure("workspace_conflict", 409)
        return active
    }

    private suspend inline fun <reified T> scopedRequest(
        method: String, path: String, binding: ClientStoredSession, expected: String?, body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): T = scopedRequestBody(method, path, binding, expected, body?.let { ClientHttpBody.Json(it) }, headers)

    private suspend inline fun <reified T> scopedRequestBody(
        method: String, path: String, binding: ClientStoredSession, expected: String?, body: ClientHttpBody?,
        headers: Map<String, String>,
    ): T = authenticated(binding) {
        val workspace = workspace(binding, expected)
        requireCurrent(binding)
        send(ClientHttpRequest(method, "$path?workspace_id=${encodeComponent(workspace)}", binding.token, body, headers))
    }

    internal fun component(value: String): String = encodeComponent(value)

    override suspend fun <T> request(
        expected: String?, method: String, path: String, body: JsonObject?, write: Boolean, mutates: Boolean,
        response: DeserializationStrategy<T>,
    ): T = request(activeSession(expected), expected, method, path, body, write, mutates, response)

    internal fun boundCashMaintenance(scope: ClientImportWorkspace): ClientCashMaintenanceOperations =
        ClientCashMaintenanceOperations(object : ClientCashWorkspaceTransport {
            override suspend fun <T> request(
                expected: String?, method: String, path: String, body: JsonObject?, write: Boolean, mutates: Boolean,
                response: DeserializationStrategy<T>,
            ): T {
                if (scope.offline) throw ClientNetworkUnavailable()
                val workspaceId = scope.id
                if (expected != null && expected != workspaceId) throw ClientOperationFailure("workspace_conflict", 409)
                return request(scope.binding, workspaceId, method, path, body, write, mutates, response)
            }
        }, ::component)

    private suspend fun <T> request(
        binding: ClientStoredSession, expected: String?, method: String, path: String, body: JsonObject?,
        write: Boolean, mutates: Boolean, response: DeserializationStrategy<T>,
    ): T {
        val workspace = workspace(binding, expected)
        if (write && binding.session.workspaces.none { it.id == workspace && it.role.canWrite })
            throw ClientOperationFailure("workspace_forbidden", 403)
        return authenticated(binding) {
            try {
                requireCurrent(binding)
                val call = ClientHttpRequest(method, path, binding.token, body?.let { ClientHttpBody.Json(it.toString()) },
                    mapOf("X-FT-Workspace-ID" to workspace))
                readClientResponse(response, http.request(call)).also {
                    requireCurrent(binding)
                }
            } catch (failure: ClientNetworkUnavailable) {
                if (mutates) throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown")
                throw failure
            } catch (failure: ClientOperationFailure) {
                if (mutates && (failure.code in setOf("protocol_error", "transport_error") || failure.status?.let { it >= 500 } == true))
                    throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown")
                throw failure
            }
        }
    }

    suspend fun accounts(expectedWorkspace: String?): List<AccountReferenceDto> {
        val directory = store as? ClientAccountDirectorySnapshotStore
        return if (directory == null) cashAccountDirectory(ledger(expectedWorkspace).ledger.snapshot.facts.accounts)
        else withAuthenticatedCachedLedger(expectedWorkspace, directory::authenticatedAccountDirectory) {
            cashAccountDirectory(it.ledger.snapshot.facts.accounts)
        }
    }

    suspend fun account(expectedWorkspace: String?, id: String): AccountCommandViewDto {
        val binding = activeSession(expectedWorkspace)
        return accountOperations(binding, workspace(binding, expectedWorkspace)).read(id)
    }

    internal suspend fun account(scope: ClientImportWorkspace, id: String): AccountCommandViewDto =
        accountOperations(scope.binding, scope.id).read(id)

    suspend fun accountDetails(expectedWorkspace: String?, id: String): CashAccountDetails {
        val binding = activeSession(expectedWorkspace)
        val operations = accountOperations(binding, workspace(binding, expectedWorkspace))
        val values = operations.read(id)
        if (values.type !in setOf("cash", "loan", "lend")) throw ClientOperationFailure("account_not_available")
        val workspace = workspace(binding, expectedWorkspace)
        val balances: BalanceList = authenticated(binding) {
            request("GET", "/api/v1/queries/accounts", binding.token, headers = mapOf("X-FT-Workspace-ID" to workspace))
        }
        val verified = operations.read(id)
        requireCurrent(binding)
        if (verified.accountId != values.accountId || verified.accountRevision != values.accountRevision)
            throw ClientOperationFailure("account_changed", 409)
        return CashAccountDetails(values, balances.accounts.filter { it.name == values.name && it.type == values.type })
    }

    internal suspend fun submitCommand(scope: ClientImportWorkspace, command: ClientPendingCommand): CashMutationReceiptDto {
        requireOnlineWriter(scope)
        val workspace = scope.id
        val headers = mapOf("Idempotency-Key" to command.id)
        if (command.kind.startsWith("account_")) {
            submitAccountCommand(scope, command)
            return try {
                accountReceipt(scope, command.id) ?: throw ClientOperationFailure("protocol_error")
            } catch (failure: ClientOperationFailure) {
                if (failure.status in setOf(401, 403)) throw failure.withoutWriteProof()
                throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
            }
        }
        return authenticated(scope.binding) {
            request(command.method, command.path, scope.binding.token, command.body,
                headers + mapOf("X-FT-Workspace-ID" to workspace) +
                    if (command.accountIds.isEmpty()) emptyMap() else mapOf("X-FT-Account-IDs" to command.accountIds.joinToString(",")))
        }
    }

    private fun accountOperations(binding: ClientStoredSession, workspaceId: String): ClientAccountOperations {
        val transport = object : ClientAccountTransport {
            override suspend fun <Response> send(account: ClientAccountRequest, response: DeserializationStrategy<Response>): Response =
                authenticated(binding) {
                    requireCurrent(binding)
                    val suffix = if ('?' in account.path) "&" else "?"
                    val request = ClientHttpRequest(account.method, "${account.path}${suffix}workspace_id=${encodeComponent(workspaceId)}",
                        binding.token, account.body?.let { ClientHttpBody.Json(it) },
                        account.key?.let { mapOf("Idempotency-Key" to it) }.orEmpty())
                    readClientResponse(response, http.request(request)).also { requireCurrent(binding) }
                }
        }
        return ClientAccountOperations(transport, ::component)
    }

    internal suspend fun accountReceipt(scope: ClientImportWorkspace, key: String): CashMutationReceiptDto? =
        try {
            accountOperations(scope.binding, scope.id).receiptByKey(key)
        } catch (failure: ClientOperationFailure) {
            if (failure.status == 404 && failure.code == "receipt_not_found") null else throw failure
        }

    private suspend fun submitAccountCommand(scope: ClientImportWorkspace, command: ClientPendingCommand) {
        val operations = accountOperations(scope.binding, scope.id)
        val original = ClientAccountRequest(command.method, command.path, command.body, command.id)
        try {
            val account = if (command.path == "/api/v1/cash-import/accounts/currency-requirements") {
                val outcome = operations.ensureCurrencies(original).singleOrNull() ?: throw ClientOperationFailure("protocol_error")
                if (outcome.status != "updated") {
                    val error = outcome.error ?: throw ClientOperationFailure("protocol_error")
                    val code = error.code.takeIf { safeServerCode.matches(it) } ?: throw ClientOperationFailure("protocol_error")
                    throw ClientOperationFailure(code, error.status, commitState = error.commitState)
                }
                outcome.account ?: throw ClientOperationFailure("protocol_error")
            } else operations.edit(original)
            validateAccountWrite(accountWriteExpectation(command), accountResponseEvidence(account, command.kind, Unit))
        } catch (failure: ClientOperationFailure) {
            if (failure.status in setOf(400, 404, 409) && failure.code in definitiveAccountRejections)
                throw ClientOperationFailure(failure.code, failure.status, failure, "not_committed", command.id)
            throw failure
        }
    }

    internal suspend fun requireOnlineWriter(ledger: ClientLedgerRead) = requireOnlineWriter(ledger.importWorkspace)

    internal suspend fun requireOnlineWriter(scope: ClientImportWorkspace) {
        requireCurrent(scope.binding)
        if (scope.offline) throw ClientOperationFailure("online_required")
        if (scope.binding.session.workspaces.none { it.id == scope.id && it.role.canWrite })
            throw ClientOperationFailure("workspace_forbidden", 403)
    }

    internal suspend fun cashWriteReceipt(scope: ClientImportWorkspace, key: String): CashMutationReceiptDto? =
        readCashReceipt(scope.binding) {
            val workspace = encodeComponent(scope.id)
            request("GET", "/api/v1/cash-mutations/receipts/by-key?workspace_id=$workspace&key=${encodeComponent(key)}", scope.binding.token)
        }

    internal suspend fun cashImportReceipt(binding: ClientStoredSession, workspace: String, key: String): CashMutationReceiptDto? =
        readCashReceipt(binding) {
            if (binding.supportsCompatibleReadPages) readPagedCashImportReceipt(binding, workspace, key)
            else withWorkspaceRead(binding, workspace) {
                scopedRequest("GET", "/api/v1/cash-import/write-set/receipt", binding, workspace,
                    headers = mapOf("Idempotency-Key" to key))
            }
        }

    private suspend fun readCashReceipt(binding: ClientStoredSession, read: suspend () -> CashMutationReceiptDto): CashMutationReceiptDto? {
        return try {
            authenticated(binding) {
                requireCurrent(binding)
                read().also { requireCurrent(binding) }
            }
        } catch (failure: ClientOperationFailure) {
            if (failure.status == 404 && failure.code == "receipt_not_found") null else throw failure
        }
    }

    internal suspend fun cashImportResultItems(scope: ClientImportWorkspace, receiptId: String): List<CashMutationResultDto> {
        if (scope.offline) throw ClientNetworkUnavailable()
        val workspace = encodeComponent(scope.id)
        val id = encodeComponent(receiptId)
        return buildList {
            for (kind in listOf("rows", "relations")) {
                var after = "0"
                while (true) {
                    requireCurrent(scope.binding)
                    val page: CashMutationResultPageDto = authenticated(scope.binding) {
                        withWorkspaceRead(scope.binding, scope.id) {
                            request("GET",
                                "/api/v1/cash-import/write-set/receipt/$id/$kind?workspace_id=$workspace&after=$after&limit=200",
                                scope.binding.token)
                        }
                    }
                    addAll(page.items)
                    val next = page.nextAfter ?: break
                    if ((next.toLongOrNull() ?: -1L) <= after.toLong()) throw ClientOperationFailure("protocol_error")
                    after = next
                }
            }
        }
    }

    internal suspend fun submitCashImport(scope: ClientImportWorkspace, key: String, body: String): CashImportConfirmation =
        submitCashImport(scope, key, ClientHttpBody.Json(body))

    internal suspend fun submitCashImport(scope: ClientImportWorkspace, key: String, body: ClientHttpBody): CashImportConfirmation {
        requireOnlineWriter(scope)
        return authenticated(scope.binding) {
            scopedRequestBody("POST", "/api/v1/cash-import/write-set", scope.binding, scope.id,
                body, mapOf("Idempotency-Key" to key))
        }
    }

    internal suspend fun cashImportWorkspace(expected: String?): Pair<ClientStoredSession, String> {
        val original = requireSession()
        val workspace = workspace(original, expected)
        val binding = try {
            onlineSession(original)
        } catch (_: ClientNetworkUnavailable) {
            requireCurrent(original)
            original
        }
        return binding to workspace(binding, workspace)
    }

    internal suspend fun cashImportConfirmation(scope: ClientImportWorkspace, key: String): CashImportConfirmation? {
        if (scope.offline) throw ClientNetworkUnavailable()
        return cashImportConfirmation(scope.binding, scope.id, key, cancel = false)
    }

    internal suspend fun cashImportConfirmation(binding: ClientStoredSession, workspace: String, key: String,
        cancel: Boolean): CashImportConfirmation? {
        requireCurrent(binding)
        if (cancel && binding.session.workspaces.none { it.id == workspace && it.role.canWrite })
            throw ClientOperationFailure("workspace_forbidden", 403)
        val headers = mapOf("Idempotency-Key" to key)
        return try {
            authenticated(binding) {
                if (cancel) {
                    scopedRequest<CashImportConfirmation>("POST", "/api/v1/cash-import/write-set/cancel", binding, workspace,
                        headers = headers)
                } else {
                    withWorkspaceRead(binding, workspace) {
                        scopedRequest<CashImportConfirmation>("GET", "/api/v1/cash-import/write-set/status", binding, workspace,
                            headers = headers)
                    }
                }
            }.let { operation ->
                requireCurrent(binding)
                requireCashImportConfirmation(key, operation)
            }
        } catch (failure: ClientOperationFailure) {
            if (!cancel && failure.status == 404 && failure.code == "import_confirmation_not_found") null else throw failure
        }
    }

    internal suspend fun parseStatement(
        ledger: ClientLedgerRead, format: CashStatementFormat, file: CashImportFileInput,
    ): ParsedCashDocument = parseStatement(ledger.importWorkspace, format, file)

    internal suspend fun parseStatement(
        scope: ClientImportWorkspace, format: CashStatementFormat, file: CashImportFileInput,
    ): ParsedCashDocument = parseStatement(scope, format, file, ::normalizeLocalCashStatement) {
        localNormalizedCashDocument(it.document)
    }

    internal suspend fun <T> parseStatement(
        scope: ClientImportWorkspace, format: CashStatementFormat, file: CashImportFileInput,
        xls: (CashStatementDocument) -> T, pdf: (CashPdfParseResultDto) -> T,
    ): T {
        requireCurrent(scope.binding)
        val kind = when (format) {
            CashStatementFormat.PDF -> "pdf"
            CashStatementFormat.XLS -> "xls"
            else -> error("statement_local_format")
        }
        if (format == CashStatementFormat.XLS && file.password != null) throw ClientOperationFailure("import_payload_invalid")
        val type = if (format == CashStatementFormat.PDF) "application/pdf" else "application/vnd.ms-excel"
        val metadata = buildJsonObject {
            put("files", buildJsonArray { add(buildJsonObject {
                put("client_file_ref", file.ref)
                file.password?.let { put("password", it) }
                file.source?.let { put("source_hint", it) }
                file.modifiedAtMillis?.let { put("last_modified_at_ms", it) }
            }) })
        }.toString()
        val upload = ClientHttpRequest("POST", "/api/v1/cash-import/$kind/parse", scope.binding.token,
            ClientHttpBody.Statement(metadata, file.ref, "statement.$kind", type, file.bytes),
            mapOf("X-FT-Workspace-ID" to scope.id))
        val document = authenticated(scope.binding) {
            if (format == CashStatementFormat.PDF) pdf(send<CashPdfParseResultDto>(upload))
            else xls(send<CashXlsParseResultDto>(upload).document)
        }
        requireCurrent(scope.binding)
        return document
    }

    suspend fun ledger(expectedWorkspaceId: String?): ClientLedgerRead =
        ledger(requireSession(), expectedWorkspaceId)

    /**
     * A host can reuse a derived read after authenticating its decoded source generation.
     * The returned reader checks that the same generation still owns the result before using it.
     */
    suspend fun <T : Any> withAuthenticatedCachedLedger(
        expectedWorkspace: String?,
        authenticate: suspend (ClientStoredSession, String) -> Pair<ClientLedgerCacheVersion, (Boolean) -> T>?,
        read: suspend (ClientLedgerRead) -> T,
    ): T = readLedger(requireSession(), expectedWorkspace, false, authenticate, read)

    internal suspend fun importPreparationLedger(expectedWorkspace: String?): ClientImportPreparationLedger {
        val proofs = store as? ClientImportPreparationSnapshotStore
        return withAuthenticatedCachedLedger(expectedWorkspace, authenticate = { binding, workspace ->
            proofs?.authenticatedImportPreparation(binding, workspace)?.let { (version, facts) ->
                version to { offline -> ClientImportPreparationLedger(ClientImportWorkspace(binding, workspace, offline), facts()) }
            }
        }) { ClientImportPreparationLedger(it, customParser = false) }
    }

    internal suspend fun pendingLedgerScope(expectedWorkspace: String?): ClientImportWorkspace {
        val sections = store as? ClientCashLedgerSectionsStore ?: return ledgerScope(expectedWorkspace)
        return coordinateCashLedgerRefresh(expectedWorkspace, sections) { scope, source, refresh ->
            val offline = sections.refreshPendingLedgerSections(scope.binding, checkNotNull(source), refresh)
            scope.copy(offline = offline)
        }
    }

    internal suspend fun ledgerScope(expectedWorkspace: String?): ClientImportWorkspace {
        val proof = store as? ClientAccountDirectorySnapshotStore
        return withAuthenticatedCachedLedger(expectedWorkspace, authenticate = { binding, workspace ->
            proof?.authenticatedImportAccountLedger(binding, workspace)?.let { (version, requireGeneration) ->
                version to { offline ->
                    requireGeneration()
                    ClientImportWorkspace(binding, workspace, offline)
                }
            }
        }) { it.importWorkspace }
    }

    internal suspend fun cashWriteScope(expectedWorkspace: String?): Pair<ClientImportWorkspace, List<LedgerAccountFactDto>> {
        val proof = store as? ClientAccountDirectorySnapshotStore
        return withAuthenticatedCachedLedger(expectedWorkspace, authenticate = { binding, workspace ->
            proof?.authenticatedAccountFacts(binding, workspace)?.let { (version, accounts) ->
                version to { offline -> ClientImportWorkspace(binding, workspace, offline) to accounts() }
            }
        }) { it.importWorkspace to it.ledger.snapshot.facts.accounts }
    }

    internal suspend fun refreshLedger(previous: ClientLedgerRead): ClientLedgerRead =
        ledger(previous.binding, previous.ledger.snapshot.workspaceId)

    internal suspend fun refreshLedger(scope: ClientImportWorkspace): ClientLedgerRead =
        ledger(scope.binding, scope.id)

    internal suspend fun refreshLedgerForRebase(scope: ClientImportWorkspace): ClientLedgerRead =
        ledger(scope.binding, scope.id, authenticateCachedVersion = true)

    internal suspend fun localImportWorkspace(expectedWorkspaceId: String?): ClientImportWorkspace {
        val original = requireSession()
        requireCurrent(original)
        val expected = initialLedgerWorkspace(original, expectedWorkspaceId)
        val binding = try {
            onlineSession(original)
        } catch (failure: ClientNetworkUnavailable) {
            requireCurrent(original)
            val workspace = original.session.activeWorkspaceId
            if (expectedWorkspaceId != null && expectedWorkspaceId != workspace) throw ClientOperationFailure("workspace_conflict")
            return ClientImportWorkspace(original,
                workspace ?: throw ClientOperationFailure("offline_sync_required", cause = failure), offline = true)
        }
        return ClientImportWorkspace(binding, verifiedLedgerWorkspace(binding, expected), offline = false)
    }

    private suspend fun ledgerReadScope(expected: String?): LedgerReadScope {
        val scope = localImportWorkspace(expected)
        if (scope.offline) return LedgerReadScope(scope, null, true)
        val suffix = "?workspace_id=${encodeComponent(scope.id)}"
        return try {
            val remote = ledgerRequest<LedgerVersionDto>("/api/v1/ledger/version$suffix", scope.binding, scope.id)
            requireCurrent(scope.binding)
            revision(remote.ledgerSeq)
            LedgerReadScope(scope, remote.ledgerSeq, false)
        } catch (_: ClientNetworkUnavailable) {
            requireCurrent(scope.binding)
            LedgerReadScope(scope, null, true)
        }
    }

    suspend fun <T : Any> withCachedLedger(
        expectedWorkspace: String?,
        cached: suspend (workspace: String, ledgerSeq: String?, offline: Boolean) -> T?,
        read: suspend (ClientLedgerRead) -> T,
    ): T {
        return withVerifiedLedgerScope(expectedWorkspace, { scope, seq -> cached(scope.id, seq, scope.offline) }, read)
    }

    suspend fun <T> withCashLedgerRefresh(
        expectedWorkspace: String?,
        read: suspend (ClientCashLedgerRefresh) -> T,
    ): T {
        return coordinateCashLedgerRefresh(expectedWorkspace, null) { _, _, refresh -> read(refresh) }
    }

    private suspend fun <T> coordinateCashLedgerRefresh(
        expectedWorkspace: String?,
        sections: ClientCashLedgerSectionsStore?,
        read: suspend (ClientImportWorkspace, ClientLedgerSectionSource?, ClientCashLedgerRefresh) -> T,
    ): T {
        val scope = localImportWorkspace(expectedWorkspace)
        val binding = scope.binding
        val workspace = scope.id
        val suffix = "?workspace_id=${encodeComponent(workspace)}"
        val source = sections?.ledgerSectionSource(binding, workspace, verifyAuthority = true)
        val remote = if (scope.offline) null else try { ledgerChangeVersion(binding, workspace) }
        catch (_: ClientNetworkUnavailable) { requireCurrent(binding); null }
        val readScope = LedgerReadScope(scope, remote?.ledgerSeq, remote == null)
        val result = read(scope, source, ClientCashLedgerRefresh(workspace, remote,
            readChanges = { base, epoch ->
                val target = checkNotNull(remote)
                val query = "${suffix}&base_ledger_seq=${encodeComponent(base)}" +
                    "&ledger_seq=${encodeComponent(target.ledgerSeq)}&epoch=${encodeComponent(epoch)}"
                val delta = try { ledgerRequest<LedgerChangesDto>(LEDGER_CHANGES_PATH + query, binding, workspace) }
                catch (failure: ClientOperationFailure) {
                    if (failure.status == 404 || failure.status == 409 && failure.code == "read_page_changed") null
                    else throw failure
                }
                requireCurrent(binding)
                delta
            },
            fullRead = { force, reset, publish ->
                ledger(readScope, null, 0L, force, reset, directRows = true, packCoverage = true,
                    publish = { session, generation, snapshot -> publish(session, generation, snapshot, remote?.epoch) },
                    beforeSave = { received -> verifyLedgerChangeTarget(binding, workspace, remote, received) })
            },
            offlineRead = { offlineLedger(binding, workspace) }))
        requireCurrent(binding)
        return result
    }

    internal suspend fun <T : Any> withVerifiedLedgerScope(
        expectedWorkspace: String?,
        cached: suspend (ClientImportWorkspace, String?) -> T?,
        read: suspend (ClientLedgerRead) -> T,
        requiredRules: String? = null,
        knownMinimum: () -> Long? = { null },
    ): T {
        val scope = ledgerReadScope(expectedWorkspace)
        val result = cached(scope.scope.copy(offline = scope.offline), scope.ledgerSeq)
        requireCurrent(scope.scope.binding)
        return result ?: read(ledger(scope, requiredRules, knownMinimum() ?: 0L))
    }

    private suspend fun ledger(scope: LedgerReadScope, requiredRules: String?, knownMinimum: Long,
        forceRemote: Boolean = false, resetVersionFloor: Boolean = false, directRows: Boolean = false,
        packCoverage: Boolean = false,
        publish: (suspend (ClientStoredSession, String?, ClientStoredLedger) -> Boolean)? = null,
        beforeSave: suspend (ClientStoredLedger) -> Unit = {}): ClientLedgerRead {
        val binding = scope.scope.binding
        val workspace = scope.workspace
        requireCurrent(binding)
        val remoteSeq = scope.ledgerSeq
        fun requireRules(result: ClientLedgerRead): ClientLedgerRead {
            if (requiredRules != null && result.ledger.snapshot.rulesVersion != requiredRules)
                throw ClientOperationFailure("rules_version_changed", 409, commitState = "not_committed")
            if (revision(result.ledger.snapshot.ledgerSeq) < knownMinimum)
                throw ClientOperationFailure("offline_sync_required")
            return result
        }
        if (scope.offline || remoteSeq == null) return requireRules(offlineLedger(binding, workspace))
        val result = try {
            val index = store.indexedLedgerVersion(binding, workspace, remoteSeq)
            val state = if (index == null) store.ledgerState(binding, workspace) else null
            val generation = index?.generation ?: state?.generation
            val cachedSeq = index?.ledgerSeq ?: state?.ledger?.snapshot?.ledgerSeq
            val current = if (!forceRemote && cachedSeq == remoteSeq) {
                val matching = store.ledgerState(binding, workspace)
                if (matching.generation != generation || matching.ledger?.snapshot?.ledgerSeq != cachedSeq)
                    throw ClientOperationFailure("read_snapshot_changed")
                val ledger = checkNotNull(matching.ledger)
                if (revision(ledger.snapshot.ledgerSeq) >= knownMinimum &&
                    (requiredRules == null || ledger.snapshot.rulesVersion == requiredRules)) ledger else null
            } else null
            val minimum = if (resetVersionFloor) revision(remoteSeq)
                else maxOf(revision(remoteSeq), cachedSeq?.let(::revision) ?: 0L, knownMinimum)
            val ledger = current ?: fetchAndSaveLedger(binding, workspace, generation, minimum, requiredRules, directRows = directRows,
                beforeSave = beforeSave, publish = publish, packCoverage = packCoverage)
            requireCurrent(binding)
            ClientLedgerRead(ledger, offline = false, binding)
        } catch (failure: ClientNetworkUnavailable) {
            val cached = offlineLedger(binding, workspace, failure)
            if (requiredRules != null && revision(cached.ledger.snapshot.ledgerSeq) < revision(remoteSeq))
                throw ClientOperationFailure("offline_sync_required", cause = failure)
            cached
        }
        return requireRules(result)
    }

    private suspend fun offlineLedger(binding: ClientStoredSession, workspace: String, failure: Throwable? = null): ClientLedgerRead {
        requireCurrent(binding)
        if (workspace != binding.session.activeWorkspaceId) throw ClientOperationFailure("workspace_conflict")
        val cached = store.ledgerState(binding, workspace).ledger
            ?: throw ClientOperationFailure("offline_sync_required", cause = failure)
        requireCurrent(binding)
        return ClientLedgerRead(cached, offline = true, binding)
    }

    private fun initialLedgerWorkspace(binding: ClientStoredSession, expected: String?): String? {
        val lastKnown = binding.session.activeWorkspaceId
        if (expected != null && lastKnown != null && expected != lastKnown)
            throw ClientOperationFailure("workspace_conflict")
        return expected ?: lastKnown
    }

    private fun verifiedLedgerWorkspace(binding: ClientStoredSession, expected: String?): String {
        if (expected != null && binding.session.workspaces.none { it.id == expected })
            throw ClientOperationFailure("workspace_forbidden", 403)
        val workspace = binding.session.activeWorkspaceId ?: throw ClientOperationFailure("workspace_required")
        if (expected != null && workspace != expected) throw ClientOperationFailure("workspace_conflict")
        return workspace
    }

    private suspend fun ledger(
        original: ClientStoredSession, expectedWorkspaceId: String?, authenticateCachedVersion: Boolean = false,
    ): ClientLedgerRead = readLedger(original, expectedWorkspaceId, authenticateCachedVersion, { _, _ -> null }) { it }

    private suspend fun <T : Any> readLedger(
        original: ClientStoredSession,
        expectedWorkspaceId: String?,
        authenticateCachedVersion: Boolean,
        authenticate: suspend (ClientStoredSession, String) -> Pair<ClientLedgerCacheVersion, (Boolean) -> T>?,
        read: suspend (ClientLedgerRead) -> T,
    ): T {
        requireCurrent(original)
        val initialWorkspace = initialLedgerWorkspace(original, expectedWorkspaceId)
        var binding = original
        var verified: Pair<ClientLedgerCacheVersion, (Boolean) -> T>? = null
        val resolved = try {
            binding = onlineSession(original)
            val workspace = verifiedLedgerWorkspace(binding, initialWorkspace)
            val derived = authenticate(binding, workspace)
            verified = derived
            val ledger = when (val plan = planLedgerRead(binding, workspace, derived?.first, authenticateCachedVersion)) {
                LedgerReadPlan.Derived -> return checkNotNull(derived).second(false)
                is LedgerReadPlan.Cached -> plan.ledger
                is LedgerReadPlan.Refresh -> fetchAndSaveLedger(binding, workspace, plan.generation, plan.minimumSeq, directRows = true,
                    beforeSave = { received -> verifyLedgerChangeTarget(binding, workspace, plan.proof, received) },
                    publish = plan.proof?.epoch?.let { epoch ->
                        { session, generation, ledger ->
                            (store as ClientCashLedgerSectionsStore).saveVersionedLedgerSections(
                                session, generation, ledger, epoch, plan.stamp)
                        }
                    })
            }
            requireCurrent(binding)
            ClientLedgerRead(ledger, offline = false, binding)
        } catch (failure: ClientNetworkUnavailable) {
            requireCurrent(binding)
            val workspace = binding.session.activeWorkspaceId
            if (expectedWorkspaceId != null && expectedWorkspaceId != workspace) throw ClientOperationFailure("workspace_conflict")
            if (workspace != null) {
                val derived = verified ?: authenticate(binding, workspace)
                requireCurrent(binding)
                if (derived != null) return derived.second(true)
            }
            val cached = workspace?.let { store.ledgerState(binding, it).ledger }
                ?: throw ClientOperationFailure("offline_sync_required", cause = failure)
            requireCurrent(binding)
            ClientLedgerRead(cached, offline = true, binding)
        }
        return read(resolved)
    }

    private suspend fun ledgerChangeVersion(binding: ClientStoredSession, workspace: String): LedgerChangeVersionDto {
        val result = ledgerRequest<LedgerChangeVersionDto>(
            "/api/v1/ledger/version?workspace_id=${encodeComponent(workspace)}&changes=1", binding, workspace)
        requireCurrent(binding)
        revision(result.ledgerSeq)
        if (result.epoch?.let { it.length !in 1..128 } == true) throw ClientOperationFailure("protocol_error")
        return result
    }

    private suspend fun verifyLedgerChangeTarget(binding: ClientStoredSession, workspace: String,
        proof: LedgerChangeVersionDto?, received: ClientStoredLedger) {
        if (proof?.epoch != null &&
            (received.snapshot.ledgerSeq != proof.ledgerSeq || ledgerChangeVersion(binding, workspace) != proof))
            throw ClientOperationFailure("read_snapshot_changed")
    }

    private suspend fun planLedgerRead(binding: ClientStoredSession, workspace: String, derived: ClientLedgerCacheVersion?,
        authenticateCachedVersion: Boolean): LedgerReadPlan {
        val indexed = derived ?: if (authenticateCachedVersion)
            store.authenticatedLedgerVersion(binding, workspace) else null
        val state = if (indexed == null) store.ledgerState(binding, workspace) else null
        val generation = indexed?.generation ?: state?.generation
        val cachedSeq = indexed?.ledgerSeq ?: state?.ledger?.snapshot?.ledgerSeq
        val sections = (store as? ClientCashLedgerSectionsStore)?.takeIf { binding.supportsCompatibleReadPages }
        val source = sections?.ledgerSectionSource(binding, workspace, verifyAuthority = false)
        val suffix = "?workspace_id=${encodeComponent(workspace)}"
        val proof = source?.version?.let { version ->
            // Reuse the full decode or the preceding derived read's verification before observing the remote epoch.
            if (version.generation != generation || version.ledgerSeq != cachedSeq)
                throw ClientOperationFailure("read_snapshot_changed")
            ledgerChangeVersion(binding, workspace)
        }
        val remoteSeq = proof?.ledgerSeq ?:
            ledgerRequest<LedgerVersionDto>("/api/v1/ledger/version$suffix", binding, workspace).ledgerSeq
        requireCurrent(binding)
        val seq = revision(remoteSeq)
        val changedEpoch = proof != null && proof.epoch != source?.epoch
        if (cachedSeq != remoteSeq || changedEpoch) {
            val minimum = if (changedEpoch && proof?.epoch != null) seq else maxOf(seq, cachedSeq?.let(::revision) ?: 0L)
            return LedgerReadPlan.Refresh(generation, minimum, proof, source?.stamp)
        }
        if (derived != null) return LedgerReadPlan.Derived
        val matching = store.ledgerState(binding, workspace)
        if (matching.generation != generation ||
            (indexed != null && matching.ledger?.snapshot?.ledgerSeq != cachedSeq))
            throw ClientOperationFailure("read_snapshot_changed")
        return LedgerReadPlan.Cached(checkNotNull(state?.ledger ?: matching.ledger))
    }

    private suspend fun fetchAndSaveLedger(binding: ClientStoredSession, workspace: String,
        expectedGeneration: String?, minimumSeq: Long, requiredRules: String? = null, directRows: Boolean = false,
        beforeSave: suspend (ClientStoredLedger) -> Unit = {},
        publish: (suspend (ClientStoredSession, String?, ClientStoredLedger) -> Boolean)? = null,
        packCoverage: Boolean = false): ClientStoredLedger {
        val snapshot = if (binding.supportsCompatibleReadPages) readPagedSnapshot(binding, workspace, minimumSeq, directRows, packCoverage)
        else ledgerRequest<LedgerSnapshotDto>("/api/v1/ledger/snapshot?workspace_id=${encodeComponent(workspace)}", binding, workspace)
        if (snapshot.workspaceId != workspace || revision(snapshot.ledgerSeq) < minimumSeq || snapshot.rulesVersion.isBlank())
            throw ClientOperationFailure("protocol_error")
        if (requiredRules != null && snapshot.rulesVersion != requiredRules)
            throw ClientOperationFailure("rules_version_changed", 409, commitState = "not_committed")
        return ClientStoredLedger(snapshot, now()).also {
            beforeSave(it)
            val saved = publish?.invoke(binding, expectedGeneration, it)
                ?: (store as? ClientAccountDirectorySnapshotStore)?.saveValidatedLedger(binding, expectedGeneration, it)
                ?: store.saveLedger(binding, expectedGeneration, it)
            if (!saved) {
                requireCurrent(binding)
                throw ClientOperationFailure("read_snapshot_changed")
            }
        }
    }

    private suspend fun readPagedSnapshot(binding: ClientStoredSession, workspace: String, minimumSeq: Long,
        directRows: Boolean, packCoverage: Boolean): LedgerSnapshotDto {
        val assembly = LedgerSnapshotAssembly(workspace, minimumSeq, packCoverage)
        val path = "$LEDGER_SNAPSHOT_PAGE_PATH?workspace_id=${encodeComponent(workspace)}"
        while (true) {
            val position = assembly.position ?: break
            requireCurrent(binding)
            val query = pagePositionQuery(position, "ledger_seq", assembly.ledgerSeq)
            if (directRows) {
                val append = authenticated(binding) {
                    withWorkspaceRead(binding, workspace) {
                        val call = ClientHttpRequest("GET", path + query, binding.token, body = null,
                            headers = readPageBundlePreference)
                        assembly.decodeDirect(http.request(call), null)
                    }
                }
                requireCurrent(binding)
                append()
            } else {
                val page = ledgerRequest<LedgerSnapshotReadPage>(path + query, binding, workspace, readPageBundlePreference)
                requireCurrent(binding)
                assembly.append(page)
            }
        }
        return assembly.complete()
    }

    private suspend fun readPagedCashImportReceipt(binding: ClientStoredSession, workspace: String, key: String): CashMutationReceiptDto {
        val assembly = CashImportReceiptAssembly(workspace)
        val path = "$CASH_IMPORT_RECEIPT_PAGE_PATH?workspace_id=${encodeComponent(workspace)}"
        val headers = readPageBundlePreference + ("Idempotency-Key" to key)
        while (true) {
            val position = assembly.position ?: break
            requireCurrent(binding)
            val query = pagePositionQuery(position, "receipt_id", assembly.receiptId)
            val page = try {
                withWorkspaceRead(binding, workspace) {
                    request<CashImportReceiptReadPage>("GET", path + query, binding.token, headers = headers)
                }
            } catch (failure: ClientOperationFailure) {
                if (assembly.receiptId != null && failure.status == 404) invalidReadPage()
                throw failure
            }
            requireCurrent(binding)
            assembly.append(page)
        }
        return assembly.complete()
    }

    private fun pagePositionQuery(position: ReadPagePosition, pinName: String, pin: String?): String {
        if (pin == null) return ""
        return "&$pinName=${encodeComponent(pin)}&section=${encodeComponent(position.section)}&offset=${position.offset}" +
            if (position.fragmentOffset == 0) "" else "&fragment_offset=${position.fragmentOffset}"
    }

    internal suspend fun requireCurrent(binding: ClientStoredSession) {
        val current = store.session()
        if (current?.token != binding.token || current.session != binding.session)
            throw ClientOperationFailure("session_changed")
    }

    private suspend fun requireSession(): ClientStoredSession =
        store.session() ?: throw ClientOperationFailure("authentication_required", 401)

    private suspend fun onlineSession(original: ClientStoredSession): ClientStoredSession {
        val (dto, supportsPages) = authenticated(original) { access.sessionCapabilities(original.token) }
        return accept(original, dto, supportsPages)
    }

    private suspend fun accept(
        original: ClientStoredSession, response: SessionDto, supportsPages: Boolean = false,
    ): ClientStoredSession {
        val session = validateClientSession(response)
        if (session.user != original.session.user) throw ClientOperationFailure("protocol_error")
        return ClientStoredSession(original.token, session, supportsPages).also {
            if (!store.verify(original, it)) throw ClientOperationFailure("session_changed")
        }
    }

    private fun revision(value: String): Long =
        value.toLongOrNull()?.takeIf { it >= 0 && it.toString() == value } ?: throw ClientOperationFailure("protocol_error")

    private suspend inline fun <reified T> ledgerRequest(path: String, session: ClientStoredSession, workspace: String,
        headers: Map<String, String> = emptyMap(),
    ): T = authenticated(session) {
        withWorkspaceRead(session, workspace) { request("GET", path, session.token, headers = headers) }
    }

    private suspend inline fun <T> withWorkspaceRead(
        session: ClientStoredSession, workspace: String, read: () -> T,
    ): T {
        try {
            return read()
        } catch (failure: ClientOperationFailure) {
            if (failure.status != 403 || failure.code != "workspace_forbidden") throw failure
            requireCurrent(session)
            val fresh = try {
                onlineSession(session)
            } catch (recheck: Exception) {
                if (recheck is ClientOperationFailure && recheck.code in setOf("session_changed", "local_state_unreadable")) throw recheck
                withContext(NonCancellable) {
                    val current = store.session()
                    if (current?.token == session.token && current.session == session.session)
                        store.forgetWorkspace(session, workspace)
                }
                if (recheck is ClientNetworkUnavailable) throw failure
                throw recheck
            }
            if (fresh.session.workspaces.any { it.id == workspace } && fresh.session.activeWorkspaceId != workspace)
                throw ClientOperationFailure("workspace_conflict")
            withContext(NonCancellable) { store.forgetWorkspace(session, workspace) }
            throw failure
        }
    }

    private suspend fun <T> authenticated(session: ClientStoredSession, action: suspend () -> T): T {
        return try {
            action()
        } catch (failure: ClientOperationFailure) {
            if (failure.status == 401) store.clear(session)
            throw failure
        }
    }

    private suspend inline fun <reified T> request(
        method: String, path: String, token: String? = null, body: String? = null, headers: Map<String, String> = emptyMap(),
    ): T = send(ClientHttpRequest(method, path, token, body?.let { ClientHttpBody.Json(it) }, headers))

    private suspend inline fun <reified T> send(request: ClientHttpRequest): T =
        readClientResponse(serializer<T>(), http.request(request))

    @Serializable
    private data class BalanceList(val accounts: List<CashAccountBalance>)

}

private val definitiveAccountRejections = setOf(
    "account_payload_invalid", "account_changed", "account_not_found", "account_in_use", "account_active", "account_name_unavailable",
)

private val safeServerCode = Regex("[a-z][a-z0-9_.]{0,79}")

internal fun ClientOperationFailure.withoutWriteProof() =
    ClientOperationFailure(code, status, this, "unknown", operationId)

internal fun <T> readClientResponse(decoder: DeserializationStrategy<T>, response: ClientHttpResponse): T {
    if (response.status !in 200..299) {
        val serverError = try {
            clientJson.decodeFromString<ServerError>(response.body)
        } catch (_: SerializationException) {
            null
        }
        val fallback = when (response.status) {
            401 -> "authentication_required"
            403 -> "workspace_forbidden"
            else -> "request_failed"
        }
        val serverCode = serverError?.error?.code?.takeIf { safeServerCode.matches(it) }
        val commitState = serverError?.commitState?.takeIf { it in setOf("not_committed", "unknown") }
        throw ClientOperationFailure(serverCode ?: fallback, response.status, commitState = commitState)
    }
    return try {
        clientJson.decodeFromString(decoder, response.body)
    } catch (failure: SerializationException) {
        throw ClientOperationFailure("protocol_error", cause = failure)
    }
}

@Serializable
private data class ServerError(val error: ErrorDetail, @SerialName("commit_state") val commitState: String? = null)

@Serializable
private data class ErrorDetail(val code: String)
