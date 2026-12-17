// 由 compose/rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。
package com.finance.tracker.business.contracts

import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Role(val canWrite: Boolean) {
    @SerialName("admin") ADMIN(true),
    @SerialName("editor") EDITOR(true),
    @SerialName("viewer") VIEWER(false),
}

@Serializable
data class CredentialsDto(
    val email: String,
    val password: String,
) {
    override fun toString(): String = "CredentialsDto(***)"
}

@Serializable
data class UserDto(
    val email: String,
    @Required val id: String = "",
)

@Serializable
data class WorkspaceDto(
    val id: String,
    val name: String,
    val role: Role,
)

@Serializable
data class SessionDto(
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
)

@Serializable
data class AuthResponseDto(
    @SerialName("token") val accessToken: String,
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
) {
    override fun toString(): String = "AuthResponseDto(***)"

    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)
}

@Serializable
data class CreateWorkspaceRequestDto(
    val name: String,
)

@Serializable
data class CreatedWorkspaceDto(
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
    val id: String,
    val name: String,
    val role: Role,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)
}

@Serializable
data class WorkspaceNameDto(
    val name: String,
)

@Serializable
data class RenamedWorkspaceDto(
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
    val id: String,
    val name: String,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)
}

@Serializable
data class DeletedWorkspaceDto(
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
    val deleted: String,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces)
}

@Serializable
data class InvitationWorkspaceDto(
    val name: String,
)

@Serializable
data class InvitationPreviewDto(
    val workspace: InvitationWorkspaceDto,
    val role: Role,
    val valid: Boolean,
)

@Serializable
data class AcknowledgementDto(
    val ok: Boolean,
)
