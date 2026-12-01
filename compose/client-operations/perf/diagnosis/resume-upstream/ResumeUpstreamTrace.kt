package com.finance.tracker.backend

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path

internal object ResumeUpstreamTrace {
    private val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    private data class Span(var nanos: Long = 0, var allocated: Long = 0, var calls: Int = 0, var rows: Long = 0)
    private class Run {
        var scope = "worker"
        val spans = linkedMapOf<String, Span>()
        val points = mutableListOf<String>()
        var receiptRows = 0
        fun span(name: String) = spans.getOrPut(name) { Span() }
    }
    private val active = ThreadLocal<Run>()
    private val status = Path.of("/proc/self/status")
    private val memoryFields = Regex("(?m)^(VmRSS|VmHWM):[ \\t]+([0-9]+) kB$")
    private val statementTables = listOf("cash_mutation_results", "cash_mutation_receipts", "cash_source_bindings",
        "cash_transactions", "cash_transaction_components", "cash_entries", "cash_entry_members", "transaction_relations")
    private val writer = org.slf4j.LoggerFactory.getLogger("com.finance.tracker.diagnostics")
    private fun allocated() = bean?.getThreadAllocatedBytes(Thread.currentThread().threadId())?.coerceAtLeast(0) ?: 0L

    fun begin() { active.set(Run()) }

    fun finish() {
        val run = active.get() ?: return
        active.remove()
        if (run.receiptRows == 0) return
        writer.info("resume_stage_totals receipt_rows={} spans={} samples={}", run.receiptRows,
            run.spans.entries.joinToString("|") { (key, v) -> "$key,${v.calls},${v.nanos},${v.allocated},${v.rows}" },
            run.points.joinToString("|"))
    }

    fun point(name: String) {
        val run = active.get() ?: return
        val runtime = Runtime.getRuntime()
        val mem = if (Files.exists(status)) memoryFields.findAll(Files.readString(status)).associate {
            it.groupValues[1] to it.groupValues[2].toLong() * 1024
        } else emptyMap()
        run.points += "$name,${mem["VmRSS"] ?: 0},${mem["VmHWM"] ?: 0},${runtime.totalMemory() - runtime.freeMemory()}"
    }

    fun receiptRows(count: Int) { active.get()?.receiptRows = count }
    fun facts(result: com.finance.tracker.business.contracts.LedgerFactsDto) {
        val run = active.get() ?: return
        val counts = listOf("transaction" to result.cashTransactions.size, "component" to result.cashTransactionComponents.size,
            "binding" to result.cashSourceBindings.size, "relation" to result.transactionRelations.size,
            "entry" to result.cashEntries.size, "member" to result.cashEntryMembers.size)
        counts.forEach { (kind, count) -> run.span("${run.scope}.facts.$kind").apply { calls++; rows += count } }
    }

    fun <T> time(name: String, action: () -> T): T {
        val run = active.get() ?: return action()
        val parent = run.scope
        run.scope = if (parent == "worker") name else "$parent.$name"
        val span = run.span(run.scope)
        val start = System.nanoTime()
        val bytes = allocated()
        return try { action() } finally {
            span.nanos += System.nanoTime() - start
            span.allocated += allocated() - bytes
            span.calls++
            run.scope = parent
        }
    }

    fun <T> jdbc(method: String, sql: String?, action: () -> T): T {
        val run = active.get() ?: return action()
        val statement = when (method) {
            "prepareStatement", "addBatch", "execute", "executeUpdate", "executeQuery", "executeBatch", "executeLargeBatch",
            "executeLargeUpdate" -> true
            else -> false
        }
        val bind = method.startsWith("set") && sql != null && run.scope.endsWith(".jooq_batch")
        if (!statement && !bind) return action()
        val table = if (statement) statementTables.firstOrNull { sql?.contains(it, ignoreCase = true) == true } ?: "other" else "result"
        val span = run.span("${run.scope}.jdbc.${if (bind) "bind" else method}.$table")
        val start = System.nanoTime()
        return try {
            val result = action()
            when (result) {
                is IntArray -> if (method == "executeBatch") span.rows += result.count { it >= 0 || it == java.sql.Statement.SUCCESS_NO_INFO }
                is LongArray -> if (method == "executeLargeBatch") span.rows += result.count { it >= 0 || it.toInt() == java.sql.Statement.SUCCESS_NO_INFO }
                is Int -> if (method == "executeUpdate") span.rows += result
                is Long -> if (method == "executeLargeUpdate") span.rows += result
            }
            result
        } finally {
            span.nanos += System.nanoTime() - start
            span.calls++
        }
    }
}
