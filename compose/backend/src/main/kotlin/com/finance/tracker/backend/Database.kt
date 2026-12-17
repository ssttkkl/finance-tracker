package com.finance.tracker.backend

import com.finance.tracker.backend.SchemaSql.cashImportConfirmationTable
import com.finance.tracker.backend.SchemaSql.cashImportRevision
import com.finance.tracker.backend.SchemaSql.ledgerChangeRevision
import com.finance.tracker.backend.SchemaSql.systemSettingsRevision
import com.finance.tracker.backend.SchemaSql.systemSettingsTable
import com.finance.tracker.backend.SchemaSql.ledgerChangeTables
import com.finance.tracker.backend.persistence.registerAssociationDecimalComparison
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement

class StorageFailure(val code: String, cause: Throwable? = null) : RuntimeException(code, cause)

internal fun storageErrorCode(failure: SQLException): String {
    if (failure.sqlState != null) return when (failure.sqlState) {
        "55P03" -> "storage.busy"
        "25006" -> "storage.readonly"
        else -> "storage.connect"
    }
    if (failure is org.sqlite.SQLiteException || failure.errorCode != 0) return when (failure.errorCode and 0xff) {
        5, 6 -> "storage.busy"
        8 -> "storage.readonly"
        else -> "storage.connect"
    }
    val message = failure.message.orEmpty().lowercase()
    return when {
        "locked" in message || "busy" in message -> "storage.busy"
        "readonly" in message || "read-only" in message -> "storage.readonly"
        else -> "storage.connect"
    }
}

