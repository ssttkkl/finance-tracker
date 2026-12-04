package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.USERS
import com.finance.tracker.backend.persistence.generated.tables.references.WORKSPACES
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class SchemaBootstrapPostgresTest {
    @Test
    fun `empty PostgreSQL database is initialized and validated`() {
        val configured = System.getenv("FT_TEST_POSTGRES_URL")
        org.junit.Assume.assumeTrue("FT_TEST_POSTGRES_URL is not configured", configured != null)
        val normalized = configured!!
            .replaceFirst("postgresql+psycopg://", "postgresql://")
            .replaceFirst("postgres://", "postgresql://")
        val uri = URI(normalized)
        require(uri.path.removePrefix("/").endsWith("_test")) { "PostgreSQL schema tests require an explicit _test database" }
        val credentials = uri.rawUserInfo?.split(':', limit = 2).orEmpty()
        val user = credentials.getOrNull(0)?.let { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8) }
        val password = credentials.getOrNull(1)?.let { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8) }
        val host = requireNotNull(uri.host)
        val port = if (uri.port < 0) 5432 else uri.port
        val adminUrl = "jdbc:postgresql://$host:$port${uri.path}"
        val properties = Properties().apply {
            user?.let { setProperty("user", it) }
            password?.let { setProperty("password", it) }
        }
        val databaseName = "ft_schema_${UUID.randomUUID().toString().replace("-", "")}_test"
        DriverManager.getConnection(adminUrl, properties).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE \"$databaseName\"") }
        }
        try {
            val database = Database("jdbc:postgresql://$host:$port/$databaseName", user, password)
            val reached = java.util.concurrent.atomic.AtomicBoolean()
            val original = java.sql.SQLException("private jdbc:postgresql://user:secret@host/private", "XX001", 7301)
            val rollback = java.sql.SQLException("private rollback diagnostic", "XX002", 7302)
            val failing = Database("jdbc:postgresql://$host:$port/$databaseName", user, password,
                decorateConnection = { failAfterThirdSchemaTable(it, reached, original, rollback) })
            val rejected = assertFailsWith<StorageFailure> { failing.bootstrapSchema() }
            kotlin.test.assertSame(original, rejected.cause)
            kotlin.test.assertSame(rollback, original.suppressed.single())
            assertEquals("finance-tracker: storage.connect (SQLState=XX001, vendorCode=7301, rollbackFailures=1)",
                storageStartupDiagnostic(rejected))
            kotlin.test.assertTrue(reached.get())
            assertEquals(0, database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM pg_tables WHERE schemaname='public'").use { rows ->
                        check(rows.next())
                        rows.getInt(1)
                    }
                }
            })
            database.bootstrapSchema()
            database.validateSchema()
            assertLedgerSequenceBaseline(database)
            database.bootstrapSchema()
            assertSchemaVersionRejections(database)
            val tableCount = database.read { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM pg_tables WHERE schemaname='public'").use { rows ->
                        check(rows.next())
                        rows.getInt(1)
                    }
                }
            }
            assertEquals(32, tableCount)
            upgradePreservesOriginalReceipt(database)
            validateRenderUpgrade(database)
            val production = SchemaSql.postgresMigrations
            val currentRevision = production.steps.last().to
            val testRevision = "test_future_revision"
            val futureChain = PostgresMigrationChain(
                production.baseline,
                production.steps + PostgresMigration(
                    from = currentRevision, to = testRevision,
                    statements = { listOf("CREATE TABLE public.future_migration_probe (id INT PRIMARY KEY)") },
                    addedTables = setOf("future_migration_probe"),
                ),
            )
            val future = Database("jdbc:postgresql://$host:$port/$databaseName", user, password, { it }, futureChain)
            validateFutureRegistration(database, future, currentRevision, testRevision)
            for (table in listOf("cash_entries", "cash_entry_members", "cash_relation_migration_audit",
                "ledger_change_heads", "ledger_change_versions", "ledger_change_keys")) {
                database.write { connection ->
                    connection.createStatement().use {
                        it.execute("DROP SCHEMA public CASCADE")
                        it.execute("CREATE SCHEMA public")
                    }
                }
                database.bootstrapSchema()
                database.validateSchema()
                database.write { connection ->
                    connection.createStatement().use { it.execute("DROP TABLE $table CASCADE") }
                }
                database.bootstrapSchema()
                assertEquals("storage.schema", assertFailsWith<StorageFailure> { database.validateSchema() }.code)
                val remaining = database.read { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT count(*) FROM pg_tables WHERE schemaname='public'").use { rows ->
                            check(rows.next())
                            rows.getInt(1)
                        }
                    }
                }
                assertEquals(tableCount - 1, remaining)
            }
        } finally {
            DriverManager.getConnection(adminUrl, properties).use { admin ->
                admin.createStatement().use { it.execute("DROP DATABASE IF EXISTS \"$databaseName\" WITH (FORCE)") }
            }
        }
    }

    private fun validateFutureRegistration(database: Database, future: Database, current: String, next: String) {
        for (startEmpty in listOf(false, true)) {
            database.write { connection ->
                connection.createStatement().use {
                    it.execute("DROP SCHEMA public CASCADE")
                    it.execute("CREATE SCHEMA public")
                }
            }
            if (!startEmpty) {
                database.bootstrapSchema()
                assertEquals("$current:true", cashImportSchemaState(database))
                future.bootstrapSchema()
                assertEquals("$current:true", cashImportSchemaState(database))
            }
            repeat(2) {
                future.bootstrapSchema(migratePostgres = true)
                future.validateSchema()
                kotlin.test.assertTrue(future.ledgerChangeJournalEnabled)
                assertEquals("$next:true", cashImportSchemaState(future))
                assertEquals("future_migration_probe", future.read { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT to_regclass('public.future_migration_probe')::text").use { rows ->
                            check(rows.next())
                            rows.getString(1)
                        }
                    }
                })
            }
            assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }
        }
    }

    private fun validateRenderUpgrade(database: Database) {
        val workspace = "render-upgrade-workspace"
        val user = "render-upgrade-user"
        val key = "render-upgrade-receipt"
        val original = seedLegacyCashImportReceipt(database, workspace, user, key)
        database.bootstrapSchema()
        assertFailsWith<StorageFailure> { database.validateSchema() }
        assertEquals("20261104_54:false", cashImportSchemaState(database))

        // An index with this name conflicts with step two, after the confirmation table has been created.
        database.write { connection ->
            connection.createStatement().use {
                it.execute("CREATE INDEX ledger_change_heads ON workspaces (id)")
            }
        }
        val error = assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }
        assertEquals("42P07", (error.cause as java.sql.SQLException).sqlState)
        assertEquals("20261104_54:false", cashImportSchemaState(database))
        database.write { connection ->
            connection.createStatement().use { it.execute("DROP INDEX ledger_change_heads") }
        }

        val workers = Executors.newFixedThreadPool(2)
        try {
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val lockHolder = workers.submit {
                database.write { connection ->
                    connection.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(7210319053)") }
                    lockHeld.countDown()
                    check(releaseLock.await(15, TimeUnit.SECONDS))
                }
            }
            try {
                kotlin.test.assertTrue(lockHeld.await(5, TimeUnit.SECONDS))
                val busy = assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }
                assertEquals("storage.busy", busy.code)
                assertEquals("20261104_54:false", cashImportSchemaState(database))
            } finally {
                releaseLock.countDown()
            }
            lockHolder.get(5, TimeUnit.SECONDS)
            val first = workers.submit { database.bootstrapSchema(migratePostgres = true) }
            val second = workers.submit { database.bootstrapSchema(migratePostgres = true) }
            first.get(20, TimeUnit.SECONDS)
            second.get(20, TimeUnit.SECONDS)
        } finally {
            workers.shutdownNow()
        }
        database.validateSchema()
        assertEquals("20261129_56:true", cashImportSchemaState(database))
        val epoch = database.read { LedgerChangeJournal(it, workspace).epoch() }
        database.bootstrapSchema(migratePostgres = true)
        database.read { connection ->
            assertEquals(epoch, LedgerChangeJournal(connection, workspace).epoch())
            assertEquals(original, ReceiptRepository(connection, workspace, false).lookupKey(user, key))
        }

        database.write { connection ->
            connection.createStatement().use { it.execute("ALTER TABLE cash_transactions DISABLE TRIGGER ledger_versioned_fact") }
        }
        assertEquals("storage.schema", assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }.code)
        assertEquals("20261129_56:true", cashImportSchemaState(database))

        seedLegacyCashImportReceipt(database, workspace, user, key)
        database.upgradeCashImportConfirmationSchema()
        assertEquals("20261127_55:true", cashImportSchemaState(database))
        database.bootstrapSchema()
        assertEquals("20261127_55:true", cashImportSchemaState(database))
        database.bootstrapSchema(migratePostgres = true)
        assertEquals("20261129_56:true", cashImportSchemaState(database))

        seedLegacyCashImportReceipt(database, workspace, user, key)
        database.write { connection ->
            connection.createStatement().use { it.execute("UPDATE alembic_version SET version_num='unknown'") }
        }
        assertEquals("storage.schema", assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }.code)
        assertEquals("unknown:false", cashImportSchemaState(database))
        database.write { connection ->
            connection.createStatement().use {
                it.execute("UPDATE alembic_version SET version_num='20261104_54'")
                it.execute("CREATE TABLE ledger_change_keys (unexpected TEXT)")
            }
        }
        assertEquals("storage.schema", assertFailsWith<StorageFailure> { database.bootstrapSchema(migratePostgres = true) }.code)
        assertEquals("20261104_54:false", cashImportSchemaState(database))
    }

    private fun cashImportSchemaState(database: Database): String = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version_num, to_regclass('public.cash_import_confirmations') IS NOT NULL FROM public.alembic_version").use {
                check(it.next())
                "${it.getString(1)}:${it.getBoolean(2)}"
            }
        }
    }

    private fun upgradePreservesOriginalReceipt(database: Database) {
        val workspace = "pre-async-workspace"
        val user = "pre-async-user"
        val key = "frozen-before-upgrade"
        val original = seedLegacyCashImportReceipt(database, workspace, user, key)
        database.write { connection ->
            connection.createStatement().use { it.execute("CREATE INDEX ix_cash_import_confirmation_ready ON workspaces (id)") }
        }
        assertFailsWith<StorageFailure> { database.upgradeCashImportConfirmationSchema() }
        database.read { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT to_regclass('cash_import_confirmations') IS NOT NULL, version_num FROM alembic_version").use {
                    check(it.next())
                    assertFalse(it.getBoolean(1))
                    assertEquals("20261104_54", it.getString(2))
                }
            }
        }
        database.write { connection ->
            connection.createStatement().use { it.execute("DROP INDEX ix_cash_import_confirmation_ready") }
        }
        repeat(2) { database.upgradeCashImportConfirmationSchema() }
        database.validateSchema()
        assertFalse(database.ledgerChangeJournalEnabled)
        repeat(2) { database.upgradeLedgerChangeJournalSchema() }
        database.validateSchema()
        kotlin.test.assertTrue(database.ledgerChangeJournalEnabled)
        database.read { connection ->
            val epoch = LedgerChangeJournal(connection, workspace).epoch()
            assertEquals(epoch.persisted, UUID.fromString(epoch.persisted).toString())
            kotlin.test.assertTrue(epoch.token.isNotEmpty())
            assertEquals(epoch, LedgerChangeJournal(connection, workspace).epoch())
            assertEquals(original, ReceiptRepository(connection, workspace, false).lookupKey(user, key))
            val status = CashImportConfirmationRepository(connection, false).view(CashImportOperationKey(workspace, user, key))
            assertEquals(ReceiptRepositoryView.strip(original)["receipt_id"]?.jsonPrimitive?.content, status?.receiptId)
        }
    }

    private fun seedLegacyCashImportReceipt(database: Database, workspace: String, user: String, key: String): JsonObject {
        val now = Instant.parse("2026-11-14T00:00:00Z")
        return database.write { connection ->
            connection.createStatement().use {
                it.execute("DROP SCHEMA public CASCADE")
                it.execute("CREATE SCHEMA public")
                val baseline = checkNotNull(javaClass.getResourceAsStream("/schema/postgresql-baseline.sql"))
                baseline.bufferedReader().use { sql -> it.execute(sql.readText()) }
            }
            val sql = connection.jooq(false)
            sql.insertInto(WORKSPACES).set(WORKSPACES.ID, workspace).set(WORKSPACES.NAME, "Old ledger")
                .set(WORKSPACES.CREATED_AT, now).execute()
            sql.insertInto(USERS).set(USERS.ID, user).set(USERS.EMAIL, "pre-async@example.invalid")
                .set(USERS.PASSWORD_HASH, "test").set(USERS.CREATED_AT, now).execute()
            ReceiptRepository(connection, workspace, false, now = { now }).create(user, key, sourceDigest(key), "cash_write_set",
                mapOf("status" to "no_changes", "summary" to emptyMap<String, Int>()), emptyList<Any>())
        }
    }
}
