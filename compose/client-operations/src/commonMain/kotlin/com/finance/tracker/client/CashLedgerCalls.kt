// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/cash-ledger.json。
package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashCatalogDto
import com.finance.tracker.business.contracts.CashCurrentMembersDto
import com.finance.tracker.business.contracts.CashCurrentRecordDto
import com.finance.tracker.business.contracts.CashMembersRequestDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import com.finance.tracker.business.contracts.CashRecordRequestDto
import com.finance.tracker.business.contracts.ClosedImportDto
import com.finance.tracker.business.contracts.ConfirmOnlineImportDto
import com.finance.tracker.business.contracts.CreateOnlinePlanDto
import com.finance.tracker.business.contracts.ImportContextRequestDto
import com.finance.tracker.business.contracts.OnlineCashSourcesDto
import com.finance.tracker.business.contracts.OnlineDetailRequestDto
import com.finance.tracker.business.contracts.OnlineImportContextDto
import com.finance.tracker.business.contracts.OnlineImportReceiptDto
import com.finance.tracker.business.contracts.OnlineImportResolutionDto
import com.finance.tracker.business.contracts.OnlineItemsPageDto
import com.finance.tracker.business.contracts.OnlineItemsRequestDto
import com.finance.tracker.business.contracts.OnlineLedgerVersionDto
import com.finance.tracker.business.contracts.OnlinePlanDetailDto
import com.finance.tracker.business.contracts.OnlinePlanRefDto
import com.finance.tracker.business.contracts.OnlinePlanSummaryDto
import com.finance.tracker.business.contracts.OnlineProcessingPageDto
import com.finance.tracker.business.contracts.OnlineProcessingRequestDto
import com.finance.tracker.business.contracts.OnlineReceiptRequestDto
import com.finance.tracker.business.contracts.OnlineResultsPageDto
import com.finance.tracker.business.contracts.OnlineResultsRequestDto
import com.finance.tracker.business.contracts.OnlineSummaryRequestDto
import com.finance.tracker.business.contracts.RemoveImportFileDto

class CashLedgerCalls(private val http: ClientHttp) {
    suspend fun onlineImportReceipt(token: String, workspaceId: String, body: OnlineReceiptRequestDto): OnlineImportReceiptDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/receipt", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineReceiptRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readSavedImportReceipt(body, response)
    }

    suspend fun onlineImportResults(token: String, workspaceId: String, body: OnlineResultsRequestDto): OnlineResultsPageDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/results", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineResultsRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineImportResults(body, response)
    }

    suspend fun confirmOnlineImport(token: String, workspaceId: String, key: String, body: ConfirmOnlineImportDto): OnlineImportReceiptDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/confirm", token,
                ClientHttpBody.Json(clientJson.encodeToString(ConfirmOnlineImportDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId, "idempotency-key" to key)),
        )
        return readImportReceipt(body, response)
    }

    suspend fun resolveOnlineImport(token: String, workspaceId: String, key: String, body: ConfirmOnlineImportDto): OnlineImportResolutionDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/resolve", token,
                ClientHttpBody.Json(clientJson.encodeToString(ConfirmOnlineImportDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId, "idempotency-key" to key)),
        )
        return readImportResolution(body, response)
    }

    suspend fun onlinePlanDetail(token: String, workspaceId: String, body: OnlineDetailRequestDto): OnlinePlanDetailDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/detail", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineDetailRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineDetail(body, response)
    }

    suspend fun onlinePlanSummary(token: String, workspaceId: String, body: OnlineSummaryRequestDto): OnlinePlanSummaryDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/summary", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineSummaryRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineSummary(body, response)
    }

    suspend fun onlinePlanItems(token: String, workspaceId: String, body: OnlineItemsRequestDto): OnlineItemsPageDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/items", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineItemsRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineItems(body, response)
    }

    suspend fun onlinePlanProcessing(token: String, workspaceId: String, body: OnlineProcessingRequestDto): OnlineProcessingPageDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans/processing", token,
                ClientHttpBody.Json(clientJson.encodeToString(OnlineProcessingRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineProcessing(body, response)
    }

    suspend fun createOnlinePlan(token: String, workspaceId: String, body: CreateOnlinePlanDto): OnlinePlanRefDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/plans", token,
                ClientHttpBody.Json(clientJson.encodeToString(CreateOnlinePlanDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlinePlan(body, awaitPreview(http, token, workspaceId, response))
    }

    suspend fun cancelImport(token: String, workspaceId: String, body: ImportContextRequestDto): ClosedImportDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/cancel", token,
                ClientHttpBody.Json(clientJson.encodeToString(ImportContextRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readClosedImport(body.sessionId, response)
    }

    suspend fun removeImportFile(token: String, workspaceId: String, body: RemoveImportFileDto): OnlineImportContextDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/files/remove", token,
                ClientHttpBody.Json(clientJson.encodeToString(RemoveImportFileDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineImportContext(body.sessionId, response)
    }

    suspend fun importContext(token: String, workspaceId: String, body: ImportContextRequestDto): OnlineImportContextDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-import/context", token,
                ClientHttpBody.Json(clientJson.encodeToString(ImportContextRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineImportContext(body.sessionId, response)
    }

    suspend fun cashPage(token: String, workspaceId: String, body: CashPageRequestDto): CashPageDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-ledger/page", token,
                ClientHttpBody.Json(clientJson.encodeToString(CashPageRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineCashPage(body, response)
    }

    suspend fun cashCatalog(token: String, workspaceId: String): CashCatalogDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/cash-ledger/catalog", token,
                null, mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineCashCatalog(response)
    }

    suspend fun ledgerVersion(token: String, workspaceId: String): OnlineLedgerVersionDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/ledger/version", token,
                null, mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readClientResponse(OnlineLedgerVersionDto.serializer(), response)
    }

    suspend fun cashMembers(token: String, workspaceId: String, body: CashMembersRequestDto): CashCurrentMembersDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-ledger/members", token,
                ClientHttpBody.Json(clientJson.encodeToString(CashMembersRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineCashMembers(response)
    }

    suspend fun cashSources(token: String, workspaceId: String, body: CashMembersRequestDto): OnlineCashSourcesDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-ledger/sources", token,
                ClientHttpBody.Json(clientJson.encodeToString(CashMembersRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineCashSources(body.projectionId, response)
    }

    suspend fun cashRecord(token: String, workspaceId: String, body: CashRecordRequestDto): CashCurrentRecordDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/cash-ledger/record", token,
                ClientHttpBody.Json(clientJson.encodeToString(CashRecordRequestDto.serializer(), body)), mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readOnlineCashRecord(body.transactionId, response)
    }
}
