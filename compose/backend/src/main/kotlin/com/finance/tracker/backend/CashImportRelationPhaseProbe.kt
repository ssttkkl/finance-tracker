package com.finance.tracker.backend

internal object CashImportRelationPhaseProbe {
    internal class Timing {
        var calls = 0
            private set
        var nanos = 0L
            private set
        var maximumNanos = 0L
            private set

        fun add(elapsed: Long) {
            calls++
            nanos += elapsed
            maximumNanos = maxOf(maximumNanos, elapsed)
        }
    }

    internal class Sample {
        var phase: String? = null
        val wall = linkedMapOf<String, Timing>()
        val jdbc = linkedMapOf<String, Timing>()
    }

    val active = ThreadLocal<Sample>()

    fun start(): Long = if (active.get() == null) 0 else System.nanoTime()

    fun finish(name: String, began: Long) {
        if (began != 0L) active.get()?.wall?.getOrPut(name, ::Timing)?.add(System.nanoTime() - began)
    }

    fun <T> time(name: String, work: () -> T): T {
        val sample = active.get() ?: return work()
        val previous = sample.phase
        sample.phase = name
        val began = System.nanoTime()
        return try {
            work()
        } finally {
            sample.wall.getOrPut(name, ::Timing).add(System.nanoTime() - began)
            sample.phase = previous
        }
    }
}
