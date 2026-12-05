package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerVersionDto
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_MAX_BYTES
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_PATH
import com.finance.tracker.business.contracts.READ_PAGE_BUNDLE_HEADER
import com.finance.tracker.business.contracts.READ_PAGE_BUNDLE_VERSION
import com.finance.tracker.client.ClientHttpResponse
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.LedgerSnapshotAssembly
import com.finance.tracker.client.pagePositionQuery
import io.ktor.http.HttpMethod

suspend fun FinanceApiClient.fetchLedgerVersion(workspaceId: String): LedgerVersionDto = fetchLedgerVersion(workspaceId, null)

internal suspend fun FinanceApiClient.fetchLedgerVersion(workspaceId: String,
    credentials: ApiCredentialSnapshot?): LedgerVersionDto {
    require(workspaceId.isNotEmpty())
    return request(HttpMethod.Get, appendQuery("/api/v1/ledger/version", listOf("workspace_id" to workspaceId)),
        clearUnauthorizedToken = false, credentials = credentials)
}

suspend fun FinanceApiClient.fetchLedgerSnapshot(workspaceId: String): LedgerSnapshotDto = fetchLedgerSnapshot(workspaceId, null)

internal suspend fun FinanceApiClient.fetchLedgerSnapshot(workspaceId: String,
    credentials: ApiCredentialSnapshot?, checkOwner: suspend () -> Unit = {}): LedgerSnapshotDto {
    require(workspaceId.isNotEmpty())
    val identity = credentials ?: boundCredentials ?: captureCredentials()
    if (supportsReadPages(identity)) return validatePageResponse {
        val assembly = LedgerSnapshotAssembly(workspaceId, 0)
        while (true) {
            val position = assembly.position ?: break
            val query = pagePositionQuery(position, "ledger_seq", assembly.ledgerSeq, ::encodePathSegment)
            val text = fetchSnapshotPage(workspaceId, identity, query, checkOwner)
            assembly.decodeDirect(ClientHttpResponse(200, text), null).invoke()
        }
        assembly.complete()
    }
    val snapshot: LedgerSnapshotDto = request(HttpMethod.Get,
        appendQuery("/api/v1/ledger/snapshot", listOf("workspace_id" to workspaceId)),
        clearUnauthorizedToken = false, credentials = identity)
    check(snapshot.workspaceId == workspaceId) { "ledger_snapshot_workspace_mismatch" }
    return snapshot
}

internal suspend fun FinanceApiClient.fetchLedgerSnapshotText(workspaceId: String, credentials: ApiCredentialSnapshot): String =
    request(HttpMethod.Get, appendQuery("/api/v1/ledger/snapshot", listOf("workspace_id" to workspaceId)),
        clearUnauthorizedToken = false, credentials = credentials, requireResponseBody = true, browserJson = true, decodeResponse = { it })

internal val pageBundleHeaders = mapOf(READ_PAGE_BUNDLE_HEADER to READ_PAGE_BUNDLE_VERSION)

internal inline fun <T> validatePageResponse(action: () -> T): T = try { action() }
catch (failure: ClientOperationFailure) { throw ApiFailure("request_failed", failure.status ?: 200, cause = failure) }

internal suspend fun FinanceApiClient.fetchSnapshotPage(workspace: String, credentials: ApiCredentialSnapshot, query: String, checkOwner: suspend () -> Unit): String {
    val path = appendQuery(LEDGER_SNAPSHOT_PAGE_PATH, listOf("workspace_id" to workspace)) + query
    return try {
        request<String>(HttpMethod.Get, path, extraHeaders = pageBundleHeaders, maxResponseBytes = LEDGER_SNAPSHOT_PAGE_MAX_BYTES,
        clearUnauthorizedToken = false, credentials = credentials, requireResponseBody = true, browserJson = true,
        beforeSend = { checkOwner(); checkPageCredentials(credentials) }, decodeResponse = { it })
    } finally { checkOwner(); checkPageCredentials(credentials) }
}
