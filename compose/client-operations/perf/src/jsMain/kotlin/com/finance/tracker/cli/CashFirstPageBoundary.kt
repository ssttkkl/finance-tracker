package com.finance.tracker.cli

import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.client.CashLedgerOperations
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.js.Promise

@JsModule("./regular-cash-boundary.mjs")
private external object BoundaryRuntime {
    fun loadCashFixture(): dynamic
    fun saveCashFixture(fixture: dynamic)
    fun sha256(value: String): String
    fun bytes(value: String): Int
    fun processRss(): Double
    fun startupRss(): Double
    fun processHighWater(): Double
    fun memoryJson(): String
    fun saveClientEvent(encoded: String): Promise<Unit>
    fun askController(index: Int, version: String, body: String): Promise<Unit>
    fun runCashWorker(origin: String, workspace: String, validate: (String, String) -> Unit): Promise<Unit>
}

internal suspend fun cashFirstPageBoundary(role: String) {
    if (role == "worker") {
        val origin = process.env.FT_PERF_CASH_BOUNDARY_ORIGIN as String
        val workspace = process.env.FT_PERF_CASH_BOUNDARY_WORKSPACE as String
        runCashFirstPageSamples(origin, workspace)
        process.disconnect()
        return
    }

    val host = BenchmarkRuntime.startRegularHost().value()
    try {
        host.stateSlot("")
        val origin = host.origin as String
        if (role == "seed") {
            val session = withClient(origin, createKey = true) {
                it.register("perf-owner@example.test", "perf-only synthetic password 832")
            }
            val initialWorkspace = session.activeWorkspaceId ?: withClient(origin) {
                checkNotNull(it.createWorkspace("Perf main workspace").activeWorkspaceId)
            }
            BoundaryRuntime.saveCashFixture(host.seed(session.user.email, initialWorkspace))
            return
        }

        check(role == "isolated")
        val fixture = BoundaryRuntime.loadCashFixture()
        val workspace = fixture.workspaces[0] as String
        var validationMark: Int? = null
        fun assertion(): (String, String) -> Unit {
            val validate = cashFirstPageVerifier(fixture)
            return { version, body ->
                val mark = host.requestMark() as Int
                if (validationMark == null) validationMark = mark
                check(mark == validationMark)
                validate(benchmarkJson.decodeFromString(CashPageDto.serializer(), body), version.toLong())
            }
        }

        recordBoundaryHost("controller-start", host)
        BoundaryRuntime.runCashWorker(origin, workspace, assertion()).value()
        recordBoundaryHost("controller-end", host)
        BenchmarkRuntime.recordSample(buildJsonObject {
            put("kind", "traffic")
            put("capture", benchmarkJson.parseToJsonElement(kotlin.js.JSON.stringify(host.boundaryTraffic())))
            put("fixtureSha256", fixture.cashDigest as String)
        }.toString())
    } finally {
        host.close().unsafeCast<Promise<Unit>>().value()
    }
}

