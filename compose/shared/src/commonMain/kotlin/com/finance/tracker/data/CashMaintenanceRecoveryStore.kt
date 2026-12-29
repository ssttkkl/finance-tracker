package com.finance.tracker.data

import com.finance.tracker.core.ImportRecoveryStorage
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class ScopedCashMaintenanceRecoveryStore(
    scope: ImportRecoveryScope,
    private val storage: ImportRecoveryStorage,
) : CashMaintenanceRecoveryStore {
    private val key = recoveryNamespace(scope, "cash-maintenance")
    private val mutex = Mutex()

    override suspend fun load(): CashMaintenanceRecoveryPointer? = mutex.withLock {
        val text = access { storage.read(key) } ?: return@withLock null
        if (text.length > 2048) invalidPointer()
        val stored = try {
            Json.decodeFromString<StoredMaintenancePointer>(text)
        } catch (_: IllegalArgumentException) {
            invalidPointer()
        }
        stored.pointer()
    }

    override suspend fun save(value: CashMaintenanceRecoveryPointer) = mutex.withLock {
        val command = value.command
        val stored = StoredMaintenancePointer(1, value.transactionId, command.idempotencyKey, command.planId, command.revision)
        stored.pointer()
        access { storage.write(key, Json.encodeToString(stored)) }
    }

    override suspend fun clear() = mutex.withLock { access { storage.remove(key) } }

    private suspend fun <T> access(action: suspend () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DomainFailure) {
        throw failure
    } catch (_: Exception) {
        throw DomainFailure("maintenance_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
    }
}

private fun invalidPointer(): Nothing = throw DomainFailure("maintenance_recovery_invalid", 0, FailureCategory.RECOVERABLE)

@Serializable
private data class StoredMaintenancePointer(
    val version: Int,
    val transactionId: String,
    val key: String,
    val planId: String,
    val revision: Long,
) {
    fun pointer(): CashMaintenanceRecoveryPointer {
        val id = transactionId.toLongOrNull() ?: invalidPointer()
        if (version != 1 || revision <= 0 || id <= 0 || id.toString() != transactionId ||
            !key.matches(Regex("[A-Za-z0-9_:.~-]{1,255}")) ||
            !planId.matches(Regex("mp_[A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{16}"))
        ) invalidPointer()
        return CashMaintenanceRecoveryPointer(transactionId, ImportFrozenCommand(planId, revision, key))
    }
}

internal class InMemoryCashMaintenanceRecoveryStore : CashMaintenanceRecoveryStore {
    private var pointer: CashMaintenanceRecoveryPointer? = null
    override suspend fun load() = pointer
    override suspend fun save(value: CashMaintenanceRecoveryPointer) { pointer = value }
    override suspend fun clear() { pointer = null }
}
