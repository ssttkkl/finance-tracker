// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/cash-ledger.json。
package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashCatalogDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CashPageRequestDto

class CashLedgerCalls(private val http: ClientHttp) {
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
}
