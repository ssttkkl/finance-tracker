package com.finance.tracker.business.domain

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class SourceOccurrenceIdentityReuseTest {
    @Test
    fun theSameOccurrenceReusesEachIdentityValue() {
        val row = SourceOccurrence("wechat", "owner", "file", "v1", "table", 1, emptyMap(), providerId = "provider")
        assertSame(row.occurrenceKey, row.occurrenceKey)
        assertSame(row.fileScopeKey, row.fileScopeKey)
        assertSame(row.providerIdentity, row.providerIdentity)
    }

    @Test
    fun concurrentFirstReadersSeeTheSameValues() {
        val row = SourceOccurrence("wechat", "owner", "file", "v1", "table", 1, emptyMap(), providerId = "provider")
        val expected = row.copy().let { listOf(it.occurrenceKey, it.fileScopeKey, it.providerIdentity) }
        val workers = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val reads = List(8) {
                workers.submit<List<String?>> {
                    start.await()
                    listOf(row.occurrenceKey, row.fileScopeKey, row.providerIdentity)
                }
            }
            start.countDown()
            reads.forEach { result -> assertEquals(expected, result.get(10, TimeUnit.SECONDS)) }
        } finally {
            workers.shutdownNow()
        }
    }
}
