package com.finance.tracker

import com.finance.tracker.data.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class CashSourcePresenceApiTest {
    @Test fun sourceBodyPresenceKeepsUnknownSeparateFromExplicitClear() = runTest {
        for (presence in listOf<Boolean?>(null, false, true)) {
            val issue = buildJsonObject {
                put("issue_id", "31"); put("revision", 1); put("code", "source_update_pending"); put("message", "账单有更新")
                put("blocking_scope", "none"); put("next_action", "resolve_issue")
                put("allowed_resolutions", buildJsonArray { add("keep_existing") })
                put("pending_fields", buildJsonObject {}); put("pending_source_payload", JsonNull)
                put("candidates", JsonArray(emptyList()))
                if (presence != null) put("pending_source_payload_present", presence)
            }
            val response = buildJsonObject {
                put("transaction_id", "11"); put("record_origin", "import"); put("state", "posted"); put("row_revision", 2)
                put("confirmation_status", "pending")
                putJsonObject("fields") {
                    put("note", "原文"); put("counterparty", "商家"); put("counterparty_account", "")
                    put("source_payload", JsonNull); put("occurred_at", JsonNull)
                    put("amount", "-5"); put("currency", "CNY")
                }
                putJsonObject("entry") {
                    put("entry_id", "1"); put("revision", 2)
                    putJsonObject("fields") {
                        put("note", "原文"); put("category_id", JsonNull); put("counterparty", "商家")
                        put("counterparty_account", ""); putJsonArray("counterparty_account_attrs") {}
                    }
                    putJsonArray("manual_fields") {}; putJsonArray("editable_fields") {}
                    put("supports_transfer_edit", false); put("original_note", "原文"); put("original_note_token", "token")
                }
                put("issues", JsonArray(listOf(issue)))
                putJsonArray("editable_fields") {}; putJsonArray("relations") {}; putJsonArray("component_choices") {}
            }
            val origin = "https://api.example.test"
            val api = FinanceApiClient({ origin }, MemoryTokenStore("test-token"), MockEngine { request ->
                assertEquals("/api/v1/cash-ledger/record", request.url.encodedPath)
                assertEquals("Bearer test-token", request.headers[HttpHeaders.Authorization])
                assertEquals(listOf("w"), request.headers.getAll("X-FT-Workspace-ID"))
                respond(response.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            })
            try {
                val bound = api.boundTo(ApiCredentialSnapshot("test-token", origin), "w")
                val record = KtorCashMaintenanceRepository(bound).record("11")
                assertEquals(presence, record.issues.single().pendingSourcePayloadPresent)
                assertNull(record.issues.single().pendingSourcePayload)
            } finally { api.close() }
        }
    }
}
