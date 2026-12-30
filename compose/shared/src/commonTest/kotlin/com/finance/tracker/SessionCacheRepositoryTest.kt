package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import kotlin.test.*
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import com.finance.tracker.business.contracts.AuthResponseDto

class SessionCacheRepositoryTest {
    @Test fun rejectedWorkspaceDetailsRetireTheSamePublicationAsLedgerReads() = runTest {
        val f = Fixture()
        val repository = f.repository {
            object : SessionRepository by f.delegate {
                override suspend fun workspaceDetails(): WorkspaceMembers =
                    throw ApiFailure("workspace_access_denied", 403).toDomainFailure()
            }
        }
        val session = repository.restoreSession()
        val management = repository.forWorkspace("first", "first@example.test")
        assertEquals(403, assertFailsWith<DomainFailure> { management.members() }.status)
        assertFalse(repository.ledgerSessionReady.first())
        assertSame(session, repository.rejection.first()?.session)
    }

    @Test fun onlineVersionRejectionInvalidatesOnlyTheLostSession() = runTest {
        for ((status, code) in listOf(401 to "authentication_required", 403 to "workspace_access_denied",
            409 to "workspace_not_selected", 403 to "workspace_role_insufficient")) {
            val f = Fixture()
            val repository = f.repository()
            val session = repository.restoreSession()
            val api = FinanceApiClient({ origin }, MemoryTokenStore("first-token"), io.ktor.client.engine.mock.MockEngine {
                respond("""{"error":{"code":"$code"}}""", io.ktor.http.HttpStatusCode.fromValue(status),
                    io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
            })
            try {
                val finance = KtorFinanceRepository(api, repository.businessOperations(api))
                assertEquals(status, assertFailsWith<DomainFailure> { finance.ledgerVersion() }.status)
                val remains = code == "workspace_role_insufficient"
                assertEquals(remains, repository.ledgerSessionReady.first())
                if (remains) {
                    assertTrue(repository.ledgerSessionReady.first())
                    assertNull(repository.rejection.first())
                } else {
                    assertFalse(repository.ledgerSessionReady.first())
                    val rejection = assertNotNull(repository.rejection.first())
                    assertSame(session, rejection.session)
                    assertEquals(status == 401, rejection.authenticationRequired)
                }
            } finally { api.close() }
        }
    }

    @Test fun queuedWorkspaceWritesCannotAdoptAReplacementSession() = runTest {
        val operations: List<suspend (SessionRepository) -> Any?> = listOf(
            { it.createWorkspace("Another") }, { it.acceptInvitation("invite") },
            { it.updateWorkspace("Renamed") }, { it.deleteWorkspace("First") },
            { it.invite(WorkspaceRole.VIEWER) }, { it.updateMember("member", WorkspaceRole.EDITOR) },
            { it.removeMember("member") },
        )
        for (operation in operations) {
            val f = Fixture(); val repository = f.repository()
            repository.restoreSession()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.delegate.beforeSession = { entered.complete(Unit); release.await() }
            val verification = async { repository.session() }
            entered.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { operation(repository) } }
            release.complete(Unit)
            verification.await()
            val callsAfterVerification = f.delegate.calls.toList()
            assertIs<CancellationException>(queued.await().exceptionOrNull())
            assertEquals(callsAfterVerification, f.delegate.calls)
        }
    }

