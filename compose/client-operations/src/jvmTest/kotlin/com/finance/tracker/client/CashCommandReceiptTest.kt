package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashImportCommitOutcomeDto
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CashCommandReceiptTest {
    private val record = freezeCashRecord(
        NewCashRecord("1", "-2.00", "CNY", "2026-10-10T00:00:00Z", "consumption"), "A", "record-key",
    )
    private val transfer = freezeCashTransfer(
        NewCashTransfer("1", "2", "2.00", "CNY", "CNY", "2026-10-10", "12:00"), "A", "B", "transfer-key",
    )
    private fun success(command: ClientPendingCommand) = CashMutationReceiptDto(
        receiptId = "receipt", operationKind = command.kind, committed = true,
        createdAt = "2026-10-10T00:00:00Z", ledgerSeq = "1", status = "success", retainedTransactionId = "2",
    )

    @Test fun journalContainsOnlyCurrentCashOperationFields() {
        val fields = Json { encodeDefaults = true }.encodeToJsonElement(record).jsonObject.keys
        assertEquals(setOf("id", "kind", "path", "body", "accountIds", "receipt", "planId"), fields)
    }

    @Test fun onlyVerifiedReceiptsProveSuccessOrFailure() {
        for (command in listOf(record, transfer)) {
            val ok = success(command)
            val failed = ok.copy(status = "failed", retainedTransactionId = null,
                commitOutcome = CashImportCommitOutcomeDto(true, false, listOf("account_changed")))
            assertEquals(ok, validateCashCommandReceipt(command, ok).receipt)
            assertEquals("not_committed", assertFailsWith<ClientOperationFailure> {
                validateCashCommandReceipt(command, failed)
            }.commitState)
            for (receipt in listOf(ok.copy(status = null), ok.copy(status = "other"), ok.copy(createdAt = ""),
                ok.copy(createdAt = "not-a-date"), ok.copy(ledgerSeq = "+1"), ok.copy(ledgerSeq = "01"),
                ok.copy(retainedTransactionId = "02"), ok.copy(ledgerSeq = "-1"), ok.copy(ledgerSeq = "x"), ok.copy(retainedTransactionId = null),
                ok.copy(retainedTransactionId = "0"), failed.copy(retainedTransactionId = "7"),
                ok.copy(commitOutcome = failed.commitOutcome), ok.copy(operationKind = "mutation"))) {
                val problem = assertFailsWith<ClientOperationFailure> { validateCashCommandReceipt(command, receipt) }
                assertEquals("unknown", problem.commitState)
                assertEquals(command.id, problem.operationId)
            }
        }
    }

    @Test fun assistantWithoutTheOriginalBodyCannotResubmit() = runBlocking {
        val cleared = record.copy(body = "")
        var lookups = 0
        val problem = assertFailsWith<ClientOperationFailure> {
            executeCashCommand(cleared, true, { lookups++; null }, { error("unexpected submission") })
        }
        assertEquals("unknown", problem.commitState)
        assertEquals(1, lookups)
        val ok = success(record)
        assertEquals(ok, executeCashCommand(cleared, false, { ok }, { error("unexpected submission") }).receipt)
    }

    @Test fun unverifiedLocalReceiptCanOnlyTriggerOriginalLookup() = runBlocking {
        val ok = success(transfer)
        val stored = transfer.copy(storedReceipt = ok.copy(status = null))
        val lookups = mutableListOf<String>()
        val failure = assertFailsWith<ClientOperationFailure> {
            executeCashCommand(stored, false, { lookups += it; null }, { error("unexpected submission") })
        }
        assertEquals("unknown", failure.commitState)
        assertEquals(ok, executeCashCommand(stored, true, { lookups += it; ok }, { error("unexpected submission") }).receipt)
        assertEquals(listOf(stored.id, stored.id), lookups)
        assertEquals(ok, executeCashCommand(transfer.copy(storedReceipt = ok), true,
            { error("unexpected lookup") }, { error("unexpected submission") }).receipt)
    }
}
