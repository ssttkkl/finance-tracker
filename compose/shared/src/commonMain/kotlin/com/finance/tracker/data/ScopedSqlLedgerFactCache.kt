package com.finance.tracker.data

import app.cash.sqldelight.db.SqlDriver
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.domain.LedgerCacheScope
import com.finance.tracker.domain.CashCreationRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A platform factory supplies the encrypted driver and owns physical files and key material. */
internal class ScopedSqlLedgerFactCache private constructor(
    private val scope: LedgerCacheScope,
    private val driver: SqlDriver,
    private val store: SqlLedgerSnapshotStore,
    private val closeDriver: suspend () -> Unit,
    private val eraseStorage: suspend () -> Unit,
    private val releaseStorage: suspend () -> Unit,
) : LedgerStorage {
    private val mutex = Mutex()
    private val closed = MutableStateFlow(false)
    private var driverClosed = false
    private var erased = false
    private var released = false
    private enum class Termination { PRESERVE, ERASE }
    private var termination: Termination? = null // Access only while holding mutex.
    private var sessions: SqlLedgerSessionStore? = null // Access only while holding mutex.
    private var cashCreationStore: SqlCashCreationJournal? = null
    private var assistantStore: SqlLedgerAssistantConversations? = null

    override suspend fun clearTokenRecords(token: String) {
        withCashCreation {
            sessionStore().removeMatching(scope, token)
            it.clear(scope, ledgerOfflineTokenDigest(token))
        }
    }

    override suspend fun onlineCashCreationJournal(token: String): CashCreationJournal {
        withCashCreation { it.register(scope, ledgerOfflineTokenDigest(token)) }
        return cashCreationJournal(token)
    }

    override fun cashCreationJournal(token: String): CashCreationJournal {
        val tokenKey = ledgerOfflineTokenDigest(token)
        return object : CashCreationJournal {
            override suspend fun read() = withCashCreation { it.read(scope, tokenKey) }
            override suspend fun swap(previous: CashCreationRecovery?, next: CashCreationRecovery?) =
                withCashCreation { it.swap(scope, tokenKey, previous, next) }
        }
    }

    override fun assistantConversations(): LedgerAssistantConversations = object : LedgerAssistantConversations {
        override suspend fun list() = withAssistantStore { it.list() }
        override suspend fun delete(previous: LedgerAssistantConversation) = withAssistantStore { it.delete(previous) }
        override suspend fun swap(previous: LedgerAssistantConversation?, next: LedgerAssistantConversation) =
            withAssistantStore { it.swap(previous, next) }
        override suspend fun purgeExpiredSkillFiles(now: Long) =
            withAssistantStore { it.purgeExpiredSkillFiles(now) }

        override suspend fun skillFiles(conversationId: String, now: Long, renewTemporaryFiles: Boolean) =
            withAssistantStore { it.skillFiles(conversationId, now, renewTemporaryFiles) }

        override suspend fun readSkillFile(conversationId: String, fileId: String, now: Long) =
            withAssistantStore { it.readSkillFile(conversationId, fileId, now) }

        override suspend fun skillReceipt(conversationId: String, callId: String) =
            withAssistantStore { it.skillReceipt(conversationId, callId) }

        override suspend fun commitSkillRun(
            previous: LedgerAssistantConversation, next: LedgerAssistantConversation, removed: Set<String>,
            files: List<LedgerAssistantFileContent>, receipt: LedgerAssistantFileReceipt, now: Long, requiredSource: String?,
            expectedLedgerVersion: Long?, renewTemporaryFiles: Boolean,
        ) = withAssistantStore { it.commitSkillRun(previous, next, removed, files, receipt, now, requiredSource, expectedLedgerVersion, renewTemporaryFiles) }
    }

    private suspend fun <T> withAssistantStore(action: suspend (SqlLedgerAssistantConversations) -> T): T = mutex.withLock {
        currentCoroutineContext().ensureActive()
        requireActive()
        val conversations = assistantStore ?: SqlLedgerAssistantConversations.open(driver)
            .also { assistantStore = it }
        requireActive()
        action(conversations).also {
            currentCoroutineContext().ensureActive()
            requireActive()
        }
    }

    private suspend fun <T> withCashCreation(call: suspend (SqlCashCreationJournal) -> T): T = mutex.withLock {
        currentCoroutineContext().ensureActive()
        requireActive()
        val journal = cashCreationStore ?: SqlCashCreationJournal.open(driver).also { cashCreationStore = it }
        requireActive()
        val result = call(journal)
        requireActive()
        currentCoroutineContext().ensureActive()
        result
    }

    companion object {
        /** closeDriver must await actual connection shutdown, including Worker/VFS handles. */
        suspend fun open(scope: LedgerCacheScope, driver: SqlDriver, closeDriver: suspend () -> Unit,
            eraseStorage: suspend () -> Unit, releaseStorage: suspend () -> Unit = {},
            ): ScopedSqlLedgerFactCache = try {
            val store = SqlLedgerSnapshotStore.open(driver)
            currentCoroutineContext().ensureActive()
            ScopedSqlLedgerFactCache(scope, driver, store, closeDriver, eraseStorage, releaseStorage)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { closeDriver() }
                catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }

    override suspend fun read(scope: LedgerCacheScope): LedgerSnapshotDto? {
        requireScope(scope)
        return mutex.withLock {
            requireActive()
            val snapshot = store.read(scope)
            requireActive()
            snapshot
        }
    }

    override suspend fun replace(scope: LedgerCacheScope, snapshot: LedgerSnapshotDto) {
        requireScope(scope)
        mutex.withLock {
            requireActive()
            store.replace(scope, snapshot)
            requireActive()
        }
    }

    override suspend fun canEraseScopeForToken(scope: LedgerCacheScope, token: String): Boolean {
        requireScope(scope)
        val digest = ledgerOfflineTokenDigest(token)
        return withCashCreation { journal ->
            journal.canErase(scope, digest, sessionStore().tokenDigest(scope))
        }
    }

    override suspend fun readOfflineSession(scope: LedgerCacheScope, token: String): SessionDto? {
        requireScope(scope)
        return mutex.withLock {
            requireActive()
            val hasFacts = store.read(scope) != null
            requireActive()
            if (!hasFacts) return@withLock null
            val session = sessionStore().read(scope, token)
            requireActive()
            session
        }
    }

    override suspend fun saveOfflineSession(scope: LedgerCacheScope, token: String, session: SessionDto) {
        requireScope(scope)
        mutex.withLock {
            requireActive()
            check(store.read(scope) != null) { "ledger_cache_missing" }
            requireActive()
            sessionStore().save(scope, token, session)
            requireActive()
        }
    }

    private suspend fun sessionStore(): SqlLedgerSessionStore = sessions
        ?: SqlLedgerSessionStore.open(driver).also { sessions = it }

    override suspend fun clear(scope: LedgerCacheScope) {
        requireScope(scope)
        terminate(Termination.ERASE)
    }

    override suspend fun close() = terminate(Termination.PRESERVE)

    private suspend fun terminate(requested: Termination) {
        closed.value = true
        mutex.withLock {
            check(termination == null || termination == requested) { "ledger_cache_close_mode_invalid" }
            termination = requested
            if (!driverClosed) { closeDriver(); driverClosed = true }
            if (requested == Termination.ERASE) {
                if (!erased) { eraseStorage(); erased = true }
            } else if (!released) { releaseStorage(); released = true }
        }
    }

    private fun requireScope(scope: LedgerCacheScope) {
        require(scope == this.scope) { "ledger_cache_scope_invalid" }
    }

    private fun requireActive() {
        if (closed.value) throw CancellationException("ledger_cache_closed")
    }
}
