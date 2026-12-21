package com.finance.tracker.data

import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CategoryDirectoryDto
import com.finance.tracker.business.contracts.LedgerOptionsDto
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.domain.LedgerCacheScope
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One authentication operation; retain this object after failure until its scoped owner closes. */
internal class LedgerSessionRestoration(
    private val api: FinanceApiClient,
    private val credentials: ApiCredentialSnapshot,
    private val directory: LedgerSessionDirectory,
    private val ticket: LedgerSessionTicket,
    private val online: Boolean = false,
    private val createErasure: (LedgerCacheScope, LedgerSessionDirectory, LedgerSessionTicket) -> LedgerCacheErasure =
        ::createPlatformLedgerCacheErasure,
    private val openCache: suspend (LedgerCacheScope, Boolean, LedgerSessionRegistration) -> LedgerStorage = ::createPlatformLedgerFactCache,
) : LedgerSessionLocal {
    private sealed interface Phase {
        data object Initial : Phase
        data object Running : Phase
        data object Ready : Phase
        data object Closed : Phase
    }
    private val offlineState = MutableStateFlow(false)
    override val offline = offlineState.asStateFlow()
    override fun markOffline() { if (!online) offlineState.value = true }
    override val token: String? get() = credentials.token
    private val phase = MutableStateFlow<Phase>(Phase.Initial)
    private val resourceMutex = Mutex()
    private val legacyMutex = Mutex()
    private var pendingLegacy: Pair<LedgerCacheScope, SessionDto>? = null
    private class Bound(val scope: LedgerCacheScope, val owner: LedgerSessionCacheOwner)
    private var owned: Bound? = null // Only under resourceMutex; failed close retains the exact owner.
    private val cleanup = MutableStateFlow<LedgerSessionCacheCleanup?>(null) // Publishes ownership to immediate close fencing.

    init { require(credentials.apiOrigin == ticket.apiOrigin) { "ledger_session_scope_invalid" } }

    override suspend fun restore(): SessionDto {
        requireOpen()
        check(phase.compareAndSet(Phase.Initial, Phase.Running)) { "ledger_session_restoration_already_started" }
        if (credentials.token == null) throw ApiFailure("authentication_required", 401)
        requireCurrent()
        var recoveredOffline = false
        val session = if (online) api.session(credentials, preserveHttpRejectionOnBodyFailure = true)
        else api.restoreSessionWithOfflineFallback(credentials) {
            requireCurrent()
            val scope = directory.current(ticket) ?: return@restoreSessionWithOfflineFallback null
            owner(scope).readOfflineSession()?.also { recoveredOffline = true }
        }
        requireCurrent()
        offlineState.value = recoveredOffline
        if (!recoveredOffline) {
            val workspaceId = session.activeWorkspaceId
            val principal = ledgerOfflinePrincipal(session.user.email)
            val verifiedScopes = session.workspaces.map { workspace ->
                LedgerCacheScope(credentials.apiOrigin, principal, workspace.id).also(directory::validateScope)
            }
            if (workspaceId != null) {
                check(session.workspaces.count { it.id == workspaceId } == 1) { "ledger_session_scope_invalid" }
            }
            val activeScope = verifiedScopes.singleOrNull { it.workspaceId == workspaceId }
            clearInaccessible(session)
            if (activeScope != null) {
                if (online) pendingLegacy = activeScope to session
                else owner(activeScope).refresh(session)
            }
        }
        requireCurrent()
        currentCoroutineContext().ensureActive()
        if (!phase.compareAndSet(Phase.Running, Phase.Ready)) superseded()
        return session
    }

    override suspend fun refreshFacts(committedLedgerSeq: String?) {
        requireOpen()
        if (phase.value != Phase.Ready) return
        requireCurrent()
        if (online && legacyMutex.withLock { pendingLegacy != null }) return
        val resource = resourceMutex.withLock { requireOpen(); owned } ?: return
        resource.owner.refreshFacts(committedLedgerSeq)
        requireCurrent()
    }

    override suspend fun page(filters: CashFiltersDto, timeZoneId: String?,
        cursor: String?, startIndex: Int?, expectedLedgerSeq: Long?, limit: Int): CashPageDto? =
        readReady { it.page(filters, timeZoneId, cursor, startIndex, expectedLedgerSeq, limit) }
    override suspend fun ledgerVersion() = readReady { it.ledgerVersion() }

    override suspend fun cashCreationJournal() = readReady(needsLedger = false) {
        it.cashCreationJournal(online = online)
    }
    override suspend fun assistantConversations() = readReady(needsLedger = false) { it.assistantConversations(online) }

    override suspend fun imports(): LedgerSessionImports? = readReady { owner ->
        LedgerSessionImports(owner, { _ ->
            requireCurrent()
            if (phase.value != Phase.Ready) superseded()
        }, {
            requireCurrent()
            if (phase.value != Phase.Ready) superseded()
            if (offline.value) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        })
    }

    override suspend fun currentGroup(projectionId: String) = readReady { it.currentGroup(projectionId) }
    override suspend fun record(transactionId: String) = readReady { it.record(transactionId) }
    override suspend fun sourceRecords(projectionId: String) = readReady { it.sourceRecords(projectionId) }

    override suspend fun categories(): CategoryDirectoryDto? = readReady { it.categories() }
    override suspend fun options(): LedgerOptionsDto? = readReady { it.options() }
    override suspend fun accounts(): List<AccountReferenceDto>? = readReady { it.accounts() }

    private suspend fun <T> readReady(needsLedger: Boolean = true, read: suspend (LedgerSessionCacheOwner) -> T?): T? {
        requireOpen()
        if (phase.value != Phase.Ready) return null
        requireCurrent()
        if (online) legacyMutex.withLock {
            pendingLegacy?.let { (scope, session) ->
                val current = owner(scope)
                if (needsLedger) {
                    current.refresh(session)
                    pendingLegacy = null
                }
            }
        }
        val resource = resourceMutex.withLock { requireOpen(); owned }
        val result = resource?.owner?.let { read(it) }
        requireCurrent()
        if (phase.value != Phase.Ready) superseded()
        return result
    }

    /** Fence first, without waiting for authentication HTTP; finish the exact resource's selected close. */
    override suspend fun close() {
        phase.value = Phase.Closed
        cleanup.value?.stop()
        withContext(NonCancellable) {
            resourceMutex.withLock {
                owned?.owner?.close()
                owned = null
                cleanup.value?.close()
                cleanup.value = null
            }
        }
    }

    /** A verified response is the sole source of revocation decisions; historical offline identity cannot prune. */
    private suspend fun clearInaccessible(session: SessionDto) = resourceMutex.withLock {
        requireCurrent()
        withContext(NonCancellable) {
            val action = LedgerSessionCacheCleanup(directory, ticket, ledgerOfflinePrincipal(session.user.email),
                session.workspaces.map { it.id }.toSet(), createErasure)
            cleanup.value = action
            requireOpen() // Close may have run before this action was published.
            action.clear()
            cleanup.value = null
            requireCurrent()
        }
    }

    private suspend fun owner(scope: LedgerCacheScope): LedgerSessionCacheOwner = resourceMutex.withLock {
        requireCurrent()
        val existing = owned
        if (existing != null) {
            check(existing.scope == scope) { "ledger_session_scope_invalid" }
            existing.owner
        } else {
            // No asynchronous storage work before the new owner becomes strongly held here.
            LedgerSessionCacheOwner(api, directory, ticket, scope, credentials,
                openCache = { existingOnly, registration -> openCache(scope, existingOnly, registration) })
                .also { owned = Bound(scope, it) }
        }
    }

    private suspend fun requireCurrent() {
        requireOpen()
        if (api.readToken() != credentials.token) superseded()
        directory.current(ticket) // The reference can be absent; its generation must still match.
        if (api.readToken() != credentials.token) superseded()
        requireOpen()
    }

    private fun requireOpen() { if (phase.value == Phase.Closed) superseded() }
    private fun superseded(): Nothing = throw CancellationException("ledger_session_operation_superseded")
}
