package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.associationPreviewPeers
import com.finance.tracker.presentation.suggestionKinds
import com.finance.tracker.presentation.suggestionPeerCount
import kotlin.test.*

class CashRelationGroupingTest {
    private fun refs(vararg ids: String) = ids.map { ImportMemberRef(null, it) }
    private val payment = ImportPairOption("a", "payment_mirror", "defer", null, listOf(
        ImportPairCandidate("1", null, refs("current", "first"), null),
        ImportPairCandidate("2", null, refs("current", "second"), null),
    ), emptyList(), listOf("accept", "ignore"), null)

    @Test fun countsDistinctPeersWithinEachType() {
        val refund = payment.copy(suggestionId = "b", kind = "refund_offset", candidates = emptyList(), members = refs("current", "third"))
        val other = refund.copy(suggestionId = "c", kind = payment.kind, members = refs("first", "current"))
        val groups = listOf(payment, refund, other).groupBy(::suggestionKinds)
        assertEquals(listOf(listOf("payment_mirror"), listOf("refund_offset")), groups.keys.toList())
        assertEquals(listOf(2, 1), groups.values.map { suggestionPeerCount(it, "current") })
        assertNull(suggestionPeerCount(listOf(refund.copy(members = refs("current"))), "current"))
    }

    @Test fun keepsJointChoicesTogetherAndAvoidsPartialCounts() {
        val joint = payment.copy(relations = listOf(ImportPairRelation("refund_offset", refs("current", "second")),
            ImportPairRelation("payment_mirror", refs("current", "first"))))
        assertEquals(listOf("payment_mirror", "refund_offset"), suggestionKinds(joint))
        assertNull(suggestionPeerCount(listOf(joint.copy(allowedActions = listOf("ignore"))), "current"))
        assertNull(suggestionPeerCount(listOf(payment.copy(candidates = emptyList(),
            members = refs("current", "first") + ImportMemberRef("unresolved", null))), "current"))
    }

    @Test fun previewExcludesExistingMembersAndKeepsAllNewPeerLabels() {
        val segments = listOf(
            "payment_mirror" to refs("current", "existing", "first", "first"),
            "refund_offset" to refs("current", "second", "first"),
        )
        val peers = associationPreviewPeers(segments, setOf("current", "existing"))
        assertEquals(listOf("first", "second"), peers.keys.toList())
        assertEquals(listOf("payment_mirror", "refund_offset"), peers["first"])
        assertEquals(listOf("refund_offset"), peers["second"])
    }
}
