package com.finance.tracker.client

import com.finance.tracker.business.contracts.AuthResponseDto
import com.finance.tracker.business.contracts.CreateInvitationRequestDto
import com.finance.tracker.business.contracts.CreateWorkspaceRequestDto
import com.finance.tracker.business.contracts.CredentialsDto
import com.finance.tracker.business.contracts.InvitationPreviewDto
import com.finance.tracker.business.contracts.ImportPairingDto
import com.finance.tracker.business.contracts.Role
import com.finance.tracker.business.contracts.SessionDto
import com.finance.tracker.business.contracts.SetMemberRoleDto
import com.finance.tracker.business.contracts.WorkspaceMembersDto
import com.finance.tracker.business.contracts.WorkspaceNameDto
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class ClientAccessOperations(
    http: ClientHttp,
    private val encodeComponent: (String) -> String,
) {
    private val identity = IdentityCalls(http)

    suspend fun login(email: String, password: String, previousToken: String? = null): AuthResponseDto =
        validateAuthentication(identity.login(previousToken, CredentialsDto(email.trim(), password)))

    suspend fun register(email: String, password: String, previousToken: String? = null): AuthResponseDto =
        validateAuthentication(identity.register(previousToken, CredentialsDto(email.trim(), password)))

    private fun validateAuthentication(auth: AuthResponseDto): AuthResponseDto {
        if (auth.accessToken.isBlank()) throw ClientOperationFailure("protocol_error")
        validateClientSession(auth.session())
        return auth
    }

    suspend fun session(token: String?): SessionDto = validateClientSession(identity.session(token))

    suspend fun logout(token: String?, clearOriginal: suspend () -> Unit): Boolean {
        var requestFailure: Throwable? = null
        try {
            return identity.logout(token).ok
        } catch (failure: Throwable) {
            requestFailure = failure
            throw failure
        } finally {
            try {
                withContext(NonCancellable) { clearOriginal() }
            } catch (cleanupFailure: Throwable) {
                val original = requestFailure
                if (original is CancellationException) {
                    if (original !== cleanupFailure) original.addSuppressed(cleanupFailure)
                } else {
                    if (original != null && original !== cleanupFailure) cleanupFailure.addSuppressed(original)
                    throw cleanupFailure
                }
            }
        }
    }

    suspend fun selectWorkspace(token: String?, workspace: String): SessionDto =
        validateClientSession(identity.selectWorkspace(token, encodeComponent(workspace))).also {
            if (it.activeWorkspaceId != workspace) throw ClientOperationFailure("protocol_error")
        }

    suspend fun createWorkspace(token: String?, name: String): SessionDto {
        val created = identity.createWorkspace(token, CreateWorkspaceRequestDto(name))
        val session = validateClientSession(created.session())
        val workspace = session.workspaces.singleOrNull { it.id == created.id }
        if (session.activeWorkspaceId != created.id || workspace == null ||
            workspace.name != created.name || workspace.role != created.role || created.role != Role.ADMIN
        ) throw ClientOperationFailure("protocol_error")
        return session
    }

    suspend fun importPairing(token: String?, workspace: String?): ImportPairingDto =
        identity.getImportPairing(token, workspaceQuery(workspace)).also {
            if (it.revision < 1) throw ClientOperationFailure("protocol_error")
        }

    suspend fun saveImportPairing(token: String?, workspace: String?, value: ImportPairingDto): ImportPairingDto {
        val saved = identity.setImportPairing(token, workspaceQuery(workspace), value)
        if (saved.enabled != value.enabled || saved.revision < value.revision) throw ClientOperationFailure("protocol_error")
        return saved
    }

    suspend fun renameWorkspace(token: String?, workspace: String?, name: String): SessionDto {
        val renamed = identity.renameWorkspace(token, workspaceQuery(workspace), WorkspaceNameDto(name))
        val session = validateClientSession(renamed.session())
        val expected = name.trimWorkspaceName()
        if (renamed.id != workspace || session.activeWorkspaceId != workspace || renamed.name != expected ||
            session.workspaces.none { it.id == workspace && it.name == renamed.name && it.role == Role.ADMIN }
        ) throw ClientOperationFailure("protocol_error")
        return session
    }

    suspend fun deleteWorkspace(token: String?, workspace: String?, confirmation: String): SessionDto {
        val result = identity.deleteWorkspace(token, workspaceQuery(workspace), WorkspaceNameDto(confirmation))
        val session = validateClientSession(result.session())
        if (result.deleted != workspace || session.workspaces.any { it.id == workspace } ||
            session.workspaces.isNotEmpty() && session.activeWorkspaceId == null
        ) throw ClientOperationFailure("protocol_error")
        return session
    }

    // 对照 Rust str::trim 使用的 Unicode White_Space，避免各平台默认空白字符集合不同。
    private fun String.trimWorkspaceName(): String =
        trim { it == '\u0085' || it.isWhitespace() && it !in '\u001c'..'\u001f' && it != '\ufeff' }

    private fun workspaceQuery(workspace: String?): String =
        encodeComponent(workspace?.takeUnless(String::isBlank) ?: throw ClientOperationFailure("workspace_required"))

    suspend fun previewInvitation(invitation: String): InvitationPreviewDto =
        identity.previewInvitation(null, encodeComponent(invitation)).also {
            if (it.workspace.name.trimWorkspaceName().isEmpty() || it.role == Role.ADMIN) {
                throw ClientOperationFailure("protocol_error")
            }
        }

    suspend fun acceptInvitation(token: String?, invitation: String): SessionDto =
        validateClientSession(identity.acceptInvitation(token, encodeComponent(invitation))).also {
            if (it.activeWorkspaceId == null) throw ClientOperationFailure("protocol_error")
        }

    suspend fun members(token: String?, workspace: String?): WorkspaceMembersDto =
        identity.listMembers(token).also { checkWorkspace(it, workspace) }

    suspend fun setRole(token: String?, workspace: String?, id: String, role: Role): WorkspaceMembersDto {
        val updated = identity.setMemberRole(token, workspaceQuery(workspace), encodeComponent(id), SetMemberRoleDto(role.name.lowercase()))
        val result = WorkspaceMembersDto(updated.workspace, updated.members)
        checkWorkspace(result, workspace)
        if (updated.userId != id || updated.role != role || result.members.none { it.userId == id && it.role == role }) {
            throw ClientOperationFailure("protocol_error")
        }
        return result
    }

    suspend fun removeMember(token: String?, workspace: String?, id: String): Boolean {
        val result = identity.deleteMember(token, workspaceQuery(workspace), encodeComponent(id))
        if (!result.ok || result.removed != id) throw ClientOperationFailure("protocol_error")
        return result.ok
    }

    suspend fun createInvitation(token: String?, workspace: String?, role: Role): ClientInvitation {
        if (role == Role.ADMIN) throw ClientOperationFailure("workspace_invite_role_invalid")
        val request = CreateInvitationRequestDto(role.name.lowercase())
        val created = identity.createInvitation(token, workspaceQuery(workspace), request)
        val expiry = created.expiresAt.let { if (it.length == 19) it + "Z" else it }
        if (created.role != role || created.token.isBlank() || created.id.isBlank() ||
            Instant.parseOrNull(expiry) == null || created.expiresInDays.toLong() != request.ttlSeconds.seconds.inWholeDays
        ) throw ClientOperationFailure("protocol_error")
        return ClientInvitation(created.token, created.role, created.expiresInDays)
    }

    private fun checkWorkspace(result: WorkspaceMembersDto, workspace: String?) {
        if (workspace != null && result.workspace.id != workspace) throw ClientOperationFailure("workspace_conflict", 409)
        val members = result.members
        if (result.workspace.id.isBlank() || result.workspace.name.trimWorkspaceName().isEmpty() ||
            members.count { it.isSelf } != 1 ||
            members.any { it.userId.isBlank() || it.email.isBlank() } ||
            members.distinctBy { it.userId }.size != members.size
        ) throw ClientOperationFailure("protocol_error")
    }
}

internal fun validateClientSession(session: SessionDto): SessionDto {
    val ids = session.workspaces.map { it.id }
    if (session.user.email.isBlank() || ids.any(String::isBlank) || ids.distinct().size != ids.size ||
        session.activeWorkspaceId?.let { it !in ids } == true
    ) throw ClientOperationFailure("protocol_error")
    return session
}
