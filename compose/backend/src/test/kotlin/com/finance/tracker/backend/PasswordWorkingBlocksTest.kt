package com.finance.tracker.backend

import java.nio.charset.CharacterCodingException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.bouncycastle.crypto.generators.Argon2BytesGenerator.Block

class PasswordWorkingBlocksTest {
    @Test fun verifiesIndependentCurrentAndLegacyVectorsWithFullKdf() {
        val passwords = Passwords()
        val input = "synthetic-É-password-🏠"
        val vectors = listOf(
            """${'$'}argon2id${'$'}v=19${'$'}m=65536,t=3,p=4${'$'}MTIzNDU2Nzg5MGFiY2RlZg${'$'}+7l1tv9/aVyMCVjqpaSX2D7EsMVGClK83/diXrLFNEs""",
            """${'$'}argon2id${'$'}v=19${'$'}m=65536,t=3,p=4${'$'}ZmVkY2JhMDk4NzY1NDMyMQ${'$'}mqUjg+pD1polFfgUxdja62pfVgVpnFXZH95RKuxPmDQ""",
            """${'$'}argon2i${'$'}v=16${'$'}m=32,t=2,p=1${'$'}b2xkLXNhbHQtMTYtYnl0ZQ${'$'}h1Ktha6RFVlNetKn/Btm1HL/TWkDmGWeSbqLqpp/oEs""",
            """${'$'}argon2d${'$'}v=19${'$'}m=64,t=2,p=1${'$'}b2xkLXNhbHQtMTYtYnl0ZQ${'$'}Qqbt37OROZdSUJGBld+z0zq3bU2PbPyImLOfVZNJ55M""",
        )
        for (encoded in vectors) {
            assertTrue(passwords.verify(encoded, input))
            assertFalse(passwords.verify(encoded, "different synthetic password"))
        }
        val generated = passwords.hash(input)
        assertTrue(generated.startsWith("\$argon2id\$v=19\$m=65536,t=3,p=4\$"))
        assertNotEquals(generated, passwords.hash(input))
        assertTrue(passwords.verify(generated, input))
        assertFalse(passwords.verify("invalid", input))
        assertFailsWith<CharacterCodingException> { passwords.verify(generated, "\udc00") }
    }

    @Test fun activeLeaseMakesConcurrentRequestUseItsOwnWorkingMemory() {
        val work = PasswordWorkingBlocks(1)
        val occupied = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val owner = executor.submit<Block> {
                work.use { supplied ->
                    val pool = assertNotNull(supplied)
                    val block = pool.allocate()
                    words(block).fill(19)
                    occupied.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    pool.deallocate(block)
                    block
                }
            }
            assertTrue(occupied.await(5, TimeUnit.SECONDS))
            work.use { assertNull(it) }
            release.countDown()
            val first = owner.get(5, TimeUnit.SECONDS)
            work.use { supplied ->
                val pool = assertNotNull(supplied)
                val second = pool.allocate()
                assertSame(first, second)
                assertTrue(words(second).all { it == 0L })
                pool.deallocate(second)
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun cancellationAndFailureClearOutstandingBlocksAndDiscardTheLease() {
        val work = PasswordWorkingBlocks(1)
        var last: Block? = null
        for (failure in listOf(IllegalStateException("injected"), CancellationException("injected"))) {
            val caught = assertFailsWith<RuntimeException> {
                work.use { supplied ->
                    val pool = assertNotNull(supplied)
                    val block = pool.allocate()
                    assertTrue(block !== last)
                    last = block
                    words(block).fill(31)
                    throw failure
                }
            }
            assertSame(failure, caught)
            assertTrue(words(assertNotNull(last)).all { it == 0L })
        }
        work.use { supplied ->
            val pool = assertNotNull(supplied)
            val fresh = pool.allocate()
            assertTrue(fresh !== last)
            pool.deallocate(fresh)
        }
        assertEquals(false, Thread.currentThread().isInterrupted)
    }

    private fun words(block: Block): LongArray = Block::class.java.getDeclaredField("v").let {
        it.isAccessible = true
        it.get(block) as LongArray
    }
}
