package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.core.DiagnosticAction
import com.finance.tracker.core.DiagnosticFeature
import com.finance.tracker.core.DiagnosticLogger
import com.finance.tracker.core.NoOpDiagnosticLogger
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class AccessStatus {
    LOADING,
    SIGNED_OUT,
    WORKSPACE,
    AUTHENTICATED,
}

data class AccessUiState(
    val status: AccessStatus = AccessStatus.LOADING,
    val session: Session? = null,
    // 同一用户重新登录时，新旧会话的可见字段可能完全相同。
    val sessionRevision: Long = 0,
    val busy: Boolean = false,
    val errorCode: String? = null,
)

class AccessViewModel(
    private val repository: SessionRepository,
    private val authenticateUser: AuthenticateUserUseCase = AuthenticateUserUseCase(repository),
    private val createWorkspaceUseCase: CreateWorkspaceUseCase = CreateWorkspaceUseCase(repository),
    private val diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AccessUiState())
    val state: StateFlow<AccessUiState> = mutableState.asStateFlow()
    private var initialized = false
    private var actionRevision = 0L

    internal fun rejectAccess(rejection: SessionRejection) {
        if (mutableState.value.session !== rejection.session) return
        val request = ++actionRevision
        if (rejection.authenticationRequired) {
            mutableState.value = AccessUiState(status = AccessStatus.SIGNED_OUT, errorCode = "authentication_required")
            return
        }
        mutableState.value = AccessUiState(status = AccessStatus.LOADING, busy = true)
        viewModelScope.launch {
            try {
                val session = repository.session()
                if (request == actionRevision) showWorkspaceSelection(session, "workspace_access_denied")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Throwable) {
                if (request == actionRevision) mutableState.value = AccessUiState(
                    status = AccessStatus.SIGNED_OUT, errorCode = cause.safeErrorCode(),
                )
            }
        }
    }

    fun initialize(requestedWorkspaceId: String? = null) {
        if (initialized) return
        initialized = true
        val request = ++actionRevision
        mutableState.value = AccessUiState(status = AccessStatus.LOADING, busy = true)
        viewModelScope.launch {
            try {
                val stored = repository.hasStoredSessionToken()
                if (request != actionRevision) return@launch
                if (!stored) {
                    mutableState.value = AccessUiState(status = AccessStatus.SIGNED_OUT)
                } else {
                    resolveSession(repository.restoreSession(), requestedWorkspaceId, request)
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.AUTHENTICATION, DiagnosticAction.RESTORE_SESSION)
                if (request == actionRevision) mutableState.value = AccessUiState(
                    status = AccessStatus.SIGNED_OUT,
                    errorCode = cause.safeErrorCode(),
                )
            }
        }
    }

    fun authenticate(email: String, password: String, registering: Boolean, requestedWorkspaceId: String? = null) {
        mutableState.value = mutableState.value.copy(
            status = AccessStatus.SIGNED_OUT,
            session = null,
            errorCode = null,
        )
        launchBusy(DiagnosticAction.AUTHENTICATE) { request ->
            resolveSession(authenticateUser(email, password, registering), requestedWorkspaceId, request)
        }
    }

    fun recordCredentialValidationFailure(validation: CredentialValidation) {
        if (validation == CredentialValidation.Valid) return
        diagnostics.recordInputValidationFailure(
            DiagnosticFeature.AUTHENTICATION,
            "auth_input_invalid_${validation.name.lowercase()}",
        )
    }

    fun recordWorkspaceNameValidationFailure() {
        diagnostics.recordInputValidationFailure(DiagnosticFeature.WORKSPACE, "invalid_workspace_name")
    }

    fun selectWorkspace(id: String) {
        launchBusy(DiagnosticAction.SELECT_WORKSPACE) { request -> resolveSession(repository.selectWorkspace(id), null, request) }
    }

    fun createWorkspace(name: String) {
        launchBusy(DiagnosticAction.CREATE_WORKSPACE) { request -> resolveSession(createWorkspaceUseCase(name), null, request) }
    }

    fun retrySession(requestedWorkspaceId: String? = null) {
        if (mutableState.value.busy) return
        launchBusy(DiagnosticAction.RESTORE_SESSION) { request -> resolveSession(repository.session(), requestedWorkspaceId, request) }
    }

    fun signOut() {
        launchBusy(DiagnosticAction.SIGN_OUT) { request ->
            try {
                repository.logout()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.AUTHENTICATION, DiagnosticAction.SIGN_OUT)
                // The API client clears the local token even when the remote sign-out fails.
            }
            if (request == actionRevision) mutableState.value = AccessUiState(status = AccessStatus.SIGNED_OUT)
        }
    }

    fun replaceSession(session: Session) {
        actionRevision++
        mutableState.value = AccessUiState(
            status = if (session.activeWorkspaceId == null) AccessStatus.WORKSPACE else AccessStatus.AUTHENTICATED,
            session = session,
            sessionRevision = actionRevision,
        )
    }

    fun showWorkspaceSelection(session: Session, errorCode: String? = null) {
        actionRevision++
        mutableState.value = AccessUiState(
            status = AccessStatus.WORKSPACE,
            session = session,
            sessionRevision = actionRevision,
            errorCode = errorCode,
        )
    }

    private suspend fun resolveSession(initial: Session, requestedWorkspaceId: String?, request: Long) {
        if (request != actionRevision) return
        val target = workspaceSelectionToRestore(initial, requestedWorkspaceId)
        val state = if (target == null) {
            entryState(initial, request)
        } else {
            try {
                entryState(repository.selectWorkspace(target), request)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                if (request != actionRevision) return
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.AUTHENTICATION, DiagnosticAction.SELECT_WORKSPACE)
                if (cause is DomainFailure && cause.status == 401) throw cause
                if (target == requestedWorkspaceId && cause is DomainFailure &&
                    cause.status == 403 && cause.code == "workspace_access_denied"
                ) {
                    restoreAfterDeniedLink(initial, request)
                } else {
                    entryState(initial, request, cause.safeErrorCode())
                }
            }
        }
        if (request == actionRevision) mutableState.value = state
    }

    private suspend fun restoreAfterDeniedLink(initial: Session, request: Long): AccessUiState {
        // 选择工作区前已关闭原会话，必须按最新权限重新打开。
        val refreshed = try {
            repository.session()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            if (cause is DomainFailure && cause.status == 401) throw cause
            cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.AUTHENTICATION, DiagnosticAction.RESTORE_SESSION)
            return entryState(initial, request, cause.safeErrorCode())
        }
        return entryState(refreshed, request, if (refreshed.hasActiveWorkspace) null else "workspace_access_denied")
    }

    private val Session.hasActiveWorkspace: Boolean
        get() = workspaces.any { it.id == activeWorkspaceId }

    private fun entryState(session: Session, request: Long, errorCode: String? = null) = AccessUiState(
        status = if (errorCode == null && session.hasActiveWorkspace) AccessStatus.AUTHENTICATED else AccessStatus.WORKSPACE,
        session = session,
        sessionRevision = request,
        errorCode = errorCode,
    )

    private fun launchBusy(action: DiagnosticAction, operation: suspend (Long) -> Unit) {
        val request = ++actionRevision
        mutableState.value = mutableState.value.copy(busy = true, errorCode = null)
        viewModelScope.launch {
            try {
                operation(request)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.AUTHENTICATION, action)
                if (request == actionRevision) {
                    mutableState.value = if (cause is DomainFailure && cause.status == 401) {
                        AccessUiState(status = AccessStatus.SIGNED_OUT, errorCode = cause.safeErrorCode())
                    } else {
                        mutableState.value.copy(errorCode = cause.safeErrorCode())
                    }
                }
            } finally {
                if (request == actionRevision) mutableState.value = mutableState.value.copy(busy = false)
            }
        }
    }
}

private fun Throwable.safeErrorCode(): String = when (this) {
    is DomainFailure -> if (category == FailureCategory.RECOVERABLE) code else "unknown_error"
    else -> "unknown_error"
}
