package com.finance.tracker

import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class CashImportLifecycleRepositoryTest {
    @Test fun unknownReceiptFailureKeepsRecoveryControlWithoutPrivateCause() = runTest {
        val api = FinanceApiClient({ "https://api.example.test" }, LifecycleTokenStore(), MockEngine {
            respond("""{"error":{"code":"commit_state_unknown","message":"private SQL /private/file"},"receipt_id":"receipt1","commit_state":"unknown"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType,"application/json"))
        })
        val failure = assertFailsWith<ApiFailure> { api.readCashMutationReceipt("receipt1") }.toDomainFailure()
        assertEquals("receipt1", failure.receiptId)
        assertEquals("unknown", failure.commitState)
        assertEquals("commit_state_unknown", failure.message)
        assertIs<ApiFailure>(failure.cause)
        api.close()
    }


    @Test fun memberFieldsAndDifferencesRemainStructuredAndExact() {
        val detail = apiJson.decodeFromString<CashPlanItemDetailDto>(DETAIL).toDomain()
        val fields = detail.members.single().fields.fields
        assertEquals(StructuredText("12345678901234567890.0100"), fields["amount"])
        assertEquals(StructuredNull, fields["note"])
        assertEquals(StructuredNumber("9007199254740993"), fields["source_snapshot"]?.let { (it as StructuredObject).fields["number"] })
        assertEquals(StructuredNull, detail.fieldDiffs.single().effective)
        assertEquals("protected", detail.fieldDiffs.single().resolution)
        assertEquals("sg_joint", detail.relationChoices.single().suggestionId)
        assertEquals(listOf("f1:r1", "f1:r2"), detail.relationChoices.single().members.map { it.rowRef })
        assertEquals("candidate1", detail.relationChoices.single().candidates.single().candidateId)
        assertEquals("removed", detail.relationEffects.single().effect)
    }

    @Test fun receiptResultsAndResolveRetainCurrentReferencesWithoutGuessing() {
        val receipt = apiJson.decodeFromString<CashMutationReceiptDto>(RECEIPT).toDomain()
        assertEquals("partial", receipt.status)
        assertEquals(2L, receipt.pendingItemCount)
        assertEquals(1L, receipt.summary["skipped"])
        assertEquals(receipt, CashMutationResolveDto("committed", apiJson.decodeFromString<CashMutationReceiptDto>(RECEIPT)).toDomain().receipt)
        val result = """{"items":[{"result_id":"r1","result_kind":"row","item_ref":"f1:r1","outcome":"skipped","code":"field_conflict","message":"字段已变化","transaction_id":"t1"}],"next_after":"9007199254740993","projection_refs":[{"transaction_id":"t1","projection_id":"p2"}],"projection_version":9}"""
        val page = apiJson.decodeFromString<CashMutationResultPageDto>(result).toDomain()
        assertEquals("9007199254740993", page.nextAfter)
        assertEquals("field_conflict", page.items.single().code)
        assertEquals(ImportProjectionRef("t1", "p2"), page.projectionRefs.single())
        assertEquals(9L, page.projectionVersion)
    }


    @Test fun accountCommandsPreserveStableIdRevisionAndExplicitFalsePatch() = runTest {
        var sent: JsonObject? = null
        val api = FinanceApiClient({ "https://api.example.test" }, LifecycleTokenStore(), MockEngine {
            sent = Json.parseToJsonElement(it.body.toByteArray().decodeToString()).jsonObject
            respond("""{"account_id":"9007199254740993","name":"账户","type":"cash","active":false,"currencies":["CNY"],"account_revision":8,"deleted":false,"receipt_id":"ar1","committed":true}""", headers = headersOf(HttpHeaders.ContentType,"application/json"))
        })
        val account = api.updateImportAccount("9007199254740993", 7,
            buildJsonObject { put("active", false) }, "account-own-key").toDomain()
        assertEquals("9007199254740993", account.accountId)
        assertEquals(8L, account.revision)
        assertFalse(account.active)
        assertEquals("ar1", account.receiptId)
        assertEquals(JsonPrimitive(false), sent!!["patch"]!!.jsonObject["active"])
        api.close()
    }


    @Test fun uploadInputsKeepPrivateFileDetailsOutOfTheirStringRepresentation() {
        assertFalse(ImportUpload("bad", LifecycleFile(true)).toString().contains("private"))
    }

}
private class LifecycleFile(private val fail: Boolean) : BoundedFileSource {
    override val name = "synthetic.csv"
    override val mediaType: String? = null
    override val size: Long? = null
    override suspend fun read(): ByteArray = error("unbounded read forbidden")
    override suspend fun readBounded(maxBytes: Int): ByteArray {
        if (fail) throw io.ktor.utils.io.errors.IOException("private local I/O")
        return byteArrayOf(1, 2, 3)
    }
}
private class LifecycleTokenStore : TokenStore {
    override suspend fun get(): String = "synthetic-token"
    override suspend fun set(value: String) = Unit
    override suspend fun clear() = Unit
}
private const val DETAIL = """{"preview_item_id":"item1","members":[{"row_ref":"f1:r1","planned_action":"save_draft","fields":{"amount":"12345678901234567890.0100","note":null,"source_snapshot":{"number":9007199254740993}},"editable_fields":["note","record_type"],"allowed_actions":["apply","defer"]}],"field_diffs":[{"row_ref":"f1:r1","field":"note","current":"人工","incoming":"来源","effective":null,"resolution":"protected"}],"issues":[],"relation_choices":[{"suggestion_id":"sg_joint","action":"defer","candidates":[{"candidate_id":"candidate1","member_refs":[{"transaction_id":"t2"}]}],"member_refs":[{"row_ref":"f1:r1"},{"row_ref":"f1:r2"}],"allowed_actions":["accept","defer","ignore"]}],"relation_effects":[{"relation_id":"rel1","kind":"refund_offset","effect":"removed","member_refs":[{"transaction_id":"t1"}]}]}"""
private const val RECEIPT = """{"receipt_id":"receipt1","plan_id":"ip_one","operation_kind":"import","committed":true,"created_at":"2026-01-01T00:00:00Z","status":"partial","summary":{"created_posted":1,"skipped":1},"needs_attention_count":2,"pending_item_count":2,"projection_version":9,"retry_context_status":"available","retry_context_expires_at":"2099-01-01T00:00:00Z"}"""
