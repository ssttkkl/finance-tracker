package com.finance.tracker.data

import com.finance.tracker.client.ClientPendingCommand
import com.finance.tracker.domain.CashCreationDraft
import com.finance.tracker.domain.CashCreationMode
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal interface CashCreationJournal {
    suspend fun read(): CashCreationRecovery?
    suspend fun swap(previous: CashCreationRecovery?, next: CashCreationRecovery?): Boolean
}

internal data class CashCreationRecovery(val command: ClientPendingCommand, val draft: CashCreationDraft) {
    override fun toString(): String = "CashCreationRecovery(command=$command)"

    fun encode(): String = Json.encodeToString(StoredCommand(command, StoredDraft(
        StoredOrdinary(draft.ordinary.values), StoredTransfer(draft.transfer), draft.mode,
    )))

    companion object {
        fun decode(text: String): CashCreationRecovery {
            val (command, draft) = Json.decodeFromString<StoredCommand>(text)
            return CashCreationRecovery(command, CashCreationDraft(
                CashOrdinaryInput(draft.ordinary.values), draft.transfer.input(), draft.mode,
            ))
        }
    }
}

@Serializable
private data class StoredCommand(val command: ClientPendingCommand, val draft: StoredDraft)

@Serializable
private class StoredDraft(
    val ordinary: StoredOrdinary, val transfer: StoredTransfer, val mode: CashCreationMode = CashCreationMode.ORDINARY,
)

@Serializable
private class StoredOrdinary(val values: Map<String, String>)

@Serializable
private class StoredTransfer(
    val fromAccountId: String = "", val toAccountId: String = "",
    val fromCurrency: String = "CNY", val toCurrency: String = "CNY",
    val amount: String = "", val toAmount: String = "", val occurredAt: String = "", val note: String = "",
) {
    constructor(input: CashTransferInput) : this(
        input.fromAccountId, input.toAccountId, input.fromCurrency, input.toCurrency,
        input.amount, input.toAmount, input.occurredAt, input.note,
    )

    fun input() = CashTransferInput(fromAccountId, toAccountId, fromCurrency, toCurrency, amount, toAmount, occurredAt, note)
}
