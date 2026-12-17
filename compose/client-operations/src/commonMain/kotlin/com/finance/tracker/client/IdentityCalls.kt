// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。
package com.finance.tracker.client

import com.finance.tracker.business.contracts.AcknowledgementDto
import com.finance.tracker.business.contracts.AuthResponseDto
import com.finance.tracker.business.contracts.CreateWorkspaceRequestDto
import com.finance.tracker.business.contracts.CreatedWorkspaceDto
import com.finance.tracker.business.contracts.CredentialsDto
import com.finance.tracker.business.contracts.SessionDto

internal class IdentityCalls(private val http: ClientHttp) {
    suspend fun register(token: String?, body: CredentialsDto): AuthResponseDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/register", token,
                ClientHttpBody.Json(clientJson.encodeToString(CredentialsDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(AuthResponseDto.serializer(), response)
    }

    suspend fun login(token: String?, body: CredentialsDto): AuthResponseDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/login", token,
                ClientHttpBody.Json(clientJson.encodeToString(CredentialsDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(AuthResponseDto.serializer(), response)
    }

    suspend fun session(token: String?): Pair<SessionDto, Boolean> {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/auth/session", token,
                null, emptyMap()),
        )
        return readClientResponse(SessionDto.serializer(), response) to response.supportsCompatibleReadPages
    }

    suspend fun createWorkspace(token: String?, body: CreateWorkspaceRequestDto): CreatedWorkspaceDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/workspaces", token,
                ClientHttpBody.Json(clientJson.encodeToString(CreateWorkspaceRequestDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(CreatedWorkspaceDto.serializer(), response)
    }

    suspend fun selectWorkspace(token: String?, encodedWorkspaceId: String): SessionDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/workspaces/$encodedWorkspaceId/select", token,
                ClientHttpBody.Json("null"), emptyMap()),
        )
        return readClientResponse(SessionDto.serializer(), response)
    }

    suspend fun logout(token: String?): AcknowledgementDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/logout", token,
                ClientHttpBody.Json("null"), emptyMap()),
        )
        return readClientResponse(AcknowledgementDto.serializer(), response)
    }
}