    @Test fun aWorkspaceWriteCannotSendAfterLogoutDuringLocalClose() = runTest {
        val f = Fixture(); f.seedScopes(); val repository = f.repository()
        repository.restoreSession()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var paused = false
        f.local.beforeClose = {
            if (!paused) { paused = true; entered.complete(Unit); release.await() }
        }
        val writing = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { repository.createWorkspace("Another") }
        }
        entered.await()
        repository.logout()
        release.complete(Unit)
        assertIs<CancellationException>(writing.await().exceptionOrNull())
        assertFalse("create" in f.delegate.calls)
    }

    private val members = """[{"user_id":"owner","email":"owner@example.invalid","role":"admin","is_self":true,"created_at":"2026-12-01T12:00:00"},
        {"user_id":"member","email":"member@example.invalid","role":"editor","is_self":false,"created_at":"2026-12-01T12:00:01"}]"""

    @Test fun memberWritesBindTheOriginalCredentialsInsteadOfReadingALaterToken() = runTest {
        val f = Fixture(); var tokenReads = 0
        val paths = mutableListOf<String>()
        val expectedWorkspaces = mutableListOf<String?>()
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get(): String { tokenReads++; return "later-token" }
            override suspend fun set(token: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine { request ->
            assertEquals("Bearer first-token", request.headers[io.ktor.http.HttpHeaders.Authorization])
            paths += request.url.encodedPath
            expectedWorkspaces += request.url.parameters["workspace_id"]
            val body = when (request.method) {
                io.ktor.http.HttpMethod.Post -> """{"id":"i","expires_at":"2027-01-01T00:00:00Z","token":"created-invite","role":"viewer","expires_in_days":7}"""
                io.ktor.http.HttpMethod.Put -> {
                    """{"workspace":{"id":"first","name":"First"},"members":$members,"user_id":"member","role":"editor"}"""
                }
                else -> """{"ok":true,"removed":"member"}"""
            }
            respond(body,
                io.ktor.http.HttpStatusCode.OK,
                io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
        })
        try {
            val actual = KtorSessionRepository(api)
            val repository = f.repository { actual.boundTo(it) }
            repository.restoreSession()
            assertEquals("created-invite", repository.invite(WorkspaceRole.VIEWER))
            repository.updateMember("member", WorkspaceRole.EDITOR)
            repository.removeMember("member")
            assertEquals(listOf("/api/v1/auth/invitations", "/api/v1/auth/members/member", "/api/v1/auth/members/member"), paths)
            assertEquals(listOf<String?>("first", "first", "first"), expectedWorkspaces)
            assertEquals(0, tokenReads)
        } finally { api.close() }
    }

    @Test fun aMemberTransportFailureAllowsTheNextRequest() = runTest {
        val f = Fixture(); var requests = 0
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get() = "first-token"
            override suspend fun set(token: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine { requests++; throw kotlinx.io.IOException("synthetic member disconnect") })
        try {
            val actual = KtorSessionRepository(api)
            val repository = f.repository { actual.boundTo(it) }
            repository.restoreSession()
            assertEquals("network_unavailable", assertFailsWith<DomainFailure> { repository.invite(WorkspaceRole.VIEWER) }.code)
            assertEquals("network_unavailable", assertFailsWith<DomainFailure> { repository.removeMember("member") }.code)
            assertEquals(2, requests)
            assertEquals(0, f.local.closes)
            assertTrue(repository.ledgerSessionReady.first())
        } finally { api.close() }
    }

    @Test fun aManagementPageCannotReceiveOrWriteToAWorkspaceSwitchedAfterItsReadStarted() = runTest {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val calls = mutableListOf<io.ktor.http.HttpMethod>()
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get() = "first-token"
            override suspend fun set(value: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine { request ->
            calls += request.method
            assertEquals(io.ktor.http.HttpMethod.Get, request.method)
            entered.complete(Unit)
            reply.await()
            respond("""{"workspace":{"id":"first","name":"First"},"members":$members}""",
                headers = io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
        })
        try {
            val actual = KtorSessionRepository(api)
            val repository = f.repository { actual.boundTo(it) }
            repository.restoreSession()
            val oldPage = repository.forWorkspace("first", f.local.session.user.email)
            val read = async { assertFailsWith<CancellationException> { oldPage.workspaceDetails() } }
            entered.await()
            f.local.session = f.local.session.copy(activeWorkspaceId = "second", workspaces = listOf(WorkspaceDto("second", "Second", Role.ADMIN)))
            repository.restoreSession()
            reply.complete(Unit)
            read.await()
            assertEquals("workspace_conflict", assertFailsWith<DomainFailure> { oldPage.invite(WorkspaceRole.VIEWER) }.code)
            f.local.session = f.local.session.copy(user = UserDto("later@example.test"), activeWorkspaceId = "first",
                workspaces = listOf(WorkspaceDto("first", "First", Role.ADMIN)))
            repository.restoreSession()
            assertEquals("workspace_conflict", assertFailsWith<DomainFailure> { oldPage.invite(WorkspaceRole.VIEWER) }.code)
            assertEquals(listOf(io.ktor.http.HttpMethod.Get), calls)
        } finally {
            reply.complete(Unit)
            api.close()
        }
    }

    @Test fun aVerifiedReconnectWithFailedLocalRestorationCannotReopenWrites() = runTest {
        val f = Fixture(); val repository = f.repository()
        repository.restoreSession()
        assertTrue(repository.ledgerSessionReady.first())
        f.createFailure = DomainFailure("projection.unavailable", 503, FailureCategory.RECOVERABLE)
        assertFailsWith<DomainFailure> { repository.session() }
        assertFalse(repository.ledgerSessionReady.first())
        f.createFailure = null
        repository.session()
        assertTrue(repository.ledgerSessionReady.first())
    }

    private suspend fun CashCreationRepository.submitCreation(mode: CashCreationMode) {
        val fields = if (mode == CashCreationMode.TRANSFER) mapOf(
            "from_account" to "零钱", "to_account" to "储蓄", "from_currency" to "CNY",
            "to_currency" to "CNY", "amount" to "1", "date" to "2026-11-19", "time" to "12:00",
        ) else mapOf(
            "account_name" to "零钱", "amount" to "-1", "currency" to "CNY",
            "occurred_at" to "2026-11-19T12:00:00Z", "record_type" to "consumption",
        )
        val ids = if (mode == CashCreationMode.TRANSFER) listOf("1", "2") else listOf("1")
        save(newCashRequest(mode, StructuredObject(fields.mapValues { StructuredText(it.value) }), "write", ids), "first", "first@example.test")
    }

    @Test fun transportFailureAllowsIndependentWritesAndRecoveryButBlocksReplacingPendingCreation() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository(); repository.restoreSession()
        var requests = 0
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get() = "first-token"
            override suspend fun set(value: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine {
            requests++; throw kotlinx.io.IOException("synthetic disconnected write")
        })
        try {
            val operations = repository.businessOperations(api)
            val journal = MemoryCreationJournal()
            val creation = KtorCashCreationRepository(operations) { journal }
            suspend fun resume() {
                val pending = checkNotNull(creation.pending("first", "first@example.test"))
                creation.save(pending, "first", "first@example.test")
            }
            val finance = KtorFinanceRepository(api, operations)
            assertEquals("result_unknown", assertFailsWith<DomainFailure> { creation.submitCreation(CashCreationMode.ORDINARY) }.code)
            assertEquals("network_unavailable", assertFailsWith<DomainFailure> { finance.classifyCashProjections(listOf("cash-entry:one"), 1, null) }.code)
            assertEquals(2, requests)
            assertEquals("operation_conflict", assertFailsWith<DomainFailure> { creation.submitCreation(CashCreationMode.TRANSFER) }.code)
            assertEquals(2, requests)
            assertEquals("result_unknown", assertFailsWith<DomainFailure> { resume() }.code)
            assertEquals(3, requests)
            val verified = repository.session()
            assertEquals(WorkspaceRole.ADMIN, verified.workspaces.single().role)
            assertEquals("result_unknown", assertFailsWith<DomainFailure> { resume() }.code)
            assertEquals(4, requests)
        } finally { api.close() }
    }

    @Test fun localProgramFailuresAndBusinessRejectionsDoNotCloseOnlineQualification() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository(); repository.restoreSession()
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get() = "first-token"
            override suspend fun set(value: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine { error("No HTTP expected") })
        try {
            for (failure in listOf(IllegalStateException("synthetic program failure"),
                kotlinx.io.IOException("synthetic local storage failure"),
                ApiFailure("permission_denied", 403), CancellationException("synthetic cancellation"))) {
                assertSame(failure, assertFailsWith<Throwable> { repository.businessOperations(api).run<Nothing> { _ -> throw failure } })
                assertTrue(repository.ledgerSessionReady.first())
            }
        } finally { api.close() }
    }

    @Test fun aLateTransportFailureKeepsTheReplacementPublication() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository(); repository.restoreSession()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
            override suspend fun get() = "first-token"
            override suspend fun set(value: String) = Unit
            override suspend fun clear() = Unit
        }, io.ktor.client.engine.mock.MockEngine {
            entered.complete(Unit); release.await(); throw kotlinx.io.IOException("synthetic late transport failure")
        })
        try {
            val oldWrite = async {
                val journal = MemoryCreationJournal()
                val creation = KtorCashCreationRepository(repository.businessOperations(api)) { journal }
                assertFailsWith<DomainFailure> { creation.submitCreation(CashCreationMode.ORDINARY) }
            }
            entered.await(); repository.restoreSession()
            release.complete(Unit); oldWrite.await()
            assertTrue(repository.ledgerSessionReady.first())
        } finally { release.complete(Unit); api.close() }
    }

    private val origin = "https://session-cache.example.test"
    private val firstUser = ledgerOfflinePrincipal("first@example.test")
    private val secondUser = ledgerOfflinePrincipal("second@example.test")
    private val firstScope = LedgerCacheScope(origin, firstUser, "first")
    private val secondScope = firstScope.copy(workspaceId = "second")
    private val secondUserScope = firstScope.copy(principal = secondUser)

    private class Locator : LedgerSessionLocatorStorage {
        var beforeWrite: (suspend () -> Unit)? = null
        private val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun compareAndSet(key: String, expected: String?, replacement: String): Boolean {
            beforeWrite?.invoke()
            if (values[key] != expected) return false
            values[key] = replacement
            return true
        }
    }

    private class Delegate(private val events: MutableList<String>) : SessionRepository {
        val calls = mutableListOf<String>()
        var logoutFailure: Throwable? = null
        var restoreFailure: Throwable? = null
        var sessionFailure: Throwable? = null
        var loginFailure: Throwable? = null
        var beforeSession: (suspend () -> Unit)? = null
        var afterLogout: (suspend () -> Unit)? = null
        var next = Session(User("first@example.test"), "first",
            listOf(Workspace("first", "First", WorkspaceRole.ADMIN)))

        override suspend fun hasStoredSessionToken() = true
        override suspend fun restoreSession(): Session { calls += "restore"; restoreFailure?.let { throw it }; return next }
        override suspend fun session(): Session {
            calls += "session"; beforeSession?.invoke(); sessionFailure?.let { throw it }; return next
        }
        override suspend fun login(email: String, password: String): Session {
            calls += "login"; loginFailure?.let { throw it }; return next.copy(user = User(email))
        }
        override suspend fun register(email: String, password: String) = next.copy(user = User(email)).also { calls += "register" }
        override suspend fun logout() { calls += "logout"; events += "logout"; logoutFailure?.let { throw it }; afterLogout?.invoke() }
        override suspend fun selectWorkspace(id: String) = next.also { calls += "select" }
        override suspend fun createWorkspace(name: String) = next.also { calls += "create" }
        override suspend fun invitationPreview(token: String) = InvitationPreview(InvitationWorkspace("x"), WorkspaceRole.VIEWER, true)
        override suspend fun acceptInvitation(token: String) = next.also { calls += "accept" }
        private var pairing = ImportPairing(true, 1)
        override suspend fun importPairing() = pairing
        override suspend fun saveImportPairing(value: ImportPairing) = value.copy(revision = value.revision + 1).also { pairing = it }
        override suspend fun workspaceDetails() = WorkspaceMembers(WorkspaceDetails("first", "First"), emptyList())
        override suspend fun updateWorkspace(name: String) = next.also { calls += "update" }
        override suspend fun deleteWorkspace(name: String) = next.also { calls += "delete" }
        override suspend fun invite(role: WorkspaceRole) = "token".also { calls += "invite" }
        override suspend fun members() = WorkspaceMembers(WorkspaceDetails("first", "First"), emptyList())
        override suspend fun updateMember(id: String, role: WorkspaceRole) { calls += "update-member" }
        override suspend fun removeMember(id: String) { calls += "remove-member" }
    }

    private class Erasures(private val events: MutableList<String>) {
        val created = mutableListOf<LedgerCacheScope>()
        val erased = mutableListOf<LedgerCacheScope>()
        val failures = mutableMapOf<LedgerCacheScope, Throwable>()
        var beforeErase: (suspend (LedgerCacheScope) -> Unit)? = null

        val factory: (LedgerCacheScope, LedgerSessionDirectory, LedgerSessionTicket) -> LedgerCacheErasure =
            { scope, directory, _ ->
                created += scope
                object : LedgerCacheErasure {
                    override suspend fun clear() {
                        beforeErase?.invoke(scope)
                        failures[scope]?.let { throw it }
                        directory.forget(scope)
                        erased += scope
                        events += "erase:${scope.workspaceId}"
                    }
                    override suspend fun close() {}
                }
            }
    }

    private class FakeLocal(
        var session: SessionDto,
        private val events: MutableList<String>,
        override val token: String? = "first-token",
    ) : LedgerSessionLocal {
        var beforeRestore: (suspend () -> Unit)? = null
        var beforeClose: (suspend () -> Unit)? = null
        var restoreFailure: Throwable? = null
        var closeFailures = 0
        var restores = 0
        var closes = 0

        override suspend fun restore(): SessionDto {
            restores++
            beforeRestore?.invoke()
            restoreFailure?.let { throw it }
            return session
        }

        override suspend fun close() {
            beforeClose?.invoke()
            closes++
            events += "local:close"
            if (closeFailures > 0) { closeFailures--; throw IllegalStateException("unconfirmed close") }
        }
    }

    private inner class HttpSession {
        val fixture = Fixture()
        val tokens = MemoryTokenStore("first-token")
        var reject = false
        var onLogout: suspend (String?) -> Unit = {}
        val api = FinanceApiClient({ origin }, tokens, io.ktor.client.engine.mock.MockEngine { request ->
            val headers = headersOf(HttpHeaders.ContentType, "application/json")
            if (request.method == HttpMethod.Options) return@MockEngine respond("{}", HttpStatusCode.NotFound, headers)
            when (request.url.encodedPath) {
                "/api/v1/auth/login", "/api/v1/auth/register" -> {
                    val user = fixture.local.session
                    if (reject) respond("""{"error":{"code":"invalid_credentials"}}""", HttpStatusCode.Unauthorized, headers)
                    else respond(Json.encodeToString(AuthResponseDto("new-token", user.user,
                        user.activeWorkspaceId, user.workspaces)), headers = headers)
                }
                "/api/v1/auth/logout" -> {
                    onLogout(request.headers[HttpHeaders.Authorization])
                    respond("""{"ok":true}""", headers = headers)
                }
                else -> error("Unexpected request")
            }
        })
        val remote = KtorSessionRepository(api)
        val repository = SessionCacheRepository(
            remote, origin,
            authenticate = { email, password, registering, owner, ticket ->
                if (registering) api.registerWithCredentials(email, password, owner, ticket)
                else api.loginWithCredentials(email, password, owner, ticket)
            },
            bindSession = remote::boundTo,
            captureCredentials = { api.captureCredentials() },
            clearRejectedToken = { api.clearTokenIfCurrent(it) },
            directory = { fixture.directory },
            createErasure = fixture.erasures.factory,
            openCache = { _, _, _ -> error("No cache probe expected") },
            createRestoration = { _, _, credentials ->
                FakeLocal(fixture.local.session, fixture.events, token = credentials.token)
            },
        )
    }

    @Test fun logoutPinsTheOriginalTokenBeforePreparingItsCacheCleanup() = runTest {
        val f = HttpSession()
        try {
            f.fixture.seedScopes()
            f.repository.restoreSession()
            var authorization: String? = null
            f.fixture.locator.beforeWrite = {
                f.fixture.locator.beforeWrite = null
                f.api.writeToken("new-token")
            }
            f.onLogout = { authorization = it }
            f.repository.logout()
            assertEquals("Bearer first-token", authorization)
            assertEquals("new-token", f.tokens.value)
        } finally { f.api.close() }
    }

    @Test fun rejectedAuthenticationPreservesTheStoredTokenAndCache() = runTest {
        for (registering in listOf(false, true)) {
            val f = HttpSession()
            try {
                f.fixture.seedScopes()
                f.repository.restoreSession()
                f.reject = true
                val failure = assertFailsWith<DomainFailure> {
                    if (registering) f.repository.register("first@example.test", "wrong")
                    else f.repository.login("first@example.test", "wrong")
                }
                assertEquals(401, failure.status)
                assertEquals("first-token", f.tokens.value)
                assertNull(assertIs<ApiFailure>(failure.cause).rejectedToken)
                assertTrue(f.fixture.erasures.erased.isEmpty())
            } finally { f.api.close() }
        }
    }

    @Test fun anOlderLogoutCannotCloseOrEraseANewLoginPublishedDuringItsHttpRequest() = runTest {
        val f = HttpSession()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            f.fixture.seedScopes()
            f.repository.restoreSession()
            f.onLogout = { entered.complete(Unit); release.await() }
            val signingOut = async { runCatching { f.repository.logout() } }
            entered.await()
            f.repository.login("first@example.test", "synthetic")
            release.complete(Unit)
            assertEquals("sign_out_incomplete", assertIs<DomainFailure>(signingOut.await().exceptionOrNull()).code)
            assertEquals("new-token", f.tokens.value)
            assertTrue(f.repository.ledgerSessionReady.first())
            f.repository.businessOperations(f.api).run { assertEquals("new-token", it.boundCredentials?.token) }
            assertTrue(f.fixture.erasures.erased.isEmpty())
        } finally { release.complete(Unit); f.api.close() }
    }

    private inner class Fixture {
        val events = mutableListOf<String>()
        val delegate = Delegate(events)
        val locator = Locator()
        val directory = LedgerSessionDirectory(locator)
        val erasures = Erasures(events)
        val bindings = mutableMapOf<LedgerCacheScope, String>()
        var probes = 0
        var createFailure: Throwable? = null
        val local = FakeLocal(
            SessionDto(UserDto("first@example.test"), "first",
                listOf(WorkspaceDto("first", "First", Role.ADMIN))),
            events,
        )

        suspend fun seedScopes() {
            val ticket = directory.begin(origin)
            listOf(firstScope, secondScope, secondUserScope).forEach { directory.register(ticket, it) }
            bindings[firstScope] = "first-token"
            bindings[secondScope] = "first-token"
            bindings[secondUserScope] = "second-token"
        }

        fun repository(bind: ((ApiCredentialSnapshot) -> SessionRepository)? = null) = SessionCacheRepository(
            delegate = delegate,
            apiOrigin = origin,
            captureCredentials = { ApiCredentialSnapshot("first-token", origin) },
            clearRejectedToken = {},
            createRestoration = { _, _, _ -> createFailure?.let { throw it } ?: local },
            authenticate = { email, password, registering, _, _ ->
                val session = if (registering) delegate.register(email, password) else delegate.login(email, password)
                val dto = SessionDto(UserDto(session.user.email), session.activeWorkspaceId,
                    session.workspaces.map { WorkspaceDto(it.id, it.name, it.role.toData()) })
                local.session = dto
                AuthenticatedApiSession(dto, ApiCredentialSnapshot("first-token", origin))
            },
            bindSession = bind ?: { delegate },
            directory = { directory },
            createErasure = erasures.factory,
            openCache = { scope, owner, ticket ->
                probes++
                object : LedgerStorage {
                    val erasure by lazy { erasures.factory(scope, owner, ticket) }
                    override suspend fun clear(scope: LedgerCacheScope) = erasure.clear()
                    override suspend fun close() {}
                    override suspend fun registerSession(token: String) = error("Read-only probe")
                    override suspend fun clearTokenRecords(token: String) {}
                    override suspend fun canEraseScopeForToken(scope: LedgerCacheScope, token: String) =
                        bindings[scope] == token
                }
            },
        )
    }

    @Test fun cancellationAfterLogoutHttpKeepsDetachedResourcesOwnedUntilTheyCanClose() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        f.erasures.failures[secondUserScope] = IllegalStateException("synthetic retained token eviction")
        f.delegate.sessionFailure = unauthorized("second-token")
        assertFailsWith<DomainFailure> { repository.session() }
        f.delegate.sessionFailure = null
        repository.restoreSession()
        val closes = f.local.closes
        f.delegate.afterLogout = { currentCoroutineContext().cancel() }
        val signingOut = launch { repository.logout() }
        signingOut.join()
        assertTrue(signingOut.isCancelled)
        f.delegate.afterLogout = null
        repository.restoreSession()
        assertTrue(f.local.closes > closes, "the detached original resource must close before a replacement is opened")
    }

    @Test fun logoutRevokesTheTokenBeforeClearingEveryScopeOfTheLastVerifiedUser() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        f.delegate.calls.clear(); f.events.clear()
        repository.logout()
        assertEquals(listOf("logout", "local:close", "erase:first", "erase:second"), f.events)
        assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
        assertEquals(listOf("logout"), f.delegate.calls)
        assertEquals(listOf(secondUserScope), f.directory.scopes(origin))
        repository.logout()
        assertEquals(listOf(firstScope, secondScope), f.erasures.created)
        assertEquals(listOf("logout", "local:close", "erase:first", "erase:second", "logout"), f.events)
    }

    @Test fun logoutWithoutAVerifiedIdentityOnlyRevokesTheTokenAndDeletesNothing() = runTest {
        val f = Fixture(); f.seedScopes()
        f.repository().logout()
        assertTrue(f.erasures.created.isEmpty())
        assertEquals(3, f.directory.scopes(origin).size)
        assertEquals(listOf("logout"), f.delegate.calls)
    }

    @Test fun restoreMapsNetworkFailureAfterCleanupAndPropagatesCancellation() = runTest {
        val f = Fixture()
        val repository = f.repository()
        f.local.restoreFailure = FinanceTransportFailure(kotlinx.io.IOException("synthetic"))
        assertEquals("network_unavailable", assertFailsWith<DomainFailure> { repository.restoreSession() }.code)
        assertEquals(1, f.local.closes)
        f.local.restoreFailure = CancellationException("cancelled")
        assertSame(f.local.restoreFailure, assertFailsWith<CancellationException> { repository.restoreSession() })
        assertEquals(2, f.local.closes)
    }

    @Test fun aFailedRestoreRecordsNoIdentityAndCannotAuthorizeDeletion() = runTest {
        val f = Fixture(); f.seedScopes()
        f.local.restoreFailure = IllegalStateException("offline")
        val repository = f.repository()
        assertSame(f.local.restoreFailure, assertFailsWith<DomainFailure> { repository.restoreSession() }.cause)
        assertEquals(1, f.local.closes)
        assertFalse(repository.ledgerSessionReady.first())
        repository.logout()
        assertTrue(f.erasures.created.isEmpty())
        assertEquals(3, f.directory.scopes(origin).size)
    }

    @Test fun aFailedErasureStillRevokesTheTokenAndResumesTheOriginalTargets() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        f.erasures.failures[secondScope] = IllegalStateException("blocked")
        val thrown = assertFailsWith<DomainFailure> { repository.logout() }
        assertEquals("sign_out_incomplete", thrown.code)
        assertEquals(listOf("login", "logout"), f.delegate.calls)
        assertEquals(listOf(firstScope), f.erasures.erased)
        f.erasures.failures.clear()
        repository.logout()
        assertEquals(listOf(firstScope, secondScope), f.erasures.created)
        assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
        assertEquals(listOf(secondUserScope), f.directory.scopes(origin))
        assertEquals(listOf("login", "logout", "logout"), f.delegate.calls)
    }

    @Test fun aRetryAfterAnotherOperationAdvancedTheDirectoryStartsAFreshCleanup() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        f.erasures.failures[secondScope] = IllegalStateException("blocked")
        assertFailsWith<DomainFailure> { repository.logout() }
        f.directory.begin(origin) // A later login or restore advanced the generation.
        f.erasures.failures.clear()
        repository.logout()
        assertEquals(listOf(secondScope), f.erasures.created.drop(2))
        assertEquals(listOf(secondScope), f.erasures.erased.drop(1))
        assertEquals(listOf(secondUserScope), f.directory.scopes(origin))
    }

    @Test fun aConcurrentOperationDuringCleanupAbortsDeletionAndReportsIncomplete() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        val later = firstScope.copy(workspaceId = "later")
        f.erasures.beforeErase = { scope ->
            if (scope == firstScope) {
                f.directory.register(f.directory.begin(origin), later)
                f.erasures.beforeErase = null
            }
        }
        val thrown = assertFailsWith<DomainFailure> { repository.logout() }
        assertEquals("sign_out_incomplete", thrown.code)
        assertTrue(thrown.cause is CancellationException)
        assertEquals(listOf(firstScope), f.erasures.erased)
        assertEquals(listOf(secondScope, secondUserScope, later), f.directory.scopes(origin))
    }

        @Test fun loggingInAsAnotherUserReplacesWhichScopesSignOutClears() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        repository.login("second@example.test", "password")
        repository.logout()
        assertEquals(listOf(secondUserScope), f.erasures.erased)
        assertEquals(listOf(firstScope, secondScope), f.directory.scopes(origin))
    }

    @Test fun aLoginThatCompletesDuringCleanupKeepsTheNewIdentity() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.erasures.beforeErase = { if (it == firstScope) { entered.complete(Unit); release.await() } }
        val signingOut = async { runCatching { repository.logout() } }
        entered.await()
        repository.login("second@example.test", "password")
        release.complete(Unit)
        assertEquals("sign_out_incomplete", assertIs<DomainFailure>(signingOut.await().exceptionOrNull()).code)
        // The newer directory operation fences the old cleanup; the new login remains tracked.
        f.erasures.beforeErase = null
        f.erasures.erased.clear()
        repository.logout()
        assertEquals(listOf(secondUserScope), f.erasures.erased)
    }

    private fun unauthorized(rejectedToken: String? = "first-token"): DomainFailure =
        DomainFailure("authentication_required", 401, FailureCategory.RECOVERABLE,
            cause = ApiFailure("authentication_required", 401).also { it.rejectedToken = rejectedToken })

    @Test fun aServerRejectionClearsScopesBoundToThatTokenWithoutAVerifiedIdentity() = runTest {
        val f = Fixture(); f.seedScopes()
        f.delegate.sessionFailure = unauthorized()
        assertFailsWith<DomainFailure> { f.repository().session() }
        assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
        assertEquals(listOf(secondUserScope), f.directory.scopes(origin))
        assertEquals(3, f.probes)
    }

    @Test fun aRejectionAfterANewLoginKeepsTheNewScopes() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        val fresh = firstScope.copy(workspaceId = "fresh")
        f.delegate.beforeSession = {
            f.directory.register(f.directory.begin(origin), fresh)
            f.bindings[fresh] = "second-token"
        }
        f.delegate.sessionFailure = unauthorized("first-token")
        assertFailsWith<DomainFailure> { repository.session() }
        assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
        assertEquals(listOf(secondUserScope, fresh), f.directory.scopes(origin))
    }

    @Test fun aNetworkFailureKeepsTokenBoundScopes() = runTest {
        val f = Fixture(); f.seedScopes()
        f.delegate.sessionFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        assertFailsWith<DomainFailure> { f.repository().session() }
        assertTrue(f.erasures.created.isEmpty()); assertEquals(3, f.directory.scopes(origin).size)
        assertEquals(0, f.probes)
    }

    @Test fun aLocalUnauthorizedFailureWithoutARejectedTokenDeletesNothing() = runTest {
        val f = Fixture(); f.seedScopes()
        f.delegate.sessionFailure = unauthorized(rejectedToken = null)
        assertFailsWith<DomainFailure> { f.repository().session() }
        assertTrue(f.erasures.created.isEmpty()); assertEquals(3, f.directory.scopes(origin).size)
    }

    @Test fun invalidCredentialsDuringLoginDoNotEvictScopes() = runTest {
        val f = Fixture(); f.seedScopes()
        f.delegate.loginFailure = unauthorized()
        assertFailsWith<DomainFailure> { f.repository().login("first@example.test", "wrong") }
        assertTrue(f.erasures.created.isEmpty()); assertEquals(3, f.directory.scopes(origin).size)
        assertEquals(0, f.probes)
    }

    @Test fun aFailedEvictionKeepsTheAuthenticationFailureAndRetriesLater() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        f.delegate.sessionFailure = unauthorized()
        f.erasures.failures[secondScope] = IllegalStateException("blocked")
        val thrown = assertFailsWith<DomainFailure> { repository.session() }
        assertEquals(401, thrown.status)
        assertEquals(listOf(firstScope), f.erasures.erased)
        f.erasures.failures.clear()
        assertFailsWith<DomainFailure> { repository.session() }
        assertEquals(listOf(firstScope, secondScope), f.erasures.created)
        assertEquals(listOf(secondScope), f.erasures.erased.drop(1))
        assertEquals(listOf(secondUserScope), f.directory.scopes(origin))
    }

    @Test fun theTokenFailureIsReportedWithTheCleanupFailureRetained() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.login("first@example.test", "password")
        val tokenFailure = IllegalStateException("remote sign-out failed")
        f.delegate.logoutFailure = tokenFailure
        f.erasures.failures[secondScope] = IllegalStateException("blocked")
        val thrown = assertFailsWith<DomainFailure> { repository.logout() }
        assertEquals("sign_out_incomplete", thrown.code)
        val paired = thrown.cause as SessionSignOutFailure
        assertSame(tokenFailure, paired.tokenFailure)
        assertEquals("sign_out_incomplete", (paired.cacheFailure as DomainFailure).code)
        assertEquals(listOf(firstScope), f.erasures.erased)
    }

    @Test fun aSecondRestoreClosesThePreviousSessionResource() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        repository.restoreSession()
        assertEquals(2, f.local.restores)
        assertTrue(f.events.count { it == "local:close" } >= 1)
    }

    @Test fun loginDetachesAndClosesTheSessionResourceBeforeUsingTheNewToken() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.events.clear()
        repository.login("second@example.test", "password")
        assertTrue(repository.ledgerSessionReady.first())
        assertEquals(listOf("local:close"), f.events)
    }

    @Test fun logoutClosesTheSessionResourceBeforeErasingScopes() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.events.clear()
        repository.logout()
        assertEquals(listOf("logout", "local:close", "erase:first", "erase:second"), f.events)
    }

    @Test fun anUnauthorizedSessionReadClosesTheSessionResourceBeforeEviction() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.delegate.sessionFailure = unauthorized("first-token")
        f.events.clear()
        assertFailsWith<DomainFailure> { repository.session() }
        assertEquals("local:close", f.events.first())
        assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
    }

    @Test fun aFailedLocalCloseIsRetainedAndRetriedByTheNextDetach() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.local.closeFailures = 2
        repository.login("second@example.test", "password")
        assertTrue(repository.ledgerSessionReady.first())
        repository.login("second@example.test", "password")
        assertEquals(4, f.local.closes)
    }

    @Test fun aLateRejectionForAnotherTokenKeepsTheActiveReader() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.delegate.sessionFailure = unauthorized("second-token")
        f.events.clear()
        assertFailsWith<DomainFailure> { repository.session() }
        assertTrue("local:close" !in f.events)
        assertTrue(repository.ledgerSessionReady.first())
    }

    @Test fun aRestoreSupersededByLogoutPublishesNothing() = runTest {
        val f = Fixture(); f.seedScopes()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.local.beforeRestore = { entered.complete(Unit); release.await() }
        val repository = f.repository()
        val restoring = async { runCatching { repository.restoreSession() } }
        entered.await()
        repository.logout()
        release.complete(Unit)
        val thrown = assertIs<DomainFailure>(restoring.await().exceptionOrNull())
        assertEquals("session_superseded", thrown.code)
        assertFalse(repository.ledgerSessionReady.first())
    }

    @Test fun aSuccessfulSessionReadReplacesThePreviousSession() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.events.clear()
        repository.session()
        assertEquals(listOf("local:close"), f.events)
        assertTrue(repository.ledgerSessionReady.first())
    }

    @Test fun aFailedSessionReadKeepsTheCurrentSession() = runTest {
        val f = Fixture(); f.seedScopes()
        val repository = f.repository()
        repository.restoreSession()
        f.delegate.sessionFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        assertFailsWith<DomainFailure> { repository.session() }
        assertTrue(repository.ledgerSessionReady.first())
    }

    @Test fun capturedBusinessResultsCannotPublishAfterAnEqualNewSessionPublication() = runTest {
        for (write in listOf(false, true)) {
            val f = Fixture(); f.seedScopes()
            val repository = f.repository(); repository.restoreSession()
            val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
                override suspend fun get() = "later-global-token"
                override suspend fun set(value: String) = Unit
                override suspend fun clear() = Unit
            }, io.ktor.client.engine.mock.MockEngine { error("No HTTP in this publication fence test") })
            try {
                val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
                val reading = async { assertFailsWith<CancellationException> {
                    repository.businessOperations(api).run(write = write) { fixed ->
                        assertEquals("first-token", fixed.boundCredentials?.token)
                        assertEquals("first", fixed.expectedWorkspace)
                        assertSame(api.credentialMutex, fixed.credentialMutex)
                        entered.complete(Unit); release.await()
                        "late original result"
                    }
                } }
                entered.await(); repository.restoreSession(); release.complete(Unit); reading.await()
                assertTrue(repository.ledgerSessionReady.first())
            } finally { api.close() }
        }
    }

    @Test fun aRealBusinessHttpResultKeepsOriginalCredentialsAndCannotPublishIntoAnotherWorkspace() = runTest {
        for (write in listOf(false, true)) {
            val f = Fixture(); f.seedScopes()
            val repository = f.repository(); repository.restoreSession()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var storedToken = "first-token"
            val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
                override suspend fun get() = storedToken
                override suspend fun set(value: String) = Unit
                override suspend fun clear() = Unit
            }, io.ktor.client.engine.mock.MockEngine { request ->
                assertEquals("Bearer first-token", request.headers[io.ktor.http.HttpHeaders.Authorization])
                assertEquals("first", request.headers["X-FT-Workspace-ID"])
                entered.complete(Unit); release.await()
                respond("{}", headers = io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"))
            })
            try {
                val reading = async { assertFailsWith<CancellationException> {
                    repository.businessOperations(api).run(write = write) { fixed ->
                        val result = fixed.request<kotlinx.serialization.json.JsonObject>(
                            if (write) io.ktor.http.HttpMethod.Post else io.ktor.http.HttpMethod.Get, "/original")
                        result
                    }
                } }
                entered.await()
                storedToken = "later-token"
                f.local.session = f.local.session.copy(activeWorkspaceId = "second", workspaces = listOf(WorkspaceDto("second", "Second", Role.ADMIN)))
                repository.restoreSession(); release.complete(Unit); reading.await()
            } finally { api.close() }
        }
    }

    @Test fun lateAccountRejectionCannotClearAReissuedSessionWithTheSameToken() = runTest {
        for (late in listOf(true, false)) {
            val f = Fixture()
            f.seedScopes()
            val repository = f.repository()
            val session = checkNotNull(repository.restoreSession())
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var cleared = false
            val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
                override suspend fun get() = "first-token"
                override suspend fun set(value: String) = Unit
                override suspend fun clear() { cleared = true }
            }, io.ktor.client.engine.mock.MockEngine {
                entered.complete(Unit)
                release.await()
                respond("""{"error":{"code":"authentication_required"}}""", io.ktor.http.HttpStatusCode.Unauthorized)
            })
            try {
                val accounts = com.finance.tracker.data.OnlineAccountRepository(TaskRepository(), repository.accountOperations(api, session))
                val action = async { runCatching { accounts.account("1") }.exceptionOrNull() }
                entered.await()
                if (late) repository.restoreSession()
                release.complete(Unit)
                val failure = action.await()
                if (late) {
                    assertTrue(failure is CancellationException)
                    assertFalse(cleared)
                    assertTrue(repository.ledgerSessionReady.first())
                    assertTrue(f.erasures.erased.isEmpty())
                } else {
                    assertFalse(repository.ledgerSessionReady.first())
                    assertEquals(listOf(firstScope, secondScope), f.erasures.erased)
                }
            } finally { api.close() }
        }
    }

    @Test fun businessRejectionsReuseExactTokenCleanupAndSyntheticRejectionsDoNotErase() = runTest {
        for (token in listOf("first-token", null)) {
            val f = Fixture(); f.seedScopes()
            val repository = f.repository(); repository.restoreSession()
            val api = FinanceApiClient({ origin }, object : com.finance.tracker.core.TokenStore {
                override suspend fun get() = "first-token"
                override suspend fun set(value: String) = Unit
                override suspend fun clear() = Unit
            }, io.ktor.client.engine.mock.MockEngine { error("No HTTP in cleanup identity test") })
            try {
                val failure = ApiFailure("authentication_required", 401).also { it.rejectedToken = token }
                assertSame(failure, assertFailsWith<ApiFailure> { repository.businessOperations(api).run<Nothing> { _ -> throw failure } })
                assertEquals(if (token == null) emptyList() else listOf(firstScope, secondScope), f.erasures.erased)
                if (token == null) assertTrue(repository.ledgerSessionReady.first()) else assertFalse(repository.ledgerSessionReady.first())
            } finally { api.close() }
        }
    }

}
