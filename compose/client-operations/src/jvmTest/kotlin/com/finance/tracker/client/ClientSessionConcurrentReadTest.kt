package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import kotlinx.serialization.json.Json
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class ClientSessionConcurrentReadTest {
    @Test
    fun lateSnapshotCannotReplaceNewerFactsInTheSameSession() {
        val store = Store()
        var first: Continuation<ClientHttpResponse>? = null
        var remoteRevision = "9007199254740995"
        val client = ClientSessionOperations(ClientHttp { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> ClientHttpResponse(200, """{"ledger_seq":"$remoteRevision"}""")
                "/api/v1/ledger/snapshot" -> if (first == null) suspendCoroutine { first = it } else snapshot(remoteRevision)
                else -> error("Unexpected path")
            }
        }, store, { it }, { "2026-11-26T00:00:00Z" })

        var slow: Result<ClientLedgerRead>? = null
        suspend { client.ledger(null) }.startCoroutine(capture { slow = it })
        assertNotNull(first)
        assertNull(slow)
        remoteRevision = "9007199254740996"
        var fast: Result<ClientLedgerRead>? = null
        suspend { client.ledger(null) }.startCoroutine(capture { fast = it })
        assertEquals(remoteRevision, fast?.getOrThrow()?.ledger?.snapshot?.ledgerSeq)
        first.resume(snapshot("9007199254740995"))
        assertEquals("read_snapshot_changed", (slow?.exceptionOrNull() as? ClientOperationFailure)?.code)
        assertEquals(remoteRevision, store.cached.ledger?.snapshot?.ledgerSeq)
    }

    @Test
    fun importReviewRefreshesRulesEvenWhenTheLedgerRevisionDoesNotAdvance() {
        val version = "9007199254740995"
        val store = Store()
        val previous = Json.decodeFromString<LedgerSnapshotDto>(snapshot(version).body).copy(rulesVersion = "old-rules")
        val initial = ClientLedgerState("original", ClientStoredLedger(previous, "2026-11-26T00:00:00Z"))
        store.cached = initial
        val updated = previous.copy(rulesVersion = "current-rules")
        var reads = 0
        var offline = false
        var remoteVersion = version
        var failSnapshot = false
        var available = previous
        val client = ClientSessionOperations(ClientHttp { request ->
            if (offline) throw ClientNetworkUnavailable()
            when (request.path.substringBefore('?')) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> ClientHttpResponse(200, """{"ledger_seq":"$remoteVersion"}""")
                "/api/v1/ledger/snapshot" -> {
                    reads++
                    if (failSnapshot) throw ClientNetworkUnavailable()
                    ClientHttpResponse(200, Json.encodeToString(available))
                }
                else -> error("Unexpected path")
            }
        }, store, { it }, { "2026-11-26T00:00:00Z" })

        var read: Result<ClientLedgerRead>? = null
        fun readWithRules(rules: String, minimum: Long? = null) {
            suspend { client.withVerifiedLedgerScope(null, { _, _ -> null }, { it }, requiredRules = rules, knownMinimum = { minimum }) }
                .startCoroutine(capture { read = it })
        }

        readWithRules("current-rules")
        val incompatible = assertFailsWith<ClientOperationFailure> { checkNotNull(read).getOrThrow() }
        assertEquals("rules_version_changed", incompatible.code)
        assertSame(initial, store.cached)
        available = updated
        readWithRules("current-rules")
        assertEquals(updated, checkNotNull(read).getOrThrow().ledger.snapshot)
        assertEquals(2, reads)

        offline = true
        readWithRules("unavailable-rules")
        val failure = assertFailsWith<ClientOperationFailure> { checkNotNull(read).getOrThrow() }
        assertEquals("rules_version_changed", failure.code)
        assertEquals(updated, store.cached.ledger?.snapshot)
        assertEquals(2, reads)

        offline = false
        remoteVersion = "9007199254740996"
        failSnapshot = true
        readWithRules("current-rules")
        val interrupted = assertFailsWith<ClientOperationFailure> { checkNotNull(read).getOrThrow() }
        assertEquals("offline_sync_required", interrupted.code)
        assertEquals(updated, store.cached.ledger?.snapshot)
        assertEquals(3, reads)

        val beforeOlderRemote = store.cached
        failSnapshot = false
        remoteVersion = version
        readWithRules("current-rules", 9007199254740996L)
        val olderRemote = assertFailsWith<ClientOperationFailure> { checkNotNull(read).getOrThrow() }
        assertEquals("protocol_error", olderRemote.code)
        assertEquals(beforeOlderRemote, store.cached)
        assertEquals(4, reads)
    }

    private fun snapshot(revision: String): ClientHttpResponse {
        val text = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).bufferedReader().use { it.readText() }
        return ClientHttpResponse(200, Json.encodeToString(Json.decodeFromString<LedgerSnapshotDto>(text).copy(ledgerSeq = revision)))
    }

    private fun <T> capture(complete: (Result<T>) -> Unit) = object : Continuation<T> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<T>) = complete(result)
    }

    private class Store : ClientSessionStore {
        var cached = ClientLedgerState()
        override suspend fun session(): ClientStoredSession = session
        override suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean = error("Unused")
        override suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession): Boolean = previous.session == session.session
        override suspend fun ledgerState(session: ClientStoredSession, workspaceId: String): ClientLedgerState = cached
        override suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean {
            if (cached.generation != expectedGeneration) return false
            cached = ClientLedgerState(ledger.snapshot.ledgerSeq, ledger)
            return true
        }
        override suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String) = error("Unused")
        override suspend fun clear(session: ClientStoredSession) = error("Unused")
    }

    private companion object {
        val session = ClientStoredSession("synthetic", SessionDto(UserDto("person@example.test"), "workspace-a",
            listOf(WorkspaceDto("workspace-a", "Example", Role.EDITOR))))
    }
}
