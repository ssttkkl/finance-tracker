package com.finance.tracker.data

import app.cash.sqldelight.db.SqlDriver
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
    private val journal: SqlCashCreationJournal,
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
    private var assistantStore: SqlLedgerAssistantConversations? = null

    override suspend fun clearTokenRecords(token: String) {
        withCashCreation {
            it.clear(scope, ledgerOfflineTokenDigest(token))
        }
    }

    override suspend fun registerSession(token: String) {
        withCashCreation { it.register(scope, ledgerOfflineTokenDigest(token)) }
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
            val journal = SqlCashCreationJournal.open(driver)
            currentCoroutineContext().ensureActive()
            ScopedSqlLedgerFactCache(scope, driver, journal, closeDriver, eraseStorage, releaseStorage)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { closeDriver() }
                catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }

    override suspend fun canEraseScopeForToken(scope: LedgerCacheScope, token: String): Boolean {
        requireScope(scope)
        val digest = ledgerOfflineTokenDigest(token)
        return withCashCreation { journal ->
            journal.canErase(scope, digest)
        }
    }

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
