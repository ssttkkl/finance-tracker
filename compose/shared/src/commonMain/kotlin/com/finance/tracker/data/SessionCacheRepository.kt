package com.finance.tracker.data

import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Both sign-out actions ran; the token failure stays authoritative and carries the cache failure. */
internal class SessionSignOutFailure(val tokenFailure: Throwable, val cacheFailure: Throwable) :
    Exception(tokenFailure.message, tokenFailure)

/** 每次操作绑定已验证的会话，切换身份后拒绝发布旧结果。 */
internal class SessionCacheRepository(
    private val delegate: SessionRepository,
    apiOrigin: String,
    private val captureCredentials: suspend () -> ApiCredentialSnapshot,
    private val clearRejectedToken: suspend (String) -> Unit,
    private val createRestoration: suspend (LedgerSessionDirectory, LedgerSessionTicket, ApiCredentialSnapshot) -> LedgerSessionLocal,
    private val authenticate: suspend (String, String, Boolean, LedgerSessionDirectory, LedgerSessionTicket) -> AuthenticatedApiSession,
    private val bindSession: (ApiCredentialSnapshot) -> SessionRepository,
    private val directory: () -> LedgerSessionDirectory = {
        LedgerSessionDirectory(createPlatformLedgerSessionLocatorStorage())
    },
    private val createErasure: (LedgerCacheScope, LedgerSessionDirectory, LedgerSessionTicket) -> LedgerCacheErasure =
        ::createPlatformLedgerCacheErasure,
    private val openCache: suspend (LedgerCacheScope, LedgerSessionDirectory, LedgerSessionTicket) -> LedgerStorage = {
            scope, owner, ticket ->
        createPlatformLedgerFactCache(scope, true, LedgerSessionRegistration(scope, owner, ticket))
    },
) : SessionRepository {
    private val origin = normalizeApiOrigin(apiOrigin, allowInsecureHttp = false)
    private val mutex = Mutex()
    private val restoreMutex = Mutex()
    private var generation = 0L
    private var identity: Identity? = null
    private val rejected = MutableStateFlow<SessionRejection?>(null)
    override val rejection = rejected.map { it }
    private val publishedLocal = MutableStateFlow<ActiveLocal?>(null)
    override val ledgerSessionReady = publishedLocal.map { it != null }.distinctUntilChanged()
    private var local: ActiveLocal?
        get() = publishedLocal.value
        set(value) {
            if (value != null) rejected.value = null
            publishedLocal.value = value
        }
    private class PendingRestoration(val token: String?) { var owner: LedgerSessionLocal? = null }
    private var restoring: PendingRestoration? = null
    private val pending = mutableMapOf<String, LedgerSessionSignOut>()
    private val pendingEvictions = mutableListOf<LedgerSessionTokenEviction>()
    private val pendingCloses = mutableListOf<LedgerSessionLocal>()

    private data class Identity(val principal: String)

    private class ActiveLocal(val local: LedgerSessionLocal, val session: Session, val generation: Long)

    internal fun businessOperations(api: FinanceApiClient): CashBusinessOperations = businessOperations(api, expected = null)

    internal fun accountOperations(api: FinanceApiClient, session: Session): CashBusinessOperations =
        businessOperations(api, expected = null, expectedSession = session)

    private fun businessOperations(api: FinanceApiClient, expected: ActiveLocal?, expectedSession: Session? = null): CashBusinessOperations = object : CashBusinessOperations {
        override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T {
            val original = expected ?: publishedLocal.value ?: throw DomainFailure("projection.unavailable", 503, FailureCategory.RECOVERABLE)
            val (workspace, generation) = mutex.withLock {
                if (expectedSession != null && original.session !== expectedSession)
                    throw CancellationException("ledger_session_operation_superseded")
                if (local !== original || this@SessionCacheRepository.generation != original.generation) throw CancellationException("ledger_session_operation_superseded")
                val workspace = checkNotNull(original.session.activeWorkspaceId)
                workspace to original.generation
            }
            suspend fun checkCurrent() {
                currentCoroutineContext().ensureActive()
                mutex.withLock {
                    if (local !== original || this@SessionCacheRepository.generation != generation)
                        throw CancellationException("ledger_session_operation_superseded")
                }
            }
            val bound = api.boundTo(ApiCredentialSnapshot(original.local.token, origin), workspace, original.session.user.email) {
                if (api.readToken() != original.local.token) throw CancellationException("ledger_session_operation_superseded")
                currentCoroutineContext().ensureActive()
                mutex.withLock {
                    if (local !== original || this@SessionCacheRepository.generation != generation)
                        throw CancellationException("ledger_session_operation_superseded")
                }
            }
            checkCurrent()
            return withRejectionCleanup(original, workspaceRead = !write) { action(bound) }.also { checkCurrent() }
        }
    }

    internal suspend fun openAssistantWorkspace(api: FinanceApiClient, session: Session): AssistantSession = domainCall {
        val active = mutex.withLock {
            val current = local ?: throw CancellationException("ledger_assistant_workspace_changed")
            if (current.session !== session || current.generation != generation)
                throw CancellationException("ledger_assistant_workspace_changed")
            current
        }
        val workspace = checkNotNull(session.activeWorkspaceId)
        val role = session.workspaces.single { it.id == workspace }.role
        val operations = businessOperations(api, active)
        OnlineAssistantSession(LedgerAssistantWorkspace(
            operations, OnlineAssistantReader(operations), checkNotNull(active.local.assistantConversations()),
            workspace, session.user.email, role.canWrite,
        ))
    }

    internal suspend fun captureCashCreationJournal(api: FinanceApiClient): CashCreationJournal {
        val token = checkNotNull(api.boundCredentials?.token)
        suspend fun ensureScope(original: ActiveLocal) {
            api.requireCurrentRequest()
            if (local !== original || original.local.token != token)
                throw CancellationException("ledger_session_operation_superseded")
        }
        val original = publishedLocal.value ?: throw CancellationException("ledger_session_operation_superseded")
        ensureScope(original)
        val journal = checkNotNull(original.local.cashCreationJournal()) { "cash_creation_storage_missing" }
        ensureScope(original)
        return object : CashCreationJournal {
            override suspend fun read() = journal.read().also { ensureScope(original) }
            override suspend fun swap(previous: CashCreationRecovery?, next: CashCreationRecovery?): Boolean {
                ensureScope(original)
                return journal.swap(previous, next).also { ensureScope(original) }
            }
        }
    }

    override suspend fun hasStoredSessionToken(): Boolean = delegate.hasStoredSessionToken()

    override suspend fun restoreSession(): Session = domainCall {
        restoreMutex.withLock {
            val generation = mutex.withLock { ++this.generation }
            closeLocal()
            restoreLocal(generation, captureCredentials())
        }
    }

    private suspend fun restoreLocal(generation: Long, credentials: ApiCredentialSnapshot, expected: Session? = null): Session {
        retryEvictions()
        val pending = PendingRestoration(credentials.token)
        mutex.withLock {
            if (this.generation != generation) superseded()
            if (pendingEvictions.any { it.token == credentials.token }) throw ApiFailure("authentication_required", 401)
            restoring = pending
        }
        var candidate: LedgerSessionLocal? = null
        try {
            val directory = directory()
            val created = createRestoration(directory, directory.begin(origin), credentials)
            candidate = created
            mutex.withLock {
                if (this.generation != generation || restoring !== pending) superseded()
                check(created.token == credentials.token) { "ledger_session_token_invalid" }
                if (pendingEvictions.any { it.token == credentials.token }) throw ApiFailure("authentication_required", 401)
                pending.owner = created
            }
            val restored = withRejectionCleanup { created.restore() }
            val session = restored.toDomain()
            if (expected != null && (ledgerOfflinePrincipal(expected.user.email) != ledgerOfflinePrincipal(session.user.email) ||
                expected.activeWorkspaceId != session.activeWorkspaceId)) superseded()
            mutex.withLock {
                if (this.generation != generation || restoring !== pending) superseded()
                local = ActiveLocal(created, session, generation)
                identity = Identity(ledgerOfflinePrincipal(restored.user.email))
                restoring = null
            }
            return session
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { candidate?.let { closeCandidate(it) }?.let { retainCleanupDiagnostic(failure, it) } }
                catch (cleanup: Throwable) { retainCleanupDiagnostic(failure, cleanup) }
                try { retryEvictions() }
                catch (cleanup: Throwable) { retainCleanupDiagnostic(failure, cleanup) }
            }
            throw failure
        } finally {
            withContext(NonCancellable) { mutex.withLock { if (restoring === pending) restoring = null } }
        }
    }

    private fun superseded(): Nothing = throw DomainFailure("session_superseded", 0, FailureCategory.UNKNOWN)

    override suspend fun session(): Session = domainCall { changeSession(detachBefore = false) { session() } }

    override suspend fun login(email: String, password: String): Session = domainCall { authenticate(email, password, false) }

    override suspend fun register(email: String, password: String): Session = domainCall { authenticate(email, password, true) }

    override suspend fun selectWorkspace(id: String): Session = domainCall {
        val original = publishedLocal.value
        val credentials = captureCredentials()
        if (original != null && credentials.token != original.local.token) superseded()
        changeSession(selection = credentials, selectingFrom = original) { selectWorkspace(id) }
    }

    override suspend fun createWorkspace(name: String): Session = domainCall { changeSession(write = true) { createWorkspace(name) } }

    override suspend fun acceptInvitation(token: String): Session = domainCall { changeSession(write = true) { acceptInvitation(token) } }

    override suspend fun updateWorkspace(name: String): Session = domainCall { changeSession(write = true) { updateWorkspace(name) } }

    override suspend fun deleteWorkspace(name: String): Session = domainCall { changeSession(write = true) { deleteWorkspace(name) } }

    override suspend fun invitationPreview(token: String): InvitationPreview = delegate.invitationPreview(token)

    private data class ManagementScope(val workspaceId: String, val principalEmail: String)

    override fun forWorkspace(id: String, principalEmail: String): SessionRepository {
        val scope = ManagementScope(id, principalEmail)
        return object : SessionRepository by this {
            override suspend fun importPairing() = workspaceRead(scope) { importPairing() }
            override suspend fun saveImportPairing(value: ImportPairing) = workspaceWrite(scope) { saveImportPairing(value) }
            override suspend fun workspaceDetails() = workspaceRead(scope) { workspaceDetails() }
            override suspend fun members() = workspaceRead(scope) { workspaceDetails() }
            override suspend fun updateWorkspace(name: String) = changeSession(write = true, managementScope = scope) { updateWorkspace(name) }
            override suspend fun deleteWorkspace(name: String) = changeSession(write = true, managementScope = scope) { deleteWorkspace(name) }
            override suspend fun invite(role: WorkspaceRole) = workspaceWrite(scope) { invite(role) }
            override suspend fun updateMember(id: String, role: WorkspaceRole) = workspaceWrite(scope) { updateMember(id, role) }
            override suspend fun removeMember(id: String) = workspaceWrite(scope) { removeMember(id) }
        }
    }

    override suspend fun importPairing() = workspaceRead(null) { importPairing() }
    override suspend fun saveImportPairing(value: ImportPairing) = workspaceWrite(null) { saveImportPairing(value) }
    override suspend fun workspaceDetails(): WorkspaceMembers = workspaceRead(null) { workspaceDetails() }
    override suspend fun members(): WorkspaceMembers = workspaceRead(null) { workspaceDetails() }

    private suspend fun <T> workspaceRead(managementScope: ManagementScope?, call: suspend SessionRepository.() -> T): T {
        val original = publishedLocal.value ?: if (managementScope == null) return delegate.call()
            else throw DomainFailure("workspace_conflict", 409, FailureCategory.RECOVERABLE)
        checkWorkspace(original, managementScope)
        mutex.withLock { requireCurrentPublication(original) }
        return withRejectionCleanup(original, workspaceRead = true) {
            bindSession(ApiCredentialSnapshot(original.local.token, origin, original.session.activeWorkspaceId)).call()
        }.also {
            currentCoroutineContext().ensureActive()
            mutex.withLock { requireCurrentPublication(original) }
        }
    }

    override suspend fun invite(role: WorkspaceRole): String = workspaceWrite { invite(role) }

    override suspend fun updateMember(id: String, role: WorkspaceRole) = workspaceWrite { updateMember(id, role) }

    override suspend fun removeMember(id: String) = workspaceWrite { removeMember(id) }

    /**
     * Revokes the token captured when sign-out starts, then clears every scope of the last verified
     * user. Revocation runs first so a login that completes during cache cleanup is not revoked by
     * this older sign-out. Both actions run and retain their own diagnostics.
     */
    override suspend fun logout() {
        val (current, resources, operationGeneration) = mutex.withLock {
            generation++
            Triple(identity, listOfNotNull(local?.local, restoring?.owner).distinct(), generation).also {
                local = null
                restoring = null
            }
        }
        var resourcesReleased = false
        try {
            var tokenFailure: Throwable? = null
            val credentials = try {
                val captured = resources.firstOrNull()?.let { ApiCredentialSnapshot(it.token, origin) } ?: captureCredentials()
                mutex.withLock { if (generation != operationGeneration) superseded() }
                captured
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) { tokenFailure = failure; null }
            var action: LedgerSessionSignOut? = null
            var cacheFailure: Throwable? = null
            try {
                if (current != null) action = prepareSignOut(current, operationGeneration)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) { cacheFailure = incomplete(failure) }
            try {
                if (credentials != null) bindSession(credentials).logout()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                tokenFailure = failure
            }
            retryEvictions()
            for (resource in resources) closeRetained(resource)?.let { failure ->
                if (cacheFailure == null) cacheFailure = failure else retainCleanupDiagnostic(checkNotNull(cacheFailure), failure)
            }
            if (resources.isEmpty()) closeRetained(null)?.let { failure ->
                if (cacheFailure == null) cacheFailure = failure else retainCleanupDiagnostic(checkNotNull(cacheFailure), failure)
            }
            resourcesReleased = true
            if (cacheFailure == null && current != null && action != null) {
                cacheFailure = clearTrackedScopes(current, checkNotNull(action), operationGeneration)
            }
            val failure = tokenFailure
            if (failure != null) {
                if (cacheFailure != null) throw DomainFailure(
                    code = (failure as? DomainFailure)?.code ?: "sign_out_incomplete",
                    status = (failure as? DomainFailure)?.status ?: 0,
                    category = (failure as? DomainFailure)?.category ?: FailureCategory.UNKNOWN,
                    cause = SessionSignOutFailure(failure, checkNotNull(cacheFailure)),
                )
                throw failure
            }
            cacheFailure?.let { throw it }
        } finally {
            if (!resourcesReleased) withContext(NonCancellable) { resources.forEach { closeRetained(it) } }
        }
    }

    private suspend fun authenticate(email: String, password: String, registering: Boolean): Session = restoreMutex.withLock {
        val generation = mutex.withLock { ++this.generation }
        closeLocal()
        val directory = directory()
        val verified = authenticate(email, password, registering, directory, directory.begin(origin))
        val session = verified.session.toDomain()
        rememberCurrent(generation, session)
        restoreLocal(generation, verified.credentials, session)
    }

    private fun captureWriteSession(): ActiveLocal = publishedLocal.value
        ?: throw DomainFailure("projection.unavailable", 503, FailureCategory.RECOVERABLE)

    private fun checkWorkspace(original: ActiveLocal, expected: ManagementScope?) {
        if (expected != null && (original.session.activeWorkspaceId != expected.workspaceId || original.session.user.email != expected.principalEmail))
            throw DomainFailure("workspace_conflict", 409, FailureCategory.RECOVERABLE)
    }

    private fun requireCurrentPublication(original: ActiveLocal) {
        if (local !== original || generation != original.generation)
            throw CancellationException("ledger_session_operation_superseded")
    }

    private suspend fun <T> workspaceWrite(managementScope: ManagementScope? = null, call: suspend SessionRepository.() -> T): T {
        val original = captureWriteSession()
        checkWorkspace(original, managementScope)
        return restoreMutex.withLock {
            mutex.withLock { requireCurrentPublication(original) }
            val bound = bindSession(ApiCredentialSnapshot(original.local.token, origin, original.session.activeWorkspaceId))
            currentCoroutineContext().ensureActive()
            mutex.withLock { requireCurrentPublication(original) }
            val result = withRejectionCleanup(original) { bound.call() }
            currentCoroutineContext().ensureActive()
            mutex.withLock { if (local !== original || generation != original.generation) superseded() }
            result
        }
    }

    private suspend fun changeSession(detachBefore: Boolean = true, write: Boolean = false,
        managementScope: ManagementScope? = null, selection: ApiCredentialSnapshot? = null, selectingFrom: ActiveLocal? = null,
        call: suspend SessionRepository.() -> Session): Session {
        val writeSession = if (write) captureWriteSession().also { checkWorkspace(it, managementScope) } else null
        return restoreMutex.withLock {
            val (original, operationGeneration) = mutex.withLock {
                if (selection != null && local !== selectingFrom) superseded()
                selectingFrom?.let(::requireCurrentPublication)
                val active = if (write) checkNotNull(writeSession).also(::requireCurrentPublication) else local
                active to if (detachBefore) ++this.generation else this.generation
            }
            var generation = operationGeneration
            val originalCredentials = if (write) ApiCredentialSnapshot(checkNotNull(original).local.token, origin,
                original.session.activeWorkspaceId) else null
            if (detachBefore) closeLocal()
            if (write || selection != null) {
                if (selection != null && captureCredentials().token != selection.token) superseded()
                currentCoroutineContext().ensureActive()
                mutex.withLock {
                    if (this.generation != operationGeneration)
                        throw CancellationException("ledger_session_operation_superseded")
                }
            }
            val credentials = originalCredentials ?: selection ?: captureCredentials()
            val session = withRejectionCleanup(original) { bindSession(credentials).call() }
            if (!detachBefore) {
                generation = mutex.withLock {
                    if (this.generation != generation) superseded()
                    ++this.generation
                }
                closeLocal()
            }
            rememberCurrent(generation, session)
            restoreLocal(generation, credentials, session)
        }
    }

    /** Close the current local reader before it can observe a changed token or workspace. */
    private suspend fun closeLocal() {
        val previous = mutex.withLock {
            listOfNotNull(local?.local, restoring?.owner).distinct().also { local = null; restoring = null }
        }
        for (resource in previous) closeRetained(resource)
        if (previous.isEmpty()) closeRetained(null)
    }

    private suspend fun closeCandidate(candidate: LedgerSessionLocal): Throwable? {
        mutex.withLock {
            if (local?.local === candidate) local = null
            if (restoring?.owner === candidate) restoring = null
        }
        return closeRetained(candidate)
    }

    /** A failed close retains the exact object so a later restore, rejection or sign-out retries it. */
    private suspend fun closeRetained(resource: LedgerSessionLocal?): Throwable? {
        var failure: Throwable? = null
        if (resource != null) {
            try {
                resource.close()
            } catch (cause: Throwable) {
                withContext(NonCancellable) {
                    mutex.withLock { if (resource !in pendingCloses) pendingCloses += resource }
                }
                currentCoroutineContext().ensureActive()
                failure = cause
            }
        }
        val pending = mutex.withLock { pendingCloses.toList() }
        for (retained in pending) {
            val settled = try {
                retained.close()
                true
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                false
            } catch (_: Throwable) {
                false
            }
            if (settled) mutex.withLock { pendingCloses.remove(retained) }
        }
        return failure
    }

    /**
     * A server 401 proves the exact token its request used is invalid; only scopes whose encrypted
     * recovery record is bound to that token are erased, so a newer login's material is never
     * selected. Synthetic local 401s carry no token and delete nothing. Cleanup failures are
     * retained for the next rejection or sign-out and never replace the authentication failure.
     */
    private suspend fun <T> withRejectionCleanup(original: ActiveLocal? = publishedLocal.value, workspaceRead: Boolean = false, operation: suspend () -> T): T = try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        val apiFailure = (failure as? ApiFailure) ?: (failure.cause as? ApiFailure)
        val lostWorkspace = apiFailure != null && (
            apiFailure.status == 403 && apiFailure.code == "workspace_access_denied" ||
            apiFailure.status == 409 && apiFailure.code == "workspace_not_selected"
        )
        if (workspaceRead && original != null && lostWorkspace) {
            val detached = mutex.withLock {
                if (local !== original || generation != original.generation) return@withLock false
                generation++
                local = null
                rejected.value = SessionRejection(original.session, authenticationRequired = false)
                true
            }
            if (detached) withContext(NonCancellable) {
                closeRetained(original.local)?.let { retainCleanupDiagnostic(failure, it) }
            }
        }
        rejectedToken(failure)?.let { token ->
            val resources = mutex.withLock {
                if (pendingEvictions.none { it.token == token })
                    pendingEvictions += LedgerSessionTokenEviction(directory(), origin, token, openCache)
                val published = local?.local?.takeIf { it.token == token }
                val pending = restoring?.takeIf { it.token == token }
                if (published != null || pending != null) generation++
                if (published != null) {
                    rejected.value = SessionRejection(checkNotNull(local).session, authenticationRequired = true)
                    local = null
                }
                if (pending != null) restoring = null
                listOfNotNull(published, pending?.owner).distinct()
            }
            withContext(NonCancellable) {
                for (resource in resources) {
                    try { closeRetained(resource)?.let { retainCleanupDiagnostic(failure, it) } }
                    catch (cleanup: Throwable) { retainCleanupDiagnostic(failure, cleanup) }
                }
                try { clearRejectedToken(token) }
                catch (cleanup: Throwable) { retainCleanupDiagnostic(failure, cleanup) }
                try { retryEvictions() }
                catch (cleanup: Throwable) { retainCleanupDiagnostic(failure, cleanup) }
            }
            currentCoroutineContext().ensureActive()
        }
        throw failure
    }

    private fun rejectedToken(failure: Throwable): String? {
        val api = when (failure) {
            is ApiFailure -> failure
            is DomainFailure -> failure.cause as? ApiFailure
            else -> null
        } ?: return null
        return api.rejectedToken.takeIf { api.status == 401 }
    }

    private fun retainCleanupDiagnostic(failure: Throwable, cleanup: Throwable) {
        if (cleanup !== failure && cleanup !in failure.suppressedExceptions) failure.addSuppressed(cleanup)
    }

    private suspend fun retryEvictions() {
        val pending = mutex.withLock { pendingEvictions.toList() }
        for (eviction in pending) {
            currentCoroutineContext().ensureActive()
            val settled = try {
                if (eviction.superseded()) eviction.close()
                eviction.clear()
                true
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                false
            } catch (_: Throwable) {
                false
            }
            if (settled) mutex.withLock { pendingEvictions.remove(eviction) }
        }
    }

    /**
     * Clears every scope of one verified identity. A retained decision that another operation
     * superseded is rebased on a new generation with fresh targets instead of leaking its internal
     * cancellation; only a real caller cancellation propagates.
     */
    private suspend fun prepareSignOut(current: Identity, generation: Long): LedgerSessionSignOut = mutex.withLock {
        if (this.generation != generation) superseded()
        var action = pending[current.principal]
        if (action != null && action.superseded()) {
            action.close()
            action = null
        }
        (action ?: newSignOut(current.principal, null).also { pending[current.principal] = it }).also { it.prepare() }
    }

    private suspend fun clearTrackedScopes(current: Identity, action: LedgerSessionSignOut, generation: Long): Throwable? {
        return try {
            action.clear()
            mutex.withLock {
                if (pending[current.principal] === action) pending.remove(current.principal)
                if (this.generation == generation && identity == current) identity = null
            }
            null
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            incomplete(cancelled)
        } catch (failure: Throwable) {
            incomplete(failure)
        }
    }

    private fun newSignOut(principal: String, active: LedgerSessionLocal?) =
        LedgerSessionSignOut(directory(), origin, principal, active, createErasure = createErasure)

    private fun incomplete(cause: Throwable) =
        DomainFailure("sign_out_incomplete", 0, FailureCategory.UNKNOWN, cause = cause)

    private suspend fun rememberCurrent(generation: Long, session: Session) {
        val principal = ledgerOfflinePrincipal(session.user.email)
        mutex.withLock {
            if (this.generation != generation) superseded()
            identity = Identity(principal)
        }
    }
}
