package com.finance.tracker

import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.UserDto
import com.finance.tracker.business.contracts.WorkspaceDto
import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.*

class LedgerCredentialSnapshotTest {
    private val headers get() = headersOf(HttpHeaders.ContentType, "application/json")
    private val original = "https://original.example.test"
    private val session = SessionDto(UserDto("synthetic@example.test"), "workspace",
        listOf(WorkspaceDto("workspace", "Synthetic workspace", Role.EDITOR)))
    @Test fun sessionRetriesKeepTheOriginalIdentityAndOrigin() = runTest {
        var origin = original
        val store = Store()
        var requests = 0
        val api = FinanceApiClient({ origin }, store, MockEngine { request ->
            assertEquals("original.example.test", request.url.host)
            assertEquals("Bearer original-token", request.headers[HttpHeaders.Authorization])
            requests++
            store.value = "later-token"; origin = "https://later.example.test"
            if (requests < 3) respond("{}", HttpStatusCode.ServiceUnavailable, headers)
            else respond(Json.encodeToString(session), headers = headers)
        })
        try {
            assertEquals(session, api.restoreSession(attempts = 3, retryDelayMillis = 0))
            assertEquals(3, requests)
            assertEquals("later-token", store.value)
        } finally { api.close() }
    }

    @Test fun invalidRemoteOriginStillAllowsLogoutToClearItsLocalCredential() = runTest {
        val store = Store()
        val api = FinanceApiClient({ "invalid origin" }, store, MockEngine { error("No HTTP expected") })
        try {
            assertEquals("api_origin_invalid", assertFailsWith<ApiFailure> { api.logout() }.code)
            assertNull(store.value)
            assertEquals(1, store.clears)
        } finally { api.close() }
    }

    private class Store : TokenStore {
        var value: String? = "original-token"
        var reads = 0
        var clears = 0
        override suspend fun get(): String? { reads++; return value }
        override suspend fun set(value: String) { this.value = value }
        override suspend fun clear() { clears++; value = null }
    }
}
