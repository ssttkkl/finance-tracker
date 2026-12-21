package com.finance.tracker.data

import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.domain.LedgerCacheScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One authentication operation; retain this object after failure until its scoped owner closes. */
internal class LedgerSessionRestoration(
    private val api: FinanceApiClient,
    private val credentials: ApiCredentialSnapshot,
    private val directory: LedgerSessionDirectory,
    private val ticket: LedgerSessionTicket,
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
    override val token: String? get() = credentials.token
    private val phase = MutableStateFlow<Phase>(Phase.Initial)
    private val resourceMutex = Mutex()
    private var owned: LedgerSessionCacheOwner? = null
    private val cleanup = MutableStateFlow<LedgerSessionCacheCleanup?>(null) // Publishes ownership to immediate close fencing.

    init { require(credentials.apiOrigin == ticket.apiOrigin) { "ledger_session_scope_invalid" } }

    override suspend fun restore(): SessionDto {
        requireOpen()
        check(phase.compareAndSet(Phase.Initial, Phase.Running)) { "ledger_session_restoration_already_started" }
        requireCurrent()
        val session = api.verifiedSession(credentials)
        requireCurrent()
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
        if (activeScope != null) resourceMutex.withLock {
            requireCurrent()
            owned = LedgerSessionCacheOwner(api, directory, ticket, activeScope, credentials) { registration ->
                openCache(activeScope, false, registration)
            }
        }
        requireCurrent()
        currentCoroutineContext().ensureActive()
        if (!phase.compareAndSet(Phase.Running, Phase.Ready)) superseded()
        return session
    }

    override suspend fun cashCreationJournal() = readReady { it.cashCreationJournal() }
    override suspend fun assistantConversations() = readReady { it.assistantConversations() }

    private suspend fun <T> readReady(read: (LedgerSessionCacheOwner) -> T): T? {
        requireOpen()
        if (phase.value != Phase.Ready) return null
        requireCurrent()
        val result = resourceMutex.withLock { requireOpen(); owned?.let(read) }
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
                owned?.close()
                owned = null
                cleanup.value?.close()
                cleanup.value = null
            }
        }
    }

    /** 只有服务端确认的可访问工作区才能用于清理。 */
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
