package com.finance.tracker

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.finance.tracker.data.ScopedSqlLedgerFactCache
import com.finance.tracker.domain.LedgerCacheScope
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ScopedSqlLedgerFactCacheTest {
    private val scope = LedgerCacheScope("https://cache.test", "synthetic-user", "synthetic-workspace")
    private suspend fun open(driver: SqlDriver, erase: suspend () -> Unit) =
        ScopedSqlLedgerFactCache.open(scope, driver, closeDriver = { driver.close() }, eraseStorage = erase)

    @Test fun openingStorageDoesNotCreateOfflineLedgerOrSessionTables() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val cache = open(driver) {}
        try {
            val tables = driver.executeQuery(null,
                "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'ledger_cache_%'",
                { cursor -> QueryResult.Value(buildList {
                    while (cursor.next().value) add(cursor.getString(0))
                }) }, 0).await()
            assertTrue(tables.isEmpty(), tables.toString())
        } finally { cache.close() }
    }

    @Test fun normalClosePreservesCommandsAndReleasesOwnershipOnlyAfterShutdown() = runTest {
        val file = File.createTempFile("ledger-close-", ".db")
        var closes = 0; var released = 0; var erased = 0
        try {
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
            val first = ScopedSqlLedgerFactCache.open(scope, driver,
                closeDriver = { driver.close(); closes++ }, eraseStorage = { erased++ },
                releaseStorage = { assertEquals(1, closes); released++ })
            val expected = pendingRecord()
            check(first.testJournal().swap(null, expected))
            first.close(); first.close()
            assertEquals(1, closes); assertEquals(1, released); assertEquals(0, erased)
            assertFails { first.testJournal().read() }
            assertFails { check(first.testJournal().swap(null, expected)) }
            assertFails { first.clear(scope) }
            val reopened = open(JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")) { erased++ }
            try { assertEquals(expected, reopened.testJournal().read()) }
            finally { reopened.clear(scope) }
            assertEquals(1, erased)
        } finally { file.delete() }
    }

    @Test fun failedNormalCloseNeverReleasesOrErasesAndCanOnlyRetryClose() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val failure = IllegalStateException("synthetic close failure")
        var closes = 0; var released = 0; var erased = 0
        val cache = ScopedSqlLedgerFactCache.open(scope, driver,
            closeDriver = { if (++closes == 1) throw failure; driver.close() },
            eraseStorage = { erased++ }, releaseStorage = { released++ })
        assertSame(failure, assertFails { cache.close() })
        assertEquals(0, released); assertEquals(0, erased)
        assertFails { cache.clear(scope) }; assertFails { cache.testJournal().read() }
        cache.close(); cache.close()
        assertEquals(2, closes); assertEquals(1, released); assertEquals(0, erased)
    }

    @Test fun failedNormalReleaseRetriesWithoutClosingTheDriverAgain() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var closes = 0; var released = 0; var erased = 0
        val failure = IllegalStateException("synthetic lease release failure")
        val cache = ScopedSqlLedgerFactCache.open(scope, driver,
            closeDriver = { driver.close(); closes++ }, eraseStorage = { erased++ },
            releaseStorage = { if (++released == 1) throw failure })
        assertSame(failure, assertFails { cache.close() })
        assertFails { cache.clear(scope) }
        cache.close(); cache.close()
        assertEquals(1, closes); assertEquals(2, released); assertEquals(0, erased)
    }

    @Test fun exactCommandAndScopeChecksUseTheRealSqlStore() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var erased = 0
        val cache = open(driver) { erased++ }
        try {
            assertNull(cache.testJournal().read())
            val expected = pendingRecord()
            check(cache.testJournal().swap(null, expected))
            assertEquals(expected, cache.testJournal().read())
            for (foreign in listOf(scope.copy(apiOrigin = "https://other.test"),
                scope.copy(principal = "other"), scope.copy(workspaceId = "other"))) {
                assertFailsWith<IllegalArgumentException> { cache.canEraseScopeForToken(foreign, journalToken) }
                assertFailsWith<IllegalArgumentException> { cache.clear(foreign) }
            }
            assertEquals(expected, cache.testJournal().read())
            assertEquals(0, erased)
        } finally { cache.clear(scope) }
        cache.clear(scope)
        assertEquals(1, erased)
        assertFails { cache.testJournal().read() }
        assertFails { check(cache.testJournal().swap(null, pendingRecord())) }
    }

    @Test fun actualSqlFailurePreservesThePreviousCommand() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val cache = open(driver) {}
        try {
            val original = pendingRecord("previous")
            check(cache.testJournal().swap(null, original))
            driver.execute(null, "CREATE TRIGGER fail_update BEFORE UPDATE ON ledger_cash_creation_commands BEGIN SELECT RAISE(ABORT, 'synthetic storage failure'); END", 0).await()
            assertFails { cache.testJournal().swap(original, pendingRecord()) }
            assertEquals(original, cache.testJournal().read())
        } finally { cache.clear(scope) }
    }

    @Test fun failedDriverCloseDoesNotEraseAndExplicitRetryRemainsPossible() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val failure = IllegalStateException("synthetic close failure")
        var closes = 0; var erases = 0
        val driver = object : SqlDriver by real {
            override fun close() { if (++closes == 1) throw failure; real.close() }
        }
        val cache = open(driver) { erases++ }
        check(cache.testJournal().swap(null, pendingRecord()))
        assertSame(failure, assertFails { cache.clear(scope) })
        assertEquals(0, erases)
        assertFails { cache.testJournal().read() }
        cache.clear(scope); cache.clear(scope)
        assertEquals(2, closes); assertEquals(1, erases)
    }

    @Test fun failedStorageErasureKeepsTheFenceAndRetriesWithoutClosingTwice() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val failure = IllegalStateException("synthetic erasure failure")
        var closes = 0; var erases = 0
        val driver = object : SqlDriver by real { override fun close() { closes++; real.close() } }
        val cache = open(driver) { if (++erases == 1) throw failure }
        assertSame(failure, assertFails { cache.clear(scope) })
        assertFails { cache.testJournal().read() }
        assertFails { check(cache.testJournal().swap(null, pendingRecord())) }
        cache.clear(scope); cache.clear(scope)
        assertEquals(1, closes); assertEquals(2, erases)
    }

    @Test fun clearingFencesAnAlreadyReadResultBeforeItCanReturn() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var pause = false; var erased = false
        val driver = object : SqlDriver by real {
            override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> = QueryResult.AsyncValue {
                val result = real.executeQuery(identifier, sql, mapper, parameters, binders).await()
                if (pause) { entered.complete(Unit); release.await() }
                result
            }
        }
        val cache = open(driver) { erased = true }
        check(cache.testJournal().swap(null, pendingRecord())); pause = true
        val reading = async { assertFails { cache.testJournal().read() } }
        entered.await()
        val clearing = launch { cache.clear(scope) }
        runCurrent(); assertFalse(erased)
        release.complete(Unit)
        reading.await(); clearing.join(); assertTrue(erased)
    }

    @Test fun cancelledAsynchronousShutdownCannotEraseAndCanBeRetried() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var closes = 0; var erases = 0
        val cache = ScopedSqlLedgerFactCache.open(scope, driver, closeDriver = {
            closes++; entered.complete(Unit); release.await(); driver.close()
        }, eraseStorage = { erases++ })
        check(cache.testJournal().swap(null, pendingRecord()))
        val clearing = launch { cache.clear(scope) }
        entered.await(); assertEquals(0, erases)
        clearing.cancelAndJoin()
        assertFails { cache.testJournal().read() }
        assertEquals(0, erases)
        release.complete(Unit)
        cache.clear(scope); cache.clear(scope)
        assertEquals(2, closes); assertEquals(1, erases)
    }

    @Test fun cancelledErasureRetriesWithoutClosingTheDriverAgain() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var closes = 0; var erases = 0
        val driver = object : SqlDriver by real { override fun close() { closes++; real.close() } }
        val cache = open(driver) { erases++; entered.complete(Unit); release.await() }
        val clearing = launch { cache.clear(scope) }
        entered.await(); clearing.cancelAndJoin()
        assertFails { cache.testJournal().read() }
        release.complete(Unit)
        cache.clear(scope); cache.clear(scope)
        assertEquals(1, closes); assertEquals(2, erases)
    }

    @Test fun cancelledInitializationWaitsForCleanupAndNeverErasesExistingStorage() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val sqlDone = CompletableDeferred<Unit>(); val pause = CompletableDeferred<Unit>()
        val closeEntered = CompletableDeferred<Unit>(); val releaseClose = CompletableDeferred<Unit>()
        var closes = 0; var erases = 0
        val driver = object : SqlDriver by real {
            override fun execute(identifier: Int?, sql: String, parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> = QueryResult.AsyncValue {
                val result = real.execute(identifier, sql, parameters, binders).await()
                sqlDone.complete(Unit); pause.await(); result
            }
        }
        val opening = launch {
            ScopedSqlLedgerFactCache.open(scope, driver, closeDriver = {
                closes++; closeEntered.complete(Unit); releaseClose.await(); real.close()
            }, eraseStorage = { erases++ })
        }
        sqlDone.await(); opening.cancel(); closeEntered.await()
        assertFalse(opening.isCompleted)
        assertEquals(1, closes); assertEquals(0, erases)
        releaseClose.complete(Unit); opening.join()
        assertTrue(opening.isCancelled); assertEquals(0, erases)
    }

    @Test fun rethrowingTheSameFailureDuringClosePreservesTheOriginalException() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val failure = IllegalStateException("synthetic reused failure")
        val driver = object : SqlDriver by real {
            override fun execute(identifier: Int?, sql: String, parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> = throw failure
            override fun close() { real.close(); throw failure }
        }
        assertSame(failure, assertFails { open(driver) { error("must not erase") } })
        assertTrue(failure.suppressedExceptions.isEmpty())
    }

    @Test fun initializationFailureClosesButNeverErasesExistingStorage() = runTest {
        val real = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val failure = IllegalStateException("synthetic schema failure")
        val closeFailure = IllegalStateException("synthetic close failure")
        var closes = 0; var erases = 0
        val driver = object : SqlDriver by real {
            override fun execute(identifier: Int?, sql: String, parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> = throw failure
            override fun close() { closes++; real.close(); throw closeFailure }
        }
        assertSame(failure, assertFails { open(driver) { erases++ } })
        assertEquals(listOf(closeFailure), failure.suppressedExceptions)
        assertEquals(1, closes); assertEquals(0, erases)
    }
}
