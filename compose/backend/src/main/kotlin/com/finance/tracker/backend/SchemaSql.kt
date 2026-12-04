package com.finance.tracker.backend

import java.io.InputStream

internal object SchemaSql {
    fun sqlite(): List<String> = load("sqlite-baseline.sql") + cashImportConfirmation()

    fun postgresql(): List<String> = load("postgresql-baseline.sql") + cashImportConfirmation() + ledgerChangeJournal()

    fun cashImportConfirmation(): List<String> = load("cash-import-confirmation.sql")

    fun ledgerChangeJournal(): List<String> = listOf(
        resource("ledger-change-journal.sql").bufferedReader(Charsets.UTF_8).use { it.readText() },
        "UPDATE alembic_version SET version_num='20261129_56' WHERE version_num='20261127_55'",
    )

    fun ledgerChangeJournalValidation(): String =
        resource("validate-ledger-change-journal.sql").bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun load(name: String): List<String> {
        val text = resource(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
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
