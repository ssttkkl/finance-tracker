package com.finance.tracker.data

import com.finance.tracker.business.domain.sha256Hex
import com.finance.tracker.domain.LedgerCacheScope

internal interface LedgerStorage {
    suspend fun registerSession(token: String)
    fun assistantConversations(): LedgerAssistantConversations? = null
    fun cashCreationJournal(token: String): CashCreationJournal? = null
    suspend fun clearTokenRecords(token: String)
    suspend fun canEraseScopeForToken(scope: LedgerCacheScope, token: String): Boolean
    suspend fun clear(scope: LedgerCacheScope)
    suspend fun close()
}

internal fun ledgerOfflinePrincipal(email: String): String {
    require(email.isNotBlank()) { "ledger_session_identity_invalid" }
    return sha256Hex(("ledger-offline-principal-v1:" + email).encodeToByteArray(throwOnInvalidSequence = true))
}

internal fun ledgerOfflineTokenDigest(token: String): String {
    require(token.isNotBlank()) { "ledger_session_token_invalid" }
    return sha256Hex(("ledger-offline-token-v1:" + token).encodeToByteArray(throwOnInvalidSequence = true))
}
