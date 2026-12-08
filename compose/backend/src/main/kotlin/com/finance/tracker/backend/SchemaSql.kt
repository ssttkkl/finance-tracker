package com.finance.tracker.backend

import java.io.InputStream

internal object SchemaSql {
    const val cashImportRevision = "20261127_55"
    const val ledgerChangeRevision = "20261129_56"
    const val systemSettingsRevision = "20261208_57"
    const val cashImportConfirmationTable = "cash_import_confirmations"
    const val systemSettingsTable = "system_settings"

    val ledgerChangeTables = setOf("ledger_change_heads", "ledger_change_versions", "ledger_change_keys")

    val postgresMigrations = PostgresMigrationChain("20261104_54", listOf(
        PostgresMigration(
            from = "20261104_54", to = cashImportRevision,
            statements = ::cashImportConfirmation,
            addedTables = setOf(cashImportConfirmationTable),
        ),
        PostgresMigration(
            from = cashImportRevision, to = ledgerChangeRevision,
            statements = { listOf(read("ledger-change-journal.sql")) },
            addedTables = ledgerChangeTables,
            validationChecks = listOf({ read("validate-ledger-change-journal.sql") }),
        ),
        PostgresMigration(
            from = ledgerChangeRevision, to = systemSettingsRevision,
            statements = ::systemSettings,
            addedTables = setOf(systemSettingsTable),
        ),
    ))

    fun sqlite(): List<String> =
        load("sqlite-baseline.sql") + cashImportConfirmation() + systemSettings()

    fun postgresqlBaseline(): List<String> = load("postgresql-baseline.sql")

    private fun cashImportConfirmation(): List<String> = load("cash-import-confirmation.sql")

    private fun systemSettings(): List<String> = load("system-settings.sql")

    private fun read(name: String): String =
        resource(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun load(name: String): List<String> {
        val text = read(name)
        val withoutComments = text.lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
        return withoutComments.split(';')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { "$it;" }
    }

    private fun resource(name: String): InputStream =
        SchemaSql::class.java.getResourceAsStream("/schema/$name")
            ?: throw StorageFailure("storage.schema")
}
