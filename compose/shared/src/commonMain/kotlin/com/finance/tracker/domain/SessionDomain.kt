package com.finance.tracker.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

enum class WorkspaceRole(val canWrite: Boolean) {
    ADMIN(true),
    EDITOR(true),
    VIEWER(false),
}

data class User(val email: String)

data class Workspace(
    val id: String,
    val name: String,
    val role: WorkspaceRole,
)

data class Session(
    val user: User,
    val activeWorkspaceId: String? = null,
    val workspaces: List<Workspace> = emptyList(),
    /** 实例级系统管理员；与工作区角色正交。 */
    val systemAdmin: Boolean = false,
)

data class InvitationWorkspace(val name: String)

data class InvitationPreview(
    val workspace: InvitationWorkspace,
    val role: WorkspaceRole,
    val valid: Boolean,
)

data class WorkspaceMember(
    val userId: String,
    val email: String,
    val role: WorkspaceRole,
    val isSelf: Boolean,
)

data class ImportPairing(val enabled: Boolean, val revision: Long)

data class WorkspaceDetails(val id: String, val name: String)

data class WorkspaceMembers(
    val workspace: WorkspaceDetails,
    val members: List<WorkspaceMember>,
)

class SessionRejection(val session: Session, val authenticationRequired: Boolean)

interface SessionRepository {
    val rejection: Flow<SessionRejection?> get() = flowOf(null)
    val ledgerSessionReady: Flow<Boolean> get() = flowOf(true)
    suspend fun hasStoredSessionToken(): Boolean
    suspend fun restoreSession(): Session
    suspend fun session(): Session
    suspend fun login(email: String, password: String): Session
    suspend fun register(email: String, password: String): Session
    suspend fun logout()
    suspend fun selectWorkspace(id: String): Session
    suspend fun createWorkspace(name: String): Session
    suspend fun invitationPreview(token: String): InvitationPreview
    suspend fun acceptInvitation(token: String): Session
    fun forWorkspace(id: String, principalEmail: String): SessionRepository = this
    suspend fun importPairing(): ImportPairing
    suspend fun saveImportPairing(value: ImportPairing): ImportPairing
    suspend fun workspaceDetails(): WorkspaceMembers
    suspend fun updateWorkspace(name: String): Session
    suspend fun deleteWorkspace(name: String): Session
    suspend fun invite(role: WorkspaceRole): String
    suspend fun members(): WorkspaceMembers
    suspend fun updateMember(id: String, role: WorkspaceRole)
    suspend fun removeMember(id: String)
}

enum class FailureCategory {
    RECOVERABLE,
    UNKNOWN,
}

class DomainFailure(
    val code: String,
    val status: Int,
    val category: FailureCategory,
    val receiptId: String? = null,
    val commitState: String? = null,
    val diagnostic: ImportDiagnostic? = null,
    cause: Throwable? = null,
) : Exception(code, cause)

fun normalizeDomainWorkspaceName(value: String): String? = value.trim().takeIf {
    it.isNotEmpty() && it.length <= MAX_WORKSPACE_NAME_LENGTH
}

fun workspaceSelectionToRestore(
    session: Session,
    requestedWorkspaceId: String?,
    restoreRouteWorkspace: Boolean = true,
): String? {
    if (restoreRouteWorkspace && requestedWorkspaceId != null && requestedWorkspaceId != session.activeWorkspaceId) {
        return requestedWorkspaceId
    }
    if (session.workspaces.none { it.id == session.activeWorkspaceId }) {
        return session.workspaces.firstOrNull()?.id
    }
    return null
}

private const val MAX_WORKSPACE_NAME_LENGTH = 255
