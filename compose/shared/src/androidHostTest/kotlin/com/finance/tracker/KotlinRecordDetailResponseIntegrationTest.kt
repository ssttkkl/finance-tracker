package com.finance.tracker

import com.finance.tracker.data.*
import com.finance.tracker.domain.StructuredObject
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class KotlinRecordDetailResponseIntegrationTest {
    @Test fun actualDetailDecodesFieldsEntriesIssuesRelationsAndSourcePayload() = runTest {
        for (backend in RustResponseFixtures.databases) verifyDetails(RustResponseFixtures(backend))
    }

    private suspend fun verifyDetails(fixtures: RustResponseFixtures) {
        var seenDraft = false
        var seenEntry = false
        var seenRelation = false
        var seenProjection = false
        var seenAmbiguousCandidate = false
        var seenSourcePayload = false
        for (name in listOf("precise-record", "draft-record", "purchase-record", "refund-record", "ambiguous-record")) {
            val capture = fixtures.load(name)
            val workspace = capture.getValue("workspace").jsonPrimitive.content
            val body = capture.getValue("body").jsonPrimitive.content
            val expected = Json.parseToJsonElement(body).jsonObject
            val transaction = expected.getValue("transaction_id").jsonPrimitive.content
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/api/v1/cash-ledger/record", request.url.encodedPath)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                val sent = Json.parseToJsonElement((request.body as TextContent).text)
                assertEquals(buildJsonObject { put("transaction_id", transaction) }, sent)
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val detail = client.forCapturedWorkspace(workspace).onlineCashRecord(transaction)
                assertEquals(transaction, detail.transactionId)
                assertEquals(expected.getValue("state").jsonPrimitive.content, detail.state)
                assertEquals(expected.getValue("row_revision").jsonPrimitive.long, detail.rowRevision)
                assertEquals(expected.getValue("confirmation_status").jsonPrimitive.content, detail.confirmationStatus)
                assertEquals(expected.getValue("record_origin").jsonPrimitive.content, detail.recordOrigin)
                assertEquals(expected.getValue("editable_fields").jsonArray.map { it.jsonPrimitive.content }, detail.editableFields)
                assertEquals(expected.getValue("fields").jsonObject, detail.fields)
                val fields = detail.fields
                assertEquals(expected.getValue("fields").jsonObject.getValue("amount"), fields["amount"])
                assertEquals(expected.getValue("fields").jsonObject.getValue("occurred_at"), fields["occurred_at"])
                assertEquals(expected.getValue("fields").jsonObject.getValue("components"), fields["components"])
                if (fields["source_payload"] is JsonObject) {
                    seenSourcePayload = true
                    assertIs<StructuredObject>(fields["source_payload"]!!.toStructuredValue())
                }
                if (expected.getValue("state").jsonPrimitive.content == "draft") seenDraft = true
                expected["entry"]?.takeIf { it != JsonNull }?.jsonObject?.let { entry ->
                    seenEntry = true
                    val actual = assertNotNull(detail.entry)
                    assertEquals(entry.getValue("entry_id").jsonPrimitive.content, actual.entryId)
                    assertEquals(entry.getValue("revision").jsonPrimitive.long, actual.revision)
                    assertEquals(entry.getValue("manual_fields").jsonArray.map { it.jsonPrimitive.content }, actual.manualFields)
                    assertEquals(entry.getValue("editable_fields").jsonArray.map { it.jsonPrimitive.content }, actual.editableFields)
                    assertEquals(entry.getValue("supports_transfer_edit").jsonPrimitive.boolean, actual.supportsTransferEdit)
                    assertEquals(entry.getValue("fields").jsonObject, actual.fields)
                }
                val issues = expected.getValue("issues").jsonArray
                assertEquals(issues.size, detail.issues.size)
                issues.forEachIndexed { index, item ->
                    val issue = item.jsonObject
                    val actual = detail.issues[index]
                    assertEquals(issue.getValue("issue_id").jsonPrimitive.content, actual.issueId)
                    assertEquals(issue.getValue("revision").jsonPrimitive.long, actual.revision)
                    assertEquals(issue.getValue("allowed_resolutions").jsonArray.map { it.jsonPrimitive.content }, actual.allowedResolutions)
                    assertEquals(issue.getValue("pending_fields").jsonObject, actual.pendingFields)
                    assertEquals(issue["pending_source_payload_present"], actual.pendingSourcePayloadPresent?.let(::JsonPrimitive) ?: JsonNull)
                    val candidates = issue["candidates"]?.jsonArray ?: JsonArray(emptyList())
                    assertEquals(candidates.size, actual.candidates.size)
                    if (candidates.isNotEmpty()) {
                        assertEquals("source_identity_ambiguous", actual.code)
                        seenAmbiguousCandidate = true
                        actual.candidates.forEachIndexed { position, candidate ->
                            val expectedCandidate = candidates[position].jsonObject
                            assertEquals(expectedCandidate.getValue("transaction_id").jsonPrimitive.content, candidate.transactionId)
                            assertEquals(expectedCandidate.getValue("row_revision").jsonPrimitive.long, candidate.rowRevision)
                            assertEquals(expectedCandidate.getValue("state").jsonPrimitive.content, candidate.state)
                        }
                    }
                }
                val relations = expected.getValue("relations").jsonArray
                assertEquals(relations.size, detail.relations.size)
                if (relations.isNotEmpty()) seenRelation = true
                relations.forEachIndexed { index, item ->
                    val relation = item.jsonObject
                    val actual = detail.relations[index]
                    assertEquals(relation.getValue("relation_id").jsonPrimitive.content, actual.relationId)
                    assertEquals(relation.getValue("kind").jsonPrimitive.content, actual.kind)
                    assertEquals(relation.getValue("state").jsonPrimitive.content, actual.state)
                    assertEquals(relation.getValue("active").jsonPrimitive.boolean, actual.active)
                    assertEquals(relation.getValue("row_revision").jsonPrimitive.long, actual.rowRevision)
                    assertEquals(relation["decision_group_id"], actual.decisionGroupId?.let(::JsonPrimitive) ?: JsonNull)
                }
                expected["projection_ref"]?.takeIf { it != JsonNull }?.jsonObject?.let { projection ->
                    seenProjection = true
                    val actual = assertNotNull(detail.projectionRef)
                    assertEquals(projection.getValue("projection_id").jsonPrimitive.content, actual.projectionId)
                    assertEquals(projection.getValue("projection_version").jsonPrimitive.long, actual.projectionVersion)
                    assertEquals(projection.getValue("attention_count").jsonPrimitive.long, actual.attentionCount)
                    assertEquals(transaction, actual.transactionId)
                    assertEquals("cash-entry:${assertNotNull(detail.entry).entryId}", actual.projectionId)
                }
                if (name == "purchase-record" || name == "refund-record") {
                    assertEquals("refund_offset", detail.relations.single().kind)
                    assertEquals(if (name == "purchase-record") "-28" else "28", fields.getValue("amount").jsonPrimitive.content)
                }
                val domain = detail.toDomain()
                assertEquals(detail.transactionId, domain.transactionId)
                assertEquals(detail.rowRevision, domain.rowRevision)
                assertEquals(detail.fields, domain.fields.toJsonObject())
                assertEquals(detail.relations.map { it.relationId }, domain.relations.map { it.relationId })
                assertEquals(detail.relations.map { it.state }, domain.relations.map { it.state })
                assertEquals(detail.issues.map { it.allowedResolutions }, domain.issues.map { it.allowedResolutions })
                assertEquals(detail.issues.map { it.candidates.map { candidate -> candidate.transactionId } },
                    domain.issues.map { issue -> issue.candidates.map { it.transactionId } })
                assertEquals(detail.entry?.entryId, domain.entry?.entryId)
                assertEquals(detail.entry?.editableFields, domain.entry?.editableFields)
                assertEquals(detail.projectionRef?.projectionId, domain.projectionRef?.projectionId)
                assertEquals(detail.projectionRef?.projectionVersion, domain.projectionRef?.projectionVersion)
                detail.issues.zip(domain.issues).forEach { (actual, mapped) ->
                    val body = actual.pendingSourcePayload
                    if (body != null) assertEquals(body, mapped.pendingSourcePayload?.toJsonObject())
                }
            } finally { client.close() }
        }
        assertTrue(seenDraft); assertTrue(seenEntry); assertTrue(seenRelation)
        assertTrue(seenProjection); assertTrue(seenAmbiguousCandidate); assertTrue(seenSourcePayload)
    }

    @Test fun sourcesReturnExactOriginalFieldsAndMatchCurrentRecordInOneRequest() = runTest {
        for (backend in RustResponseFixtures.databases) {
            val fixtures = RustResponseFixtures(backend)
            val capture = fixtures.load("precise-sources")
            val workspace = capture.getValue("workspace").jsonPrimitive.content
            val body = capture.getValue("body").jsonPrimitive.content
            val record = fixtures.load("precise-record")
            assertEquals(workspace, record.getValue("workspace").jsonPrimitive.content)
            val expected = Json.parseToJsonElement(record.getValue("body").jsonPrimitive.content).jsonObject
            val projection = expected.getValue("projection_ref").jsonObject
            val id = projection.getValue("projection_id").jsonPrimitive.content
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/api/v1/cash-ledger/sources", request.url.encodedPath)
                assertEquals(workspace, request.headers["x-ft-workspace-id"])
                val sent = Json.parseToJsonElement((request.body as TextContent).text)
                assertEquals(buildJsonObject { put("projection_id", id) }, sent)
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = FinanceApiClient({ "https://api.example.invalid" }, CategoryTokenStore(), engine)
            try {
                val sources = KtorCashMaintenanceRepository(client.forCapturedWorkspace(workspace)).sources(id)
                assertEquals(1, engine.requestHistory.size)
                assertEquals(projection.getValue("projection_version").jsonPrimitive.long, sources.projectionVersion)
                assertEquals(id, sources.projection.projectionId)
                val source = sources.members.single()
                assertEquals(expected.getValue("transaction_id").jsonPrimitive.content, source.transactionId)
                assertEquals("零钱", source.accountName)
                val component = source.components.single()
                assertEquals(source.accountName, component.accountName)
                assertEquals("-28", component.amount)
                assertEquals("CNY", component.currency)
                val raw = assertIs<StructuredObject>(source.sourcePayload).toJsonObject()
                assertEquals("98765432101234567890123456789", raw.getValue("订单").jsonPrimitive.content)
                assertEquals("0.123456789012345678901", raw.getValue("汇率").jsonPrimitive.content)
                assertEquals(expected.getValue("relations").jsonArray.size, source.relations.size)
                assertEquals(expected.getValue("fields").jsonObject, source.fields.toJsonObject())
            } finally { client.close() }
        }
    }
}
