package com.finance.tracker.domain

sealed interface ImportRecoveryPointer {
    data class Session(val sessionId: String) : ImportRecoveryPointer
    data class Submission(val sessionId: String, val command: ImportFrozenCommand) : ImportRecoveryPointer
    data class Receipt(val receiptId: String) : ImportRecoveryPointer
}

interface ImportRecoveryStore {
    suspend fun load(): ImportRecoveryPointer?
    suspend fun save(value: ImportRecoveryPointer)
    suspend fun clear()
}

interface ImportAccountRecovery {
    suspend fun keys(): List<String>
    suspend fun add(key: String)
    suspend fun complete(key: String)
    suspend fun verify(key: String): Boolean
}

data class CashMaintenanceRecoveryPointer(val transactionId: String, val command: ImportFrozenCommand)

interface CashMaintenanceRecoveryStore {
    suspend fun load(): CashMaintenanceRecoveryPointer?
    suspend fun save(value: CashMaintenanceRecoveryPointer)
    suspend fun clear()
}
