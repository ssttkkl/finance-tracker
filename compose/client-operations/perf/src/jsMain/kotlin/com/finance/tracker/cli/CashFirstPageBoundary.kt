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
    fun holdQuery(value: CashLedgerOperations)
    fun releaseQuery()
    fun startProfile(phase: String): Promise<Unit>
    fun endProfile(): Promise<Unit>
    fun saveClientEvent(encoded: String): Promise<Unit>
    fun askController(index: Int, version: String, body: String): Promise<Unit>
    fun runCashWorker(origin: String, workspace: String, validate: (String, String) -> Unit): Promise<Unit>
}

internal suspend fun cashFirstPageBoundary(role: String) {
    if (role == "worker") {
        val origin = process.env.FT_PERF_CASH_BOUNDARY_ORIGIN as String
        val workspace = process.env.FT_PERF_CASH_BOUNDARY_WORKSPACE as String
        runCashFirstPageSamples(origin, workspace, null)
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

        check(role == "baseline" || role == "isolated")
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
        if (role == "baseline") runCashFirstPageSamples(origin, workspace, ::assertion)
        else BoundaryRuntime.runCashWorker(origin, workspace, assertion()).value()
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

private suspend fun runCashFirstPageSamples(
    origin: String,
    workspace: String,
    buildLocalCheck: (() -> (String, String) -> Unit)?,
) {
    val startup = BoundaryRuntime.startupRss()
    check(startup > 0)
    withClient(origin) { it.selectWorkspace(workspace) }
    val snapshot = withClient(origin) { it.ledger(workspace).ledger.snapshot }
    check(snapshot.workspaceId == workspace && snapshot.facts.cashTransactions.size == 3000)
    if (process.env.FT_PERF_CASH_BOUNDARY_PROFILE == "1") {
        repeat(2) {
            check(benchmarkCashFirstPage(snapshot).items.size == 20)
        }
        BoundaryRuntime.startProfile("construct").value()
        val operations = CashLedgerOperations(snapshot, nodeCalendar)
        BoundaryRuntime.endProfile().value()
        BoundaryRuntime.startProfile("page").value()
        val page = operations.page(timeZoneId = "UTC", startIndex = 0)
        BoundaryRuntime.endProfile().value()
        val encoded = benchmarkJson.encodeToString(CashPageDto.serializer(), page)
        BoundaryRuntime.askController(0, snapshot.ledgerSeq, encoded).value()
        BoundaryRuntime.saveClientEvent(buildJsonObject {
            put("kind", "profile-output")
            put("responseSha256", BoundaryRuntime.sha256(encoded))
        }.toString()).value()
        return
    }
    val retainOtherQuery = process.env.FT_PERF_CASH_BOUNDARY_RETAIN == "1"
    if (retainOtherQuery) BoundaryRuntime.holdQuery(CashLedgerOperations(snapshot, nodeCalendar))
    try {
        val localCheck = buildLocalCheck?.invoke()
        BoundaryRuntime.saveClientEvent(buildJsonObject {
            put("kind", "client-before-warmup")
            put("retainsOtherQuery", retainOtherQuery)
            put("startupRssBytes", startup)
            put("residentBytes", BoundaryRuntime.processRss())
        }.toString()).value()

        repeat(35) { index ->
            val sample = Sample(index)
            val page = sample.measure { benchmarkCashFirstPage(snapshot) }
            val startRss = BenchmarkRuntime.operationStartRss()
            val peak = checkNotNull(sample.peakRss)
            check(peak >= startRss && startRss > 0)
            val encodeStart = BenchmarkRuntime.nowMs()
            val encoded = benchmarkJson.encodeToString(CashPageDto.serializer(), page)
            val verifyStart = BenchmarkRuntime.nowMs()
            if (localCheck == null) BoundaryRuntime.askController(index, snapshot.ledgerSeq, encoded).value()
            else localCheck(snapshot.ledgerSeq, encoded)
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
    } finally {
        if (retainOtherQuery) BoundaryRuntime.releaseQuery()
    }
}

private fun recordBoundaryHost(kind: String, host: dynamic) {
    BenchmarkRuntime.recordSample(buildJsonObject {
        put("kind", kind)
        put("residentBytes", BoundaryRuntime.processRss())
        put("reportedProcessHighWaterBytes", BoundaryRuntime.processHighWater())
        put("service", benchmarkJson.parseToJsonElement(kotlin.js.JSON.stringify(host.boundaryBackendRss())))
    }.toString())
}
