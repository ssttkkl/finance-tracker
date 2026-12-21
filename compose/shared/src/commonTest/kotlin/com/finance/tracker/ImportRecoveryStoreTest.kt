package com.finance.tracker

import com.finance.tracker.core.*
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.ImportFrozenCommand
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlin.test.*

class ImportRecoveryStoreTest {
    private val session = "a".repeat(43)
    private val plan = "ip_$session.${"b".repeat(16)}"
    private val scope = ImportRecoveryScope("https://one.test", "person@one.test", "workspace1")

    @Test fun onlineImportNeverResumesOrOverwritesLocalBatches() = runTest {
        val storage = RecoveryMemoryStorage()
        val local = ScopedImportRecoveryStore(scope, storage)
        val batch = ImportRecoveryPointer.LocalBatch("batch-01")
        local.save(batch)
        fun online() = ScopedImportRecoveryStore(scope, storage, online = true)
        assertNull(online().load())
        val submission = ImportRecoveryPointer.Submission(
            "b22756f7-bdf3-4315-92b3-79fd14a4abd7",
            ImportFrozenCommand("61aae347-16c4-4970-9897-9861c2be53fa", 3, "key-original"),
        )
        online().save(submission)
        assertEquals(submission, online().load())
        assertEquals(batch, local.load())
        online().clear()
        assertNull(online().load())
        assertEquals(batch, local.load())
    }

