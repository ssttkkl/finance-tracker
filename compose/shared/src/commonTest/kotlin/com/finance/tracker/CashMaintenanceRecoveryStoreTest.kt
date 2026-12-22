package com.finance.tracker

import com.finance.tracker.data.ScopedCashMaintenanceRecoveryStore
import com.finance.tracker.data.ScopedImportRecoveryStore
import com.finance.tracker.data.ImportRecoveryScope
import kotlinx.coroutines.CancellationException
import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CashMaintenanceRecoveryStoreTest {
    @Test fun storesOnlyOriginalCommandAndIsolatesOriginUserWorkspaceAndImport() = runTest {
        val storage = MaintenanceStorage()
        val scope = ImportRecoveryScope("https://api.example.test", "user@example.test", "workspace-one")
        val store = ScopedCashMaintenanceRecoveryStore(scope, storage)
        val command = ImportFrozenCommand("mp_" + "a".repeat(43) + "." + "b".repeat(16), 3, "original")
        val pointer = CashMaintenanceRecoveryPointer("11", command)
        store.save(pointer)
        assertEquals(pointer, store.load())
        assertEquals(1, storage.values.size)
        assertFalse(storage.values.values.single().contains("note"))
        for (other in listOf(scope.copy(apiOrigin="https://other.example.test"), scope.copy(principal="other@example.test"), scope.copy(workspaceId="workspace-two"))) {
            assertNull(ScopedCashMaintenanceRecoveryStore(other, storage).load())
        }
        assertNull(ScopedImportRecoveryStore(scope, storage).load())
        store.clear(); assertNull(store.load())
    }
    @Test fun corruptOrOversizedPointersFailClosed() = runTest {
        val storage = MaintenanceStorage()
        val store = ScopedCashMaintenanceRecoveryStore(ImportRecoveryScope("https://api.example.test", "user", "workspace"), storage)
        store.save(CashMaintenanceRecoveryPointer("11", ImportFrozenCommand("mp_"+"a".repeat(43)+"."+"b".repeat(16), 1, "original-key")))
        val key = storage.values.keys.single()
        val stored = storage.values.getValue(key)
        for (text in listOf(stored.replace("original-key", "bad key"), stored.replace("mp_", "bad_"),
            stored.replace("\"revision\":1", "\"revision\":0"), "x".repeat(2049), "{}", "{\"version\":99}", "{\"version\":1,\"note\":\"private\"}")) {
            storage.values[key] = text
            assertEquals("maintenance_recovery_invalid", assertFailsWith<DomainFailure> { store.load() }.code)
            assertEquals(text, storage.values[key])
        }
    }

    @Test fun transactionIdMustBeCanonicalAndFitTheServerRange() = runTest {
        val storage = MaintenanceStorage()
        val store = ScopedCashMaintenanceRecoveryStore(ImportRecoveryScope("https://api.example.test", "user", "workspace"), storage)
        val valid = CashMaintenanceRecoveryPointer(
            Long.MAX_VALUE.toString(), ImportFrozenCommand("mp_" + "a".repeat(43) + "." + "b".repeat(16), 1, "key"),
        )
        store.save(valid)
        assertEquals(valid, store.load())
        val (key, stored) = storage.values.entries.single()
        for (id in listOf("9223372036854775808", "01", "+1", "-1", "0")) {
            val invalid = stored.replace(valid.transactionId, id)
            storage.values[key] = invalid
            assertEquals("maintenance_recovery_invalid", assertFailsWith<DomainFailure> { store.load() }.code)
            assertEquals("maintenance_recovery_invalid", assertFailsWith<DomainFailure> { store.save(valid.copy(transactionId = id)) }.code)
            assertEquals(invalid, storage.values[key])
        }
    }

    @Test fun storageFailureAndCancellationAreDistinctFromInvalidData() = runTest {
        val storage = object : ImportRecoveryStorage by InMemoryImportRecoveryStorage() {
            override suspend fun read(key: String): String? = error("failed")
            override suspend fun remove(key: String): Unit = throw CancellationException("cancelled")
        }
        val store = ScopedCashMaintenanceRecoveryStore(ImportRecoveryScope("https://api.example.test", "user", "workspace"), storage)
        assertEquals("maintenance_recovery_unavailable", assertFailsWith<DomainFailure> { store.load() }.code)
        assertFailsWith<CancellationException> { store.clear() }
    }
}
private class MaintenanceStorage : ImportRecoveryStorage {
    val values = mutableMapOf<String,String>()
    override suspend fun read(key: String) = values[key]
    override suspend fun write(key: String, value: String) { values[key] = value }
    override suspend fun remove(key: String) { values.remove(key) }
}
