package com.finance.tracker

import com.finance.tracker.client.NewCashRecord
import com.finance.tracker.client.freezeCashRecord
import com.finance.tracker.data.LedgerStorage
import com.finance.tracker.data.CashCreationJournal
import com.finance.tracker.domain.CashCreationDraft
import com.finance.tracker.domain.CashCreationMode
import com.finance.tracker.domain.CashCreationRequest
import com.finance.tracker.domain.StructuredObject
import com.finance.tracker.data.CashCreationRecovery
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput

internal const val journalToken = "synthetic-private-token"

internal fun LedgerStorage.testJournal() = checkNotNull(cashCreationJournal(journalToken))

internal fun pendingRecord(id: String = "pending-record") = CashCreationRecovery(
    freezeCashRecord(
        NewCashRecord("1", "-12345678901234567890.123456789012345678", "CNY", "2026-11-19T12:00:00Z", "consumption"),
        "Original", id,
    ),
    CashCreationDraft(CashOrdinaryInput(emptyMap()), CashTransferInput()),
)

internal class MemoryCreationJournal(private var stored: CashCreationRecovery? = null) : CashCreationJournal {
    override suspend fun read() = stored
    override suspend fun swap(previous: CashCreationRecovery?, next: CashCreationRecovery?): Boolean {
        if (stored != previous) return false
        stored = next
        return true
    }
}

internal fun newCashRequest(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>) =
    CashCreationRequest.New(key, CashCreationDraft(CashOrdinaryInput(emptyMap()), CashTransferInput(), mode), input, accountIds)
