package com.finance.tracker.data

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException

fun Role.toDomain(): WorkspaceRole = WorkspaceRole.valueOf(name)

fun UserDto.toDomain(): User = User(email)

fun WorkspaceDto.toDomain(): Workspace = Workspace(id, name, role.toDomain())

fun SessionDto.toDomain(): Session = Session(
    user = user.toDomain(),
    activeWorkspaceId = activeWorkspaceId,
    workspaces = workspaces.map(WorkspaceDto::toDomain),
    systemAdmin = systemAdmin,
)

fun AuthResponseDto.toDomainSession(): Session = session().toDomain()

fun InvitationPreviewDto.toDomain(): InvitationPreview = InvitationPreview(
    workspace = InvitationWorkspace(workspace.name),
    role = role.toDomain(),
    valid = valid,
)

fun WorkspaceDetailsDto.toDomain(): WorkspaceDetails = WorkspaceDetails(id, name)

fun MemberDto.toDomain(): WorkspaceMember = WorkspaceMember(
    userId = userId,
    email = email,
    role = role.toDomain(),
    isSelf = isSelf,
)

fun WorkspaceMembersDto.toDomain(): WorkspaceMembers = WorkspaceMembers(
    workspace = workspace.toDomain(),
    members = members.map(MemberDto::toDomain),
)

fun WorkspaceRole.toData(): Role = Role.valueOf(name)

fun ApiFailure.toDomainFailure(): DomainFailure = DomainFailure(
    code = when (code) {
        "invitation_not_found" -> "invitation_invalid"
        "invitation_already_accepted" -> "invitation_already_used"
        else -> code
    },
    status = status,
    category = if (status in 400..599) FailureCategory.RECOVERABLE else FailureCategory.UNKNOWN,
    receiptId = receiptId,
    commitState = commitState,
    diagnostic = diagnostic,
    cause = this,
)

fun Throwable.toDomainFailure(): DomainFailure {
    if (this is DomainFailure) return this
    if (this is ApiFailure) return toDomainFailure()
    if (this is com.finance.tracker.client.ClientOperationFailure) {
        val api = generateSequence<Throwable>(cause) { it.cause }.filterIsInstance<ApiFailure>().firstOrNull()
        return DomainFailure(code, status ?: 0, FailureCategory.RECOVERABLE, receiptId = api?.receiptId,
            commitState = commitState, diagnostic = api?.diagnostic, cause = this)
    }
    val isNetworkFailure = this is com.finance.tracker.client.ClientNetworkUnavailable ||
        this is io.ktor.utils.io.errors.IOException || this is io.ktor.client.plugins.HttpRequestTimeoutException
    return if (isNetworkFailure) {
        DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE, cause = this)
    } else {
        DomainFailure("unknown_error", 0, FailureCategory.UNKNOWN, cause = this)
    }
}

internal suspend fun <T> domainCall(operation: suspend () -> T): T = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    throw failure.toDomainFailure()
}
