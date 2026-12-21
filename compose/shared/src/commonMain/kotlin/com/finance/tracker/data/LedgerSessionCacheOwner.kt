package com.finance.tracker.data

import com.finance.tracker.domain.LedgerCacheScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One fixed recovery operation. Retain this instance, including after failure, until close succeeds. */
internal class LedgerSessionCacheOwner(
    private val api: FinanceApiClient,
    private val directory: LedgerSessionDirectory,
    private val ticket: LedgerSessionTicket,
    private val scope: LedgerCacheScope,
    credentials: ApiCredentialSnapshot,
    private val openCache: suspend (LedgerSessionRegistration) -> LedgerStorage,
) {
    private val token = requireNotNull(credentials.token?.takeIf { it.isNotBlank() }) { "ledger_session_token_invalid" }
    private val resourceMutex = Mutex()
    private val closing = MutableStateFlow(false)
    private var owned: LedgerStorage? = null
    private var registered = false

    init {
        directory.validateScope(scope)
        require(credentials.apiOrigin == scope.apiOrigin && ticket.apiOrigin == scope.apiOrigin) { "ledger_session_scope_invalid" }
    }

    private fun LedgerStorage.journalForSession(): CashCreationJournal =
        checkNotNull(cashCreationJournal(token)) {
            "cash_creation_storage_missing"
        }

    fun cashCreationJournal(): CashCreationJournal = object : CashCreationJournal {
        override suspend fun read() = withLedgerStorage { storage ->
            storage.journalForSession().read()
        }
        override suspend fun swap(previous: com.finance.tracker.domain.CashCreationRecovery?, next: com.finance.tracker.domain.CashCreationRecovery?) =
            withLedgerStorage { storage ->
                storage.journalForSession().swap(previous, next)
            }
    }

    fun assistantConversations(): LedgerAssistantConversations = object : LedgerAssistantConversations {
        override suspend fun list() = withLedgerStorage { storage ->
            checkNotNull(storage.assistantConversations()).list()
        }

        override suspend fun delete(previous: LedgerAssistantConversation): Boolean =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).delete(previous) }

        override suspend fun swap(previous: LedgerAssistantConversation?, next: LedgerAssistantConversation) =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).swap(previous, next) }
        override suspend fun purgeExpiredSkillFiles(now: Long) =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).purgeExpiredSkillFiles(now) }

        override suspend fun skillFiles(conversationId: String, now: Long, renewTemporaryFiles: Boolean) =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).skillFiles(conversationId, now, renewTemporaryFiles) }

        override suspend fun readSkillFile(conversationId: String, fileId: String, now: Long) =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).readSkillFile(conversationId, fileId, now) }

        override suspend fun skillReceipt(conversationId: String, callId: String) =
            withLedgerStorage { storage -> checkNotNull(storage.assistantConversations()).skillReceipt(conversationId, callId) }

        override suspend fun commitSkillRun(
            previous: LedgerAssistantConversation, next: LedgerAssistantConversation, removed: Set<String>,
            files: List<LedgerAssistantFileContent>, receipt: LedgerAssistantFileReceipt, now: Long, requiredSource: String?,
            expectedLedgerVersion: Long?, renewTemporaryFiles: Boolean,
        ) = withLedgerStorage { storage ->
            checkNotNull(storage.assistantConversations()).commitSkillRun(previous, next, removed, files, receipt, now, requiredSource, expectedLedgerVersion, renewTemporaryFiles)
        }
    }

    private suspend fun <T> withLedgerStorage(
        action: suspend (LedgerStorage) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        requireOpen()
        return resourceMutex.withLock {
            requireOpen()
            requireCurrent()
            val resource = owned ?: withContext(NonCancellable) { acquire() }
            currentCoroutineContext().ensureActive()
            requireCurrent()
            requireOpen()
            currentCoroutineContext().ensureActive()
            if (!registered) {
                resource.registerSession(token)
                registered = true
                requireCurrent()
                requireOpen()
            }
            val result = action(resource)
            currentCoroutineContext().ensureActive()
            requireCurrent()
            requireOpen()
            result
        }
    }

    suspend fun close() {
        closing.value = true
        withContext(NonCancellable) {
            resourceMutex.withLock {
                owned?.close()
                owned = null
            }
        }
    }

    /** Called under resourceMutex and NonCancellable: publish ownership before any cancellable hand-off. */
    private suspend fun acquire(): LedgerStorage {
        requireOpen()
        requireCurrent()
        val resource = owned ?: openCache(LedgerSessionRegistration(scope, directory, ticket)).also { owned = it }
        requireCurrent()
        requireOpen()
        return resource
    }

    private suspend fun requireCurrent() {
        if (api.readToken() != token) superseded()
        directory.current(ticket)
        if (api.readToken() != token) superseded()
    }

    private fun requireOpen() { if (closing.value) throw CancellationException("ledger_cache_closed") }
    private fun superseded(): Nothing = throw CancellationException("ledger_session_operation_superseded")
}
