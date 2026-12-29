package com.finance.tracker.data

import com.finance.tracker.domain.AssistantConversation
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.domain.AssistantWriteState
import com.finance.tracker.client.ClientPendingCommand
import com.finance.tracker.domain.LedgerAssistantToolStatus
import com.finance.tracker.domain.validateAssistantCounterpartyAccount
import com.finance.tracker.business.contracts.AccountReferenceDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerAssistantConfirmationTest {
    @Test fun viewExposesPendingWriteWithoutChangingTheStoredConversation() {
        val card = LedgerAssistantDraft("local", "call", JsonObject(mapOf("note" to JsonPrimitive("private"))))
        val chat = LedgerAssistantConversation("chat", "now").withConfirmation(card)
        assertEquals(AssistantWriteState.NOT_SUBMITTED, chat.toDomain().draft?.writeState)
        val command = ClientPendingCommand("key", "cash_create_manual", "/", "body", listOf("1"))
        val pending = chat.withConfirmation(card.copy(command = command))
        val stored = Json.encodeToString(pending)
        val display = pending.toDomain()
        assertTrue(display.hasUnresolvedWrite)
        assertEquals(AssistantWriteState.PENDING, display.messages.single().confirmation?.writeState)
        assertEquals("private", display.draft?.fields?.get("note"))
        assertEquals(stored, Json.encodeToString(pending))
        assertTrue("display" !in stored && "private" !in display.messages.toString())
        assertTrue(Json.decodeFromString<LedgerAssistantConversation>(stored).toDomain().hasUnresolvedWrite)

        val receipt = CashMutationReceiptDto(
            receiptId = "receipt", operationKind = command.kind, committed = true,
            createdAt = "2026-10-10T00:00:00Z", ledgerSeq = "1", status = "success", retainedTransactionId = "2",
        )
        fun restored(result: CashMutationReceiptDto): AssistantConversation {
            val saved = card.copy(command = command.copy(storedReceipt = result))
            val encoded = Json.encodeToString(pending.withConfirmation(saved))
            return Json.decodeFromString<LedgerAssistantConversation>(encoded).toDomain()
        }
        val success = restored(receipt)
        assertEquals(AssistantWriteState.SAVED, success.draft?.writeState)
        assertTrue(!success.hasUnresolvedWrite)
        val conflict = restored(receipt.copy(committed = false))
        assertEquals(AssistantWriteState.PENDING, conflict.draft?.writeState)
        assertTrue(conflict.hasUnresolvedWrite)
    }

    @Test fun topLevelDraftIsNotAnAuthorizedConversation() {
        assertFailsWith<kotlinx.serialization.SerializationException> {
            Json.decodeFromString<LedgerAssistantConversation>(
                """{"id":"chat","updatedAt":"2026-12-07T00:00:00Z","draft":{"localId":"first","toolCallId":"tool1","fields":{}}}""",
            )
        }
    }
    @Test fun accountAttributesDescribeOnlyWhatTheUserEntered() {
        assertTrue(validateAssistantCounterpartyAccount(null, emptyList()))
        assertTrue(validateAssistantCounterpartyAccount(" 1234 ", listOf("tail")))
        assertTrue(validateAssistantCounterpartyAccount("尾号＊1234", listOf("masked")))
        assertTrue(validateAssistantCounterpartyAccount("12345", listOf("full")))
        assertTrue(!validateAssistantCounterpartyAccount("1234", listOf("full")))
        assertTrue(!validateAssistantCounterpartyAccount("12345", listOf("masked", "reconstructed")))
        assertTrue(!validateAssistantCounterpartyAccount("****1234", listOf("full")))
    }

    @Test
    fun ordinaryRecordSendsTheSameInstantInUtcAcrossTheDateBoundary() {
        val accounts = listOf(AccountReferenceDto(1, "Cash", "cash", currencies = listOf("CNY")))
        val fields = Json.decodeFromString<JsonObject>("""{
            "record_type":"consumption","account_id":"1","currency":"CNY",
            "amount":"36.50","occurred_at":"2026-12-05T01:00:00+08:00"
        }""")
        val command = freezeAssistantRecord(fields, accounts, "stable-key")
        val body = Json.decodeFromString<JsonObject>(command.body)
        assertEquals(JsonPrimitive("2026-12-04T17:00:00Z"), body["occurred_at"])
        assertEquals(JsonPrimitive("-36.50"), body["amount"])
    }

    @Test
    fun closingTheOriginalToolRetainsTheMessageAndOnlyReplacementExpiresIt() {
        val first = LedgerAssistantDraft("first", "tool1", JsonObject(emptyMap()))
        val second = LedgerAssistantDraft("second", "tool2", JsonObject(emptyMap()))
        val restored = LedgerAssistantConversation("chat", "2026-12-07T00:00:00Z").withConfirmation(first)
        assertEquals(first, restored.draft)
        val cancelled = restored.withConfirmation(first.copy(cancelled = true, supersededByInput = true)).withConfirmation(null)
        assertNull(cancelled.draft)
        assertEquals(false, cancelled.messages.single().confirmation?.expired)
        val nextTrace = LedgerAssistantMessage(toolTrace = LedgerAssistantToolTrace(
            "run_script", JsonObject(emptyMap()), LedgerAssistantToolStatus.WAITING, draftId = second.localId,
        ))
        val installed = cancelled.copy(messages = cancelled.messages + nextTrace).withConfirmation(second)
        val reopened = Json.decodeFromString<LedgerAssistantConversation>(Json.encodeToString(installed))
        assertEquals(second, reopened.draft)
        assertTrue(reopened.messages.first().confirmation?.expired == true)
    }

    @Test
    fun freezesAnInternalTransferThroughTheExistingCommandWithExactAmounts() {
        val accounts = listOf(
            AccountReferenceDto(1, "Cash", "cash", currencies = listOf("CNY")),
            AccountReferenceDto(2, "Card", "cash", currencies = listOf("USD", "CNY")),
        )
        val fields = Json.decodeFromString<JsonObject>("""{
            "record_type":"transfer","from_account_id":"1","to_account_id":"2","from_currency":"CNY",
            "to_currency":"USD","amount":"20.50","to_amount":"2.95","occurred_at":"2026-12-07T08:35:00+08:00"
        }""")
        val command = freezeAssistantRecord(fields, accounts, "stable-key")
        assertEquals("cash_create_transfer", command.kind)
        assertEquals("stable-key", command.id)
        assertEquals(listOf("1", "2"), command.accountIds)
        val body = Json.decodeFromString<JsonObject>(command.body)
        assertEquals(JsonPrimitive("20.50"), body["amount"])
        assertEquals(JsonPrimitive("2.95"), body["to_amount"])
        assertEquals(JsonPrimitive("00:35:00"), body["time"])
        assertFailsWith<IllegalArgumentException> {
            freezeAssistantRecord(JsonObject(fields - "to_amount"), accounts, "stable-key")
        }

        val sameCurrency = JsonObject(fields - "to_amount" + ("to_currency" to JsonPrimitive("CNY")))
        assertNull(Json.decodeFromString<JsonObject>(freezeAssistantRecord(sameCurrency, accounts, "same").body)["to_amount"])
    }
}
