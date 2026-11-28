package com.finance.tracker.backend

internal object SnapshotReadTrace {
    class Timing(var calls: Int = 0, var elapsedNs: Long = 0)

    private val active = ThreadLocal<MutableMap<String, Timing>>()

    class SourcePrefetch(val guarded: Boolean) {
        var selected = 1
            private set
        var preflightNs = 0L
            private set

        fun preferEight(checkBound: () -> Boolean): Int {
            if (!guarded) return 1
            val start = System.nanoTime()
            selected = if (checkBound()) 8 else 1
            preflightNs += System.nanoTime() - start
            return selected
        }
    }

    private val fixturePrefetch = ThreadLocal<SourcePrefetch>()

    fun sourceBindingFetchSize(checkBound: () -> Boolean): Int =
        fixturePrefetch.get()?.preferEight(checkBound) ?: 1

    fun <T> withFixturePrefetch(value: SourcePrefetch, action: () -> T): T {
        fixturePrefetch.set(value)
        try { return action() }
        finally { fixturePrefetch.remove() }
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
