package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class InvitationWorkspaceDto(val name: String)

@Serializable
data class InvitationPreviewDto(
    val workspace: InvitationWorkspaceDto,
    val role: Role,
    val valid: Boolean,
)

@Serializable
data class MemberDto(
    @SerialName("user_id") val userId: String,
    val email: String,
    val role: Role,
    @SerialName("is_self") val isSelf: Boolean,
)

@Serializable
data class WorkspaceMembersDto(val workspace: WorkspaceDetailsDto, val members: List<MemberDto>)

@Serializable
data class WorkspaceDetailsDto(val id: String, val name: String)
