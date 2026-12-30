// 由 rust/scripts/gen-identity.py 生成，请修改 ft-contracts/identity.json。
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
data class ImportPairingDto(
    val enabled: Boolean,
    val revision: Long,
)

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
    @SerialName("system_admin") val systemAdmin: Boolean = false,
)

@Serializable
data class AuthResponseDto(
    @SerialName("token") val accessToken: String,
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
    @SerialName("system_admin") val systemAdmin: Boolean = false,
) {
    override fun toString(): String = "AuthResponseDto(***)"

    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces, systemAdmin)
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
    @SerialName("system_admin") val systemAdmin: Boolean = false,
    val id: String,
    val name: String,
    val role: Role,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces, systemAdmin)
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
    @SerialName("system_admin") val systemAdmin: Boolean = false,
    val id: String,
    val name: String,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces, systemAdmin)
}

@Serializable
data class DeletedWorkspaceDto(
    val user: UserDto,
    @SerialName("active_workspace_id") val activeWorkspaceId: String? = null,
    @Required val workspaces: List<WorkspaceDto> = emptyList(),
    @SerialName("system_admin") val systemAdmin: Boolean = false,
    val deleted: String,
) {
    fun session(): SessionDto = SessionDto(user, activeWorkspaceId, workspaces, systemAdmin)
}

@Serializable
data class WorkspaceDetailsDto(
    val id: String,
    val name: String,
)

@Serializable
data class MemberDto(
    @SerialName("user_id") val userId: String,
    val email: String,
    val role: Role,
    @SerialName("is_self") val isSelf: Boolean,
    @SerialName("created_at") val createdAt: String,
)

@Serializable
data class WorkspaceMembersDto(
    val workspace: WorkspaceDetailsDto,
    @Required val members: List<MemberDto> = emptyList(),
)

@Serializable
data class SetMemberRoleDto(
    val role: String,
)

@Serializable
data class UpdatedMemberDto(
    val workspace: WorkspaceDetailsDto,
    @Required val members: List<MemberDto> = emptyList(),
    @SerialName("user_id") val userId: String,
    val role: Role,
)

@Serializable
data class RemovedMemberDto(
    val removed: String,
    val ok: Boolean,
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class CreateInvitationRequestDto(
    val role: String,
    @SerialName("ttl_seconds") @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val ttlSeconds: Long = 604800,
)

@Serializable
data class CreatedInvitationDto(
    val id: String,
    val role: Role,
    val token: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("expires_in_days") val expiresInDays: Int,
) {
    override fun toString(): String = "CreatedInvitationDto(***)"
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
