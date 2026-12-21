package com.finance.tracker

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.ApiCredentialSnapshot
import com.finance.tracker.data.FinanceApiClient
import com.finance.tracker.data.LedgerSessionCacheOwner
import com.finance.tracker.data.ScopedSqlLedgerFactCache
import io.ktor.client.engine.mock.MockEngine
import com.finance.tracker.data.ledgerOfflinePrincipal
import com.finance.tracker.data.LedgerSessionDirectory
import com.finance.tracker.data.LedgerSessionLocatorStorage
import com.finance.tracker.domain.LedgerCacheScope
import com.finance.tracker.domain.CashCreationRecovery
import com.finance.tracker.domain.CashCreationDraft
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput
import com.finance.tracker.client.freezeCashRecord
import com.finance.tracker.client.NewCashRecord
import com.finance.tracker.data.LedgerSessionTokenEviction
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class LedgerSessionStorageTest {
    private fun directory(records: MutableMap<String, String> = mutableMapOf()): LedgerSessionDirectory {
        return LedgerSessionDirectory(object : LedgerSessionLocatorStorage {
            override suspend fun read(key: String) = records[key]
            override suspend fun compareAndSet(key: String, expected: String?, replacement: String): Boolean {
                if (records[key] != expected) return false
                records[key] = replacement
                return true
            }
        })
    }

    @Test fun rejectingTheOnlyAssistantSessionErasesItsStorage() = runTest {
        val directory = directory()
        val ticket = directory.begin(scope.apiOrigin)
        val file = File.createTempFile("assistant-eviction", ".db")
        var erased = 0
        suspend fun open() = cache(JdbcSqliteDriver("jdbc:sqlite:${file.path}")) { erased++ }
        val api = FinanceApiClient({ scope.apiOrigin }, object : TokenStore {
            override suspend fun get() = token
            override suspend fun set(value: String) = error("Unexpected login")
            override suspend fun clear() = error("Unexpected logout")
        }, MockEngine { error("No HTTP for local conversations") })
        val owner = LedgerSessionCacheOwner(api, directory, ticket, scope,
            ApiCredentialSnapshot(token, scope.apiOrigin)) { registration ->
            registration.beforeOpen()
            open()
        }
        try {
            assertTrue(owner.assistantConversations().list().isEmpty())
            owner.close()
            LedgerSessionTokenEviction(directory, scope.apiOrigin, token) { _, _, _ -> open() }.clear()
            assertEquals(1, erased)
        } finally {
            owner.close()
            api.close()
            file.delete()
        }
    }

    @Test fun delayedRejectionOfEarlierTokenKeepsOnlineCommandInSameScope() = runTest {
        val directory = directory()
        directory.register(directory.begin(scope.apiOrigin), scope)
        val command = freezeCashRecord(
            NewCashRecord("1", "-1.20", "CNY", "2026-11-19T12:00:00Z", "consumption"),
            "Original", "pending-record")
        val pending = CashCreationRecovery(command,
            CashCreationDraft(CashOrdinaryInput(emptyMap()),
                CashTransferInput()))
        val file = File.createTempFile("journal-eviction", ".db")
        var erased = 0
        suspend fun open() = cache(JdbcSqliteDriver("jdbc:sqlite:${file.path}")) { erased++ }
        try {
            val first = open()
            try {
                first.registerSession(token)
                first.registerSession("online")
                assertTrue(first.cashCreationJournal(token).swap(null, pending))
                assertTrue(first.cashCreationJournal("online").swap(null, pending))
            } finally { first.close() }
            LedgerSessionTokenEviction(directory, scope.apiOrigin, token) { _, _, _ -> open() }.clear()
            val remaining = open()
            try {
                assertNull(remaining.cashCreationJournal(token).read())
                val journal = remaining.cashCreationJournal("online")
                assertEquals(pending, journal.read())
                assertTrue(journal.swap(pending, null))
            } finally { remaining.close() }
            assertEquals(0, erased)
            LedgerSessionTokenEviction(directory, scope.apiOrigin, "unrelated") { _, _, _ -> open() }.clear()
            assertEquals(0, erased)
            LedgerSessionTokenEviction(directory, scope.apiOrigin, "online") { _, _, _ -> open() }.clear()
            assertEquals(1, erased)
        } finally { file.delete() }
    }

    @Test fun onlyReadingAnEmptyOnlineJournalRetainsOwnershipUntilRejection() = runTest {
        val directory = directory()
        directory.register(directory.begin(scope.apiOrigin), scope)
        val file = File.createTempFile("journal-read", ".db")
        var erased = 0
        suspend fun open() = cache(JdbcSqliteDriver("jdbc:sqlite:${file.path}")) { erased++ }
        try {
            val storage = open()
            try {
                storage.registerSession("first")
                assertNull(storage.cashCreationJournal("first").read())
                storage.registerSession("second")
                assertNull(storage.cashCreationJournal("second").read())
            } finally { storage.close() }
            for (rejected in listOf("first", "unrelated")) {
                LedgerSessionTokenEviction(directory, scope.apiOrigin, rejected) { _, _, _ -> open() }.clear()
                assertEquals(0, erased)
            }
            LedgerSessionTokenEviction(directory, scope.apiOrigin, "second") { _, _, _ -> open() }.clear()
            assertEquals(1, erased)
        } finally { file.delete() }
    }

    private val session = SessionDto(UserDto("synthetic@example.test"), "workspace",
        listOf(WorkspaceDto("workspace", "Synthetic workspace", Role.EDITOR)))
    private val scope get() = LedgerCacheScope("https://example.test", ledgerOfflinePrincipal(session.user.email), "workspace")
    private val token = "synthetic-local-token-that-must-not-be-copied"
    private suspend fun cache(driver: SqlDriver, erase: suspend () -> Unit = {}) = ScopedSqlLedgerFactCache.open(scope, driver,
        closeDriver = { driver.close() }, eraseStorage = erase)

    @Test fun identityKeysRejectInvalidUtf16AndDoNotChangeTheServerIdentityText() {
        assertNotEquals(ledgerOfflinePrincipal("Synthetic@example.test"), ledgerOfflinePrincipal(session.user.email))
        assertFails { ledgerOfflinePrincipal(" ") }
        assertFails { ledgerOfflinePrincipal("synthetic-" + '\uD800') }
    }

}
