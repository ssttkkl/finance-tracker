package com.finance.tracker.backend

import java.util.concurrent.atomic.AtomicBoolean
import org.bouncycastle.crypto.generators.Argon2BytesGenerator.Block
import org.bouncycastle.crypto.generators.Argon2BytesGenerator.BlockPool
import org.bouncycastle.crypto.generators.Argon2BytesGenerator.FixedBlockPool

internal class PasswordWorkingBlocks(private val blockLimit: Int) {
    private val occupied = AtomicBoolean()
    private var idle: Lease? = null

    fun <T> use(derive: (BlockPool?) -> T): T {
        if (!occupied.compareAndSet(false, true)) return derive(null)
        try {
            val lease = idle ?: Lease(blockLimit)
            idle = null
            var complete = false
            try {
                return derive(lease).also { complete = true }
            } finally {
                if (lease.finish(complete && !Thread.currentThread().isInterrupted)) idle = lease
            }
        } finally {
            occupied.set(false)
        }
    }

    private class Lease(blockLimit: Int) : BlockPool {
        private val cleared = FixedBlockPool(blockLimit)
        private val borrowed = ArrayList<Block>()
        private var outstanding = 0

        override fun allocate(): Block = cleared.allocate().also {
            borrowed.add(it)
            outstanding++
        }

        override fun deallocate(block: Block) {
            cleared.deallocate(block)
            outstanding--
        }

        fun finish(complete: Boolean): Boolean {
            val canReuse = complete && outstanding == 0
            if (!canReuse) for (index in borrowed.indices) borrowed[index].clear()
            borrowed.clear()
            return canReuse
        }
    }
}
