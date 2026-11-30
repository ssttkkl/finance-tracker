package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LedgerSnapshotSection
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class SnapshotGenerationProbeTest {
    @Test
    fun partitionsOneWideValueWithoutChangingItsBytes() {
        val original = ByteArray(400001) { (it * 13).toByte() }
        val hashes = MessageDigest.getInstance("SHA-256")
        val emitted = mutableListOf<Int>()
        val blocks = ProbeBlockOutput { buffer, length ->
            hashes.update(buffer, 0, length)
            emitted += length
        }
        blocks.write(original, 0, 1235)
        blocks.write(original, 1235, original.size - 1235)
        blocks.drain()
        assertEquals(listOf(131072, 131072, 131072, 6785), emitted)
        assertTrue(MessageDigest.getInstance("SHA-256").digest(original).contentEquals(hashes.digest()))
    }

    @Test
    fun fixedIdBucketsDoNotDependOnEarlierRowCount() {
        val section = LedgerSnapshotSection.CASH_TRANSACTIONS
        fun bucket(id: String) = snapshotProbeBucket(section, buildJsonObject { put("id", id) })
        assertEquals(bucket("1"), bucket("64"))
        assertEquals(bucket("65"), bucket("128"))
        assertTrue(bucket("64") != bucket("65"))
    }

    @Test
    fun textBucketsKeepAdjacentUuidAndUnicodeRowsTogetherWithoutReordering() {
        val section = LedgerSnapshotSection.CASH_ENTRIES
        fun bucket(id: String) = snapshotProbeBucket(section, buildJsonObject { put("id", id) })
        val ids = listOf("", "a0000000-0000-0000-0000-000000000000", "afffffff-0000-0000-0000-000000000000",
            "b0000000-0000-0000-0000-000000000000", "界一", "界二", "😀一", "😀二", "😁一")
        val runs = ids.fold(mutableListOf<MutableList<String>>()) { groups, id ->
            if (groups.lastOrNull()?.firstOrNull()?.let(::bucket) != bucket(id)) groups.add(mutableListOf())
            groups.last().add(id)
            groups
        }
        assertEquals(listOf(1, 2, 1, 2, 2, 1), runs.map { it.size })
        assertEquals(ids, runs.flatten())
    }

}
