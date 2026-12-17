package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.data.mapping.toStructuredObject
import com.finance.tracker.domain.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinMaintenancePlanResponseIntegrationTest {
    @Test fun actualDraftMergeTargetChoicesPlanAndRetainedReceiptUseExistingRepository() = runTest {
        val root = Path.of(requireNotNull(System.getenv("FT_KOTLIN_CLIENT_CONTRACT_DIR")))
        val captures = Json.parseToJsonElement(Files.readString(root.resolve("draft-merge-response.json"))).jsonArray
        assertEquals(2, captures.size)
        for (raw in captures) {
            val capture = raw.jsonObject; val input = capture.getValue("request").jsonObject
            val plan = capture.getValue("plan").jsonObject; val after = capture.getValue("after").jsonObject
            var previewed = false; var committed = false
            val engine = MockEngine { call ->
                val path = call.url.encodedPath
                val result = when {
                    path.startsWith("/api/v1/cash-records/") -> {
                        assertEquals(HttpMethod.Get, call.method)
                        assertTrue(path.endsWith((if (committed) after else input).getValue("transaction_id").jsonPrimitive.content))
                        capture.getValue(if (committed) "after" else "before")
                    }
                    path.endsWith("/plans") -> {
                        assertEquals(HttpMethod.Post, call.method)
                        val sent = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                        for (field in listOf("intent", "transaction_id", "expected_revision", "patch", "issue_resolutions")) assertEquals(input[field], sent[field], field)
                        previewed = true; plan
                    }
                    path.contains("/items/") -> capture.getValue("items").jsonArray.single()
                    path.endsWith("/commit") -> {
                        assertEquals(HttpMethod.Post, call.method); assertEquals(capture.getValue("key").jsonPrimitive.content, call.headers["Idempotency-Key"])
                        assertEquals(plan["plan_revision"], Json.parseToJsonElement((call.body as TextContent).text).jsonObject["expected_plan_revision"])
                        committed = true; capture.getValue("receipt")
                    }
                    else -> error("unexpected $path")
                }
                respond(result.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val repository = KtorCashMaintenanceRepository(client)
                val before = repository.record(input.getValue("transaction_id").jsonPrimitive.content)
                assertTrue(before.issues.any { "merge_into" in it.allowedResolutions })
                val request = CashMaintenanceRequest(input.getValue("intent").jsonPrimitive.content, before.transactionId,
                    input.getValue("expected_revision").jsonPrimitive.long, input.getValue("patch").jsonObject.toStructuredObject(),
                    issueResolutions = input.getValue("issue_resolutions").jsonArray.map { item ->
                        val choice = item.jsonObject
                        CashIssueResolution(choice.getValue("issue_id").jsonPrimitive.content,
                            choice.getValue("expected_issue_revision").jsonPrimitive.long, choice.getValue("resolution").jsonPrimitive.content,
                            choice.getValue("target_transaction_id").jsonPrimitive.content, choice.getValue("expected_target_revision").jsonPrimitive.long)
                    })
                val current = repository.preview(request); assertTrue(previewed); assertTrue(current.canCommit)
                assertEquals(1, current.summary["merge_draft"])
                val detail = repository.item(current.planId, current.items.single().itemId)
                assertEquals(after.getValue("transaction_id").jsonPrimitive.content, detail.members.single().transactionId)
                val receipt = repository.commit(ImportFrozenCommand(current.planId, current.revision, capture.getValue("key").jsonPrimitive.content))
                assertTrue(committed); assertTrue(receipt.committed); assertEquals(1, receipt.summary["merged_draft"])
                assertEquals(after.getValue("transaction_id").jsonPrimitive.content, receipt.retainedTransactionId)
                val retained = repository.record(requireNotNull(receipt.retainedTransactionId))
                assertEquals(after.getValue("entry").jsonObject.getValue("fields"), retained.entry!!.fields.toJsonObject())
                assertEquals(JsonPrimitive(""), retained.entry!!.fields.toJsonObject()["note"])
                assertEquals(if (capture.getValue("draft_target").jsonPrimitive.boolean) "draft" else "posted", after.getValue("state").jsonPrimitive.content)
            } finally { client.close() }
        }
    }
    @Test fun actualTransferMemberRequestPlanAndReceiptUseExistingRepository() = runTest {
        for (backend in RustResponseFixtures.databases) for (name in listOf("transfer-plan", "fx-plan")) {
            val capture = RustResponseFixtures(backend).load(name)
            val workspace = capture.getValue("workspace").jsonPrimitive.content
            val input = capture.getValue("request").jsonObject
            val plan = capture.getValue("plan").jsonObject; val receipt = capture.getValue("receipt").jsonObject
            var previewed = false; var committed = false
            val engine = MockEngine { call ->
                assertEquals(workspace, call.headers["x-ft-workspace-id"])
                val path = call.url.encodedPath
                val base = "/api/v1/cash-mutations/plans"
                val current = "$base/${plan.getValue("plan_id").jsonPrimitive.content}"
                val result = when {
                    path == base -> {
                        assertEquals(HttpMethod.Post, call.method)
                        val sent = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                        for (key in listOf("intent", "transaction_id", "expected_revision", "entry_id", "expected_entry_revision", "member_patches", "patch"))
                            assertEquals(input[key], sent[key], key)
                        previewed = true; plan
                    }
                    path == "$current/commit" -> {
                        assertEquals(capture.getValue("key").jsonPrimitive.content, call.headers["Idempotency-Key"])
                        assertEquals(plan["plan_revision"], Json.parseToJsonElement((call.body as TextContent).text).jsonObject["expected_plan_revision"])
                        committed = true; receipt
                    }
                    path.startsWith("$current/items/") -> capture.getValue("items").jsonArray.single {
                        it.jsonObject.getValue("preview_item_id").jsonPrimitive.content == path.substringAfterLast('/')
                    }
                    else -> error("unexpected $path")
                }
                respond(result.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val repository = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace))
                val request = CashMaintenanceRequest(input.getValue("intent").jsonPrimitive.content,
                    input.getValue("transaction_id").jsonPrimitive.content, input.getValue("expected_revision").jsonPrimitive.long,
                    patch = input.getValue("patch").jsonObject.toStructuredObject(),
                    entryId = input.getValue("entry_id").jsonPrimitive.content,
                    expectedEntryRevision = input.getValue("expected_entry_revision").jsonPrimitive.long,
                    memberPatches = input.getValue("member_patches").jsonArray.map { value ->
                        val member = value.jsonObject
                        CashMemberPatch(member.getValue("transaction_id").jsonPrimitive.content, member.getValue("patch").jsonObject.toStructuredObject())
                    })
                val current = repository.preview(request); assertTrue(previewed); assertTrue(current.canCommit)
                assertEquals(plan.getValue("plan_id").jsonPrimitive.content, current.planId)
                assertEquals(2, current.summary["update_posted"])
                val item = current.items.single(); val detail = repository.item(current.planId, item.itemId)
                assertEquals(2, detail.members.size)
                val result = repository.commit(ImportFrozenCommand(current.planId, current.revision, capture.getValue("key").jsonPrimitive.content))
                assertTrue(committed); assertTrue(result.committed); assertEquals(2, result.summary["updated_posted"])
                assertEquals(receipt.getValue("receipt_id").jsonPrimitive.content, result.receiptId)
            } finally { client.close() }
        }
    }
    @Test fun actualIndependentIdentityChoicesStateAndReceiptUseExistingRepository() = runTest {
        val root = Path.of(requireNotNull(System.getenv("FT_KOTLIN_CLIENT_CONTRACT_DIR")))
        val captures = Json.parseToJsonElement(Files.readString(root.resolve("independent-identity-response.json"))).jsonArray
        assertEquals(2, captures.size)
        for (raw in captures) {
            val capture = raw.jsonObject; val input = capture.getValue("request").jsonObject
            val plan = capture.getValue("plan").jsonObject; var committed = false; var previewed = false
            val engine = MockEngine { call ->
                val path = call.url.encodedPath
                val body = when {
                    path.startsWith("/api/v1/cash-records/") -> { assertEquals(HttpMethod.Get, call.method); capture.getValue(if (committed) "after" else "before") }
                    path.endsWith("/plans") -> {
                        assertEquals(HttpMethod.Post, call.method)
                        val sent = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                        for (field in listOf("intent", "transaction_id", "expected_revision", "patch", "issue_resolutions")) assertEquals(input[field], sent[field], field)
                        previewed = true; plan
                    }
                    path.contains("/items/") -> { assertEquals(HttpMethod.Get, call.method); capture.getValue("item") }
                    path.endsWith("/commit") -> {
                        assertEquals(HttpMethod.Post, call.method); assertEquals(capture.getValue("key").jsonPrimitive.content, call.headers["Idempotency-Key"])
                        assertEquals(plan["plan_revision"], Json.parseToJsonElement((call.body as TextContent).text).jsonObject["expected_plan_revision"])
                        committed = true; capture.getValue("receipt")
                    }
                    else -> error("unexpected $path")
                }
                respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val repository = KtorCashMaintenanceRepository(client)
                val identifier = input.getValue("transaction_id").jsonPrimitive.content
                val before = repository.record(identifier); val issue = before.issues.single()
                assertTrue("create_independent" in issue.allowedResolutions)
                val request = CashMaintenanceRequest(input.getValue("intent").jsonPrimitive.content, identifier,
                    input.getValue("expected_revision").jsonPrimitive.long, input.getValue("patch").jsonObject.toStructuredObject(),
                    issueResolutions = input.getValue("issue_resolutions").jsonArray.map { value ->
                        val choice = value.jsonObject
                        CashIssueResolution(choice.getValue("issue_id").jsonPrimitive.content,
                            choice.getValue("expected_issue_revision").jsonPrimitive.long, choice.getValue("resolution").jsonPrimitive.content)
                    })
                val current = repository.preview(request); assertTrue(previewed); assertTrue(current.canCommit)
                assertEquals(1, current.summary["resolve_issue"]); assertEquals(1, current.summary["create_independent"])
                val detail = repository.item(current.planId, current.items.single().itemId)
                assertEquals(identifier, detail.members.single().transactionId)
                val receipt = repository.commit(ImportFrozenCommand(current.planId, current.revision, capture.getValue("key").jsonPrimitive.content))
                assertTrue(committed); assertTrue(receipt.committed); assertEquals(1, receipt.summary["resolved_issues"])
                assertEquals(capture.getValue("receipt").jsonObject.getValue("receipt_id").jsonPrimitive.content, receipt.receiptId)
                val after = repository.record(identifier); assertTrue(after.issues.isEmpty())
                assertEquals(if (capture.getValue("finalize").jsonPrimitive.boolean) "posted" else "draft", after.state)
                assertEquals(before.transactionId, after.transactionId)
                assertEquals(capture.getValue("after").jsonObject.getValue("fields"), after.fields.toJsonObject())
            } finally { client.close() }
        }
    }
    @Test fun actualSourceIssueChoicesPendingBodyManualValuesAndReceiptUseExistingRepository() = runTest {
        val cases = listOf("auto", "manual", "protected", "clear", "protected-clear")
        for (backend in RustResponseFixtures.databases) for (name in cases) {
            val capture = RustResponseFixtures(backend).load("source-$name")
            val workspace = capture.getValue("workspace").jsonPrimitive.content
            val incoming = JsonPrimitive(if (name == "auto") "来源新原文" else "来源新原文-$name")
            val input = capture.getValue("request").jsonObject
            val plan = capture.getValue("plan").jsonObject; var committed = false; var previewed = false
            val engine = MockEngine { call ->
                val path = call.url.encodedPath
                assertEquals(workspace, call.headers["x-ft-workspace-id"])
                val base = "/api/v1/cash-mutations/plans"
                val current = "$base/${plan.getValue("plan_id").jsonPrimitive.content}"
                val body = when {
                    path == "/api/v1/cash-ledger/record" -> {
                        assertEquals(HttpMethod.Post, call.method)
                        val sent = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                        assertEquals(input["transaction_id"], sent["transaction_id"])
                        capture.getValue(if (committed) "after" else "before")
                    }
                    path == base -> {
                        assertEquals(HttpMethod.Post, call.method)
                        val sent = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                        for (field in listOf("intent", "transaction_id", "expected_revision", "patch", "issue_resolutions")) assertEquals(input[field], sent[field], field)
                        previewed = true; plan
                    }
                    path == "$current/items/${input.getValue("transaction_id").jsonPrimitive.content}" -> { assertEquals(HttpMethod.Get, call.method); capture.getValue("item") }
                    path == "$current/commit" -> {
                        assertEquals(HttpMethod.Post, call.method); assertEquals(capture.getValue("key").jsonPrimitive.content, call.headers["Idempotency-Key"])
                        assertEquals(plan["plan_revision"], Json.parseToJsonElement((call.body as TextContent).text).jsonObject["expected_plan_revision"])
                        committed = true; capture.getValue("receipt")
                    }
                    else -> error("unexpected $path")
                }
                respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val repository = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace))
                val identifier = input.getValue("transaction_id").jsonPrimitive.content
                val before = repository.record(identifier); val issue = before.issues.single()
                assertEquals(listOf("apply_source", "keep_existing"), issue.allowedResolutions)
                assertEquals(true, issue.pendingSourcePayloadPresent)
                assertEquals(incoming, issue.pendingSourcePayload!!.toJsonObject()["备注"])
                val request = CashMaintenanceRequest(input.getValue("intent").jsonPrimitive.content, identifier,
                    input.getValue("expected_revision").jsonPrimitive.long, input.getValue("patch").jsonObject.toStructuredObject(),
                    issueResolutions = input.getValue("issue_resolutions").jsonArray.map { value ->
                        val choice = value.jsonObject
                        CashIssueResolution(choice.getValue("issue_id").jsonPrimitive.content,
                            choice.getValue("expected_issue_revision").jsonPrimitive.long, choice.getValue("resolution").jsonPrimitive.content)
                    })
                val current = repository.preview(request); assertTrue(previewed); assertTrue(current.canCommit)
                assertEquals(1, current.summary["resolve_issue"])
                val detail = repository.item(current.planId, current.items.single().itemId)
                assertEquals(capture.getValue("expected_note"), detail.entry!!.fields.toJsonObject().getValue("note"))
                assertEquals(incoming, detail.members.single().fields.toJsonObject().getValue("note"))
                val receipt = repository.commit(ImportFrozenCommand(current.planId, current.revision, capture.getValue("key").jsonPrimitive.content))
                assertTrue(committed); assertTrue(receipt.committed); assertEquals(1, receipt.summary["resolved_issues"])
                assertEquals(capture.getValue("receipt").jsonObject.getValue("receipt_id").jsonPrimitive.content, receipt.receiptId)
                val after = repository.record(identifier); assertTrue(after.issues.isEmpty())
                assertEquals(capture["expected_note"], after.entry!!.fields.toJsonObject()["note"])
                assertEquals(incoming, after.fields.toJsonObject()["note"])
                assertEquals(issue.pendingSourcePayload!!.toJsonObject(), after.fields.toJsonObject()["source_payload"])
                assertEquals(name != "auto", "note" in after.entry!!.manualFields)
            } finally { client.close() }
        }
    }
    @Test fun actualMaintenancePlanPagingItemAndReceiptDecode() = runTest {
        for (backend in RustResponseFixtures.databases) {
            val fixtures = RustResponseFixtures(backend)
            verifyPage(fixtures.load("draft-plan"), "draft")
            verifyPage(fixtures.load("transfer-plan"), "posted")
        }
    }

    private suspend fun verifyPage(fixture: JsonObject, state: String) {
        val workspace = fixture.getValue("workspace").jsonPrimitive.content
        val view = fixture.getValue("plan").jsonObject
        val planId = view.getValue("plan_id").jsonPrimitive.content
        val base = "/api/v1/cash-mutations/plans/$planId"
        val item = fixture.getValue("items").jsonArray.single().jsonObject
        val itemId = item.getValue("preview_item_id").jsonPrimitive.content
        val receipt = fixture.getValue("receipt").jsonObject
        val key = fixture.getValue("key").jsonPrimitive.content
        val engine = MockEngine { request ->
            assertEquals(workspace, request.headers["x-ft-workspace-id"])
            val path = request.url.encodedPath
            val body = when (path) {
                "$base/commit" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(key, request.headers["Idempotency-Key"])
                    val sent = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals(view["plan_revision"], sent["expected_plan_revision"])
                    receipt
                }
                "$base/items/$itemId" -> item
                "$base/items" -> {
                    assertEquals("50", request.url.parameters["limit"])
                    assertEquals("all", request.url.parameters["confirmation_status"])
                    fixture.getValue("page")
                }
                base -> view
                else -> error("unexpected $path")
            }
            if (path != "$base/commit") assertEquals(HttpMethod.Get, request.method)
            respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
        try {
            val api = client.forCapturedWorkspace(workspace)
            val plan = api.readCashMaintenancePlan(planId)
            assertEquals(view.getValue("plan_revision").jsonPrimitive.long, plan.planRevision)
            assertEquals(view.getValue("summary").jsonObject, JsonObject(plan.summary.mapValues { JsonPrimitive(it.value) }))
            val page = api.readCashMaintenanceItems(planId)
            assertEquals(plan.items, page.items)
            assertNull(page.nextCursor)
            assertEquals(state, page.items.single().anticipatedState)
            assertEquals(itemId, page.items.single().previewItemId)
            assertEquals(itemId, api.readCashMaintenanceItem(planId, itemId).previewItemId)
            val committed = api.commitCashMaintenance(planId, plan.planRevision, key)
            assertEquals(receipt.getValue("receipt_id").jsonPrimitive.content, committed.receiptId)
            assertEquals(receipt.getValue("summary").jsonObject, JsonObject(committed.summary.mapValues { JsonPrimitive(it.value) }))
        } finally { client.close() }
    }
}
