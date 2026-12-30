package com.finance.tracker.data

import com.finance.tracker.core.*
import com.finance.tracker.domain.*

class KtorSessionRepository(private val apiClient: FinanceApiClient) : SessionRepository {
    internal fun boundTo(credentials: ApiCredentialSnapshot): SessionRepository = object : SessionRepository by this {
        override suspend fun logout() { domainCall { apiClient.logout(credentials) } }
        override suspend fun session(): Session = domainCall { apiClient.session(credentials).toDomain() }
        override suspend fun selectWorkspace(id: String): Session = domainCall { apiClient.selectWorkspace(id, credentials).toDomain() }
        override suspend fun createWorkspace(name: String): Session = domainCall { apiClient.createWorkspace(name, credentials).toDomain() }
        override suspend fun acceptInvitation(token: String): Session = domainCall { apiClient.acceptInvitation(token, credentials).toDomain() }
        override suspend fun members(): WorkspaceMembers = domainCall { apiClient.members(credentials).toDomain() }
        override suspend fun importPairing() = domainCall { apiClient.importPairing(credentials) }
        override suspend fun saveImportPairing(value: ImportPairing) = domainCall { apiClient.saveImportPairing(value, credentials) }
        override suspend fun workspaceDetails(): WorkspaceMembers = members()
        override suspend fun updateWorkspace(name: String): Session = domainCall { apiClient.updateWorkspace(name, credentials).toDomain() }
        override suspend fun deleteWorkspace(name: String): Session = domainCall { apiClient.deleteWorkspace(name, credentials).toDomain() }
        override suspend fun invite(role: WorkspaceRole): String = domainCall { apiClient.invite(role.toData(), credentials).token }
        override suspend fun updateMember(id: String, role: WorkspaceRole) {
            domainCall { apiClient.updateMember(id, role.toData(), credentials) }
        }
        override suspend fun removeMember(id: String) {
            domainCall { apiClient.removeMember(id, credentials) }
        }
    }

    override suspend fun hasStoredSessionToken(): Boolean = domainCall { apiClient.hasStoredSessionToken() }

    override suspend fun restoreSession(): Session = domainCall { apiClient.restoreSession().toDomain() }

    override suspend fun session(): Session = domainCall { apiClient.session().toDomain() }

    override suspend fun login(email: String, password: String): Session = domainCall { apiClient.login(email, password).toDomain() }

    override suspend fun register(email: String, password: String): Session = domainCall { apiClient.register(email, password).toDomain() }

    override suspend fun logout() {
        domainCall { apiClient.logout() }
    }

    override suspend fun selectWorkspace(id: String): Session = domainCall { apiClient.selectWorkspace(id).toDomain() }

    override suspend fun createWorkspace(name: String): Session = domainCall { apiClient.createWorkspace(name).toDomain() }

    override suspend fun invitationPreview(token: String): InvitationPreview = domainCall { apiClient.invitationPreview(token).toDomain() }

    override suspend fun acceptInvitation(token: String): Session = domainCall { apiClient.acceptInvitation(token).toDomain() }

    override suspend fun importPairing() = domainCall { apiClient.importPairing(apiClient.captureCredentials()) }
    override suspend fun saveImportPairing(value: ImportPairing) = domainCall { apiClient.saveImportPairing(value, apiClient.captureCredentials()) }
    override suspend fun workspaceDetails(): WorkspaceMembers = domainCall { apiClient.workspaceDetails().toDomain() }

    override suspend fun updateWorkspace(name: String): Session = domainCall { apiClient.updateWorkspace(name).toDomain() }

    override suspend fun deleteWorkspace(name: String): Session = domainCall { apiClient.deleteWorkspace(name).toDomain() }

    override suspend fun invite(role: WorkspaceRole): String = domainCall { apiClient.invite(role.toData()).token }

    override suspend fun members(): WorkspaceMembers = domainCall { apiClient.members().toDomain() }

    override suspend fun updateMember(id: String, role: WorkspaceRole) {
        domainCall { apiClient.updateMember(id, role.toData()) }
    }

    override suspend fun removeMember(id: String) {
        domainCall { apiClient.removeMember(id) }
    }
}
