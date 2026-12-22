package com.finance.tracker.domain

enum class CashCreationMode { ORDINARY, TRANSFER }
data class CashOrdinaryInput(val values: Map<String, String>)
data class CashTransferInput(val fromAccountId: String = "", val toAccountId: String = "",
    val fromCurrency: String = "CNY", val toCurrency: String = "CNY", val amount: String = "", val toAmount: String = "",
    val occurredAt: String = "", val note: String = "")
data class CashCreationDraft(val ordinary: CashOrdinaryInput, val transfer: CashTransferInput,
    val mode: CashCreationMode = CashCreationMode.ORDINARY)

sealed class CashCreationRequest(val id: String, val draft: CashCreationDraft) {
    class New(id: String, draft: CashCreationDraft, val input: StructuredObject, val accountIds: List<String>) :
        CashCreationRequest(id, draft)

    class Pending(id: String, draft: CashCreationDraft) : CashCreationRequest(id, draft)
}

interface CashCreationRepository {
    val supportsRecovery: Boolean get() = false
    suspend fun pending(workspaceId: String, principalEmail: String): CashCreationRequest.Pending? = null
    suspend fun save(request: CashCreationRequest, workspaceId: String, principalEmail: String)
    suspend fun acknowledgeRecovery(commandId: String, workspaceId: String, principalEmail: String) {}
}
