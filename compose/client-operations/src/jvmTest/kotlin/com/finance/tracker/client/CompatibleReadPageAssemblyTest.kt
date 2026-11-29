package com.finance.tracker.client

import com.finance.tracker.business.contracts.*
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

class CompatibleReadPageAssemblyTest {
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
    fun cashRefreshChecksEpochBeforePublishingAndAllowsAProvenRestoredVersion() = runBlocking {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val saved = Json.decodeFromString<LedgerSnapshotDto>(fixture)
        val workspace = WorkspaceDto(saved.workspaceId, "Fixture", Role.EDITOR)
        val binding = ClientStoredSession("synthetic-token", SessionDto(UserDto("fixture@example.invalid"),
            workspace.id, listOf(workspace)))
        for (mode in listOf("same-sequence-epoch-changed", "offline-before-publication", "restored", "failed-publication",
            "bad-last-page", "cas-rejected")) {
            val cache = SnapshotStore(binding, saved)
            val target = if (mode == "restored") (saved.ledgerSeq.toLong() - 1).toString() else saved.ledgerSeq
            val snapshot = saved.copy(ledgerSeq = target)
            val sections = LedgerSnapshotSection.entries.map { it.wireName }
            val facts = Json.encodeToJsonElement(snapshot.facts).jsonObject
            var pageIndex = 0
            var versionReads = 0
            val transport = ClientHttp { request ->
                when (request.path.substringBefore('?')) {
                    "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(binding.session), true)
                    "/api/v1/ledger/version" -> {
                        assertTrue(request.path.endsWith("&changes=1"))
                        versionReads++
                        assertEquals(0, cache.writes)
                        if (versionReads == 2 && mode == "offline-before-publication") throw ClientNetworkUnavailable()
                        val epoch = if (versionReads == 2 && mode == "same-sequence-epoch-changed") "replaced" else "initial"
                        ClientHttpResponse(200, Json.encodeToString(LedgerChangeVersionDto(target, epoch)))
                    }
                    LEDGER_SNAPSHOT_PAGE_PATH -> {
                        val part = sections[pageIndex++]
                        if (mode == "bad-last-page" && pageIndex == sections.size)
                            return@ClientHttp ClientHttpResponse(200, "{")
                        val rows = facts.getValue(part).jsonArray
                        val next = sections.getOrNull(pageIndex)?.let { ReadPagePosition(it, 0) }
                        val page = LedgerSnapshotReadPage(workspace.id, target, snapshot.rulesVersion,
                            snapshot.facts.categoryDirectoryRevision, ReadPageChunk(ReadPagePosition(part, 0), rows.size, rows, null, next))
                        ClientHttpResponse(200, Json.encodeToString(page))
                    }
                    else -> error("Unexpected route")
                }
            }
            val client = ClientSessionOperations(transport, cache, { it }, { "2026-11-27T01:00:00Z" })
            var publications = 0
            suspend fun read() = client.withCashLedgerRefresh(workspace.id) { refresh ->
                refresh.fullRead(true, mode == "restored") { session, generation, ledger, epoch ->
                    publications++
                    assertEquals("initial", epoch)
                    if (mode == "failed-publication") throw ClientOperationFailure("local_state_unreadable")
                    if (mode == "cas-rejected") return@fullRead false
                    cache.saveLedger(session, generation, ledger)
                }
            }
            when (mode) {
                "same-sequence-epoch-changed", "cas-rejected" -> {
                    assertEquals("read_snapshot_changed", assertFailsWith<ClientOperationFailure> { read() }.code)
                    assertEquals(0, cache.writes)
                    assertEquals(saved, cache.current.ledger?.snapshot)
                }
                "offline-before-publication" -> {
                    val offline = read()
                    assertTrue(offline.offline)
                    assertEquals(saved, offline.ledger.snapshot)
                    assertEquals(0, cache.writes)
                }
                "bad-last-page" -> {
                    assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { read() }.code)
                    assertEquals(0, cache.writes)
                    assertEquals(saved, cache.current.ledger?.snapshot)
                }
                "failed-publication" -> {
                    assertEquals("local_state_unreadable", assertFailsWith<ClientOperationFailure> { read() }.code)
                    assertEquals(0, cache.writes)
                    assertEquals(saved, cache.current.ledger?.snapshot)
                }
                else -> {
                    assertEquals(snapshot, read().ledger.snapshot)
                    assertEquals(1, cache.writes)
                }
            }
            assertEquals(if (mode in setOf("restored", "failed-publication", "cas-rejected")) 1 else 0, publications)
            assertEquals(if (mode == "bad-last-page") 1 else 2, versionReads)
            assertEquals(sections.size, pageIndex)
        }
    }

    @Test
    fun pagedSnapshotOnlyPublishesACompleteVersionAndFallsBackOnlyWithoutNegotiation() = runBlocking {
        val legacyJson = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val legacy = Json.decodeFromString<LedgerSnapshotDto>(legacyJson)
        val snapshot = legacy.copy(ledgerSeq = (legacy.ledgerSeq.toLong() + 1).toString())
        val sourceFacts = Json.encodeToJsonElement(snapshot.facts).jsonObject
        val sections = LedgerSnapshotSection.entries.map { it.wireName }
        val workspace = WorkspaceDto(legacy.workspaceId, "Fixture", Role.EDITOR)
        val session = ClientStoredSession("synthetic-token", SessionDto(UserDto("fixture@example.invalid"),
            workspace.id, listOf(workspace)))
        val modes = listOf("complete", "old-server", "closed", "missing", "duplicate", "premature-end", "wrong-scope",
            "changed-version", "complete-bundle", "missing-chunk", "duplicate-chunk", "bundle-closed", "bundle-forbidden",
            "bad-final-row", "bad-final-row-after-switch", "malformed-final-page-after-switch", "rejected-cas")
        for ((direct, mode) in listOf(false, true).flatMap { direct -> modes.map { direct to it } }) {
            val cache = SnapshotStore(session, legacy).also { it.rejectSave = mode == "rejected-cas" }
            val paths = mutableListOf<String>()
            var pageIndex = 0
            val http = ClientHttp { request ->
                val path = request.path.substringBefore('?')
                paths += path
                when (path) {
                    "/api/v1/auth/session" -> ClientHttpResponse(200, Json.encodeToString(session.session), mode != "old-server")
                    "/api/v1/ledger/version" -> ClientHttpResponse(200, Json.encodeToString(LedgerVersionDto(snapshot.ledgerSeq)))
                    "/api/v1/ledger/snapshot" -> {
                        assertEquals("old-server", mode)
                        ClientHttpResponse(200, Json.encodeToString(snapshot))
                    }
                    LEDGER_SNAPSHOT_PAGE_PATH -> {
                        assertEquals(READ_PAGE_BUNDLE_VERSION, request.headers[READ_PAGE_BUNDLE_HEADER])
                        if (mode == "bundle-closed" && pageIndex == 1) throw ClientNetworkUnavailable()
                        if (mode == "bundle-forbidden" && pageIndex == 1)
                            return@ClientHttp ClientHttpResponse(403, """{"error":{"code":"workspace_forbidden"}}""")
                        if (mode in setOf("complete-bundle", "missing-chunk", "duplicate-chunk", "bundle-closed", "bundle-forbidden", "bad-final-row", "rejected-cas")) {
                            assertEquals(0, pageIndex++)
                            val chunks = sections.mapIndexed { index, section ->
                                val rows = sourceFacts.getValue(section).jsonArray
                                ReadPageChunk(ReadPagePosition(section, 0), rows.size, rows, null,
                                    sections.getOrNull(index + 1)?.let { ReadPagePosition(it, 0) })
                            }
                            val more = when (mode) {
                                "missing-chunk" -> chunks.drop(2)
                                "duplicate-chunk" -> listOf(chunks.first()) + chunks.drop(2)
                                "bad-final-row" -> chunks.drop(1).let { remaining ->
                                    val bad = remaining.indexOfLast { it.items.isNotEmpty() }
                                    remaining.mapIndexed { i, chunk ->
                                        if (i == bad) chunk.copy(items = chunk.items.dropLast(1) + JsonPrimitive(false)) else chunk
                                    }
                                }
                                "bundle-closed", "bundle-forbidden" -> chunks.subList(1, 3)
                                else -> chunks.drop(1)
                            }
                            val bundled = LedgerSnapshotReadPage(workspace.id, snapshot.ledgerSeq, snapshot.rulesVersion,
                                snapshot.facts.categoryDirectoryRevision, chunks.first(), more)
                            return@ClientHttp ClientHttpResponse(200, Json.encodeToString(bundled))
                        }
                        if (mode == "closed" && pageIndex == 1) throw ClientNetworkUnavailable()
                        if (mode == "missing" && pageIndex == 1)
                            return@ClientHttp ClientHttpResponse(404, """{"error":{"code":"read_page_missing"}}""")
                        val index = if (mode == "duplicate" && pageIndex == 1) 0 else pageIndex
                        val section = sections[index]
                        val switchedOnLastPage = index == sections.lastIndex && mode.endsWith("after-switch")
                        if (switchedOnLastPage) {
                            cache.binding = ClientStoredSession(session.token,
                                session.session.copy(activeWorkspaceId = "other-workspace"))
                            if (mode == "malformed-final-page-after-switch") return@ClientHttp ClientHttpResponse(200, "{")
                        }
                        val data = if (switchedOnLastPage) listOf(JsonPrimitive(false))
                            else sourceFacts.getValue(section).jsonArray
                        val next = sections.getOrNull(index + 1)?.let { ReadPagePosition(it, 0) }
                        if (pageIndex != 0) assertTrue(request.path.contains("&ledger_seq=${snapshot.ledgerSeq}&section=$section") || mode == "duplicate")
                        val page = LedgerSnapshotReadPage(
                            if (mode == "wrong-scope" && pageIndex == 1) "other-workspace" else workspace.id,
                            if (mode == "changed-version" && pageIndex == 1) (snapshot.ledgerSeq.toLong() + 1).toString() else snapshot.ledgerSeq,
                            snapshot.rulesVersion, snapshot.facts.categoryDirectoryRevision,
                            ReadPageChunk(ReadPagePosition(section, 0), data.size, data, null,
                                if (mode == "premature-end" && pageIndex == 1) null else next),
                        )
                        pageIndex++
                        ClientHttpResponse(200, Json.encodeToString(page))
                    }
                    else -> error("Unexpected route $path")
                }
            }
            val operations = ClientSessionOperations(http, cache, { it }, { "2026-11-27T01:00:00Z" },
                diagnosticDetachedOrdinaryRows = !direct)
            suspend fun loadLedger(): ClientLedgerRead =
                if (direct) operations.refreshLedgerForRebase(ClientImportWorkspace(session, workspace.id, offline = false))
                else operations.ledger(workspace.id)
            when (mode) {
                "complete", "old-server", "complete-bundle" -> {
                    val result = loadLedger()
                    assertEquals(snapshot, result.ledger.snapshot)
                    assertEquals(1, cache.writes)
                    val requests = when (mode) {
                        "old-server" -> 0
                        "complete-bundle" -> 1
                        else -> sections.size
                    }
                    assertEquals(requests, pageIndex)
                }
                "closed", "bundle-closed" -> {
                    val result = loadLedger()
                    assertTrue(result.offline)
                    assertEquals(legacy, result.ledger.snapshot)
                    assertEquals(0, cache.writes)
                }
                else -> {
                    val failure = assertFailsWith<ClientOperationFailure>(mode) { loadLedger() }
                    assertEquals(0, cache.writes, mode)
                    when (mode) {
                        "rejected-cas" -> assertEquals("read_snapshot_changed", failure.code)
                        "bad-final-row-after-switch" -> assertEquals("session_changed", failure.code)
                        "malformed-final-page-after-switch" -> assertEquals("protocol_error", failure.code)
                    }
                    if (mode == "bundle-forbidden") {
                        assertEquals("workspace_forbidden", failure.code)
                        assertEquals(1, cache.forgets)
                        assertNull(cache.current.ledger)
                    } else assertEquals(legacy, cache.current.ledger?.snapshot)
                }
            }
            if (mode != "old-server") assertTrue("/api/v1/ledger/snapshot" !in paths)
        }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun detachedRowsDeferEncodingFailureAndExpireTheInitialSaveCapability() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(fixture)
        val good = snapshot.facts.cashEntryMembers.first()
        val bad = good.copy(standaloneValues = JsonObject(mapOf("open" to JsonUnquotedLiteral("invalid"))))
        val builder = DetachedLedgerRowBuilder(LedgerCashEntryMemberFactDto.serializer())
        builder.add(good)
        builder.add(bad)
        val rows = builder.finish()
        assertSame(bad, rows[1])
        val ledger = ClientStoredLedger(snapshot, "2026-11-26T01:00:00Z")
        assertNull(takeDiagnosticInitialLedgerRows(ledger))
        ledger.diagnosticInitialPackedSave = true
        val encode = assertNotNull(takeDiagnosticInitialLedgerRows(ledger))
        assertNull(takeDiagnosticInitialLedgerRows(ledger))
        val text = assertNotNull(encode(rows))
        assertFailsWith<IllegalArgumentException> { text.toList() }
        ledger.diagnosticInitialPackedSave = false
        assertFailsWith<IllegalStateException> { encode(rows) }
    }

    @Test
    fun detachedRowsKeepUnpairedUnicodeThroughOriginalTypedFallback() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val original = Json.decodeFromString<LedgerSnapshotDto>(fixture).facts.cashEntryMembers.first()
        val unpaired = JsonPrimitive("\uD800")
        val row = original.copy(standaloneValues = JsonObject(mapOf("unpaired" to unpaired)))
        val builder = DetachedLedgerRowBuilder(LedgerCashEntryMemberFactDto.serializer())
        builder.add(row)
        val rows = builder.finish()
        assertEquals(1, rows.statistics()[3])
        assertSame(row, rows.single())
        assertSame(unpaired, rows.single().standaloneValues.jsonObject["unpaired"])
    }

    @Test
    fun ordinaryOfflineReadCannotReturnThePreviousWorkspaceSnapshot() = runBlocking {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val snapshot = Json.decodeFromString<LedgerSnapshotDto>(fixture)
        val workspace = WorkspaceDto(snapshot.workspaceId, "Fixture", Role.EDITOR)
        val other = WorkspaceDto("other-workspace", "Other", Role.EDITOR)
        val session = ClientStoredSession("synthetic-token", SessionDto(UserDto("fixture@example.invalid"),
            other.id, listOf(workspace, other)))
        val cache = SnapshotStore(session, snapshot)
        var requests = 0
        val operations = ClientSessionOperations(ClientHttp {
            requests++
            throw ClientNetworkUnavailable()
        }, cache, { it }, { "2026-11-27T01:00:00Z" })
        assertEquals("workspace_conflict", assertFailsWith<ClientOperationFailure> {
            operations.ledger(workspace.id)
        }.code)
        assertEquals(0, requests)
        assertEquals(0, cache.writes)
        assertEquals(snapshot, cache.current.ledger?.snapshot)
        cache.current = ClientLedgerState("original")
        assertEquals("offline_sync_required", assertFailsWith<ClientOperationFailure> {
            operations.ledger(other.id)
        }.code)
        assertEquals(1, requests)
        assertEquals(0, cache.writes)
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
            val original = legacy.complete()
            val expected = clientJson.encodeToString(original)
            assertEquals(expected, clientJson.encodeToString(direct.complete()))
            val packed = LedgerSnapshotAssembly(snapshot.workspaceId, 0, detachedRows = true)
            packed.decodeDirect(ClientHttpResponse(200, wire)) { _, _ -> }.invoke()
            val expanded = packed.complete()
            assertEquals(original, expanded)
            assertEquals(expected, clientJson.encodeToString(expanded))
            val source = original.facts.cashTransactions.single().sourcePayload
            val expandedSource = expanded.facts.cashTransactions.single().sourcePayload
            assertEquals(source.jsonObject.keys.toList(), expandedSource.jsonObject.keys.toList())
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
    fun aMissingOrChangedContinuationCannotStandInForAnAbsentOriginalReceipt() = runBlocking {
        val body = checkNotNull(javaClass.getResourceAsStream("/cash-operation-snapshot.json")).use { it.readBytes().decodeToString() }
        val ledger = Json.decodeFromString<LedgerSnapshotDto>(body)
        val workspace = WorkspaceDto(ledger.workspaceId, "Fixture", Role.VIEWER)
        val session = ClientStoredSession("synthetic-token", SessionDto(UserDto("fixture@example.invalid"),
            workspace.id, listOf(workspace)), supportsCompatibleReadPages = true)
        val sections = CashImportReceiptSection.entries.map { it.wireName }
        val receipt = CashMutationReceiptDto("original-receipt", operationKind = "cash_write_set", committed = true,
            createdAt = "2026-11-27T01:00:00Z", ledgerSeq = "9007199254740993", pendingItemCount = 0)
        val transaction = CashWriteSetTransactionResultDto("9007199254740993", Long.MAX_VALUE.toString(), listOf("2"))
        val header = buildJsonObject {
            put("receipt", Json.encodeToJsonElement(receipt))
            put("has_pending_transaction_ids", true)
        }
        for (mode in listOf("complete", "missing-first", "missing-continuation", "changed-receipt", "wrong-version", "premature-end",
            "complete-bundle", "missing-chunk")) {
            val cache = SnapshotStore(session, ledger)
            var index = 0
            val requests = mutableListOf<String>()
            val http = ClientHttp { request ->
                assertEquals("GET", request.method)
                assertEquals("origin-key", request.headers["Idempotency-Key"])
                assertEquals(CASH_IMPORT_RECEIPT_PAGE_PATH, request.path.substringBefore('?'))
                assertEquals(READ_PAGE_BUNDLE_VERSION, request.headers[READ_PAGE_BUNDLE_HEADER])
                requests += request.path
                if (mode == "complete-bundle" || mode == "missing-chunk") {
                    assertEquals(0, index++)
                    val chunks = sections.mapIndexed { position, section ->
                        val values = when (position) {
                            0 -> listOf(header)
                            1 -> listOf(Json.encodeToJsonElement(transaction))
                            else -> emptyList()
                        }
                        ReadPageChunk(ReadPagePosition(section, 0), values.size, values, null,
                            sections.getOrNull(position + 1)?.let { ReadPagePosition(it, 0) })
                    }
                    val page = CashImportReceiptReadPage(workspace.id, receipt.receiptId, checkNotNull(receipt.ledgerSeq),
                        chunks.first(), chunks.drop(if (mode == "missing-chunk") 2 else 1))
                    return@ClientHttp ClientHttpResponse(200, Json.encodeToString(page))
                }
                val here = index++
                if (mode == "missing-first" && here == 0 || mode == "missing-continuation" && here == 1)
                    return@ClientHttp ClientHttpResponse(404, """{"error":{"code":"receipt_not_found"}}""")
                val field = sections[here]
                val values = when (here) {
                    0 -> listOf(header)
                    1 -> listOf(Json.encodeToJsonElement(transaction))
                    else -> emptyList()
                }
                val next = if (mode == "premature-end" && here == 1) null
                else sections.getOrNull(here + 1)?.let { ReadPagePosition(it, 0) }
                val page = CashImportReceiptReadPage(workspace.id,
                    if (mode == "changed-receipt" && here == 1) "other-receipt" else receipt.receiptId,
                    if (mode == "wrong-version" && here == 1) "9007199254740994" else checkNotNull(receipt.ledgerSeq),
                    ReadPageChunk(ReadPagePosition(field, 0), values.size, values, null, next))
                ClientHttpResponse(200, Json.encodeToString(page))
            }
            val operations = ClientSessionOperations(http, cache, { it }, { "2026-11-27T01:00:00Z" })
            when (mode) {
                "complete", "complete-bundle" -> {
                    val mounted = assertNotNull(operations.cashImportReceipt(session, workspace.id, "origin-key"))
                    assertEquals(receipt.copy(writeSetResult = CashWriteSetResultDto(listOf(transaction), emptyList(),
                        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
                        pendingTransactionIds = emptyList()), mounted)
                    assertEquals(if (mode == "complete-bundle") 1 else sections.size, requests.size)
                }
                "missing-first" -> assertNull(operations.cashImportReceipt(session, workspace.id, "origin-key"))
                else -> {
                    val failure = assertFailsWith<ClientOperationFailure> {
                        operations.cashImportReceipt(session, workspace.id, "origin-key")
                    }
                    assertEquals("protocol_error", failure.code)
                    assertEquals(if (mode == "missing-chunk") 1 else 2, requests.size)
                }
            }
            assertEquals(0, cache.writes)
        }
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

    private class SnapshotStore(var binding: ClientStoredSession, ledger: LedgerSnapshotDto) : ClientSessionStore {
        var writes = 0
        var rejectSave = false
        var forgets = 0
        var current = ClientLedgerState("original", ClientStoredLedger(ledger, "2026-11-26T01:00:00Z"))
        override suspend fun session() = binding
        override suspend fun authenticate(previous: ClientStoredSession?, session: ClientStoredSession): Boolean = error("Unused")
        override suspend fun verify(previous: ClientStoredSession, session: ClientStoredSession) = true
        override suspend fun ledgerState(session: ClientStoredSession, workspaceId: String) = current
        override suspend fun saveLedger(session: ClientStoredSession, expectedGeneration: String?, ledger: ClientStoredLedger): Boolean {
            assertEquals("original", expectedGeneration)
            if (rejectSave) return false
            writes++
            current = ClientLedgerState("next", ledger)
            return true
        }
        override suspend fun forgetWorkspace(session: ClientStoredSession, workspaceId: String) {
            forgets++
            current = ClientLedgerState("forgotten")
        }
        override suspend fun clear(session: ClientStoredSession): Unit = error("Unused")
    }
}
