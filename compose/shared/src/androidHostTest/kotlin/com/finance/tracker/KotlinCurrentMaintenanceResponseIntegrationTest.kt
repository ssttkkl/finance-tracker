package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.data.mapping.toStructuredObject
import com.finance.tracker.domain.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinCurrentMaintenanceResponseIntegrationTest {
    private fun request(raw: JsonObject) = CashMaintenanceRequest(
        intent = raw.getValue("intent").jsonPrimitive.content, transactionId = raw.getValue("transaction_id").jsonPrimitive.content,
        expectedRevision = raw.getValue("expected_revision").jsonPrimitive.long,
        patch = raw.getValue("patch").jsonObject.toStructuredObject(),
        relationChoices = raw["relation_choices"]?.jsonArray.orEmpty().map { value -> val choice = value.jsonObject
            CashRelationDecision(choice.getValue("suggestion_id").jsonPrimitive.content, choice.getValue("action").jsonPrimitive.content,
                choice["candidate_id"]?.jsonPrimitive?.contentOrNull, choice["common_fields"]?.jsonObject?.toStructuredObject(),
                choice["inherit_common_fields"]?.jsonPrimitive?.booleanOrNull)
        },
        editContextId = raw["edit_context_id"]?.jsonPrimitive?.contentOrNull,
        previousPlanId = raw["previous_plan_id"]?.jsonPrimitive?.contentOrNull,
        expectedPlanRevision = raw["expected_plan_revision"]?.jsonPrimitive?.longOrNull,
        relationAdditions = raw["relation_additions"]?.jsonArray.orEmpty().map { value -> val addition = value.jsonObject
            CashRelationAddition(addition.getValue("target_transaction_id").jsonPrimitive.content, addition.getValue("expected_target_revision").jsonPrimitive.long,
                addition.getValue("anchor_component_id").jsonPrimitive.content, addition.getValue("target_component_id").jsonPrimitive.content,
                addition.getValue("kind").jsonPrimitive.content,
                addition["common_fields"]?.jsonObject?.toStructuredObject())
        },
    )
    @Test fun actualCurrentRelationPlansAndReceiptsUseExistingRepositoryAndDomainMapping() = runTest {
        for (backend in RustResponseFixtures.databases) {
            val fixtures = RustResponseFixtures(backend)
            verifyPlan(fixtures.load("joint-plan"), 3)
            verifyPlan(fixtures.load("manual-plan"), 1)
        }
    }

    private suspend fun verifyPlan(capture: JsonObject, confirmed: Long) {
        val workspace = capture.getValue("workspace").jsonPrimitive.content
        val previews = capture.getValue("previews").jsonArray
        val plan = capture.getValue("plan").jsonObject; val receipt = capture.getValue("receipt").jsonObject
        var index = 0; var committed = false
        val engine = MockEngine { call ->
            val path = call.url.encodedPath
            assertEquals(workspace, call.headers["x-ft-workspace-id"])
            val base = "/api/v1/cash-mutations/plans"
            val current = "$base/${plan.getValue("plan_id").jsonPrimitive.content}"
            val body = when {
                path == base -> {
                    assertEquals(HttpMethod.Post, call.method)
                    val step = previews[index++].jsonObject
                    val actual = Json.parseToJsonElement((call.body as TextContent).text).jsonObject
                    for ((key, rawExpected) in step.getValue("request").jsonObject) {
                        val expected = if (key == "relation_additions") JsonArray(rawExpected.jsonArray.map { item ->
                            JsonObject(item.jsonObject.filterKeys { it != "subtype" })
                        }) else rawExpected
                        if (expected == JsonNull) assertTrue(actual[key] == null || actual[key] == JsonNull, key)
                        else if (expected == JsonArray(emptyList())) assertEquals(expected, actual[key] ?: JsonArray(emptyList()), key)
                        else assertEquals(expected, actual[key], key)
                        if (key == "relation_additions") assertTrue(actual[key]!!.jsonArray.all { "subtype" !in it.jsonObject })
                    }
                    step.getValue("body")
                }
                path == "$current/commit" -> {
                    assertEquals(HttpMethod.Post, call.method); assertEquals(capture.getValue("key").jsonPrimitive.content, call.headers["Idempotency-Key"])
                    assertEquals(plan.getValue("plan_revision"), Json.parseToJsonElement((call.body as TextContent).text).jsonObject["expected_plan_revision"])
                    committed = true; receipt
                }
                path.startsWith("$current/items/") -> capture.getValue("items").jsonArray.single { it.jsonObject.getValue("preview_item_id").jsonPrimitive.content == path.substringAfterLast('/') }
                path == current -> { assertEquals(HttpMethod.Get, call.method); plan }
                else -> error("unexpected $path")
            }
            respond(body.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
        try {
            val repository = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace))
            for (step in previews) {
                val result = repository.preview(request(step.jsonObject.getValue("request").jsonObject))
                assertEquals(step.jsonObject.getValue("body").jsonObject.getValue("plan_id").jsonPrimitive.content, result.planId)
            }
            val current = repository.plan(plan.getValue("plan_id").jsonPrimitive.content)
            assertTrue(current.canCommit); assertTrue(current.items.isNotEmpty())
            for (item in capture.getValue("items").jsonArray) {
                val details = repository.item(current.planId, item.jsonObject.getValue("preview_item_id").jsonPrimitive.content)
                assertEquals(item.jsonObject.getValue("members").jsonArray.size, details.members.size)
                assertTrue(details.relationChoices.isNotEmpty())
            }
            val result = repository.commit(ImportFrozenCommand(current.planId, current.revision, capture.getValue("key").jsonPrimitive.content))
            assertTrue(result.committed); assertEquals("mutation", result.operationKind); assertEquals(confirmed, result.summary["relations_confirmed"])
            assertEquals(receipt.getValue("receipt_id").jsonPrimitive.content, result.receiptId); assertTrue(committed); assertEquals(previews.size, index)
        } finally { client.close() }
    }
}
