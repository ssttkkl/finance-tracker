package com.finance.tracker.client

import com.finance.tracker.business.contracts.*
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

class CompatibleReadPageAssemblyTest {
    @Test
    fun packedCoverageSharesOnlyExactOrderedTokensWithinTheGroup() {
        val packer = DetachedCoverage()
        val input = listOf(
            "{\"coverage\":1,\"key\":\"Aa\"}",
            "{\"coverage\":1,\"key\":\"Aa\"}",
            "{\"coverage\":1,\"key\":\"BB\"}",
            "{\"key\":\"Aa\",\"coverage\":1}",
            "{\"coverage\":1e0,\"key\":\"Aa\"}",
        )
        val results = input.map { packer.pack(Json.parseToJsonElement(it)) }
        packer.finish()
        assertSame(results[0], results[1])
        for (index in 2 until input.size) assertNotSame(results[0], results[index])
        assertEquals(input, results.map { it.toString() })
    }

    @Test
    fun packedCoverageStopsProbingUniqueRootsAndStartsAgainAfterRotation() {
        val packer = DetachedCoverage()
        val source = (0 until 256).map { JsonObject(mapOf("ordinal" to JsonPrimitive(it))) }
        val first = packer.pack(source.first())
        source.subList(1, 24).forEach(packer::pack)
        assertNotSame(first, packer.pack(source.first()))
        source.subList(25, source.size).forEach(packer::pack)
        val nextGroup = packer.pack(source.first())
        val sharedNextGroup = packer.pack(source.first())
        packer.finish()

        assertNotSame(first, nextGroup)
        assertSame(nextGroup, sharedNextGroup)
        assertEquals(first, nextGroup)
    }

    @Test
    fun packedCoverageStopsProbingAfterUnrepresentableRoots() {
        val packer = DetachedCoverage()
        val small = Json.parseToJsonElement("""{"value":1}""")
        val deep = Json.parseToJsonElement("[".repeat(12) + "0" + "]".repeat(12))
        val first = packer.pack(small)
        repeat(24) { packer.pack(deep) }
        val last = packer.pack(small)
        packer.finish()

        assertNotSame(first, last)
        assertEquals(first, last)
    }

    @Test
    fun detachedCoveragePreservesAllValueOperationsAndDeepLegacyValues() {
        val samples = listOf(
            """{"q":"界😀","open":[9007199254740993,-0,1e9999,{"b":1,"a":2,"b":3}],"odd":"\ud800"}""",
            """[["界",""],null,{},[],-0.0100e+2]""", "null", "false", "1e9999",
            "[".repeat(100) + Json.encodeToString("leaf") + "]".repeat(100),
        )
        val old = samples.map(Json::parseToJsonElement)
        val packer = DetachedCoverage()
        val compact = old.map(packer::pack)
        packer.finish()
        packer.finish()
        assertSame(old.last(), compact.last())
        assertFailsWith<IllegalStateException> { packer.pack(old.first()) }
        for ((expected, actual) in old.zip(compact)) {
            assertEquals(expected, actual)
            assertEquals(actual, expected)
            assertEquals(expected.hashCode(), actual.hashCode())
            assertEquals(expected.toString(), actual.toString())
            assertEquals(Json.encodeToString(ExactJsonElementSerializer, expected),
                Json.encodeToString(ExactJsonElementSerializer, actual))
        }
        val objectValue = compact.first().jsonObject
        assertEquals(old.first().jsonObject.keys.toList(), objectValue.keys.toList())
        assertEquals(old.first().jsonObject.entries.toList(), objectValue.entries.toList())
        assertEquals(objectValue.getValue("open"), objectValue.getValue("open"))
        assertNull(objectValue["missing"])
        assertFailsWith<IndexOutOfBoundsException> { compact[1].jsonArray[-1] }
        val consumed = compact[1].jsonArray.iterator()
        while (consumed.hasNext()) consumed.next()
        assertFailsWith<NoSuchElementException> { consumed.next() }
        assertFailsWith<SerializationException> { Json.parseToJsonElement("{") }
    }

    @Test
    fun wideCoverageUsesTheOriginalValueWithoutHoldingOtherGroupsOpen() {
        val manyKeys = JsonObject((1..17).associate { "key$it" to JsonPrimitive(it) })
        val wideLeaf = JsonObject(mapOf("wide" to JsonPrimitive("界😀".repeat(100_000))))
        val manyElements = JsonArray(List(80_000) { JsonNull })
        val normal = JsonObject(mapOf("text" to JsonPrimitive("界".repeat(15_000))))
        val packer = DetachedCoverage()
        val repeated = List(20) { packer.pack(normal) }
        val fallback = listOf(manyKeys, wideLeaf, manyElements)
        val unpacked = fallback.map(packer::pack)
        val ordinaryAfterFallback = packer.pack(normal)
        packer.finish()
        for ((expected, actual) in fallback.zip(unpacked)) assertSame(expected, actual)
        for (item in repeated) assertEquals(normal, item)
        assertEquals(normal, ordinaryAfterFallback)
    }