private suspend fun runCashFirstPageSamples(origin: String, workspace: String) {
    val startup = BoundaryRuntime.startupRss()
    check(startup > 0)
    recordClientMemory("client-loaded")
    withClient(origin) { it.selectWorkspace(workspace) }
    recordClientMemory("client-selected")
    var directRows = 0
    var fallbacks = 0
    val snapshot = withClient(origin) { client ->
        check(client.useDirectSnapshotRows)
        client.snapshotLoadDiagnostic = { stage, count ->
            when (stage) {
                "snapshot_direct_rows" -> directRows += checkNotNull(count)
                "snapshot_direct_fallback" -> fallbacks++
                else -> Unit
            }
        }
        client.ledger(workspace).ledger.snapshot
    }
    check(directRows == 12050 && fallbacks == 0)
    check(snapshot.workspaceId == workspace && snapshot.facts.cashTransactions.size == 3000)
    BoundaryRuntime.saveClientEvent(buildJsonObject {
        put("kind", "client-before-warmup")
        put("startupRssBytes", startup)
        put("memory", benchmarkJson.parseToJsonElement(BoundaryRuntime.memoryJson()))
        put("directRows", directRows)
        put("fallbacks", fallbacks)
        put("cashTransactions", snapshot.facts.cashTransactions.size)
        put("sourceBindings", snapshot.facts.cashSourceBindings.size)
        put("entries", snapshot.facts.cashEntries.size)
        put("entryMembers", snapshot.facts.cashEntryMembers.size)
    }.toString()).value()

    if (process.env.FT_PERF_CASH_BOUNDARY_PROFILE == "1") {
        val before = BoundaryRuntime.memoryJson()
        val construction = Sample(0)
        val operations = construction.measure { CashLedgerOperations(snapshot, nodeCalendar) }
        val constructionStartRss = BenchmarkRuntime.operationStartRss()
        val afterConstruction = BoundaryRuntime.memoryJson()
        val paging = Sample(0)
        val page = paging.measure { operations.page(timeZoneId = "UTC", startIndex = 0) }
        val pagingStartRss = BenchmarkRuntime.operationStartRss()
        val afterPage = BoundaryRuntime.memoryJson()
        val encoded = benchmarkJson.encodeToString(CashPageDto.serializer(), page)
        BoundaryRuntime.askController(0, snapshot.ledgerSeq, encoded).value()
        BoundaryRuntime.saveClientEvent(buildJsonObject {
            put("kind", "query-phases")
            put("constructionStartRss", constructionStartRss)
            put("constructionPeakRss", checkNotNull(construction.peakRss))
            put("constructionMs", checkNotNull(construction.elapsed))
            put("pagingStartRss", pagingStartRss)
            put("pagingPeakRss", checkNotNull(paging.peakRss))
            put("pagingMs", checkNotNull(paging.elapsed))
            put("before", benchmarkJson.parseToJsonElement(before))
            put("afterConstruction", benchmarkJson.parseToJsonElement(afterConstruction))
            put("afterPage", benchmarkJson.parseToJsonElement(afterPage))
            put("responseSha256", BoundaryRuntime.sha256(encoded))
        }.toString()).value()
        return
    }
    repeat(35) { index ->
        val sample = Sample(index)
        val page = sample.measure { benchmarkCashFirstPage(snapshot) }
        val startRss = BenchmarkRuntime.operationStartRss()
        val peak = checkNotNull(sample.peakRss)
        check(peak >= startRss && startRss > 0)
        val encodeStart = BenchmarkRuntime.nowMs()
        val encoded = benchmarkJson.encodeToString(CashPageDto.serializer(), page)
        val verifyStart = BenchmarkRuntime.nowMs()
        BoundaryRuntime.askController(index, snapshot.ledgerSeq, encoded).value()
        val verifiedAt = BenchmarkRuntime.nowMs()
        BoundaryRuntime.saveClientEvent(buildJsonObject {
            put("kind", "sample")
            put("id", "cash.first-page")
            put("index", index)
            put("asserted", true)
            if (index < 5) put("warmup", true)
            put("ms", checkNotNull(sample.elapsed))
            put("rssBytes", peak)
            put("startRssBytes", startRss)
            put("verifyPayloadBytes", BoundaryRuntime.bytes(encoded))
            put("encodeAfterWindowMs", verifyStart - encodeStart)
            put("verifyAfterWindowMs", verifiedAt - verifyStart)
            put("responseSha256", BoundaryRuntime.sha256(encoded))
        }.toString()).value()
    }
}

private suspend fun recordClientMemory(kind: String) {
    BoundaryRuntime.saveClientEvent(buildJsonObject {
        put("kind", kind)
        put("memory", benchmarkJson.parseToJsonElement(BoundaryRuntime.memoryJson()))
    }.toString()).value()
}

private fun recordBoundaryHost(kind: String, host: dynamic) {
    BenchmarkRuntime.recordSample(buildJsonObject {
        put("kind", kind)
        put("residentBytes", BoundaryRuntime.processRss())
        put("reportedProcessHighWaterBytes", BoundaryRuntime.processHighWater())
        put("service", benchmarkJson.parseToJsonElement(kotlin.js.JSON.stringify(host.boundaryBackendRss())))
    }.toString())
}
