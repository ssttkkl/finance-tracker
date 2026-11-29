package com.finance.tracker.backend

internal object SnapshotReadTrace {
    class Timing(var calls: Int = 0, var elapsedNs: Long = 0)

    private val active = ThreadLocal<MutableMap<String, Timing>>()

    class MemberPrefetch(private val guarded: Boolean, private val record: Boolean) {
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

    private val memberPrefetch = ThreadLocal<MemberPrefetch>()

    fun chooseMemberPrefetch(batchRows: Int, check: () -> Boolean): Int =
        memberPrefetch.get()?.choose(batchRows, check) ?: if (check()) batchRows else 1

    fun <T> withMemberPrefetch(trace: MemberPrefetch, action: () -> T): T {
        check(memberPrefetch.get() == null)
        memberPrefetch.set(trace)
        try { return action() }
        finally { memberPrefetch.remove() }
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
