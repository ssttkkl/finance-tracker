package com.finance.tracker

import com.finance.tracker.core.TokenStore
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class CashCreationApiTest {
    @Test fun incompleteLocalSuccessStaysPendingUntilTheOriginalReceiptIsVerified() = runTest {
        val pending = pendingRecord("original-key")
        val receipt = com.finance.tracker.business.contracts.CashMutationReceiptDto(
            receiptId = "one", operationKind = pending.command.kind, committed = true,
            createdAt = "2026-11-19T00:00:00Z", ledgerSeq = "1", status = "success",
        )
        val stored = pending.copy(command = pending.command.copy(storedReceipt = receipt))
        val journal = MemoryCreationJournal(stored)
        var calls = 0
        val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/v1/cash-mutations/receipts/by-key", request.url.encodedPath)
            assertEquals(pending.command.id, request.url.parameters["key"])
            val id = if (++calls == 1) JsonNull else JsonPrimitive("42")
            respond("""{"receipt_id":"one","committed":true,"operation_kind":"cash_create_manual",
                "created_at":"2026-11-19T00:00:00Z","ledger_seq":"1","retained_transaction_id":$id,
                "commit_outcome":null,"status":"success"}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val bound = api.boundTo(ApiCredentialSnapshot("token", "https://api.example.test"), "workspace", "owner@example.test")
            val repo = KtorCashCreationRepository(object : CashBusinessOperations {
                override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T = action(bound)
            }) { journal }
            suspend fun resume() = repo.saveRecovery(stored, "workspace", "owner@example.test", lookupFirst = true)
            assertEquals("unknown", assertFailsWith<DomainFailure> { resume() }.commitState)
            repo.acknowledgeRecovery(stored.command.id, "workspace", "owner@example.test")
            assertEquals(stored, journal.read())
            resume()
            assertEquals("42", journal.read()?.command?.receipt?.retainedTransactionId)
            resume()
            assertEquals(2, calls)
            repo.acknowledgeRecovery(stored.command.id, "workspace", "owner@example.test")
            assertNull(journal.read())
        } finally { api.close() }
    }

    @Test fun transfersOnlyUseTheScopedCommandWithTheOriginalAmount() = runTest {
        val requests = mutableListOf<String>()
        val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine { request ->
            requests += request.url.encodedPath
            assertEquals("transfer-key", request.headers["Idempotency-Key"])
            assertEquals("1,2", request.headers["X-FT-Account-IDs"])
            assertEquals("workspace", request.headers["X-FT-Workspace-ID"])
            val body = apiJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("12345678901234567890.0100", body.getValue("amount").jsonPrimitive.content)
            assertEquals("", body.getValue("note").jsonPrimitive.content)
            respond("""{"error":{"code":"invalid_record","message":"invalid","details":{"commit_state":"not_committed"}}}""",
                HttpStatusCode.UnprocessableEntity, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://api.example.test"), "workspace", "owner@example.test")
            val repo = KtorCashCreationRepository(object : CashBusinessOperations {
                override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T = action(fixed)
            })
            val input = StructuredObject(mapOf(
                "from_account" to "零钱", "to_account" to "储蓄", "amount" to "12345678901234567890.0100",
                "from_currency" to "CNY", "to_currency" to "CNY", "date" to "2026-11-19", "time" to "12:00", "note" to "",
            ).mapValues { StructuredText(it.value) })
            val failure = assertFailsWith<DomainFailure> {
                repo.save(CashCreationMode.TRANSFER, input, "transfer-key", listOf("1", "2"), "workspace", "owner@example.test")
            }
            assertEquals("invalid_record", failure.code)
            assertEquals(422, failure.status)
            assertEquals(listOf("/api/v1/cashflow/transfer/commands"), requests)
        } finally {
            api.close()
        }
    }

    @Test fun conflictingReceiptsCannotClearTheOriginalCommand() = runTest {
        val command = com.finance.tracker.client.freezeCashRecord(
            com.finance.tracker.client.NewCashRecord("1", "-1.20", "CNY", "2026-11-19T12:00:00Z", "consumption"),
            "Original", "write-key")
        val methods = mutableListOf<HttpMethod>()
        val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine { request ->
            methods += request.method
            val headers = headersOf(HttpHeaders.ContentType, "application/json")
            if (methods.size <= 2) {
                respond("""{"receipt_id":"one","committed":true,"operation_kind":"cash_create_manual","created_at":"2026-11-19T00:00:00Z","ledger_seq":"1","retained_transaction_id":"1","commit_outcome":null,"status":"success","commit_state":"unknown"}""",
                    HttpStatusCode.OK, headers)
            } else {
                respond("""{"error":{"code":"invalid_record","details":{"commit_state":"unknown"}},"commit_state":"not_committed"}""",
                    HttpStatusCode.BadRequest, headers)
            }
        })
        try {
            val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://api.example.test"), "workspace", "owner@example.test")
            for (lookup in listOf(false, true, false)) {
                val failure = assertFailsWith<com.finance.tracker.client.ClientOperationFailure> {
                    fixed.executeFixedCashCommand(command, lookupFirst = lookup)
                }
                assertEquals("result_unknown", failure.code)
                assertEquals("unknown", failure.commitState)
                assertEquals(command.id, failure.operationId)
            }
            assertEquals(listOf(HttpMethod.Post, HttpMethod.Get, HttpMethod.Post), methods)
        } finally { api.close() }
    }

    @Test fun contradictoryRejectionsKeepTheOriginalOperation() = runTest {
        val command = com.finance.tracker.client.freezeCashRecord(
            com.finance.tracker.client.NewCashRecord("1", "-1.20", "CNY", "2026-11-19T12:00:00Z", "consumption"),
            "Original", "write-key")
        val cases = listOf(
            HttpStatusCode.NotFound to """{"error":{"code":"receipt_not_found"},"receipt_id":"one"}""",
            HttpStatusCode.BadRequest to """{"error":{"code":"invalid_record","details":{"committed":true}},"commit_state":"not_committed"}""",
            HttpStatusCode.BadRequest to """{"error":{"code":"invalid_record","receipt_id":"one"}}""",
            HttpStatusCode.BadRequest to """{"error":{"code":"invalid_record"},"commit_state":null}""",
            HttpStatusCode.RequestTimeout to """{"error":{"code":"invalid_record"},"commit_state":"not_committed"}""",
            HttpStatusCode.ServiceUnavailable to """{"error":{"code":"invalid_record"},"commit_state":"not_committed"}""",
        )
        for ((status, payload) in cases) {
            val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine {
                if (status == HttpStatusCode.NotFound) assertEquals(HttpMethod.Get, it.method)
                respond(payload, status, headersOf(HttpHeaders.ContentType, "application/json"))
            })
            try {
                val fixed = api.boundTo(ApiCredentialSnapshot("token", "https://api.example.test"), "workspace", "owner@example.test")
                val failure = assertFailsWith<com.finance.tracker.client.ClientOperationFailure> {
                    fixed.executeFixedCashCommand(command, lookupFirst = status == HttpStatusCode.NotFound)
                }
                assertEquals("result_unknown", failure.code)
                assertEquals("unknown", failure.commitState)
                assertEquals(command.id, failure.operationId)
            } finally { api.close() }
        }
    }

    @Test fun keyedSaveNeverCrossesAUserInTheSameWorkspace() = runTest {
        var requests = 0
        val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine {
            requests++
            val status = if (requests == 1) "success" else "unrecognized"
            respond("""{"receipt_id":"one","committed":true,"operation_kind":"cash_create_manual","created_at":"2026-11-19T00:00:00Z","ledger_seq":"1","retained_transaction_id":"1","commit_outcome":null,"status":"$status"}""",
                HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        try {
            val bound = api.boundTo(ApiCredentialSnapshot("other-token", "https://api.example.test"), "workspace", "other@example.test")
            val operations = object : CashBusinessOperations {
                override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T =
                    action(bound)
            }
            val repo = KtorCashCreationRepository(operations)
            val input = StructuredObject(mapOf(
                "account_name" to StructuredText("Original account"), "amount" to StructuredText("-1.20"),
                "currency" to StructuredText("CNY"), "occurred_at" to StructuredText("2026-11-19T12:00:00Z"),
                "record_type" to StructuredText("consumption"),
            ))
            assertFailsWith<CancellationException> {
                repo.save(CashCreationMode.ORDINARY, input, "original", listOf("1"), "workspace", "owner@example.test")
            }
            assertEquals(0, requests)
            repo.save(CashCreationMode.ORDINARY, input, "new", listOf("1"), "workspace", "other@example.test")
            assertEquals(1, requests)
            for (resume in listOf(false, true)) {
                val failure = assertFailsWith<DomainFailure> {
                    if (resume) repo.resume(CashCreationMode.ORDINARY, input, "unknown", listOf("1"), "workspace", "other@example.test")
                    else repo.save(CashCreationMode.ORDINARY, input, "unknown", listOf("1"), "workspace", "other@example.test")
                }
                assertEquals("result_unknown", failure.code)
            }
        } finally {
            api.close()
        }
    }

    @Test fun theJournalReleasesOnlyACertainOriginalRejection() = runTest {
        val journal = MemoryCreationJournal()
        val requests = mutableListOf<Pair<HttpMethod, String>>()
        val api = FinanceApiClient({ "https://api.example.test" }, CreationTokenStore(), MockEngine { request ->
            assertNotNull(journal.read())
            requests += request.method to request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            if (request.headers["Idempotency-Key"] == "invalid-record") {
                respond("""{"error":{"code":"invalid_record"}}""", HttpStatusCode.UnprocessableEntity, json)
            } else {
                respond("""{"error":{"code":"workspace_forbidden"}}""", HttpStatusCode.Forbidden, json)
            }
        })
        try {
            val bound = api.boundTo(ApiCredentialSnapshot("owner-token", "https://api.example.test"), "workspace", "owner@example.test")
            val operations = object : CashBusinessOperations {
                override suspend fun <T> run(write: Boolean, action: suspend (FinanceApiClient) -> T): T =
                    action(bound)
            }
            val repo = KtorCashCreationRepository(operations) { journal }
            val draft = CashCreationDraft(CashOrdinaryInput(emptyMap()), CashTransferInput())
            val frozen = com.finance.tracker.client.freezeCashRecord(
                com.finance.tracker.client.NewCashRecord("1", "-1.20", "CNY", "2026-11-19T12:00:00Z", "consumption"),
                "Original", "invalid-record")
            val failure = assertFailsWith<DomainFailure> {
                repo.saveRecovery(CashCreationRecovery(frozen, draft), "workspace", "owner@example.test", lookupFirst = false)
            }
            assertEquals("not_committed", failure.commitState)
            assertNull(journal.read())
            val denied = CashCreationRecovery(frozen.copy(id = "permission-changed"), draft)
            assertEquals(403, assertFailsWith<DomainFailure> {
                repo.saveRecovery(denied, "workspace", "owner@example.test", lookupFirst = false)
            }.status)
            assertEquals(denied, journal.read())
            assertEquals(403, assertFailsWith<DomainFailure> {
                repo.saveRecovery(denied, "workspace", "owner@example.test", lookupFirst = true)
            }.status)
            assertEquals(denied, journal.read())
            assertEquals(listOf(HttpMethod.Post, HttpMethod.Post, HttpMethod.Get), requests.map { it.first })
        } finally { api.close() }
    }
}
private class CreationTokenStore : TokenStore {
    override suspend fun get() = "isolated-token"
    override suspend fun set(value: String) {}
    override suspend fun clear() {}
}
