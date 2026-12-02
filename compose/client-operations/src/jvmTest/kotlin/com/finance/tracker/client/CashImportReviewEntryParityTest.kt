package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashImportAccountInput
import com.finance.tracker.business.contracts.CashImportPreviewInput
import com.finance.tracker.business.contracts.CashWriteSetRequestDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.domain.ParsedImportFile
import com.finance.tracker.business.domain.cashWriteSetJson
import com.finance.tracker.business.domain.buildLocalCashImportBusinessPlan
import com.finance.tracker.business.domain.freezeLocalCashImportPreviewPlan
import com.finance.tracker.business.domain.identifyCashImportPreview
import com.finance.tracker.business.domain.prepareLocalCashImportView
import com.finance.tracker.business.domain.parseLocalCashCsvStatement
import com.finance.tracker.business.domain.sha256Hex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CashImportReviewEntryParityTest {
    @Test
    fun guaranteedJsonStringBytesCatchHighEscapesAndDoNotOvercountOtherText() {
        fun exceeds(values: List<String>, limit: Int): Boolean = values.any(RequiredJsonStringBudget(limit)::exceededBy)
        val ascii = "\u0001\u0000\\\"\b\t\n\u000C\r"
        val encoded = Json.encodeToString(ascii).encodeToByteArray().size
        assertFalse(exceeds(listOf(ascii), encoded))
        assertTrue(exceeds(listOf(ascii), encoded - 1))
        val mixed = listOf("ASCII", "界¢𐐷\uD800", "\u0001")
        val actual = mixed.sumOf { Json.encodeToString(it).encodeToByteArray().size }
        assertFalse(exceeds(mixed, actual))
        assertTrue(exceeds(listOf("\u0001", "\u0002"), 15))
    }

    @Test
    fun requiredStringsInRealWriteSetArePresentWithOrWithoutDefaults() {
        val json = cashWriteSetJson
        val number = "900719925474099312345"
        val key = "\u0001\u0002"
        val leaf = "\u0003"
        val note = "\u0004\u0005"
        val stringBytes = listOf(key, leaf, note).sumOf { json.encodeToString(it).encodeToByteArray().size }
        val request = json.decodeFromString<CashWriteSetRequestDto>(
            """{"base_ledger_seq":"1","rules_version":"test","changes":{"transactions":[{
                "target":{"reference":{"type":"new","ref":"row"},"expected_revision":null},
                "values":{"account_id":null,"state":"posted","record_origin":"source",
                "manual_transfer_id":null,"cash_granularity":"transaction","source_type":"fixture",
                "record_id":"row","source_payload":{${json.encodeToString(key)}:[{"":${json.encodeToString(leaf)}},$number]},
                "relation_metadata":null,"source_fingerprint":null,"manual_overrides":null,"occurred_at":null,
                "amount":null,"currency":null,"counterparty":"","counterparty_account":"",
                "counterparty_account_attrs":null,"note":${json.encodeToString(note)},"category_id":null,
                "record_type":null,"record_subtype":null},"components":[]}]}}""",
        )
        val payloadKeyBytes = 2
        val minimum = stringBytes + payloadKeyBytes
        assertFalse(requiredCashImportStringsExceed(request, minimum))
        assertTrue(requiredCashImportStringsExceed(request, minimum - 1))
        for (encoding in listOf(json, Json(json) { encodeDefaults = false })) {
            val body = encoding.encodeToString(request)
            assertTrue(body.encodeToByteArray().size >= minimum)
            for (token in listOf(key, leaf, note)) assertTrue(json.encodeToString(token) in body)
            assertTrue(number in body)
        }
    }

    @Test
    fun reviewUsesTheSameStatementAndCommittedFactsAsTheInstalledCli() {
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(resource("cash-operation-snapshot.json").decodeToString())
        val bytes = resource("alipay-01.csv")
        val document = parseLocalCashCsvStatement(bytes)
        val file = ParsedImportFile("fixture-file", sha256Hex(bytes), "parsed", document, filename = "alipay-01.csv", size = bytes.size.toLong())
        val choices = CashImportPreviewInput(2, null, emptyList(), emptyList(), emptyList())
        val calendar = CashLedgerCalendar({ it == "UTC" }, { _, _ -> 0 }, { _, _ -> error("No date limits") })
        val review = CashImportReviewOperations(snapshot.workspaceId, calendar)
            .review(snapshot, "fixture-batch", "fixture-plan", 2, listOf(file), choices)

        assertEquals(2L, review.plan.sessionRevision)
        assertEquals(snapshot.workspaceId, review.workspaceId)
        assertEquals(snapshot.ledgerSeq, review.calculation.request.baseLedgerSeq)
        assertEquals("fixture-batch", review.plan.sessionId)
        assertTrue(checkNotNull(review.plan.fileResults.single().recognizedRowCount) > 0)
    }

    @Test
    fun missingDateKeepsPublishedOrderMembersAndCursorInsteadOfReadingTheClock() {
        val original = Json.decodeFromString<LedgerSnapshotDto>(resource("cash-operation-snapshot.json").decodeToString())
        val bytes = resource("alipay-01.csv")
        val document = parseLocalCashCsvStatement(bytes)
        val candidates = document.rows.filter { row ->
            val fields = row.fields.orEmpty()
            row.disposition == "candidate" && fields["occurred_at"] != null && fields["currency"] == "CNY" &&
                fields["amount"].toString().toDoubleOrNull()?.let { amount -> amount != 0.0 } == true
        }.distinctBy { it.providerId }.take(2)
        assertEquals(2, candidates.size)
        val rows = candidates.mapIndexed { index, row ->
            val fields = checkNotNull(row.fields) + ("occurred_at" to (if (index == 0) null else "2026-07-01T12:00:00Z"))
            row.copy(fields = fields, issueCodes = if (index == 0) listOf("time_unreadable") else emptyList())
        }
        val file = ParsedImportFile("fixture-file", sha256Hex(bytes), "parsed",
            document.copy(rows = rows, observedCount = 2, declaredCount = 2), filename = "alipay-01.csv")
        val preparation = prepareLocalCashImportView("fixture-batch", listOf(file), original, null)
        val accounts = preparation.sourceAccounts.map { CashImportAccountInput(it.sourceAccountRef, "10", 1) }
        val input = clientJson.encodeToJsonElement(CashImportPreviewInput.serializer(),
            CashImportPreviewInput(2, null, accounts, emptyList(), emptyList())).jsonObject
        val calendar = CashLedgerCalendar({ it == "UTC" }, { _, _ -> 0 }, { _, _ -> error("No date limits") })
        fun read(at: String): CashImportReviewView {
            val plan = buildLocalCashImportBusinessPlan(listOf(file), original, input, requireActive = {},
                now = { Instant.parse(at) })
            val reader = cashImportPlanReader(identifyCashImportPreview(freezeLocalCashImportPreviewPlan(plan),
                "fixture-plan", "fixture-batch", 2), calendar)
            reader.validateReadable()
            return CashImportReviewView(reader)
        }

        val initial = read("2026-06-01T12:00:00Z")
        val later = read("2026-08-01T12:00:00Z")
        val first = initial.items(null, 1)
        val id = first.items.single().previewItemId
        assertNotEquals(first.items.single().memberRefs, later.items(null, 1).items.single().memberRefs)
        val expectedDetail = initial.item(id)
        val blocks = mutableListOf<String>()
        val index = initial.writeBlocks { blocks.add(it) }
        val reopened = CashImportReviewView.open("fixture-plan", index, blocks::get)
        assertEquals(first, reopened.items(null, 1))
        assertEquals(initial.items(checkNotNull(first.nextCursor), 1), reopened.items(first.nextCursor, 1))
        assertEquals(initial.items(null, 20, "pending"), reopened.items(null, 20, "pending"))
        assertEquals(initial.items(null, 20, "confirmed"), reopened.items(null, 20, "confirmed"))
        assertEquals(expectedDetail, reopened.item(id))
        assertEquals(initial.processing(null, 20), reopened.processing(null, 20))
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }
}
