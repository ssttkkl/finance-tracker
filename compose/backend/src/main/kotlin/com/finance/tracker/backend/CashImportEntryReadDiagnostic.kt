package com.finance.tracker.backend

internal class CashImportEntryReadDiagnostic {
    private var scope = "outer"
    val times = linkedMapOf<String, Long>()
    val counts = linkedMapOf<String, Long>()

    fun add(name: String, count: Int) {
        val key = "$scope.$name"
        counts[key] = counts.getOrDefault(key, 0L) + count
    }

    fun clock(name: String, started: Long) {
        val key = "$scope.$name"
        times[key] = times.getOrDefault(key, 0L) + (System.nanoTime() - started)
    }

    fun <T> related(block: () -> T): T {
        val previous = scope
        scope = "related"
        try {
            return block()
        } finally {
            scope = previous
        }
    }

    companion object {
        val active = ThreadLocal<CashImportEntryReadDiagnostic>()
    }
}

internal inline fun <T> traceImportEntryRead(name: String, block: () -> T): T {
    val diagnostic = CashImportEntryReadDiagnostic.active.get() ?: return block()
    val start = System.nanoTime()
    try {
        return block()
    } finally {
        diagnostic.clock(name, start)
    }
}

internal fun countImportEntryRead(name: String, count: Int) {
    CashImportEntryReadDiagnostic.active.get()?.add(name, count)
}
