package com.finance.tracker.core

interface ImportRecoveryStorage {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String)
    suspend fun remove(key: String)
    suspend fun keys(prefix: String, limit: Int): List<String> = error("import_recovery_unavailable")
}

expect fun createPlatformImportRecoveryStorage(): ImportRecoveryStorage

class InMemoryImportRecoveryStorage : ImportRecoveryStorage {
    private val values = mutableMapOf<String, String>()
    override suspend fun read(key: String) = values[key]
    override suspend fun write(key: String, value: String) { values[key] = value }
    override suspend fun remove(key: String) { values.remove(key) }
    override suspend fun keys(prefix: String, limit: Int) = values.keys.filter { it.startsWith(prefix) }.take(limit)
}
