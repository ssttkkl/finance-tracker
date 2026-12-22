package com.finance.tracker

import com.finance.tracker.app.*
import com.finance.tracker.core.*
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.toByteArray
import androidx.paging.PagingSource
import kotlinx.serialization.json.Json
import com.finance.tracker.business.contracts.CashPageRequestDto
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest

class FinanceApiClientTest {
    private val onlinePage = """{"items":[],"projection_version":7,"page_size":20,"filters":{},
        "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
        "monthly_summaries":[],"pending_item_count":0,"month_positions":[],"start_index":0,
        "items_before":0,"items_after":0,"total_count":0,"snapshot":"first"}"""

    @Test fun onlineRecordRequiresConsistentTransactionAndRevision() = runTest {
        val id = "9007199254740993"
        var version = 3
        var state = "posted"
        val valid = """{"entry_id":"1","revision":2,"fields":{"note":"","category_id":null,"counterparty":"手工",
            "counterparty_account":"","counterparty_account_attrs":[]},"manual_fields":["note","counterparty"],
            "editable_fields":[],"supports_transfer_edit":false,"original_note":"原文","original_note_token":"token"}"""
        var entry = valid
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), MockEngine { request ->
            assertEquals("/api/v1/cash-ledger/record", request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
            respondJson("""{"entry":$entry,"transaction_id":"$id","row_revision":$version,"record_origin":"manual",
                "state":"$state","confirmation_status":"confirmed","fields":{"note":"原文","counterparty":"",
                "counterparty_account":"","source_payload":null,"occurred_at":null,"amount":"-5","currency":"CNY"},
                "editable_fields":[],"issues":[],"relations":[],"component_choices":[],"projection_ref":{
                "transaction_id":"$id","projection_version":3,"projection_id":"cash-entry:1","attention_count":0}}""")
        })
        try {
            val maintenance = KtorCashMaintenanceRepository(api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w"))
            val record = maintenance.record(id)
            assertEquals(id, record.transactionId)
            assertEquals(StructuredText(""), record.entry?.fields?.fields?.get("note"))
            assertEquals(StructuredText("手工"), record.entry?.fields?.fields?.get("counterparty"))
            for (bad in listOf("null", valid.replace("note", "missing"), valid.replace("category_id", "typo"),
                valid.replaceFirst("[]", "[2]"), valid.replace("\"手工\"", "true"))) {
                entry = bad
                assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.record(id) }.code)
            }
            entry = valid
            assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.record("7") }.code)
            state = "draft"
            assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.record(id) }.code)
            state = "posted"
            version = 0
            assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.record(id) }.code)
        } finally { api.close() }
    }

    @Test fun onlineSourcesPreserveOriginalValuesAndRejectMixedVersions() = runTest {
        val projection = """{"projection_id":"cash-entry:test","occurred_at":"2023-06-30T16:00:00+00:00","account":{"id":1,"name":"零钱","type":"cash","active":true,"currencies":null},"counterparty":"","category":null,"note":"门店","amount":"-28","currency":"CNY","economic_type":"expense","business_label":null,"composition":[],"member_count":1,"accepted_relation_summary":[],"source_type":null,"source_types":[],"record_id":"","visible":true,"hidden_reason":null,"transfer":null,"state":"posted","statistics_eligible":true,"attention_count":0,"confirmation_status":"confirmed","projection_version":9,"entry_id":"bf1c6c25-5784-49ba-84fd-6ada751d0ed3","transaction_id":"9007199254740993","record_type":"consumption","record_subtype":"not_applicable","attention_codes":[],"component_accounts":[]}"""
        val original = """{"note":"原始","counterparty":"","counterparty_account":"","occurred_at":null,
            "source_payload":{"order":"A"},"amount":"-28","currency":"CNY"}"""
        var fields = original
        var version = 9
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), MockEngine { request ->
            assertEquals("/api/v1/cash-ledger/sources", request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
            respondJson("""{"projection_version":$version,"projection":$projection,"members":[{"id":"9007199254740993","row_revision":1,
                "fields":$fields,
                "account_name":"零钱","components":[{"id":"9007199254740995","amount":"-28","currency":"CNY","account_name":"零钱","account":null,"label":""}],"relations":[]}]}""")
        })
        try {
            val maintenance = KtorCashMaintenanceRepository(api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w"))
            val source = maintenance.sources("cash-entry:test")
            assertEquals("门店", source.projection.note)
            assertEquals("原始", source.members.single().note)
            assertEquals("9007199254740993", source.members.single().transactionId)
            assertEquals("9007199254740995", source.members.single().components.single().componentId)
            assertTrue(source.members.single().sourcePayload != null)
            for (invalid in listOf(original.replace("source_payload","missing"), original.replace("{\"order\":\"A\"}", "[]"),
                original.replace("\"-28\"", "28"), original.replace("\"原始\"", "false"))) {
                fields = invalid
                assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.sources("cash-entry:test") }.code)
            }
            fields = original.replace("{\"order\":\"A\"}", "null")
            assertNull(maintenance.sources("cash-entry:test").members.single().sourcePayload)
            version++
            assertEquals("protocol_error", assertFailsWith<DomainFailure> { maintenance.sources("cash-entry:test") }.code)
        } finally { api.close() }
    }

    @Test fun onlineGroupPreservesMemberIdsRevisionsAndStatus() = runTest {
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), MockEngine { request ->
            assertEquals("/api/v1/cash-ledger/members", request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
            assertEquals("""{"projection_id":"cash-entry:refund"}""", request.body.toByteArray().decodeToString())
            respondJson("""{"projection_version":9,"members":[{"transaction_id":"9007199254740993",
                "row_revision":9007199254740995,"confirmation_status":"pending"}]}""")
        })
        try {
            val maintenance = KtorCashMaintenanceRepository(api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w"))
            val group = maintenance.currentGroup("cash-entry:refund")
            assertEquals(9L, group.projectionVersion)
            assertEquals(CashCurrentMember("9007199254740993", 9007199254740995L, "pending"), group.members.single())
        } finally { api.close() }
    }

    @Test fun onlineVersionIsAnExactIntegerAndUsesTheBoundWorkspace() = runTest {
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), MockEngine { request ->
            assertEquals("/api/v1/ledger/version", request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
            respondJson("""{"ledger_seq":9007199254740993,"rules_version":1}""")
        })
        try {
            val finance = KtorFinanceRepository(api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w"))
            assertEquals(9007199254740993L, finance.ledgerVersion())
        } finally { api.close() }
    }

    @Test fun pendingImportKeepsReceiptAcrossIndexedReads() = runTest {
        val requests = mutableListOf<CashPageRequestDto>()
        val engine = MockEngine { request ->
            requests += Json.decodeFromString<CashPageRequestDto>(request.body.toByteArray().decodeToString())
            if (requests.size == 2) respond("""{"error":{"code":"read_snapshot_changed"}}""", HttpStatusCode.Conflict)
            else respondJson(onlinePage.replace("{}", """{"import_receipt_id":"receipt","confirmation_status":"pending"}""")
                .replace("\"pending_item_count\"", """ "pending_relation_count":0,"pending_item_count" """))
        }
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), engine)
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w")
            val filters = CashFilters(importReceiptId = "receipt", confirmationStatus = "pending", hideZeroAmount = false)
            val source = CashProjectionPagingSource(KtorFinanceRepository(fixed), filters,
                onSnapshotInvalidated = {}) { _, _ -> }
            assertTrue(source.load(PagingSource.LoadParams.Refresh<Int>(null, 20, true)) is PagingSource.LoadResult.Page)
            assertTrue(source.load(PagingSource.LoadParams.Append(20, 20, true)) is PagingSource.LoadResult.Invalid)
            assertEquals(listOf(null, "first"), requests.map { it.expectedSnapshot })
            assertTrue(requests.all { it.filters.importReceiptId == "receipt" && it.filters.importTransactionIds == null })
        } finally { api.close() }
    }

    @Test fun indexedReadsBindWorkspaceAndReuseOnlyThisPagingSourceSnapshot() = runTest {
        val requests = mutableListOf<CashPageRequestDto>()
        val engine = MockEngine { request ->
            assertEquals("/api/v1/cash-ledger/page", request.url.encodedPath)
            assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
            assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
            requests += Json.decodeFromString<CashPageRequestDto>(request.body.toByteArray().decodeToString())
            if (requests.size == 2) {
                respond("""{"error":{"code":"read_snapshot_changed"}}""", HttpStatusCode.Conflict)
            } else respondJson(onlinePage)
        }
        val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), engine)
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w")
            val finance = KtorFinanceRepository(fixed)
            var invalidated = false
            var loaded = 0
            fun source() = CashProjectionPagingSource(finance, CashFilters(amountMin = "0.000000000000000001"),
                onSnapshotInvalidated = { invalidated = true }) { _, _ -> loaded++ }
            val paging = source()
            val refresh = PagingSource.LoadParams.Refresh<Int>(null, 20, true)
            assertTrue(paging.load(refresh) is PagingSource.LoadResult.Page)
            assertTrue(paging.load(PagingSource.LoadParams.Append(20, 20, true)) is PagingSource.LoadResult.Invalid)
            assertTrue(invalidated)
            assertTrue(source().load(refresh) is PagingSource.LoadResult.Page)
            assertEquals(2, loaded)
            assertEquals(listOf(null, "first", null), requests.map { it.expectedSnapshot })
            assertEquals(listOf(0, 20, 0), requests.map { it.startIndex })
            assertTrue(requests.all { it.filters.amountMin == "0.000000000000000001" && it.timezone.isNotBlank() })
        } finally { api.close() }
    }

    @Test fun latePageRejectionsCannotInvalidateNewWorkspaceOrClearItsToken() = runTest {
        for (status in listOf(401, 409, 200, 0)) {
            var current = true
            val store = MemoryTokenStore("token")
            val api = FinanceApiClient({ "https://test.invalid" }, store, MockEngine {
                current = false
                if (status == 0) throw io.ktor.utils.io.errors.IOException("lost")
                respond("""{"error":{"code":"read_snapshot_changed"}}""", HttpStatusCode.fromValue(status))
            })
            try {
                val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "old") {
                    if (!current) throw kotlinx.coroutines.CancellationException("changed")
                }
                val source = CashProjectionPagingSource(KtorFinanceRepository(fixed), CashFilters(),
                    onSnapshotInvalidated = { error("stale invalidation") },
                    onFirstPageError = { error("stale error") }) { _, _ -> error("stale page") }
                assertFailsWith<kotlinx.coroutines.CancellationException> {
                    source.load(PagingSource.LoadParams.Refresh(null, 20, true))
                }
                assertEquals("token", store.value)
            } finally { api.close() }
        }
    }

    @Test fun currentPageRejectionStillClearsUnauthorizedToken() = runTest {
        val store = MemoryTokenStore("token")
        val api = FinanceApiClient({ "https://test.invalid" }, store, MockEngine {
            respond("{}", HttpStatusCode.Unauthorized)
        })
        try {
            val bound = api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w")
            assertEquals(401, assertFailsWith<DomainFailure> {
                KtorFinanceRepository(bound).fetchCashPage(CashFilters(), startIndex = 0)
            }.status)
            assertNull(store.value)
        } finally { api.close() }
    }

    @Test fun lateCashPageAndNetworkFailureAreDistinct() = runTest {
        val store = MemoryTokenStore("token")
        var calls = 0
        val api = FinanceApiClient({ "https://test.invalid" }, store, MockEngine {
            if (++calls == 1) throw io.ktor.utils.io.errors.IOException("unreachable")
            store.set("changed")
            respondJson(onlinePage)
        })
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://test.invalid"), "w")
            val finance = KtorFinanceRepository(fixed)
            assertEquals("network_unavailable", assertFailsWith<DomainFailure> {
                finance.fetchCashPage(CashFilters(), startIndex = 0)
            }.code)
            assertFailsWith<kotlinx.coroutines.CancellationException> {
                finance.fetchCashPage(CashFilters(), startIndex = 0)
            }
            assertEquals(2, calls)
        } finally { api.close() }
    }

    @Test fun aBoundClientKeepsItsIdentityAndSharesTransportOwnershipAndCredentialLock() = runTest {
        val calls = mutableListOf<HttpRequestData>()
        val store = MemoryTokenStore("later-token")
        val api = FinanceApiClient({ "https://later.example.test" }, store, MockEngine { request ->
            calls += request
            respondJson("{}")
        })
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("original-token", "https://original.example.test"), "original-workspace")
            kotlin.test.assertSame(api.httpClient, fixed.httpClient)
            kotlin.test.assertSame(api.credentialMutex, fixed.credentialMutex)
            fixed.close()
            fixed.request<kotlinx.serialization.json.JsonObject>(io.ktor.http.HttpMethod.Post, "/bound")
            assertEquals("original.example.test", calls.last().url.host)
            assertEquals("Bearer original-token", calls.last().headers[HttpHeaders.Authorization])
            assertEquals(listOf("original-workspace"), calls.last().headers.getAll("X-FT-Workspace-ID"))
            assertFailsWith<IllegalStateException> {
                fixed.request<kotlinx.serialization.json.JsonObject>(io.ktor.http.HttpMethod.Post, "/invalid",
                    extraHeaders = mapOf("x-ft-workspace-id" to "later"))
            }
            api.request<kotlinx.serialization.json.JsonObject>(io.ktor.http.HttpMethod.Get, "/unbound")
            assertEquals("Bearer later-token", calls.last().headers[HttpHeaders.Authorization])
            assertNull(calls.last().headers["X-FT-Workspace-ID"])
            assertEquals(2, calls.size)
        } finally { api.close() }
    }

    @Test
    fun loginUsesExistingEndpointStoresNewTokenAndReturnsSession() = runTest {
        val store = MemoryTokenStore("old-token")
        var request: HttpRequestData? = null
        val engine = MockEngine { call ->
            request = call
            respondJson("""
                {"token":"new-token","user":{"id":"user-1","email":"owner@example.com"},"active_workspace_id":"w-1","workspaces":[{"id":"w-1","name":"账本","role":"admin"}]}
            """.trimIndent())
        }
        val client = FinanceApiClient({ "https://api.example.com" }, store, engine)

        val session = client.login("owner@example.com", "a-very-long-password")

        assertEquals("/api/v1/auth/login", request?.url?.encodedPath)
        assertEquals("Bearer old-token", request?.headers?.get(HttpHeaders.Authorization))
        assertEquals("new-token", store.value)
        assertEquals("w-1", session.activeWorkspaceId)
        assertEquals(Role.ADMIN, session.workspaces.single().role)
        client.close()
    }

    @Test
    fun incompleteLoginDoesNotReplaceThePreviousToken() = runTest {
        val payloads = listOf(
            """{"token":"new-token","user":{"email":"owner@example.com"},"workspaces":[]}""",
            """{"token":"new-token","user":{"id":"u1","email":"owner@example.com"}}""",
        )
        for (payload in payloads) {
            val store = MemoryTokenStore("old-token")
            val client = FinanceApiClient({ "https://api.example.com" }, store, MockEngine { respondJson(payload) })
            try {
                assertFailsWith<ApiFailure> { client.login("owner@example.com", "a-very-long-password") }
                assertEquals("old-token", store.value)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun invitationErrorsFromKtorKeepStatusAndRequireANewLink() = runTest {
        for ((status, wire, code) in listOf(
            Triple(HttpStatusCode.Conflict, "invitation_already_accepted", "invitation_already_used"),
            Triple(HttpStatusCode.NotFound, "invitation_not_found", "invitation_invalid"),
            Triple(HttpStatusCode.Gone, "invitation_expired", "invitation_expired"),
            Triple(HttpStatusCode.Conflict, "workspace_conflict", "workspace_conflict"),
        )) {
            val api = FinanceApiClient({ "https://test.invalid" }, MemoryTokenStore("token"), MockEngine {
                respond("""{"error":{"code":"$wire"}}""", status)
            })
            try {
                val repository = KtorSessionRepository(api)
                for (failure in listOf(
                    assertFailsWith<DomainFailure> { repository.invitationPreview("a") },
                    assertFailsWith<DomainFailure> { repository.acceptInvitation("a") },
                )) {
                    assertEquals(code, failure.code)
                    assertEquals(status.value, failure.status)
                    assertEquals(code != "workspace_conflict", isTerminalInvitationFailure(failure))
                }
                assertTrue(api.hasStoredSessionToken())
            } finally { api.close() }
        }
    }

    @Test
    fun workspaceAndInvitationRequestsPreserveExistingJsonAndPathContracts() = runTest {
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val authorizations = mutableListOf<String?>()
        val engine = MockEngine { call ->
            paths += call.url.encodedPath
            bodies += (call.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
            authorizations += call.headers[HttpHeaders.Authorization]
            when {
                call.url.encodedPath.endsWith("/select") -> respondJson("""{"user":{"id":"user-1","email":"owner@example.com"},"active_workspace_id":"team one","workspaces":[{"id":"team one","name":"Test","role":"admin"}]}""")
                call.url.encodedPath.endsWith("/invitations/token%2Fone") -> respondJson("""{"workspace":{"name":"共享账本"},"role":"editor","valid":true}""")
                else -> error("Unexpected API request")
            }
        }
        val client = FinanceApiClient({ "https://api.example.com" }, MemoryTokenStore("token"), engine)

        client.selectWorkspace("team one")
        val preview = client.invitationPreview("token/one")

        assertTrue(paths[0].endsWith("/workspaces/team%20one/select"))
        assertTrue(paths[1].endsWith("/invitations/token%2Fone"))
        assertEquals("null", bodies[0])
        assertEquals(listOf("Bearer token", null), authorizations)
        assertEquals("共享账本", preview.workspace.name)
        client.close()
    }

    @Test
    fun investmentPortfolioEventDecoderAcceptsOnlyCompletePortfolioEvents() {
        val streamData = """{"version":2,"portfolio":{"accounts":[{"name":"Broker","currency":"USD","positions":[]}],"total_market_value":"125.50"}}"""
        val portfolio = decodeInvestmentPortfolioEvent("portfolio", streamData)

        assertEquals("125.50", portfolio?.totalMarketValue)
        assertEquals("Broker", portfolio?.accounts?.single()?.name)
        assertNull(decodeInvestmentPortfolioEvent("refresh_error", streamData))
        assertNull(decodeInvestmentPortfolioEvent("portfolio", "not-json"))
    }

    @Test
    fun apiErrorsKeepOnlyServerCodeAndStatus() = runTest {
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("""{"error":{"code":"workspace_forbidden","message":"private backend text"}}"""),
                status = HttpStatusCode.Forbidden,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = FinanceApiClient({ "https://api.example.com" }, MemoryTokenStore(), engine)

        val failure = assertFailsWith<ApiFailure> { client.session() }

        assertEquals("workspace_forbidden", failure.code)
        assertEquals(403, failure.status)
        assertEquals("workspace_forbidden", failure.message)
        client.close()
    }

    @Test
    fun logoutClearsTokenEvenWhenTheServerRejectsTheRequest() = runTest {
        val store = MemoryTokenStore("token")
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("{}"),
                status = HttpStatusCode.ServiceUnavailable,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = FinanceApiClient({ "https://api.example.com" }, store, engine)

        assertFailsWith<ApiFailure> { client.logout() }
        assertNull(store.value)
        client.close()
    }

    @Test
    fun unauthorizedSessionClearsAnExpiredToken() = runTest {
        val store = MemoryTokenStore("expired-token")
        val engine = MockEngine {
            respond(
                content = ByteReadChannel("not-json"),
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, "text/plain"),
            )
        }
        val client = FinanceApiClient({ "https://api.example.com" }, store, engine)

        assertFailsWith<ApiFailure> { client.restoreSession(retryDelayMillis = 0) }

        assertNull(store.value)
        client.close()
    }

    @Test
    fun sessionRestoreRetriesTemporaryFailuresAndStopsAfterSuccess() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            if (requests < 3) {
                respond(
                    content = ByteReadChannel("{}"),
                    status = HttpStatusCode.ServiceUnavailable,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respondJson("""{"user":{"id":"user-1","email":"owner@example.com"},"active_workspace_id":null,"workspaces":[]}""")
            }
        }
        val client = FinanceApiClient({ "https://api.example.com" }, MemoryTokenStore("saved-token"), engine)

        val session = client.restoreSession(retryDelayMillis = 0)

        assertEquals("owner@example.com", session.user.email)
        assertEquals(3, requests)
        client.close()
    }

    @Test
    fun sessionRestoreDoesNotRetryAuthenticationFailures() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            respond(
                content = ByteReadChannel("{}"),
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = FinanceApiClient({ "https://api.example.com" }, MemoryTokenStore("expired"), engine)

        assertFailsWith<ApiFailure> { client.restoreSession(retryDelayMillis = 0) }

        assertEquals(1, requests)
        client.close()
    }

    @Test
    fun unavailableTokenStoreFailsClosedBeforeSendingRequests() = runTest {
        var requests = 0
        val store = MemoryTokenStore().apply { failReads = true }
        val engine = MockEngine {
            requests++
            respondJson("{}")
        }
        val client = FinanceApiClient({ "https://api.example.com" }, store, engine)

        val failure = assertFailsWith<ApiFailure> { client.session() }

        assertEquals("token_store_unavailable", failure.code)
        assertEquals(0, requests)
        client.close()
    }

    private fun MockRequestHandleScope.respondJson(body: String) = respond(
        content = ByteReadChannel(body),
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )
}

internal class MemoryTokenStore(initial: String? = null) : TokenStore {
    var value: String? = initial
        private set
    var failReads = false

    override suspend fun get(): String? {
        if (failReads) error("storage access details")
        return value
    }
    override suspend fun set(value: String) { this.value = value }
    override suspend fun clear() { value = null }
}