    @Test
    fun directRowsMatchExactOpenValuesAndLegacyFallbackWithReorderedAndDuplicateKeys() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(fixture)
        val sections = LedgerSnapshotSection.entries.map { it.wireName }
        val facts = Json.encodeToJsonElement(snapshot.facts).jsonObject
        val chunks = sections.mapIndexed { i, section ->
            val items = facts.getValue(section).jsonArray
            val rows = if (section == "cash_transactions") listOf(JsonObject(items.single().jsonObject +
                ("source_payload" to Json.parseToJsonElement("""{"big":9007199254740993,"decimal":-0.0100e+2}""")))) else items
            val next = sections.getOrNull(i + 1)?.let { ReadPagePosition(it, 0) }
            ReadPageChunk(ReadPagePosition(section, 0), rows.size, rows, null, next)
        }
        val page = LedgerSnapshotReadPage(snapshot.workspaceId, snapshot.ledgerSeq, snapshot.rulesVersion,
            snapshot.facts.categoryDirectoryRevision, chunks.first(), chunks.drop(1))
        val encoded = clientJson.encodeToString(page)
        // Keep more_chunks ahead of chunk and also put position after items in every chunk.
        fun reverseTree(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.entries.reversed().associate { it.key to reverseTree(it.value) })
            is JsonArray -> JsonArray(value.map(::reverseTree))
            else -> value
        }
        val reordered = reverseTree(Json.parseToJsonElement(encoded)).toString()
        val repeatedEnvelope = reordered.replaceFirst("""{"more_chunks""", """{"workspace_id":"discarded","more_chunks""")
        assertNotEquals(reordered, repeatedEnvelope)
        val repeatedRow = reordered.replaceFirst(""""items":[{""", """"items":[{"id":{},""")
        assertNotEquals(reordered, repeatedRow)
        for ((wire, fallback) in listOf(encoded to false, reordered to false, repeatedEnvelope to true, repeatedRow to false)) {
            val legacy = LedgerSnapshotAssembly(snapshot.workspaceId, 0)
            legacy.append(readClientResponse(LedgerSnapshotReadPage.serializer(), ClientHttpResponse(200, wire)))
            val direct = LedgerSnapshotAssembly(snapshot.workspaceId, 0)
            val stages = mutableListOf<String>()
            direct.decodeDirect(ClientHttpResponse(200, wire)) { stage, _ -> stages += stage }.invoke()
            val expected = clientJson.encodeToString(legacy.complete())
            assertEquals(expected, clientJson.encodeToString(direct.complete()))
            assertContains(expected, "-0.0100e+2")
            assertContains(expected, "9007199254740993")
            assertEquals(listOf(if (fallback) "snapshot_direct_fallback" else "snapshot_direct_rows"), stages)
        }
    }

    @Test
    fun directPageKeepsLegacyFragmentContinuation() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(fixture)
        val facts = Json.encodeToJsonElement(snapshot.facts).jsonObject
        val sections = LedgerSnapshotSection.entries.map { it.wireName }
        val row = facts.getValue(sections.first()).jsonArray.single().toString().encodeToByteArray()
        val midpoint = row.size / 2
        val start = ReadPagePosition(sections.first(), 0)
        val continuation = start.copy(fragmentOffset = midpoint)
        val more = sections.drop(1).mapIndexed { i, section ->
            val values = facts.getValue(section).jsonArray
            ReadPageChunk(ReadPagePosition(section, 0), values.size, values, null,
                sections.getOrNull(i + 2)?.let { ReadPagePosition(it, 0) })
        }
        val pages = listOf(
            LedgerSnapshotReadPage(snapshot.workspaceId, snapshot.ledgerSeq, snapshot.rulesVersion, snapshot.facts.categoryDirectoryRevision,
                ReadPageChunk(start, 1, emptyList(), ReadPageFragment(row.size, Base64.encode(row.copyOfRange(0, midpoint))), continuation)),
            LedgerSnapshotReadPage(snapshot.workspaceId, snapshot.ledgerSeq, snapshot.rulesVersion, snapshot.facts.categoryDirectoryRevision,
                ReadPageChunk(continuation, 1, emptyList(), ReadPageFragment(row.size, Base64.encode(row.copyOfRange(midpoint, row.size))),
                    ReadPagePosition(sections[1], 0)), more),
        )
        val assembly = LedgerSnapshotAssembly(snapshot.workspaceId, 0)
        for (page in pages) {
            assembly.decodeDirect(ClientHttpResponse(200, clientJson.encodeToString(page)), null).invoke()
        }
        assertEquals(snapshot, assembly.complete())
    }

    @Test
    fun fragmentOffsetsAndCollectionTotalsAreVerifiedBeforeAnElementIsExposed() {
        val read = mutableListOf<JsonElement>()
        val assembly = ReadPageAssembly(listOf("facts", "other")) { _, value -> read += value }
        val value = JsonPrimitive("😀 现金 \\ row")
        val body = value.toString().encodeToByteArray()
        val chunks = listOf(body.copyOfRange(0, 2), body.copyOfRange(2, body.size))
        val start = ReadPagePosition("facts", 0)
        val second = start.copy(fragmentOffset = chunks[0].size)
        fun fragment(position: ReadPagePosition, data: ByteArray, next: ReadPagePosition?) =
            ReadPageChunk(position, 1, emptyList(), ReadPageFragment(body.size, Base64.encode(data)), next)
        assembly.append(fragment(start, chunks[0], second))
        assertEquals(emptyList(), read)
        assertFailsWith<ClientOperationFailure> { assembly.append(fragment(start, chunks[1], ReadPagePosition("other", 0))) }
        assembly.append(fragment(second, chunks[1], ReadPagePosition("other", 0)))
        assertEquals<List<JsonElement>>(listOf(value), read)
        assembly.append(ReadPageChunk(ReadPagePosition("other", 0), 0, emptyList(), null, null))
        assertNull(assembly.expected)

        val missing = ReadPageAssembly(listOf("facts", "other")) { _, _ -> }
        assertFailsWith<ClientOperationFailure> {
            missing.append(ReadPageChunk(start, 2, listOf(value), null, ReadPagePosition("other", 0)))
        }
    }

    @Test
    fun oversizedChunkIsRejectedBeforeConsumingAnyRows() {
        val assembly = ReadPageAssembly(listOf("facts")) { _, _ -> error("oversized chunk consumed") }
        val rows = List(READ_PAGE_CHUNK_MAX_ITEMS + 1) { JsonPrimitive("value") }
        assertFailsWith<ClientOperationFailure> {
            assembly.append(ReadPageChunk(ReadPagePosition("facts", 0), rows.size, rows, null, null))
        }
    }

    @Test
    fun receiptPagesAndBundlesRequireTheSameCompleteVersion() {
        val names = CashImportReceiptSection.entries.map { it.wireName }
        val receipt = CashMutationReceiptDto("original-receipt", operationKind = "cash_write_set", committed = true,
            createdAt = "2026-11-27T01:00:00Z", ledgerSeq = "9007199254740993", pendingItemCount = 0)
        val transaction = CashWriteSetTransactionResultDto("9007199254740993", Long.MAX_VALUE.toString(), listOf("2"))
        val chunks = names.mapIndexed { index, name ->
            val items = when (index) {
                0 -> listOf(buildJsonObject {
                    put("receipt", Json.encodeToJsonElement(receipt))
                    put("has_pending_transaction_ids", true)
                })
                1 -> listOf(Json.encodeToJsonElement(transaction))
                else -> emptyList()
            }
            ReadPageChunk(ReadPagePosition(name, 0), items.size, items, null,
                names.getOrNull(index + 1)?.let { ReadPagePosition(it, 0) })
        }
        val pages = chunks.map { CashImportReceiptReadPage("workspace", receipt.receiptId, checkNotNull(receipt.ledgerSeq), it) }
        val expected = receipt.copy(writeSetResult = CashWriteSetResultDto(listOf(transaction), emptyList(),
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()), pendingTransactionIds = emptyList())
        fun assemble(parts: List<CashImportReceiptReadPage>): CashMutationReceiptDto {
            val assembly = CashImportReceiptAssembly("workspace")
            parts.forEach(assembly::append)
            return assembly.complete()
        }
        assertEquals(expected, assemble(pages))
        assertEquals(expected, assemble(listOf(pages.first().copy(moreChunks = chunks.drop(1)))))
        for (parts in listOf(
            pages.drop(1), pages.take(1),
            listOf(pages.first(), pages[1].copy(receiptId = "other")) + pages.drop(2),
            listOf(pages.first(), pages[1].copy(ledgerSeq = "9007199254740994")) + pages.drop(2),
            listOf(pages.first(), pages[1].copy(chunk = chunks[1].copy(next = null))),
            listOf(pages.first().copy(moreChunks = chunks.drop(2))),
        )) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { assemble(parts) }.code)
        }
    }
}