    @Test fun rustRecoveryKeepsIndependentSessionAndPlanIds() = runTest {
        val sid = "b22756f7-bdf3-4315-92b3-79fd14a4abd7"
        val pid = "61aae347-16c4-4970-9897-9861c2be53fa"
        val memory = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope,memory)
        store.save(ImportRecoveryPointer.Session(sid))
        assertEquals(ImportRecoveryPointer.Session(sid),ScopedImportRecoveryStore(scope,memory).load())
        val command = ImportFrozenCommand(pid,3,"key-original")
        val submission = ImportRecoveryPointer.Submission(sid,command)
        store.save(submission)
        assertEquals(submission,ScopedImportRecoveryStore(scope,memory).load())
        assertNull(ScopedImportRecoveryStore(scope.copy(workspaceId="other"),memory).load())
        for (bad in listOf(command.copy(planId=sid),command.copy(planId=plan),command.copy(revision=1),
            command.copy(planId=pid.uppercase()),command.copy(planId="unsafe"),command.copy(idempotencyKey=""))) {
            assertFailsWith<DomainFailure> { store.save(submission.copy(command=bad)) }
            assertEquals(submission,store.load())
        }
        val raw = memory.values.values.single()
        val key = memory.values.keys.single()
        for (invalid in listOf(raw.replace("submission","local_batch"),raw.replace("submission","receipt"),
            raw.replace(sid,session),raw.replace(pid,plan),raw.dropLast(1)+""","password":"bad"}""")) {
            memory.values[key] = invalid
            assertFailsWith<DomainFailure> { store.load() }
        }
        store.save(ImportRecoveryPointer.Receipt(pid))
        assertFalse("key-original" in memory.values.values.single())
    }

    @Test fun localBatchRecoveryReopensWithoutAStoredRuntimePlanOrRequestCopy() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        store.save(ImportRecoveryPointer.Receipt("receipt1"))
        val key = storage.values.keys.single()
        val body = """{"version":2,"kind":"local_batch","batchId":"batch-01"}"""
        storage.values[key] = body
        val restored = assertIs<ImportRecoveryPointer.LocalBatch>(ScopedImportRecoveryStore(scope, storage).load())
        assertEquals("batch-01", restored.batchId)
        store.save(restored)
        assertEquals(body, storage.values[key])
    }

    @Test fun localBatchEnvelopeRejectsMixedLegacyFieldsBadVersionsAndInvalidBatchReferences() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        store.save(ImportRecoveryPointer.LocalBatch("batch"))
        val key = storage.values.keys.single()
        for (body in listOf(
            """{"version":1,"kind":"local_batch","batchId":"batch"}""",
            """{"version":2,"kind":"receipt","receiptId":"receipt1"}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","key":"key"}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","planId":"plan"}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","sessionId":"session"}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","revision":1}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","receiptId":"receipt1"}""",
            """{"version":2,"kind":"local_batch","batchId":"batch","batchId":"other"}""",
            """{"version":2,"kind":"local_batch","batchId":"../batch"}""",
            """{"version":2,"kind":"local_batch","batchId":null}""",
            """{"version":3,"kind":"local_batch","batchId":"batch"}""")) {
            storage.values[key] = body
            assertEquals("import_recovery_invalid", assertFailsWith<DomainFailure> { store.load() }.code)
        }
        storage.values.clear()
        for (batch in listOf("", "../batch", "a".repeat(129), "with:attempt:1"))
            assertFailsWith<DomainFailure> { store.save(ImportRecoveryPointer.LocalBatch(batch)) }
        assertTrue(storage.values.isEmpty())
    }

    @Test fun cancellationInAnyStorageOperationIsNeverConvertedToFailure() = runTest {
        val storage = object : ImportRecoveryStorage {
            override suspend fun read(key: String): String? = throw CancellationException("cancelled")
            override suspend fun write(key: String, value: String): Unit = throw CancellationException("cancelled")
            override suspend fun remove(key: String): Unit = throw CancellationException("cancelled")
        }
        val store = ScopedImportRecoveryStore(scope, storage)
        assertFailsWith<CancellationException> { store.load() }
        assertFailsWith<CancellationException> { store.save(ImportRecoveryPointer.Session(session)) }
        assertFailsWith<CancellationException> { store.clear() }
    }

    @Test fun publicPlanIdentifierRoundTripsAndBelongsToTheSameSession() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        val sessionId = "a".repeat(43)
        val pointer = ImportRecoveryPointer.Submission(sessionId, ImportFrozenCommand("ip_$sessionId.${"b".repeat(16)}", 2, "original"))
        store.save(pointer)
        assertEquals(pointer, store.load())
        assertFailsWith<DomainFailure> { store.save(pointer.copy(sessionId = "c".repeat(43))) }
    }

    @Test fun savesOnlyReferencesAndRestoresFrozenRequestExactly() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        val pointer = ImportRecoveryPointer.Submission(session, ImportFrozenCommand(plan, 9, "original:key"))
        store.save(pointer)
        assertEquals(pointer, ScopedImportRecoveryStore(scope, storage).load())
        val body = storage.values.values.single()
        assertFalse(body.contains(scope.principal))
        assertFalse(body.contains(scope.workspaceId))
        assertFalse(storage.values.keys.single().contains(scope.principal))
        assertFalse(body.contains("password"))
        assertFalse(body.contains("choices"))
        store.save(ImportRecoveryPointer.Receipt("receipt1"))
        assertEquals(ImportRecoveryPointer.Receipt("receipt1"), store.load())
        assertFalse(storage.values.values.single().contains("original:key"))
        store.clear()
        assertNull(store.load())
    }

    @Test fun serverPrincipalAndWorkspaceEachIsolateRecovery() = runTest {
        val storage = RecoveryMemoryStorage()
        val scopes = listOf(scope, scope.copy(apiOrigin = "https://two.test"), scope.copy(principal = "other@one.test"), scope.copy(workspaceId = "workspace2"))
        scopes.forEachIndexed { index, value -> ScopedImportRecoveryStore(value, storage).save(ImportRecoveryPointer.Session("a".repeat(42) + index)) }
        scopes.forEachIndexed { index, value -> assertEquals(ImportRecoveryPointer.Session("a".repeat(42) + index), ScopedImportRecoveryStore(value, storage).load()) }
        ScopedImportRecoveryStore(scopes[1], storage).clear()
        assertEquals(ImportRecoveryPointer.Session("a".repeat(42) + 0), ScopedImportRecoveryStore(scope, storage).load())
        assertNull(ScopedImportRecoveryStore(scopes[1], storage).load())
    }

    @Test fun malformedOrExtendedPointerNeverSilentlyStartsNewTask() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        store.save(ImportRecoveryPointer.Session(session))
        val key = storage.values.keys.single()
        for (body in listOf("broken", "{}", "{\"version\":2,\"kind\":\"session\",\"sessionId\":\"session1\"}",
            "{\"version\":1,\"kind\":\"session\",\"sessionId\":\"session1\",\"password\":\"secret\"}",
            "{\"version\":1,\"kind\":\"submission\",\"sessionId\":\"session1\",\"planId\":\"ip_one\",\"revision\":0,\"key\":\"original\"}",
            "{\"version\":1,\"kind\":\"receipt\",\"receiptId\":\"receipt1\",\"sessionId\":\"session1\"}", "x".repeat(4097))) {
            storage.values[key] = body
            assertEquals("import_recovery_invalid", assertFailsWith<DomainFailure> { store.load() }.code)
            assertEquals(body, storage.values[key])
        }
    }

    @Test fun storageFailureIsSafeAndDoesNotReturnMissing() = runTest {
        val storage = object : ImportRecoveryStorage {
            override suspend fun read(key: String): String? = error("private filesystem")
            override suspend fun write(key: String, value: String) { error("private filesystem") }
            override suspend fun remove(key: String) { error("private filesystem") }
        }
        val store = ScopedImportRecoveryStore(scope, storage)
        val failure = assertFailsWith<DomainFailure> { store.load() }
        assertEquals("import_recovery_unavailable", failure.code)
        assertNull(failure.cause)
        assertFailsWith<DomainFailure> { store.save(ImportRecoveryPointer.Session(session)) }
        assertFailsWith<DomainFailure> { store.clear() }
    }

    @Test fun repeatedKeysAndCoercedPrimitivesAreRejected() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        store.save(ImportRecoveryPointer.Receipt("receipt1"))
        val key = storage.values.keys.single()
        for (body in listOf(
            "{\"version\":1,\"kind\":\"receipt\",\"receiptId\":\"original\",\"receiptId\":\"other\"}",
            "{\"version\":1,\"version\":1,\"kind\":\"receipt\",\"receiptId\":\"receipt1\"}",
            "{\"version\":1,\"kind\":\"session\",\"kind\":\"receipt\",\"receiptId\":\"receipt1\"}",
            "{\"version\":1,\"kind\":\"receipt\",\"receiptId\":\"original\",\"receipt\\u0049d\":\"other\"}",
            "{\"version\":\"1\",\"kind\":\"receipt\",\"receiptId\":\"receipt1\"}",
            "{\"version\":1,\"kind\":\"receipt\",\"receiptId\":123}")) {
            storage.values[key] = body
            assertEquals("import_recovery_invalid", assertFailsWith<DomainFailure> { store.load() }.code)
        }
    }

    @Test fun invalidReferencesAreRejectedBeforeStorage() = runTest {
        val storage = RecoveryMemoryStorage()
        val store = ScopedImportRecoveryStore(scope, storage)
        for (pointer in listOf(ImportRecoveryPointer.Session("../private"), ImportRecoveryPointer.Receipt(""),
            ImportRecoveryPointer.Submission(session, ImportFrozenCommand(plan, -1, "key")),
            ImportRecoveryPointer.Submission(session, ImportFrozenCommand(plan, 1, "x".repeat(256))))) {
            assertFailsWith<DomainFailure> { store.save(pointer) }
        }
        assertTrue(storage.values.isEmpty())
    }
}

internal class RecoveryMemoryStorage : ImportRecoveryStorage {
    val values = mutableMapOf<String, String>()
    override suspend fun read(key: String): String? = values[key]
    override suspend fun write(key: String, value: String) { values[key] = value }
    override suspend fun remove(key: String) { values.remove(key) }
    override suspend fun keys(prefix: String, limit: Int): List<String> = values.keys.filter { it.startsWith(prefix) }.take(limit)
}
