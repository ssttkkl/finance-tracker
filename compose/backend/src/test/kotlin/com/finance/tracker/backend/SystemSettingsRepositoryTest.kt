package com.finance.tracker.backend

import java.net.URI
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 一项一行的系统配置存储：双后端同一份合同。 */
internal class SystemSettingsRepositoryTest {

    private val cipher = requireNotNull(SecretCipher.create("system-settings-test-secret-0123456789"))
    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val run = "t${System.nanoTime().toString().takeLast(9)}"

    private fun key(name: String) = "test.$run.$name"

    @Test
    fun createsReadsAndVersionsASetting() {
        withDatabase { database ->
            val settings = key("model")
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)
                assertTrue(repository.read(listOf(settings)).isEmpty())

                val created = repository.put(
                    key = settings, type = SystemSettingType.TEXT, value = "gpt-4.1", secret = null,
                    expectedRevision = 0, updatedBy = "ops@example.com", now = now,
                )
                assertEquals(1, created.revision)
                assertEquals("gpt-4.1", created.value)
                assertNull(created.ciphertext)

                val updated = repository.put(
                    key = settings, type = SystemSettingType.TEXT, value = "claude-sonnet-4-5", secret = null,
                    expectedRevision = created.revision, updatedBy = "other@example.com",
                    now = now.plusSeconds(60),
                )
                assertEquals(2, updated.revision)
                assertEquals("claude-sonnet-4-5", updated.value)
                assertEquals("other@example.com", updated.updatedBy)
                assertEquals(now.plusSeconds(60).toEpochMilli(), updated.updatedAt.toEpochMilli())
            }
        }
    }

    @Test
    fun rejectsStaleRevisionWithoutOverwriting() {
        withDatabase { database ->
            val settings = key("address")
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)
                repository.put(
                    key = settings, type = SystemSettingType.TEXT, value = "https://api.openai.com/v1",
                    secret = null, expectedRevision = 0, updatedBy = "ops@example.com", now = now,
                )

                assertFailsWith<SystemSettingConflict> {
                    repository.put(
                        key = settings, type = SystemSettingType.TEXT, value = "https://attacker.example",
                        secret = null, expectedRevision = 0, updatedBy = "other@example.com", now = now,
                    )
                }
                assertFailsWith<SystemSettingConflict> {
                    repository.put(
                        key = settings, type = SystemSettingType.TEXT, value = "https://attacker.example",
                        secret = null, expectedRevision = 7, updatedBy = "other@example.com", now = now,
                    )
                }

                val unchanged = checkNotNull(repository.read(listOf(settings))[settings])
                assertEquals("https://api.openai.com/v1", unchanged.value)
                assertEquals(1, unchanged.revision)
            }
        }
    }

    @Test
    fun storesSecretsOnlyAsCiphertext() {
        withDatabase { database ->
            val settings = key("apiKey")
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)
                val stored = repository.put(
                    key = settings, type = SystemSettingType.SECRET, value = null,
                    secret = cipher.encrypt("sk-live-secret-value"), expectedRevision = 0,
                    updatedBy = "ops@example.com", now = now,
                )

                assertNull(stored.value)
                assertTrue(stored.secretConfigured)
                assertTrue(stored.ciphertext?.contains("sk-live") == false)
                assertEquals(cipher.fingerprint, stored.fingerprint)
                assertEquals("sk-live-secret-value", repository.secretValue(settings, cipher))
            }
        }
    }

    @Test
    fun rotatedKeyLeavesSecretUnavailable() {
        withDatabase { database ->
            val settings = key("rotatedKey")
            val rotated = requireNotNull(SecretCipher.create("another-config-secret-0123456789abcdefgh"))
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)
                repository.put(
                    key = settings, type = SystemSettingType.SECRET, value = null,
                    secret = cipher.encrypt("sk-live-secret-value"), expectedRevision = 0,
                    updatedBy = "ops@example.com", now = now,
                )

                assertNull(repository.secretValue(settings, rotated))
                assertNull(repository.secretValue(settings, null))
                assertTrue(checkNotNull(repository.read(listOf(settings))[settings]).secretConfigured)
            }
        }
    }

    @Test
    fun clearingSecretKeepsOtherFields() {
        withDatabase { database ->
            val settings = key("clearKey")
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)
                val created = repository.put(
                    key = settings, type = SystemSettingType.SECRET, value = null,
                    secret = cipher.encrypt("sk-live-secret-value"), expectedRevision = 0,
                    updatedBy = "ops@example.com", now = now,
                )

                repository.clearSecret(settings, created.revision)

                assertNull(repository.read(listOf(settings))[settings])
                assertNull(repository.secretValue(settings, cipher))
                assertFailsWith<SystemSettingConflict> {
                    repository.clearSecret(settings, created.revision)
                }
            }
        }
    }

    @Test
    fun rejectsInvalidTypedValues() {
        withDatabase { database ->
            database.write { connection ->
                val repository = SystemSettingsRepository(connection, database.sqlite)

                assertFailsWith<SystemSettingInvalid> {
                    repository.put(key("badInteger"), SystemSettingType.INTEGER, "not-a-number", null, 0, "ops", now)
                }
                assertFailsWith<SystemSettingInvalid> {
                    repository.put(key("badBoolean"), SystemSettingType.BOOLEAN, "yes", null, 0, "ops", now)
                }
                assertFailsWith<SystemSettingInvalid> {
                    repository.put(key("badSecret"), SystemSettingType.SECRET, "plaintext", null, 0, "ops", now)
                }
                assertFailsWith<SystemSettingInvalid> {
                    repository.put(key("badPlain"), SystemSettingType.TEXT, null, cipher.encrypt("x"), 0, "ops", now)
                }
                assertFailsWith<SystemSettingInvalid> {
                    repository.put("not a key", SystemSettingType.TEXT, "x", null, 0, "ops", now)
                }
                assertTrue(repository.readAll().keys.none { it.startsWith("test.$run.bad") })
            }
        }
    }

    @Test
    fun rotatedEncryptionKeyMarksTheStoredSecretUndecryptable() {
        withDatabase { database ->
            val first = SystemConfigService(database, cipher, now = { now })
            // 共享的 `_test` 库可能留有上一轮的行，因此按当前版本写入并在结束时清除。
            val existing = first.snapshot().settings.first { it.key == AssistantSetting.API_KEY.key }
            first.update(
                AssistantSetting.API_KEY.key,
                com.finance.tracker.business.contracts.SystemSettingUpdateDto(
                    secret = "sk-live", expectedRevision = existing.revision,
                ),
                "ops@example.com",
            )
            val rotated = SystemConfigService(
                database,
                requireNotNull(SecretCipher.create("rotated-deployment-secret-0123456789")),
                now = { now },
            )
            val stored = rotated.snapshot().settings.first { it.key == AssistantSetting.API_KEY.key }
            assertTrue(stored.secretConfigured)
            assertTrue(!stored.secretDecryptable)
            assertNull(rotated.assistantConnection())
            rotated.update(
                AssistantSetting.API_KEY.key,
                com.finance.tracker.business.contracts.SystemSettingUpdateDto(
                    secretAction = "clear", expectedRevision = stored.revision,
                ),
                "ops@example.com",
            )
        }
    }

    private fun withDatabase(block: (Database) -> Unit) {
        val url = System.getenv("FT_TEST_POSTGRES_URL")
        val database = if (url.isNullOrBlank()) {
            val directory = Files.createTempDirectory("ft-system-settings-")
            Database("jdbc:sqlite:${directory.resolve("system_settings_test.db")}").also { it.bootstrapSchema() }
        } else {
            require(URI(url.replaceFirst("postgresql+psycopg://", "postgresql://")).path.endsWith("_test")) {
                "Explicit PostgreSQL test database required"
            }
            val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to url))
            Database(config.jdbcUrl, config.user, config.password).also {
                it.bootstrapSchema()
                it.validateSchema()
            }
        }
        block(database)
    }
}
