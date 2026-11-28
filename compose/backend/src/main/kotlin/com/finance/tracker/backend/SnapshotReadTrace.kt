package com.finance.tracker.backend

import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

internal object SnapshotReadTrace {
    class Timing(var calls: Int = 0, var elapsedNs: Long = 0)

    private val active = ThreadLocal<MutableMap<String, Timing>>()

    private val fixturePrefetch = ThreadLocal<Int>()
    fun sourceBindingFetchSize(): Int = fixturePrefetch.get() ?: 1

    fun <T> withFixturePrefetch(rows: Int, action: () -> T): T {
        check(rows == 1 || rows == 8)
        fixturePrefetch.set(rows)
        try { return action() }
        finally { fixturePrefetch.remove() }
    }

    class PortalExecutions(var count: Int = 0)

    fun <T> observePortalExecutions(executions: PortalExecutions, action: () -> T): T {
        val logger = Logger.getLogger("org.postgresql.core.v3.QueryExecutorImpl")
        check(logger.handlers.isEmpty())
        val previousLevel = logger.level
        val previousParentHandlers = logger.useParentHandlers
        val owner = Thread.currentThread()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (Thread.currentThread() !== owner || record.message.trimStart() != "FE=> Execute(portal={0},limit={1})") return
                val parameters = record.parameters ?: return
                if (parameters.getOrNull(0) != null && ((parameters.getOrNull(1) as? Int) ?: 0) > 0) executions.count++
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.useParentHandlers = false
        logger.addHandler(handler)
        logger.level = Level.FINEST
        try { return action() }
        finally {
            logger.level = previousLevel
            logger.removeHandler(handler)
            logger.useParentHandlers = previousParentHandlers
        }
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
