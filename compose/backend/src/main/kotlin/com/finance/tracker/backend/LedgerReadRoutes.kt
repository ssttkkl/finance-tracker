package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LedgerSnapshotSection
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
        val result = runInterruptible(Dispatchers.IO) { service.version(token, request) }
        call.respond(result)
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
        val diagnosticId = if (System.getenv("FT_DIAGNOSTIC_ADJACENT_SNAPSHOT") == "1")
            call.request.headers["x-ft-diagnostic-snapshot"]?.toIntOrNull()?.takeIf { it > 0 } else null
        val guarded = call.request.headers["x-ft-diagnostic-source-prefetch"] == "guarded"
        val body = runInterruptible(Dispatchers.IO) {
            if (diagnosticId == null) service.snapshotPage(token, request, page, encoding)
            else {
                val trace = SnapshotReadTrace.SourcePrefetch(guarded)
                val result = SnapshotReadTrace.withFixturePrefetch(trace) { service.snapshotPage(token, request, page, encoding) }
                println("FT_SNAPSHOT_PREFETCH $diagnosticId ${trace.selected} ${trace.preflightNs}")
                result
            }
        }
        call.respondReadPage(body)
    }

}
