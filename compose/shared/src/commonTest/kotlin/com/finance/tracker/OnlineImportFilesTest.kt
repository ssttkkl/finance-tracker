package com.finance.tracker

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.contracts.CashMonthlySummaryDto
import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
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

    private val ready = view.copy(canPreview = true, lastPlanId = "prior",
        files = listOf(view.files.single().copy(recognizedRowCount = 2)))
    private val wire = Json { encodeDefaults = true }
    private val totals = OnlineSummaryGroupDto(1, listOf(CashMonthlySummaryDto("2026-01", emptyList())))
    private val summary = OnlinePlanSummaryDto("session", "new", "UTC", totals, OnlineSummaryGroupDto(0, emptyList()), totals, 1, 0)
    private val page = OnlineItemsPageDto("session","new",0,1,null,listOf(
        OnlinePlanRowDto("item","row","saved","pending","draft",false,"2026-01-03T00:00:00Z",
            "consumption","not_applicable","-3","CNY","店","餐费",emptyList(),listOf("account_missing"))))
    private val names = mapOf("f1" to "账单.csv")
    private val choices = ImportChoiceSet(listOf(ImportAccountSelection("src",ImportAccountTarget("42",7))))

    @Test fun previewAndReopenUseSamePlanAndNeverUploadAgain() = runTest {
        var created = 0
        val client = api { request ->
            assertEquals("workspace",request.headers["X-FT-Workspace-ID"])
            val body = request.body.toByteArray().decodeToString()
            assertFalse("账单.csv" in body)
            when (request.url.encodedPath.removePrefix("/api/v1/cash-import/")) {
                "plans" -> {
                    created++
                    assertEquals(CreateOnlinePlanDto("session",2,"prior",listOf(OnlineAccountSelectionDto("src","42",7))),
                        Json.decodeFromString<CreateOnlinePlanDto>(body))
                    respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                }
                "plans/summary" -> respond(wire.encodeToString(summary))
                "plans/items" -> respond(wire.encodeToString(page))
                "plans/processing" -> respond(wire.encodeToString(OnlineProcessingPageDto("session","new",0,1,null,
                    listOf(OnlineSkippedRowDto("other","saved","duplicate","already_imported","已有流水")))))
                else -> error("unexpected request")
            }
        }
        try {
            val plan = client.previewOnlineImport(ready,choices,"UTC",names)
            assertEquals("new",plan.planId)
            assertEquals("账单.csv",plan.files.single().displayName)
            assertEquals("account_missing",plan.items.single().attentionReasons.single().code)
            assertEquals(1L,plan.summary["duplicate"])
            assertEquals("2026-01",plan.monthlySummaries["pending"]?.single()?.month)
            assertEquals(plan,client.openOnlineImportPlan(ready.copy(lastPlanId="new",sessionRevision=3),"UTC",names))
            assertEquals(1,created)
            assertEquals(plan.items,client.onlineImportItems(plan,null,20,"pending",0).items)
            assertEquals("duplicate",client.onlineImportProcessing(plan,null,20).items.single().plannedAction)
        } finally { root.close() }
    }

    @Test fun previewDoesNotDropEditsOrCombineDifferentPlans() = runTest {
        var calls = 0
        val client = api {
            calls++
            respond(wire.encodeToString(if (calls == 1) summary else summary.copy(planId="prior")))
        }
        try {
            val edit = choices.copy(rows=listOf(ImportRecordChoice("row",ImportRowDecision.DEFER)))
            assertFailsWith<ApiFailure> { client.previewOnlineImport(ready,edit,"UTC",names) }
            assertEquals(0,calls)
            assertFailsWith<com.finance.tracker.client.ClientOperationFailure> {
                client.openOnlineImportPlan(ready,"UTC",names)
            }
            assertEquals(1,calls)
        } finally { root.close() }
    }

    @Test fun previewDetailUsesSelectedRowAndPreservesOriginalText() = runTest {
        var row = page.items.single()
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "summary" -> respond(wire.encodeToString(summary))
                "items" -> respond(wire.encodeToString(page))
                "detail" -> respond(wire.encodeToString(OnlinePlanDetailDto("session","new",row,
                    OnlinePlanEntryDto("edit","店","餐费",null),"save_draft","wechat",
                    kotlinx.serialization.json.buildJsonObject {
                        put("交易单号",kotlinx.serialization.json.JsonPrimitive("00001"))
                    },null,listOf(OnlinePlanComponentDto("src","零钱",null,"-3","CNY")))))
                else -> error("unexpected request")
            }
        }
        try {
            val files = view.files + OnlineImportFileDto("second","f2","wechat",1)
            val plan = client.openOnlineImportPlan(ready.copy(lastPlanId="new", files = files),"UTC",names)
            val item = plan.items.single()
            val detail = client.onlineImportDetail(plan,item)
            val original = detail.members.single().fields.fields["source_payload"] as StructuredObject
            assertEquals(StructuredText("00001"),original.fields["交易单号"])
            assertEquals("edit",detail.entry?.editRef)
            assertTrue(item.detailAvailable)
            row = page.items.single().copy(fileRef = "second")
            assertFailsWith<ApiFailure> { client.onlineImportDetail(plan,item) }
            row = page.items.single().copy(rowRef = "other")
            assertFailsWith<ApiFailure> { client.onlineImportDetail(plan,item) }
        } finally { root.close() }
    }

    @Test fun createAndReopenRejectTotalsThatExceedRecognizedRows() = runTest {
        val client = api { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "plans" -> respond(wire.encodeToString(OnlinePlanRefDto("session",3,"new","expires",0,1,2)))
                "summary" -> respond(wire.encodeToString(summary))
                else -> respond(wire.encodeToString(page))
            }
        }
        try {
            val single = ready.copy(files = view.files)
            assertFailsWith<ApiFailure> { client.previewOnlineImport(single,choices,"UTC",names) }
            assertFailsWith<ApiFailure> {
                client.openOnlineImportPlan(single.copy(lastPlanId = "new", sessionRevision = 3),"UTC",names)
            }
        } finally { root.close() }
    }

    @Test fun changedLoginStopsBeforeFetchingRows() = runTest {
        var calls = 0
        val client = api {
            calls++
            token = "new-login"
            respond(wire.encodeToString(summary))
        }
        try {
            assertFailsWith<CancellationException> {
                client.openOnlineImportPlan(ready.copy(lastPlanId = "new"),"UTC",names)
            }
            assertEquals(1,calls)
        } finally { root.close() }
    }

    @Test fun previewRejectsWrongFileOrInconsistentCount() = runTest {
        var calls = 0
        val client = api { request ->
            if (request.url.encodedPath.endsWith("summary")) respond(wire.encodeToString(summary))
            else {
                calls++
                val other = if (calls == 1) page.copy(items = listOf(page.items.single().copy(fileRef="other")))
                    else page.copy(totalCount = 0, items = emptyList())
                respond(wire.encodeToString(other))
            }
        }
        try {
            repeat(2) {
                assertEquals("protocol_error",assertFailsWith<ApiFailure> {
                    client.openOnlineImportPlan(ready.copy(lastPlanId = "new"),"UTC",names)
                }.code)
            }
        } finally { root.close() }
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
