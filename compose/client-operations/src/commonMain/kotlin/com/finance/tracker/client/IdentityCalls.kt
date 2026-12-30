// 由 rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。
package com.finance.tracker.client

import com.finance.tracker.business.contracts.AcknowledgementDto
import com.finance.tracker.business.contracts.AuthResponseDto
import com.finance.tracker.business.contracts.CreateInvitationRequestDto
import com.finance.tracker.business.contracts.CreateWorkspaceRequestDto
import com.finance.tracker.business.contracts.CreatedInvitationDto
import com.finance.tracker.business.contracts.CreatedWorkspaceDto
import com.finance.tracker.business.contracts.CredentialsDto
import com.finance.tracker.business.contracts.DeletedWorkspaceDto
import com.finance.tracker.business.contracts.ImportPairingDto
import com.finance.tracker.business.contracts.InvitationPreviewDto
import com.finance.tracker.business.contracts.RemovedMemberDto
import com.finance.tracker.business.contracts.RenamedWorkspaceDto
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.SetMemberRoleDto
import com.finance.tracker.business.contracts.UpdatedMemberDto
import com.finance.tracker.business.contracts.WorkspaceMembersDto
import com.finance.tracker.business.contracts.WorkspaceNameDto

internal class IdentityCalls(private val http: ClientHttp) {
    suspend fun getImportPairing(token: String?, encodedWorkspaceId: String): ImportPairingDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/auth/import-pairing?workspace_id=$encodedWorkspaceId", token,
                null, emptyMap()),
        )
        return readClientResponse(ImportPairingDto.serializer(), response)
    }

    suspend fun setImportPairing(token: String?, encodedWorkspaceId: String, body: ImportPairingDto): ImportPairingDto {
        val response = http.request(
            ClientHttpRequest("PUT", "/api/v1/auth/import-pairing?workspace_id=$encodedWorkspaceId", token,
                ClientHttpBody.Json(clientJson.encodeToString(ImportPairingDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(ImportPairingDto.serializer(), response)
    }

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

    suspend fun session(token: String?): SessionDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/auth/session", token,
                null, emptyMap()),
        )
        return readClientResponse(SessionDto.serializer(), response)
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

    suspend fun renameWorkspace(token: String?, encodedWorkspaceId: String, body: WorkspaceNameDto): RenamedWorkspaceDto {
        val response = http.request(
            ClientHttpRequest("PUT", "/api/v1/auth/workspace?workspace_id=$encodedWorkspaceId", token,
                ClientHttpBody.Json(clientJson.encodeToString(WorkspaceNameDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(RenamedWorkspaceDto.serializer(), response)
    }

    suspend fun deleteWorkspace(token: String?, encodedWorkspaceId: String, body: WorkspaceNameDto): DeletedWorkspaceDto {
        val response = http.request(
            ClientHttpRequest("DELETE", "/api/v1/auth/workspace?workspace_id=$encodedWorkspaceId", token,
                ClientHttpBody.Json(clientJson.encodeToString(WorkspaceNameDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(DeletedWorkspaceDto.serializer(), response)
    }

    suspend fun listMembers(token: String?): WorkspaceMembersDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/auth/members", token,
                null, emptyMap()),
        )
        return readClientResponse(WorkspaceMembersDto.serializer(), response)
    }

    suspend fun setMemberRole(token: String?, encodedWorkspaceId: String, encodedUserId: String, body: SetMemberRoleDto): UpdatedMemberDto {
        val response = http.request(
            ClientHttpRequest("PUT", "/api/v1/auth/members/$encodedUserId?workspace_id=$encodedWorkspaceId", token,
                ClientHttpBody.Json(clientJson.encodeToString(SetMemberRoleDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(UpdatedMemberDto.serializer(), response)
    }

    suspend fun deleteMember(token: String?, encodedWorkspaceId: String, encodedUserId: String): RemovedMemberDto {
        val response = http.request(
            ClientHttpRequest("DELETE", "/api/v1/auth/members/$encodedUserId?workspace_id=$encodedWorkspaceId", token,
                null, emptyMap()),
        )
        return readClientResponse(RemovedMemberDto.serializer(), response)
    }

    suspend fun createInvitation(token: String?, encodedWorkspaceId: String, body: CreateInvitationRequestDto): CreatedInvitationDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/invitations?workspace_id=$encodedWorkspaceId", token,
                ClientHttpBody.Json(clientJson.encodeToString(CreateInvitationRequestDto.serializer(), body)), emptyMap()),
        )
        return readClientResponse(CreatedInvitationDto.serializer(), response)
    }

    suspend fun previewInvitation(token: String?, encodedInvitation: String): InvitationPreviewDto {
        val response = http.request(
            ClientHttpRequest("GET", "/api/v1/auth/invitations/$encodedInvitation", token,
                null, emptyMap()),
        )
        return readClientResponse(InvitationPreviewDto.serializer(), response)
    }

    suspend fun acceptInvitation(token: String?, encodedInvitation: String): SessionDto {
        val response = http.request(
            ClientHttpRequest("POST", "/api/v1/auth/invitations/$encodedInvitation/accept", token,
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
