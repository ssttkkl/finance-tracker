package com.finance.tracker.backend

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger

internal object ReceiptLifetimeProbe {
    private data class Page(val number: Int, val start: Long)
    private val sequence = AtomicInteger()
    private val page = ThreadLocal<Page>()
    private val heap = ManagementFactory.getMemoryMXBean()
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

    fun <T> capture(action: () -> T): T {
        page.set(Page(sequence.incrementAndGet(), System.nanoTime()))
        try {
            mark("start")
            return action()
        } finally {
            mark("return")
            page.remove()
        }
    }

    fun mark(phase: String, section: String = "-", count: Int = 0) {
        val current = page.get() ?: return
        val memory = heap.heapMemoryUsage
        println("receipt_lifetime page=${current.number} epochMs=${System.currentTimeMillis()} " +
            "elapsedUs=${(System.nanoTime() - current.start) / 1000} phase=$phase section=$section count=$count " +
            "used=${memory.used} committed=${memory.committed} " +
            "allocated=${threads.getThreadAllocatedBytes(Thread.currentThread().threadId())}")
    }
}
