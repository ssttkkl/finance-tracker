package com.finance.tracker.backend

internal object SnapshotReadTrace {
    class Timing(var calls: Int = 0, var elapsedNs: Long = 0)

    private val active = ThreadLocal<MutableMap<String, Timing>>()

    class TransactionPrefetch(private val guarded: Boolean, private val record: Boolean) {
        val stages = if (record) linkedMapOf<String, Timing>() else null
        var selected = 1
            private set
        var preflightNs = 0L
            private set

        fun choose(batchRows: Int, check: () -> Boolean): Int {
            if (!guarded) return 1
            val start = if (record) System.nanoTime() else 0L
            selected = if (check()) batchRows else 1
            if (record) preflightNs += System.nanoTime() - start
            return selected
        }
    }

    private val transactionPrefetch = ThreadLocal<TransactionPrefetch>()

    fun chooseTransactionPrefetch(batchRows: Int, check: () -> Boolean): Int =
        transactionPrefetch.get()?.choose(batchRows, check) ?: if (check()) batchRows else 1

    fun <T> traceTransactionStages(action: () -> T): T {
        val stages = transactionPrefetch.get()?.stages ?: return action()
        return capture(stages, action)
    }

    fun <T> withTransactionPrefetch(trace: TransactionPrefetch, action: () -> T): T {
        check(transactionPrefetch.get() == null)
        transactionPrefetch.set(trace)
        try { return action() }
        finally { transactionPrefetch.remove() }
    }

    fun <T> capture(samples: MutableMap<String, Timing>, action: () -> T): T {
        check(active.get() == null)
        active.set(samples)
        try { return action() }
        finally { active.remove() }
    }

    fun <T> stage(name: String, action: () -> T): T {
        val samples = active.get() ?: return action()
        val timing = samples.getOrPut(name, ::Timing)
        val start = System.nanoTime()
        try { return action() }
        finally {
            timing.calls++
            timing.elapsedNs += System.nanoTime() - start
        }
    }
}
