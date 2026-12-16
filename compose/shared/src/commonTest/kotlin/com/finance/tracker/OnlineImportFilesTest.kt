package com.finance.tracker

import com.finance.tracker.business.contracts.*
import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.BoundedFileSource
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.*

class OnlineImportFilesTest {
    private lateinit var root: FinanceApiClient
    private var token = "original"
    private val view = OnlineImportContextDto("session", 2, "expires", "open",
        listOf(OnlineImportFileDto("saved", "f1", "icbc", 1)), emptyList(), false, null)
    private val empty = view.copy(sessionRevision = 1, files = emptyList())
    private class File(private val readAction: () -> Unit = {}) : BoundedFileSource {
        override val name = "private-path/secret.PDF"
        override val size = 4L
        override val mediaType: String? = null
        override suspend fun read(): ByteArray = error("unbounded")
        override suspend fun readBounded(maxBytes: Int): ByteArray {
            assertEquals(100 * 1024 * 1024, maxBytes)
            readAction()
            return byteArrayOf(1, 2, 3, -1)
        }
    }

    private fun api(handler: MockRequestHandler): FinanceApiClient {
        val origin = "https://api.example.test"
        root = FinanceApiClient({ origin }, object : TokenStore {
            override suspend fun get() = token
            override suspend fun set(value: String) { token = value }
            override suspend fun clear() { token = "" }
        }, MockEngine(handler))
        return root.boundTo(ApiCredentialSnapshot(token, origin), "workspace", "a@example.test")
    }

    @Test fun createUploadReplaceAndRemove() = runTest {
        val paths = mutableListOf<String>()
        val client = api { request ->
            assertEquals("Bearer original", request.headers[HttpHeaders.Authorization])
            assertEquals("workspace", request.headers["X-FT-Workspace-ID"])
            assertEquals("", request.url.encodedQuery)
            val path = request.url.encodedPath.removePrefix("/api/v1/cash-import/")
            paths += path
            val body = request.body.toByteArray().decodeToString()
            assertFalse("private-path" in body || "secret" in body)
            when (path) {
                "batches" -> respond("{\"batch_id\":\"session\",\"status\":\"created\"}")
                "context" -> respond(Json.encodeToString(empty))
                "files" -> {
                    assertTrue("statement.pdf" in body && "pass-word" in body)
                    assertEquals(paths.size == 4, "replacing_file_ref" in body)
                    respond(Json.encodeToString(if (paths.size == 3) view else view.copy(
                        sessionRevision = 3, files = listOf(OnlineImportFileDto("new", "f2", "icbc", 1)))))
                }
                "files/remove" -> respond(Json.encodeToString(empty.copy(sessionRevision = 4)))
                else -> error(path)
            }
        }
        try {
            assertEquals(empty, client.createOnlineImport())
            assertEquals(view, client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File(), "pass-word")))
            val replaced = client.uploadOnlineImportFile(view, CashImportUploadInput("f2", File(), "pass-word"), "saved")
            assertEquals(4L, client.removeOnlineImportFile(replaced, "new").sessionRevision)
            assertEquals(listOf("batches", "context", "files", "files", "files/remove"), paths)
        } finally { root.close() }
    }

    @Test fun rejectsImpossibleFileChanges() = runTest {
        val second = OnlineImportFileDto("new", "f2", "icbc", 1)
        val both = view.copy(sessionRevision = 3, files = view.files + second)
        val results = mutableListOf(view.copy(sessionRevision = 1), both, empty.copy(sessionRevision = 4),
            view.copy(sessionRevision = 5), view)
        val client = api { respond(Json.encodeToString(results.removeAt(0))) }
        try {
            assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File())) }
            assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(view, CashImportUploadInput("f2", File()), "saved") }
            repeat(2) { assertFailsWith<ApiFailure> { client.removeOnlineImportFile(both, "new") } }
            assertEquals(view, client.uploadOnlineImportFile(view, CashImportUploadInput("f1", File())))
            assertTrue(results.isEmpty())
        } finally { root.close() }
    }

    @Test fun staleSessionNeverSendsBytes() = runTest {
        var calls = 0
        val client = api { calls++; error("unexpected send") }
        try {
            assertFailsWith<CancellationException> {
                client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File { token = "new" }))
            }
            assertEquals(0, calls)
        } finally { root.close() }
    }

    @Test fun noRetryOrAcceptanceOfUnrelatedFiles() = runTest {
        var calls = 0
        val client = api {
            calls++
            if (calls == 1) respond("{}", HttpStatusCode.Conflict)
            else respond(Json.encodeToString(if (calls == 2) view.copy(sessionId = "other") else empty))
        }
        try {
            repeat(3) {
                assertFailsWith<ApiFailure> { client.uploadOnlineImportFile(empty, CashImportUploadInput("f1", File())) }
                assertEquals(it + 1, calls)
            }
        } finally { root.close() }
    }
}
