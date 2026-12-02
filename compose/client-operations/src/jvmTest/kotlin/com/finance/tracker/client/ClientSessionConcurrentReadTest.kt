package com.finance.tracker.client

import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.business.domain.CashImportPreparationFacts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class ClientSessionConcurrentReadTest {
    @Test
    fun lateForbiddenDoesNotForgetTheWorkspaceAfterTheLocalSessionSwitches() {
        for (switchDuringRecheck in listOf(false, true)) {
            val store = Store()
            val original = ClientLedgerState("original", ClientStoredLedger(
                Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body), "2026-11-26T00:00:00Z"))
            store.reset(original)
            val other = ClientStoredSession(session.token, session.session.copy(activeWorkspaceId = "other-workspace"))
            var checks = 0
            val client = ClientSessionOperations(ClientHttp { request ->
                when (request.path.substringBefore('?')) {
                    "/api/v1/auth/session" -> {
                        val response = if (++checks == 2 && switchDuringRecheck) {
                            store.switchSession(other)
                            other
                        } else session
                        ClientHttpResponse(200, Json.encodeToString(response.session))
                    }
                    "/api/v1/ledger/version" -> {
                        if (!switchDuringRecheck) store.switchSession(other)
                        ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                    }
                    else -> error("Unexpected path")
                }
            }, store, { it }, { "2026-11-26T00:00:00Z" })
            var result: Result<Unit>? = null
            suspend { client.withCashLedgerRefresh<Unit>("workspace-a") { error("Forbidden read continued") } }
                .startCoroutine(capture { result = it })
            val failure = assertFailsWith<ClientOperationFailure> { checkNotNull(result).getOrThrow() }
            assertEquals("session_changed", failure.code)
            assertEquals(if (switchDuringRecheck) 2 else 1, checks)
            assertSame(original, store.cached)
            assertEquals(false, store.forgotten)
        }
    }

    @Test
    fun aLatePendingVersionCannotRefreshAnotherSession() {
        val store = Store()
        val old = ClientLedgerState("original", ClientStoredLedger(
            Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body), "2026-11-26T00:00:00Z"))
        store.reset(old)
        val other = ClientStoredSession(session.token, session.session.copy(activeWorkspaceId = "other-workspace"))
        var sourceReads = 0
        val sections = object : ClientSessionStore by store, ClientCashLedgerSectionsStore {
            override suspend fun ledgerSectionSource(binding: ClientStoredSession, workspace: String,
                verifyAuthority: Boolean): ClientLedgerSectionSource {
                assertEquals("workspace-a", workspace)
                assertEquals(true, verifyAuthority)
                sourceReads++
                return ClientLedgerSectionSource("stamp", ClientLedgerCacheVersion("original", "5"), "epoch")
            }

            override suspend fun refreshPendingLedgerSections(binding: ClientStoredSession, source: ClientLedgerSectionSource,
                refresh: ClientCashLedgerRefresh): Boolean = error("The stale version must not enter the host")

            override suspend fun saveVersionedLedgerSections(binding: ClientStoredSession, generation: String?,
                ledger: ClientStoredLedger, epoch: String?, expectedStamp: String?): Boolean = error("The stale version must not publish")
        }
        var response: Continuation<ClientHttpResponse>? = null
        val client = ClientSessionOperations(ClientHttp { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> suspendCoroutine { response = it }
                else -> error("Unexpected path")
            }
        }, sections, { it }, { "2026-11-26T00:00:00Z" })

        var read: Result<ClientImportWorkspace>? = null
        suspend { client.pendingLedgerScope("workspace-a") }.startCoroutine(capture { read = it })
        assertEquals(1, sourceReads)
        assertNull(read)
        store.switchSession(other)
        assertNotNull(response).resume(ClientHttpResponse(200, """{"ledger_seq":"6","epoch":"epoch"}"""))
        assertEquals("session_changed", (read?.exceptionOrNull() as? ClientOperationFailure)?.code)
        assertSame(old, store.cached)
        assertEquals(false, store.forgotten)
    }

    @Test
    fun cashWriteReusesTypedAccountFactsFromTheAuthenticatedMatchingGeneration() {
        val store = Store().also { it.typedStateFailure = true }
        val exact = listOf(LedgerAccountFactDto("001", "Account", "cash", true, JsonNull, "1"))
        var factReads = 0
        val proof = object : ClientSessionStore by store, ClientAccountDirectorySnapshotStore {
            override suspend fun saveValidatedLedger(binding: ClientStoredSession, generation: String?,
                ledger: ClientStoredLedger): Boolean = error("There is no version change")

            override fun authenticatedAccountFacts(binding: ClientStoredSession, workspace: String):
                Pair<ClientLedgerCacheVersion, () -> List<LedgerAccountFactDto>> {
                assertEquals("workspace-a", workspace)
                return ClientLedgerCacheVersion("original", "5") to {
                    factReads++
                    exact
                }
            }
        }
        val client = ClientSessionOperations(ClientHttp { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> ClientHttpResponse(200, """{"ledger_seq":"5"}""")
                else -> error("The matching generation must not require a ledger snapshot")
            }
        }, proof, { it }, { "2026-11-26T00:00:00Z" })
        var read: Result<Pair<ClientImportWorkspace, List<LedgerAccountFactDto>>>? = null
        suspend { client.cashWriteScope("workspace-a") }.startCoroutine(capture { read = it })
        val (scope, accounts) = checkNotNull(read).getOrThrow()
        assertSame(exact, accounts)
        assertEquals("workspace-a", scope.id)
        assertEquals(false, scope.offline)
        assertEquals(1, factReads)
    }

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

    @Test
    fun ordinaryLedgerRefreshPreservesTheCachedGenerationAndErrorOrder() {
        val old = ClientLedgerState("original", ClientStoredLedger(
            Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body), "2026-11-26T00:00:00Z"))
        val fresh = Json.decodeFromString<LedgerSnapshotDto>(snapshot("6").body)
        for (mode in listOf("same", "advanced", "interrupted", "bad-page", "conflict", "corrupt", "unauthorized", "forbidden")) {
            val store = Store().also {
                it.reset(old)
                it.typedStateFailure = mode == "corrupt"
            }
            val requests = mutableListOf<String>()
            val client = ClientSessionOperations(ClientHttp { request ->
                val path = request.path.substringBefore('?')
                requests += path
                when (path) {
                    "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                    "/api/v1/ledger/version" -> when (mode) {
                        "same" -> ClientHttpResponse(200, """{"ledger_seq":"5"}""")
                        else -> ClientHttpResponse(200, """{"ledger_seq":"6"}""")
                    }
                    "/api/v1/ledger/snapshot" -> when (mode) {
                        "interrupted" -> throw ClientNetworkUnavailable()
                        "bad-page" -> ClientHttpResponse(200, "{}")
                        "unauthorized" -> ClientHttpResponse(401, """{"error":{"code":"authentication_required"}}""")
                        "forbidden" -> ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                        "conflict" -> {
                            store.cached = old.copy(generation = "competing")
                            ClientHttpResponse(200, Json.encodeToString(fresh))
                        }
                        else -> ClientHttpResponse(200, Json.encodeToString(fresh))
                    }
                    else -> error("Unexpected path")
                }
            }, store, { it }, { "2026-11-26T00:00:00Z" })
            var result: Result<ClientLedgerRead>? = null
            suspend { client.ledger("workspace-a") }.startCoroutine(capture { result = it })
            val completed = checkNotNull(result)
            when (mode) {
                "same", "interrupted" -> {
                    val read = completed.getOrThrow()
                    assertSame(old.ledger, read.ledger)
                    assertEquals(mode == "interrupted", read.offline)
                    assertSame(old, store.cached)
                }
                "advanced" -> {
                    assertEquals(fresh, completed.getOrThrow().ledger.snapshot)
                    assertEquals(fresh, store.cached.ledger?.snapshot)
                }
                else -> {
                    val failure = assertFailsWith<ClientOperationFailure> { completed.getOrThrow() }
                    val (code, generation) = when (mode) {
                        "bad-page" -> "protocol_error" to "original"
                        "conflict" -> "read_snapshot_changed" to "competing"
                        "corrupt" -> "local_state_unreadable" to "original"
                        "unauthorized" -> "authentication_required" to "cleared"
                        else -> "workspace_forbidden" to "invalidated"
                    }
                    assertEquals(code, failure.code, mode)
                    assertEquals(generation, store.cached.generation, mode)
                }
            }
            val expected = when (mode) {
                "corrupt" -> listOf("/api/v1/auth/session")
                "same" -> listOf("/api/v1/auth/session", "/api/v1/ledger/version")
                "forbidden" -> listOf("/api/v1/auth/session", "/api/v1/ledger/version", "/api/v1/ledger/snapshot", "/api/v1/auth/session")
                else -> listOf("/api/v1/auth/session", "/api/v1/ledger/version", "/api/v1/ledger/snapshot")
            }
            assertEquals(expected, requests, mode)
        }
    }

    @Test
    fun rebaseRefreshAuthenticatesTheOldGenerationWithoutMaterializingItsFacts() {
        val store = Store()
        val previous = Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body)
        val fresh = previous.copy(ledgerSeq = "6")
        fun read(indexed: Boolean, remote: String, mode: String): Result<ClientLedgerRead> {
            val old = ClientLedgerState("original", ClientStoredLedger(previous, "2026-11-26T00:00:00Z"))
            store.reset(old)
            store.indexed = indexed
            store.corrupt = mode == "corrupt"
            store.materialized = 0
            store.authenticated = 0
            store.forgotten = false
            var sessionChecks = 0
            val client = ClientSessionOperations(ClientHttp { request ->
                when (request.path.substringBefore('?')) {
                    "/api/v1/auth/session" -> {
                        if (++sessionChecks == 2 && mode == "recheck-offline") throw ClientNetworkUnavailable()
                        if (sessionChecks == 2 && mode == "recheck-local-failure") throw ClientOperationFailure("local_state_unreadable")
                        val current = if (sessionChecks == 2 && mode == "switch")
                            session.session.copy(activeWorkspaceId = "other-workspace") else session.session
                        ClientHttpResponse(200, Json.encodeToString(current))
                    }
                    "/api/v1/ledger/version" -> when (mode) {
                        "offline" -> throw ClientNetworkUnavailable()
                        "denied", "switch", "recheck-offline", "recheck-local-failure" ->
                            ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                        else -> ClientHttpResponse(200, """{"ledger_seq":"$remote"}""")
                    }
                    "/api/v1/ledger/snapshot" -> {
                        if (mode == "interrupted") throw ClientNetworkUnavailable()
                        if (mode == "race") store.cached = old.copy(generation = "competing-generation")
                        if (mode == "regressed") snapshot("4") else ClientHttpResponse(200, Json.encodeToString(fresh))
                    }
                    else -> error("Unexpected path")
                }
            }, store, { it }, { "2026-11-26T00:00:00Z" })
            var result: Result<ClientLedgerRead>? = null
            suspend { client.refreshLedgerForRebase(ClientImportWorkspace(session, "workspace-a", offline = false)) }
                .startCoroutine(capture { result = it })
            return checkNotNull(result)
        }

        assertEquals(fresh, read(true, "6", "advanced").getOrThrow().ledger.snapshot)
        assertEquals(1, store.authenticated)
        assertEquals(0, store.materialized)
        assertEquals(fresh, store.cached.ledger?.snapshot)

        assertEquals(fresh, read(false, "6", "legacy").getOrThrow().ledger.snapshot)
        assertEquals(1, store.materialized)
        assertEquals(previous, read(true, "5", "same").getOrThrow().ledger.snapshot)
        assertEquals(1, store.materialized)
        for (mode in listOf("offline", "interrupted")) {
            val offline = read(true, "6", mode).getOrThrow()
            assertEquals(previous, offline.ledger.snapshot)
            assertEquals(true, offline.offline)
            assertEquals("original", store.cached.generation)
            assertEquals(1, store.materialized)
        }

        fun assertFailure(mode: String, code: String, remote: String = "6") {
            val failure = assertFailsWith<ClientOperationFailure> { read(true, remote, mode).getOrThrow() }
            assertEquals(code, failure.code)
            assertEquals(0, store.materialized)
        }

        assertFailure("corrupt", "local_state_unreadable")
        assertEquals("original", store.cached.generation)
        assertFailure("race", "read_snapshot_changed")
        assertEquals("competing-generation", store.cached.generation)
        assertFailure("regressed", "protocol_error", "4")
        assertEquals("original", store.cached.generation)
        assertFailure("denied", "workspace_forbidden")
        assertEquals(true, store.forgotten)
        assertFailure("switch", "workspace_conflict")
        assertEquals(false, store.forgotten)
        assertFailure("recheck-offline", "workspace_forbidden")
        assertEquals(true, store.forgotten)
        assertFailure("recheck-local-failure", "local_state_unreadable")
        assertEquals(false, store.forgotten)
    }

    @Test
    fun cachedProjectionAuthenticatesBeforeTheVersionRequestAndUsesTheOriginalFallback() {
        val store = Store()
        val previous = Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body)
        val fresh = previous.copy(ledgerSeq = "6")
        val paths = mutableListOf<String>()
        var used = false
        fun read(mode: String): Result<Pair<String, Boolean>> {
            paths.clear()
            used = false
            store.reset(ClientLedgerState("original", ClientStoredLedger(previous, "2026-11-26T00:00:00Z")))
            store.materialized = 0
            store.forgotten = false
            store.typedStateFailure = mode == "unproven"
            val client = ClientSessionOperations(ClientHttp { request ->
                val path = request.path.substringBefore('?')
                paths += path
                when (path) {
                    "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                    "/api/v1/ledger/version" -> when (mode) {
                        "offline" -> throw ClientNetworkUnavailable()
                        "denied", "unproven" -> ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                        "advanced" -> ClientHttpResponse(200, """{"ledger_seq":"6"}""")
                        else -> ClientHttpResponse(200, """{"ledger_seq":"5"}""")
                    }
                    "/api/v1/ledger/snapshot" -> ClientHttpResponse(200, Json.encodeToString(fresh))
                    else -> error("Unexpected path")
                }
            }, store, { it }, { "2026-11-26T00:00:00Z" })
            var result: Result<Pair<String, Boolean>>? = null
            suspend {
                client.withAuthenticatedCachedLedger(null, { _, workspace ->
                    assertEquals("workspace-a", workspace)
                    assertEquals(listOf("/api/v1/auth/session"), paths)
                    when (mode) {
                        "unproven" -> null
                        "corrupt" -> throw ClientOperationFailure("local_state_unreadable")
                        else -> ClientLedgerCacheVersion("original", "5") to { offline: Boolean ->
                            used = true
                            "5" to offline
                        }
                    }
                }) { current -> current.ledger.snapshot.ledgerSeq to current.offline }
            }.startCoroutine(capture { result = it })
            return checkNotNull(result)
        }

        assertEquals("5" to false, read("same").getOrThrow())
        assertEquals(true, used)
        assertEquals(0, store.materialized)
        assertEquals("5" to true, read("offline").getOrThrow())
        assertEquals(true, used)
        assertEquals(0, store.materialized)
        assertEquals("6" to false, read("advanced").getOrThrow())
        assertEquals(false, used)
        assertEquals(0, store.materialized)
        for (mode in listOf("unproven", "corrupt")) {
            assertEquals("local_state_unreadable", assertFailsWith<ClientOperationFailure> { read(mode).getOrThrow() }.code)
            assertEquals(listOf("/api/v1/auth/session"), paths)
            assertEquals(false, used)
            assertEquals(false, store.forgotten)
        }
        assertEquals("workspace_forbidden", assertFailsWith<ClientOperationFailure> { read("denied").getOrThrow() }.code)
        assertEquals(false, used)
        assertEquals(true, store.forgotten)
    }

    @Test
    fun accountDirectoryPublishesOnlyValidatedFactsAndUsesTheAuthenticatedReadOrder() {
        val versionPath = "/api/v1/ledger/version"
        val sessionPath = "/api/v1/auth/session"
        val snapshotPath = "/api/v1/ledger/snapshot"
        val expected = Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body)
        val backing = Store()
        var proven = false
        var authenticated = 0
        var used = 0
        var mode = "initial"
        var remoteSeq = "5"
        val paths = mutableListOf<String>()
        val store = object : ClientSessionStore by backing, ClientAccountDirectorySnapshotStore {
            override suspend fun saveValidatedLedger(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger): Boolean {
                assertEquals("workspace-a", ledger.snapshot.workspaceId)
                assertEquals(remoteSeq, ledger.snapshot.ledgerSeq)
                return backing.saveLedger(binding, generation, ledger).also { proven = it }
            }

            override fun authenticatedAccountDirectory(binding: ClientStoredSession, workspace: String):
                Pair<ClientLedgerCacheVersion, (Boolean) -> List<AccountReferenceDto>>? {
                authenticated++
                assertEquals("workspace-a", workspace)
                assertEquals(listOf(sessionPath), paths)
                if (!proven) return null
                if (mode == "corrupt") throw ClientOperationFailure("local_state_unreadable")
                val previous = checkNotNull(backing.cached.ledger).snapshot
                val generation = checkNotNull(backing.cached.generation)
                return ClientLedgerCacheVersion(generation, previous.ledgerSeq) to {
                    used++
                    cashAccountDirectory(previous.facts.accounts)
                }
            }
        }
        val client = ClientSessionOperations(ClientHttp { request ->
            val path = request.path.substringBefore('?')
            paths += path
            when (path) {
                sessionPath -> if (mode == "unauthorized") ClientHttpResponse(401, """{"error":{"code":"authentication_required"}}""")
                    else ClientHttpResponse(200, Json.encodeToString(session.session))
                versionPath -> when (mode) {
                    "denied" -> ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                    "offline" -> throw ClientNetworkUnavailable()
                    "switch" -> {
                        backing.switchSession(ClientStoredSession(session.token, session.session.copy(activeWorkspaceId = "other-workspace")))
                        ClientHttpResponse(200, """{"ledger_seq":"$remoteSeq"}""")
                    }
                    else -> ClientHttpResponse(200, """{"ledger_seq":"$remoteSeq"}""")
                }
                snapshotPath -> if (mode == "invalid-remote")
                    ClientHttpResponse(200, Json.encodeToString(expected.copy(workspaceId = "other-workspace")))
                else snapshot(remoteSeq)
                else -> error("Unexpected path")
            }
        }, store, { it }, { "2026-11-26T00:00:00Z" })

        fun <T> perform(block: suspend () -> T): Result<T> {
            paths.clear()
            var result: Result<T>? = null
            block.startCoroutine(capture { result = it })
            return checkNotNull(result)
        }

        mode = "invalid-remote"
        assertEquals("protocol_error", (perform { client.ledger(null) }.exceptionOrNull() as ClientOperationFailure).code)
        assertEquals(false, proven)
        mode = "initial"
        assertEquals(expected, perform { client.ledger(null) }.getOrThrow().ledger.snapshot)
        assertEquals(true, proven)
        assertEquals(0, authenticated)
        val originalDirectory = cashAccountDirectory(expected.facts.accounts)
        backing.materialized = 0
        for (kind in listOf("same", "offline")) {
            mode = kind
            assertEquals(originalDirectory, perform { client.accounts(null) }.getOrThrow())
            assertEquals(listOf(sessionPath, versionPath), paths)
        }
        assertEquals(2, used)
        assertEquals(0, backing.materialized)
        remoteSeq = "6"
        mode = "advanced"
        assertEquals(originalDirectory, perform { client.accounts(null) }.getOrThrow())
        assertEquals(listOf(sessionPath, versionPath, snapshotPath), paths)
        assertEquals("6", backing.cached.ledger?.snapshot?.ledgerSeq)
        assertEquals(2, used)
        for ((kind, code) in listOf("corrupt" to "local_state_unreadable", "switch" to "session_changed",
            "denied" to "workspace_forbidden", "unauthorized" to "authentication_required")) {
            mode = kind
            backing.reset(ClientLedgerState("retained", ClientStoredLedger(expected, "time")))
            val failure = perform { client.accounts(null) }.exceptionOrNull() as ClientOperationFailure
            assertEquals(code, failure.code)
            if (kind in listOf("corrupt", "unauthorized")) assertEquals(listOf(sessionPath), paths)
        }
        assertEquals(2, used)
    }

    @Test
    fun importPreparationUsesTheSameValidatedGenerationAndRefreshesOrRejectsIt() {
        val backing = Store()
        val old = Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body)
        val initial = ClientLedgerState("initial", ClientStoredLedger(old, "time"))
        backing.reset(initial)
        var current = old
        var offline = false
        var forbidden = false
        var derivedAvailable = true
        var uses = 0
        val paths = mutableListOf<String>()
        val store = object : ClientSessionStore by backing, ClientImportPreparationSnapshotStore {
            override fun authenticatedImportPreparation(binding: ClientStoredSession, workspace: String):
                Pair<ClientLedgerCacheVersion, () -> CashImportPreparationFacts>? {
                if (!derivedAvailable) return null
                val cached = backing.cached
                val ledger = checkNotNull(cached.ledger).snapshot
                assertEquals(ledger.workspaceId, workspace)
                return ClientLedgerCacheVersion(checkNotNull(cached.generation), ledger.ledgerSeq) to {
                    uses++
                    CashImportPreparationFacts(ledger.facts)
                }
            }
        }
        val client = ClientSessionOperations(ClientHttp { call ->
            val path = call.path.substringBefore('?')
            paths += path
            when (path) {
                "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session))
                "/api/v1/ledger/version" -> when {
                    offline -> throw ClientNetworkUnavailable()
                    forbidden -> ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                    else -> ClientHttpResponse(200, """{"ledger_seq":"${current.ledgerSeq}"}""")
                }
                "/api/v1/ledger/snapshot" -> ClientHttpResponse(200, Json.encodeToString(current))
                else -> error("Unexpected path")
            }
        }, store, { it }, { "2026-11-26T00:00:00Z" })

        fun read(): Result<ClientImportPreparationLedger> {
            paths.clear()
            var result: Result<ClientImportPreparationLedger>? = null
            suspend { client.importPreparationLedger(null) }.startCoroutine(capture { result = it })
            return checkNotNull(result)
        }

        backing.materialized = 0
        assertEquals(old.facts.accounts.map { it.id }, read().getOrThrow().facts.accounts.map { it.id })
        offline = true
        assertEquals(true, read().getOrThrow().scope.offline)
        assertEquals(2, uses)
        assertEquals(0, backing.materialized)

        offline = false
        derivedAvailable = false
        assertEquals(old.facts.statementAccountMappings, read().getOrThrow().facts.statementAccountMappings)
        assertEquals(true, backing.materialized > 0)
        derivedAvailable = true
        current = old.copy(ledgerSeq = "6", facts = old.facts.copy(accounts = listOf(
            LedgerAccountFactDto("9007199254740993", "Updated", "cash", true, JsonNull, "9007199254740995"),
        )))
        assertEquals("9007199254740995", read().getOrThrow().facts.accounts.single().revision)
        assertEquals("/api/v1/ledger/snapshot", paths.last())
        assertEquals(2, uses)
        forbidden = true
        assertEquals("workspace_forbidden", assertIs<ClientOperationFailure>(read().exceptionOrNull()).code)
        assertEquals(2, uses)
    }

    @Test
    fun ledgerScopeReusesOnlyItsAuthenticatedGeneration() {
        val sessionPath = "/api/v1/auth/session"
        val versionPath = "/api/v1/ledger/version"
        val snapshotPath = "/api/v1/ledger/snapshot"
        val backing = Store()
        val facts = Json.decodeFromString<LedgerSnapshotDto>(snapshot("5").body)
        val initial = ClientLedgerState("initial", ClientStoredLedger(facts, "time"))
        val paths = mutableListOf<String>()
        var mode = "same"
        var proofUses = 0
        val store = object : ClientSessionStore by backing, ClientAccountDirectorySnapshotStore {
            override suspend fun saveValidatedLedger(binding: ClientStoredSession, generation: String?, ledger: ClientStoredLedger) =
                backing.saveLedger(binding, generation, ledger)

            override fun authenticatedAccountDirectory(binding: ClientStoredSession, workspace: String):
                Pair<ClientLedgerCacheVersion, (Boolean) -> List<AccountReferenceDto>>? = error("Unrelated directory query")

            override fun authenticatedImportAccountLedger(binding: ClientStoredSession, workspace: String):
                Pair<ClientLedgerCacheVersion, () -> Unit>? {
                assertEquals(listOf(sessionPath), paths)
                assertEquals("workspace-a", workspace)
                if (mode == "no-proof") return null
                if (mode == "corrupt") throw ClientOperationFailure("local_state_unreadable")
                return ClientLedgerCacheVersion("initial", "5") to {
                    if (backing.cached.generation != "initial") throw ClientOperationFailure("read_snapshot_changed")
                    proofUses++
                }
            }
        }
        val client = ClientSessionOperations(ClientHttp { request ->
            when (val path = request.path.substringBefore('?').also(paths::add)) {
                sessionPath -> if (mode == "denied")
                    ClientHttpResponse(401, """{"error":{"code":"authentication_required"}}""")
                else ClientHttpResponse(200, Json.encodeToString(session.session))
                versionPath -> when (mode) {
                    "offline" -> throw ClientNetworkUnavailable()
                    "changed-generation" -> {
                        backing.cached = initial.copy(generation = "concurrent")
                        ClientHttpResponse(200, """{"ledger_seq":"5"}""")
                    }
                    "advanced" -> ClientHttpResponse(200, """{"ledger_seq":"6"}""")
                    else -> ClientHttpResponse(200, """{"ledger_seq":"5"}""")
                }
                snapshotPath -> snapshot("6")
                else -> error("Unexpected path $path")
            }
        }, store, { it }, { "time" })

        fun scope(scenario: String): Result<ClientImportWorkspace> {
            mode = scenario
            paths.clear()
            backing.reset(initial)
            backing.materialized = 0
            var result: Result<ClientImportWorkspace>? = null
            suspend { client.ledgerScope("workspace-a") }.startCoroutine(capture { result = it })
            return checkNotNull(result)
        }

        fun assertScope(scenario: String, offline: Boolean = false) {
            val actual = scope(scenario).getOrThrow()
            assertEquals("workspace-a", actual.id)
            assertEquals(session.token, actual.binding.token)
            assertEquals(session.session, actual.binding.session)
            assertEquals(offline, actual.offline)
        }

        assertScope("same")
        assertEquals(listOf(sessionPath, versionPath), paths)
        assertEquals(0, backing.materialized)
        assertScope("offline", offline = true)
        assertEquals(listOf(sessionPath, versionPath), paths)
        assertEquals(0, backing.materialized)
        assertEquals("read_snapshot_changed", (scope("changed-generation").exceptionOrNull() as ClientOperationFailure).code)
        assertEquals(0, backing.materialized)
        assertEquals("local_state_unreadable", (scope("corrupt").exceptionOrNull() as ClientOperationFailure).code)
        assertEquals(listOf(sessionPath), paths)
        assertEquals("authentication_required", (scope("denied").exceptionOrNull() as ClientOperationFailure).code)
        assertEquals(listOf(sessionPath), paths)
        assertScope("advanced")
        assertEquals(listOf(sessionPath, versionPath, snapshotPath), paths)
        assertEquals("6", backing.cached.ledger?.snapshot?.ledgerSeq)
        assertScope("no-proof")
        assertEquals(listOf(sessionPath, versionPath), paths)
        assertEquals(2, backing.materialized)
        assertEquals(2, proofUses)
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
        var materialized = 0
        var authenticated = 0
        var indexed = false
        var corrupt = false
        var typedStateFailure = false
        var forgotten = false
        private var binding = session

        fun reset(state: ClientLedgerState) {
            binding = session
            cached = state
        }

        fun switchSession(session: ClientStoredSession) { binding = session }

        override suspend fun session(): ClientStoredSession = binding
        override suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean = error("Unused")
        override suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession): Boolean {
            if (previous.session != binding.session) return false
            binding = session
            return true
        }
        override suspend fun ledgerState(session: ClientStoredSession, workspaceId: String): ClientLedgerState {
            materialized++
            if (typedStateFailure) throw ClientOperationFailure("local_state_unreadable")
            return cached
        }
        override suspend fun authenticatedLedgerVersion(session: ClientStoredSession, workspaceId: String): ClientLedgerCacheVersion? {
            if (corrupt) throw ClientOperationFailure("local_state_unreadable")
            if (!indexed) return null
            authenticated++
            return ClientLedgerCacheVersion(checkNotNull(cached.generation), checkNotNull(cached.ledger).snapshot.ledgerSeq)
        }
        override suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean {
            if (cached.generation != expectedGeneration) return false
            cached = ClientLedgerState(ledger.snapshot.ledgerSeq, ledger)
            return true
        }
        override suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String) {
            forgotten = true
            cached = ClientLedgerState("invalidated")
        }
        override suspend fun clear(session: ClientStoredSession) {
            cached = ClientLedgerState("cleared")
        }
    }

    private companion object {
        val session = ClientStoredSession("synthetic", SessionDto(UserDto("person@example.test"), "workspace-a",
            listOf(WorkspaceDto("workspace-a", "Example", Role.EDITOR), WorkspaceDto("other-workspace", "Other", Role.EDITOR))))
    }
}
