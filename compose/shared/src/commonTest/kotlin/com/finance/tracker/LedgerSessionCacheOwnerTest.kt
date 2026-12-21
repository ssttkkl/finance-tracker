package com.finance.tracker

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.LedgerCacheScope
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import kotlin.test.*

class LedgerSessionCacheOwnerTest {
    private val origin = "https://owner.example.test"
    private val session = SessionDto(UserDto("synthetic@example.test"), "workspace",
        listOf(WorkspaceDto("workspace", "Synthetic", Role.EDITOR)))
    private val scope = LedgerCacheScope(origin, ledgerOfflinePrincipal(session.user.email), "workspace")

    @Test fun staleCredentialsAndDirectoryTicketsCannotOpenOrReadACache() = runTest {
        for (changeToken in listOf(true, false)) {
            val f = fixture()
            try {
                if (changeToken) f.api.writeToken("later-token") else f.directory.begin(origin)
                assertFailsWith<CancellationException> { f.owner.cashCreationJournal().read() }
                assertTrue(f.opens == 0)
            } finally { f.owner.close(); f.api.close() }
        }
    }

    @Test fun cancellationDuringOpenKeepsTheAcquiredStorageOwnedUntilExplicitClose() = runTest {
        val f = fixture()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.beforeOpenReturn = { entered.complete(Unit); release.await() }
        try {
            val read = launch { f.owner.cashCreationJournal().read() }
            entered.await(); read.cancel(); yield()
            assertFalse(read.isCompleted)
            assertEquals(0, f.storage.closes)
            release.complete(Unit); read.join()
            assertTrue(read.isCancelled)
            f.owner.close()
            assertEquals(1, f.storage.closes)
        } finally { release.complete(Unit); f.owner.close(); f.api.close() }
    }

    @Test fun closeFencesAPendingOpenAndWaitsForTheActualStorageClose() = runTest {
        val f = fixture()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        f.beforeOpenReturn = { entered.complete(Unit); release.await() }
        f.storage.beforeClose = { closing.complete(Unit); finish.await() }
        try {
            val read = async { assertFailsWith<CancellationException> { f.owner.cashCreationJournal().read() } }
            entered.await()
            val close = launch { f.owner.close() }
            yield(); assertFalse(close.isCompleted)
            release.complete(Unit); read.await(); closing.await()
            assertFalse(close.isCompleted)
            assertFailsWith<CancellationException> { f.owner.cashCreationJournal().read() }
            finish.complete(Unit); close.join()
            assertEquals(1, f.storage.closes)
        } finally { release.complete(Unit); finish.complete(Unit); f.owner.close(); f.api.close() }
    }

    @Test fun failedCloseRetainsTheSameOwnerAndRetriesOnlyItsOriginalAction() = runTest {
        val f = fixture()
        val failure = IllegalStateException("synthetic close failure")
        try {
            f.owner.cashCreationJournal().read()
            f.storage.beforeClose = { throw failure }
            val actual = assertFailsWith<IllegalStateException> { f.owner.close() }
            assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === failure })
            assertFailsWith<CancellationException> { f.owner.cashCreationJournal().read() }
            f.storage.beforeClose = null
            f.owner.close(); f.owner.close()
            assertEquals(2, f.storage.closes)
            assertEquals(0, f.storage.clears)
            assertEquals(1, f.opens)
        } finally { f.owner.close(); f.api.close() }
    }

    private suspend fun fixture(): Fixture {
        val f = Fixture()
        f.ticket = f.directory.begin(origin)
        f.directory.register(f.ticket, scope)
        f.owner = LedgerSessionCacheOwner(f.api, f.directory, f.ticket, scope,
            ApiCredentialSnapshot("original-token", origin)) { registration ->
            f.opens++
            registration.beforeOpen()
            f.beforeOpenReturn?.invoke()
            f.storage
        }
        return f
    }

    private inner class Fixture {
        val storage = Storage()
        val directory = LedgerSessionDirectory(object : LedgerSessionLocatorStorage {
            var value: String? = null
            override suspend fun read(key: String) = value
            override suspend fun compareAndSet(key: String, expected: String?, replacement: String): Boolean {
                if (value != expected) return false
                value = replacement
                return true
            }
        })
        val api = FinanceApiClient({ origin }, object : TokenStore {
            var value = "original-token"
            override suspend fun get() = value
            override suspend fun set(value: String) { this.value = value }
            override suspend fun clear() = error("No implicit logout")
        }, MockEngine { error("No direct HTTP from this protocol fixture") })
        var opens = 0
        var beforeOpenReturn: (suspend () -> Unit)? = null
        lateinit var owner: LedgerSessionCacheOwner
        lateinit var ticket: LedgerSessionTicket
    }

    private class Storage : LedgerStorage {
        var closes = 0
        var clears = 0
        var beforeClose: (suspend () -> Unit)? = null
        override suspend fun read(scope: LedgerCacheScope): LedgerSnapshotDto? = error("unexpected snapshot")
        override suspend fun replace(scope: LedgerCacheScope, snapshot: LedgerSnapshotDto) = error("unexpected snapshot")
        override suspend fun onlineCashCreationJournal(token: String) = object : CashCreationJournal {
            override suspend fun read() = null
            override suspend fun swap(previous: com.finance.tracker.domain.CashCreationRecovery?, next: com.finance.tracker.domain.CashCreationRecovery?) = error("unexpected swap")
        }
        override suspend fun readOfflineSession(scope: LedgerCacheScope, token: String): SessionDto? = error("unexpected identity")
        override suspend fun saveOfflineSession(scope: LedgerCacheScope, token: String, session: SessionDto) = error("unexpected identity")
        override suspend fun close() { closes++; beforeClose?.invoke() }
        override suspend fun clear(scope: LedgerCacheScope) { clears++ }
    }
}
