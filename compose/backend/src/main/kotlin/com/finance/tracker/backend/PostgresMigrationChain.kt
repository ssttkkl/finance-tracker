package com.finance.tracker.backend

internal data class PostgresMigration(
    val from: String,
    val to: String,
    val statements: () -> List<String>,
    val addedTables: Set<String> = emptySet(),
    val removedTables: Set<String> = emptySet(),
    val validationChecks: List<() -> String>? = null,
)

internal class PostgresMigrationChain(val baseline: String, val steps: List<PostgresMigration>) {
    private val revisions = listOf(baseline) + steps.map { it.to }
    val managedTables = steps.flatMap { it.addedTables + it.removedTables }.toSet()

    init {
        require(revisions.size == revisions.toSet().size) { "Duplicate PostgreSQL migration revision" }
        require(steps.withIndex().all { (index, step) -> step.from == revisions[index] }) {
            "PostgreSQL migrations must form a continuous chain"
        }
    }

    fun applied(revision: String): List<PostgresMigration> = steps.take(offset(revision))

    fun pending(revision: String): List<PostgresMigration> = steps.drop(offset(revision))

    private fun offset(revision: String): Int =
        revisions.indexOf(revision).takeIf { it >= 0 } ?: throw StorageFailure("storage.schema")
}
