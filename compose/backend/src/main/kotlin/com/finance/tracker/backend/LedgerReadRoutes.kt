package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.contracts.LEDGER_CHANGES_PATH
import io.ktor.http.HttpHeaders
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.util.AttributeKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal fun Route.ledgerReadRoutes(service: LedgerReadService, principalKey: AttributeKey<Principal>) {
    get("/api/v1/ledger/version") {
        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val request = call.attributes[principalKey]
        val expectedWorkspace = call.request.queryParameters["workspace_id"]
        if (expectedWorkspace != null && expectedWorkspace != request.workspaceId) throw AccessFailure(true)
        if (call.request.queryParameters["changes"] == "1") {
            val result = runInterruptible(Dispatchers.IO) { service.versionWithEvidence(token, request) }
            call.respond(result)
        } else {
            val result = runInterruptible(Dispatchers.IO) { service.version(token, request) }
            call.respond(result)
        }
    }
    get("/api/v1/ledger/snapshot") {
        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val request = call.attributes[principalKey]
        val expectedWorkspace = call.request.queryParameters["workspace_id"]
        if (expectedWorkspace != null && expectedWorkspace != request.workspaceId) throw AccessFailure(true)
        val result = runInterruptible(Dispatchers.IO) { service.snapshot(token, request) }
        call.respond(result)
    }

    get(snapshotReadPagePath) {
        val request = call.attributes[principalKey]
        val page = call.readPageRequest("ledger_seq", LedgerSnapshotSection.entries.map { it.wireName })
        if (page.workspace != request.workspaceId) throw AccessFailure(true)
        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val encoding = call.readPageEncoding()
        val mode = if (System.getenv("FT_DIAGNOSTIC_TRANSACTION_SNAPSHOT") == "1")
            call.request.headers["x-ft-diagnostic-transaction-prefetch"] else null
        val record = call.request.headers["x-ft-diagnostic-transaction-snapshot"]?.toIntOrNull()?.takeIf { it > 0 }
        val body = runInterruptible(Dispatchers.IO) {
            if (mode !in setOf("baseline", "guarded")) service.snapshotPage(token, request, page, encoding)
            else {
                val trace = SnapshotReadTrace.TransactionPrefetch(mode == "guarded", record != null)
                val result = SnapshotReadTrace.withTransactionPrefetch(trace) { service.snapshotPage(token, request, page, encoding) }
                if (record != null) {
                    val stages = listOf("database_count", "jdbc_prefetch_preflight", "jdbc_cursor_open", "jdbc_cursor_next")
                    val times = stages.joinToString(" ") { trace.stages?.get(it)?.elapsedNs?.toString() ?: "0" }
                    println("FT_SNAPSHOT_PREFETCH $record ${trace.selected} ${trace.preflightNs} $times")
                }
                result
            }
        }
        call.respondReadPage(body)
    }

    get(LEDGER_CHANGES_PATH) {
        val request = call.attributes[principalKey]
        val parameters = call.request.queryParameters
        if (parameters.names() != setOf("workspace_id", "base_ledger_seq", "ledger_seq", "epoch") ||
            parameters.names().any { parameters.getAll(it)?.size != 1 }) throw ReadPageFailure()
        val workspace = parameters["workspace_id"] ?: throw ReadPageFailure()
        if (workspace != request.workspaceId) throw AccessFailure(true)
        fun sequence(name: String): Long {
            val raw = parameters[name] ?: throw ReadPageFailure()
            return raw.toLongOrNull()?.takeIf { it >= 0 && it.toString() == raw } ?: throw ReadPageFailure()
        }
        val base = sequence("base_ledger_seq")
        val target = sequence("ledger_seq")
        val epoch = parameters["epoch"]?.takeIf { it.length in 1..128 } ?: throw ReadPageFailure()
        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val encoding = call.readPageEncoding()
        val body = runInterruptible(Dispatchers.IO) { service.changes(token, request, workspace, base, target, epoch, encoding) }
        call.respondReadPage(body)
    }

}
