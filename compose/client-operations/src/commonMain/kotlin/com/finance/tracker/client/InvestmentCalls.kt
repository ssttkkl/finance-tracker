// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/investment.json。
package com.finance.tracker.client

import com.finance.tracker.business.contracts.InvestmentEvidenceDto

class InvestmentCalls(private val http: ClientHttp) {
    suspend fun investmentEvidence(token: String, workspaceId: String, encodedEventId: String): InvestmentEvidenceDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/evidence/investment-events/$encodedEventId", token,
                null, mapOf("x-ft-workspace-id" to workspaceId)),
        )
        return readClientResponse(OnlineSerializer(InvestmentEvidenceDto.serializer()), response)
    }
}