/** Server-only SQL boundary. Empty databases are initialized from the checked-in baseline; existing schema is validated. */
class Database internal constructor(
    private val jdbcUrl: String,
    private val user: String?,
    private val password: String?,
    private val decorateConnection: (Connection) -> Connection,
    private val postgresMigrations: PostgresMigrationChain,
) {
    constructor(
        jdbcUrl: String,
        user: String? = null,
        password: String? = null,
        decorateConnection: (Connection) -> Connection = { it },
    ) : this(jdbcUrl, user, password, decorateConnection, SchemaSql.postgresMigrations)

    val sqlite = jdbcUrl.startsWith("jdbc:sqlite:")
    val runtimeNotices: List<String> = if (sqlite) sqlitePermissionNotices() else emptyList()
    internal var ledgerChangeJournalEnabled: Boolean = false
        private set

    init {
        if (!sqlite && !jdbcUrl.startsWith("jdbc:postgresql:")) throw StorageFailure("storage.config")
    }

    internal fun bootstrapSchema(migratePostgres: Boolean = false) {
        try {
            if (sqlite) bootstrapSqlite() else bootstrapPostgres(migratePostgres)
        } catch (failure: StorageFailure) {
            throw failure
        } catch (failure: SQLException) {
            throw StorageFailure(storageErrorCode(failure), failure)
        }
    }

    private fun bootstrapSqlite() {
        val path = Path.of(jdbcUrl.removePrefix("jdbc:sqlite:"))
        if (!path.isAbsolute) throw StorageFailure("storage.config")
        val parent = path.parent ?: throw StorageFailure("storage.config")
        if (!Files.isDirectory(parent)) throw StorageFailure("storage.connect")
        val properties = java.util.Properties()
        DriverManager.getConnection("jdbc:sqlite:file:${path.toUri().rawPath}?mode=rwc", properties).use { rawConnection ->
            val connection = decorateConnection(rawConnection)
            connection.createStatement().use {
                it.execute("PRAGMA foreign_keys=ON")
                it.execute("PRAGMA busy_timeout=5000")
            }
            connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                if (sqliteTables(connection).isNotEmpty()) {
                    connection.createStatement().use { it.execute("ROLLBACK") }
                    return
                }
                connection.createStatement().use { statement -> SchemaSql.sqlite().forEach(statement::execute) }
                connection.createStatement().use { it.execute("COMMIT") }
            } catch (failure: Throwable) {
                try { connection.createStatement().use { it.execute("ROLLBACK") } } catch (rollback: SQLException) { failure.addSuppressed(rollback) }
                throw failure
            }
        }
        try { Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        catch (_: UnsupportedOperationException) { }
        catch (_: java.io.IOException) { }
    }

    private fun bootstrapPostgres(migrate: Boolean) {
        val properties = java.util.Properties().apply {
            user?.let { setProperty("user", it) }
            password?.let { setProperty("password", it) }
            setProperty("connectTimeout", "10")
            setProperty("socketTimeout", "30")
        }
        DriverManager.getConnection(jdbcUrl, properties).use { rawConnection ->
            val connection = decorateConnection(rawConnection)
            if (migrate) connection.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
            connection.autoCommit = false
            try {
                connection.createStatement().use { statement ->
                    if (migrate) statement.execute("SET LOCAL lock_timeout = '5s'")
                    statement.execute("SET LOCAL search_path TO public")
                    statement.execute("SELECT pg_advisory_xact_lock(7210319053)")
                }
                val tables = postgresTables(connection)
                if (tables.isEmpty()) {
                    connection.createStatement().use { statement ->
                        SchemaSql.postgresqlBaseline().forEach(statement::execute)
                    }
                    migratePostgresSchema(connection, verifyRender = migrate)
                } else if (migrate) {
                    migratePostgresSchema(connection, verifyRender = true)
                } else {
                    connection.rollback()
                    return
                }
                connection.commit()
            } catch (failure: Throwable) {
                try { connection.rollback() } catch (rollback: SQLException) { failure.addSuppressed(rollback) }
                throw failure
            }
        }
    }

    private fun migratePostgresSchema(connection: Connection, verifyRender: Boolean) {
        val version = postgresSchemaVersion(connection)
        validatePostgresStructure(connection, version, verifyRender)
        for (step in postgresMigrations.pending(version)) {
            applyPostgresMigration(connection, step)
            validatePostgresStructure(connection, step.to, verifyRender)
        }
    }

    private fun applyPostgresMigration(connection: Connection, step: PostgresMigration) {
        connection.createStatement().use { statement -> step.statements().forEach(statement::execute) }
        connection.prepareStatement("UPDATE public.alembic_version SET version_num=? WHERE version_num=?").use {
            it.setString(1, step.to)
            it.setString(2, step.from)
            if (it.executeUpdate() != 1) throw StorageFailure("storage.schema")
        }
    }

    private fun validatePostgresStructure(connection: Connection, version: String, verifyRender: Boolean = false) {
        val applied = postgresMigrations.applied(version)
        val required = baseTables.toMutableSet()
        for (step in applied) {
            required.removeAll(step.removedTables)
            required.addAll(step.addedTables)
        }
        val tables = postgresTables(connection)
        if (!tables.containsAll(required) || (postgresMigrations.managedTables - required).any { it in tables }) {
            throw StorageFailure("storage.schema")
        }
        if (verifyRender) {
            val checks = applied.asReversed().firstNotNullOfOrNull { it.validationChecks }.orEmpty()
            connection.createStatement().use { statement ->
                for (query in checks) {
                    statement.executeQuery(query()).use { rows ->
                        if (!rows.next() || !rows.getBoolean(1)) throw StorageFailure("storage.schema")
                    }
                }
            }
        }
    }

    private fun sqliteTables(connection: Connection): Set<String> = mutableSetOf<String>().apply {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").use { rows ->
                while (rows.next()) add(rows.getString(1))
            }
        }
    }

    private fun postgresTables(connection: Connection): Set<String> = mutableSetOf<String>().apply {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname='public'").use { rows ->
                while (rows.next()) add(rows.getString(1))
            }
        }
    }

    private fun sqlitePermissionNotices(): List<String> {
        val path = Path.of(jdbcUrl.removePrefix("jdbc:sqlite:"))
        for (candidate in listOf(path, Path.of("$path-wal"), Path.of("$path-shm"))) {
            if (!Files.exists(candidate)) continue
            val mode = try { Files.getAttribute(candidate, "unix:mode") as Int }
                catch (_: UnsupportedOperationException) { return emptyList() }
                catch (_: java.io.IOException) { throw StorageFailure("storage.connect") }
            if (mode and 0x3f != 0) return listOf(
                "SQLite database or sidecar permissions may allow other users to read it; restrict it to the owner.")
        }
        return emptyList()
    }

    fun <T> read(block: (Connection) -> T): T = transaction(false, block)

    fun <T> write(block: (Connection) -> T): T = transaction(true, block)

    internal fun <T> writeGuarded(beforeCommit: () -> Unit, block: (Connection) -> T): T = transaction(true, block, beforeCommit)

    internal fun <T> writeNonblocking(lockTimeoutMillis: Int = 1, block: (Connection) -> T): T =
        transaction(true, block, lockTimeoutMillis = lockTimeoutMillis)

    private fun <T> transaction(write: Boolean, block: (Connection) -> T, beforeCommit: () -> Unit = {}, lockTimeoutMillis: Int? = null): T {
        try {
            val url = if (sqlite) {
                val path = Path.of(jdbcUrl.removePrefix("jdbc:sqlite:"))
                if (!path.isAbsolute || !Files.isRegularFile(path)) throw StorageFailure("storage.connect")
                "jdbc:sqlite:file:${path.toUri().rawPath}?mode=rw"
            } else jdbcUrl
            val properties = java.util.Properties().apply {
                user?.let { setProperty("user", it) }
                password?.let { setProperty("password", it) }
                if (!sqlite) { setProperty("connectTimeout", "10"); setProperty("socketTimeout", "30") }
            }
            DriverManager.getConnection(url, properties).use { rawConnection ->
                if (sqlite) registerAssociationDecimalComparison(rawConnection)
                if (sqlite) rawConnection.createStatement().use {
                    it.execute("PRAGMA foreign_keys=ON")
                    it.execute(if (lockTimeoutMillis != null) "PRAGMA busy_timeout=0" else "PRAGMA busy_timeout=5000")
                    it.execute("PRAGMA journal_mode=WAL")
                    // WAL + NORMAL keeps transaction atomicity while avoiding a full fsync per mutation.
                    it.execute("PRAGMA synchronous=NORMAL")
                }
                val connection=managedCashSqlConnection(decorateConnection(rawConnection),sqlite)
                val explicitSqlite = sqlite && write
                if (explicitSqlite) connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                else connection.autoCommit = false
                if (lockTimeoutMillis != null && !sqlite) connection.createStatement().use {
                    it.execute("SET LOCAL lock_timeout = '${lockTimeoutMillis}ms'")
                }
                fun finish(commit: Boolean) {
                    if (explicitSqlite) connection.createStatement().use { it.execute(if (commit) "COMMIT" else "ROLLBACK") }
                    else if (commit) connection.commit() else connection.rollback()
                }
                try {
                    val result = block(connection)
                    if (write) beforeCommit()
                    finish(write)
                    return result
                } catch (failure: Throwable) {
                    try { finish(false) } catch (rollback: SQLException) { failure.addSuppressed(rollback) }
                    throw failure
                }
            }
        } catch (failure: SQLException) {
            throw StorageFailure(storageErrorCode(failure))
        } catch (failure: org.jooq.exception.DataAccessException) {
            val sql = failure.sqlCause() ?: throw failure
            throw StorageFailure(storageErrorCode(sql))
        }
    }

    internal fun upgradeCashImportConfirmationSchema() = upgradePostgresStep(cashImportRevision)

    internal fun upgradeLedgerChangeJournalSchema() = upgradePostgresStep(ledgerChangeRevision)

    private fun upgradePostgresStep(target: String) = write { connection ->
        if (sqlite) throw StorageFailure("storage.schema")
        val step = postgresMigrations.steps.single { it.to == target }
        connection.createStatement().use {
            it.execute("SET LOCAL search_path TO public")
            it.execute("SELECT pg_advisory_xact_lock(7210319053)")
        }
        val version = postgresSchemaVersion(connection)
        validatePostgresStructure(connection, version)
        when (version) {
            step.to -> Unit
            step.from -> {
                applyPostgresMigration(connection, step)
                validatePostgresStructure(connection, step.to)
            }
            else -> throw StorageFailure("storage.schema")
        }
    }

    private fun postgresSchemaVersion(connection: Connection): String {
        if ("alembic_version" !in postgresTables(connection)) throw StorageFailure("storage.schema")
        return connection.createStatement().use(::schemaVersion)
    }

    private fun schemaVersion(statement: Statement): String {
        val table = if (sqlite) "alembic_version" else "public.alembic_version"
        return statement.executeQuery("SELECT version_num FROM $table").use { rows ->
            if (!rows.next()) throw StorageFailure("storage.schema")
            val version = rows.getString(1) ?: throw StorageFailure("storage.schema")
            if (rows.next()) throw StorageFailure("storage.schema")
            version
        }
    }

    fun validateSchema() {
        ledgerChangeJournalEnabled = read(::validatedLedgerChangeSchema)
    }

    private fun validatedLedgerChangeSchema(connection: Connection): Boolean {
        try {
            if (!sqlite) {
                val version = postgresSchemaVersion(connection)
                if (version == postgresMigrations.baseline) throw StorageFailure("storage.schema")
                validatePostgresStructure(connection, version)
                return postgresMigrations.applied(version).any { it.to == ledgerChangeRevision }
            }
            val tables = sqliteTables(connection)
            if (!tables.containsAll(baseTables + cashImportConfirmationTable + systemSettingsTable) ||
                tables.any { it in ledgerChangeTables }
            ) throw StorageFailure("storage.schema")
            connection.createStatement().use { statement ->
                if (schemaVersion(statement) != systemSettingsRevision) throw StorageFailure("storage.schema")
            }
            return false
        } catch (failure: StorageFailure) { throw failure }
        catch (_: SQLException) { throw StorageFailure("storage.schema") }
    }

    private companion object {
        val baseTables = setOf(
            "alembic_version",
            "workspaces", "accounts", "cash_transactions", "cash_transaction_components", "investment_events",
            "ledger_snapshots", "transaction_relations", "account_aliases", "sync_cursors",
            "cash_investment_funding_relations", "users", "workspace_memberships",
            "user_sessions", "workspace_invitations", "cash_categories", "cash_category_states",
            "statement_account_mappings", "cash_source_bindings", "cash_source_empty_pages",
            "cash_transaction_issues", "cash_issue_candidates", "cash_mutation_receipts",
            "cash_mutation_results", "cash_relation_candidates",
            "cash_entries", "cash_entry_members", "cash_relation_migration_audit",
        )
    }
}
