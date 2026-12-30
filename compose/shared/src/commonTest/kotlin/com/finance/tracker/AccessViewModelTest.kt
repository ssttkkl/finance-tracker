package com.finance.tracker

import com.finance.tracker.app.*
import com.finance.tracker.core.*
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AccessViewModelTest {
    @Test fun expiredAndRevokedSessionsLoseTheirDestinationWithoutAffectingNewLogins() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = FakeSessionRepository()
            val model = AccessViewModel(repo)
            val old = repo.restoreSession()
            val current = old.copy()
            model.replaceSession(old)
            model.replaceSession(current)
            model.rejectAccess(SessionRejection(old, true))
            assertSame(current, model.state.value.session)
            model.rejectAccess(SessionRejection(current, false))
            assertNull(model.state.value.session)
            runCurrent()
            assertEquals(AccessStatus.WORKSPACE, model.state.value.status)
            assertEquals(1, repo.sessionCalls)
            model.rejectAccess(SessionRejection(old, true))
            assertNull(model.state.value.session)
            assertEquals(AccessStatus.SIGNED_OUT, model.state.value.status)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun reconnectIsSingleFlightAndKeepsTheOriginalSessionUntilVerified() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        try {
            val repository = FakeSessionRepository()
            val original = repository.restoreSession()
            val viewModel = AccessViewModel(repository)
            viewModel.replaceSession(original)
            repository.beforeSession = { entered.complete(Unit); release.await() }
            viewModel.retrySession(original.activeWorkspaceId)
            viewModel.retrySession(original.activeWorkspaceId)
            runCurrent(); entered.await()
            assertEquals(1, repository.sessionCalls)
            assertTrue(viewModel.state.value.busy)
            assertSame(original, viewModel.state.value.session)
            release.complete(Unit); advanceUntilIdle()
            assertFalse(viewModel.state.value.busy)
            assertEquals(AccessStatus.AUTHENTICATED, viewModel.state.value.status)
            assertEquals(original.activeWorkspaceId, viewModel.state.value.session?.activeWorkspaceId)
        } finally { release.complete(Unit); Dispatchers.resetMain() }
    }

    @Test fun aLateReconnectCannotReplaceOrReportErrorsOnANewerSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (failed in listOf(false, true)) {
                val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
                val repository = FakeSessionRepository()
                val viewModel = AccessViewModel(repository)
                viewModel.replaceSession(repository.restoreSession())
                repository.beforeSession = { entered.complete(Unit); release.await() }
                if (failed) repository.sessionFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                viewModel.retrySession("workspace-1"); runCurrent(); entered.await()
                val replacement = Session(User("later@example.test"), "later", listOf(Workspace("later", "Later", WorkspaceRole.ADMIN)))
                viewModel.replaceSession(replacement)
                release.complete(Unit); advanceUntilIdle()
                assertSame(replacement, viewModel.state.value.session)
                assertNull(viewModel.state.value.errorCode)
                assertFalse(viewModel.state.value.busy)
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun failedReconnectRetainsTheOriginalSessionAndCanBeExplicitlyRetried() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository()
            val viewModel = AccessViewModel(repository)
            val original = repository.restoreSession(); viewModel.replaceSession(original)
            repository.sessionFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
            viewModel.retrySession(original.activeWorkspaceId); advanceUntilIdle()
            assertSame(original, viewModel.state.value.session)
            assertEquals("network_unavailable", viewModel.state.value.errorCode)
            assertFalse(viewModel.state.value.busy)
            repository.sessionFailure = null
            viewModel.retrySession(original.activeWorkspaceId); advanceUntilIdle()
            assertEquals(2, repository.sessionCalls)
            assertNull(viewModel.state.value.errorCode)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun deniedDeepLinkReopensTheCurrentWorkspaceButConnectionFailureDoesNot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (denied in listOf(true, false)) {
                val repository = FakeSessionRepository()
                repository.selectFailure = if (denied)
                    DomainFailure("workspace_access_denied", 403, FailureCategory.RECOVERABLE)
                else DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
                val model = AccessViewModel(repository)
                model.initialize("other")
                advanceUntilIdle()
                assertEquals(if (denied) AccessStatus.AUTHENTICATED else AccessStatus.WORKSPACE, model.state.value.status)
                assertEquals(if (denied) null else "network_unavailable", model.state.value.errorCode)
                assertEquals("workspace-1", model.state.value.session?.activeWorkspaceId)
                assertEquals(if (denied) 1 else 0, repository.sessionCalls)
                assertEquals(listOf("other"), repository.selectedWorkspaceIds)
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun failureToRefreshAfterDeniedLinkKeepsWorkspaceRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository()
            repository.selectFailure = DomainFailure("workspace_access_denied", 403, FailureCategory.RECOVERABLE)
            repository.sessionFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
            val model = AccessViewModel(repository)
            model.initialize("other")
            advanceUntilIdle()
            assertEquals(AccessStatus.WORKSPACE, model.state.value.status)
            assertEquals("network_unavailable", model.state.value.errorCode)
            repository.sessionFailure = null
            repository.refreshed = repository.restoreSession().copy(activeWorkspaceId = "workspace-2")
            model.retrySession("other")
            advanceUntilIdle()
            assertEquals(AccessStatus.AUTHENTICATED, model.state.value.status)
            assertEquals("workspace-2", model.state.value.session?.activeWorkspaceId)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun rejectedLinkNeedsAnAccessibleActiveWorkspaceFromTheNewSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository().apply {
                selectFailure = DomainFailure("workspace_access_denied", 403, FailureCategory.RECOVERABLE)
                refreshed = restoreSession().copy(activeWorkspaceId = null)
            }
            val model = AccessViewModel(repository)
            model.initialize("other")
            advanceUntilIdle()
            assertEquals(AccessStatus.WORKSPACE, model.state.value.status)
            assertEquals("workspace_access_denied", model.state.value.errorCode)
            assertNull(model.state.value.session?.activeWorkspaceId)

            val original = repository.restoreSession()
            repository.refreshed = original.copy(workspaces = original.workspaces.filterNot { it.id == original.activeWorkspaceId })
            model.retrySession("other")
            advanceUntilIdle()
            assertEquals(AccessStatus.WORKSPACE, model.state.value.status)
            assertEquals("workspace_access_denied", model.state.value.errorCode)

            repository.sessionFailure = DomainFailure("authentication_required", 401, FailureCategory.RECOVERABLE)
            model.retrySession("other")
            advanceUntilIdle()
            assertEquals(AccessStatus.SIGNED_OUT, model.state.value.status)
            assertNull(model.state.value.session)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun deniedLinkRefreshCannotReplaceANewerSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val resume = CompletableDeferred<Unit>()
            val repository = FakeSessionRepository().apply {
                selectFailure = DomainFailure("workspace_access_denied", 403, FailureCategory.RECOVERABLE)
                beforeSession = { resume.await() }
            }
            val model = AccessViewModel(repository)
            model.initialize("other")
            runCurrent()
            assertEquals(1, repository.sessionCalls)
            val newer = repository.restoreSession().copy(activeWorkspaceId = "workspace-2")
            model.replaceSession(newer)
            resume.complete(Unit)
            advanceUntilIdle()
            assertSame(newer, model.state.value.session)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun loginDoesNotReapplyRegistrationLengthRules() = runTest {
        val repository = FakeSessionRepository()
        val login = AuthenticateUserUseCase(repository)
        assertEquals("workspace-1", login("user@example.com", "short", false).activeWorkspaceId)
    }

    @Test
    fun restoresSessionAndHonorsWorkspaceFromDeepLink() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository()
            val viewModel = AccessViewModel(repository)

            viewModel.initialize(requestedWorkspaceId = "workspace-2")
            advanceUntilIdle()

            assertEquals(AccessStatus.AUTHENTICATED, viewModel.state.value.status)
            assertEquals("workspace-2", viewModel.state.value.session?.activeWorkspaceId)
            assertEquals(listOf("workspace-2"), repository.selectedWorkspaceIds)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun keepsAuthenticationFailureAsSafeCodeAndDoesNotExposeExceptionText() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository().apply {
                loginFailure = DomainFailure("invalid_credentials", 401, FailureCategory.RECOVERABLE)
            }
            val viewModel = AccessViewModel(repository)

            viewModel.initialize()
            advanceUntilIdle()
            viewModel.authenticate("user@example.com", "not-the-password", registering = false)
            advanceUntilIdle()

            assertEquals(AccessStatus.SIGNED_OUT, viewModel.state.value.status)
            assertEquals("invalid_credentials", viewModel.state.value.errorCode)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun convertsUnexpectedAuthenticationFailuresToTheGenericUnknownCode() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository().apply {
                loginFailure = IllegalStateException("user@example.com token=secret")
            }
            val viewModel = AccessViewModel(repository)

            viewModel.initialize()
            advanceUntilIdle()
            viewModel.authenticate("user@example.com", "a-valid-password", registering = false)
            advanceUntilIdle()

            assertEquals("unknown_error", viewModel.state.value.errorCode)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rejectsInvalidRegistrationInputBeforeCallingTheRepository() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository()
            val viewModel = AccessViewModel(repository)

            viewModel.initialize()
            advanceUntilIdle()
            viewModel.authenticate("invalid", "short", registering = true)
            advanceUntilIdle()

            assertEquals("auth_input_invalid_emailinvalid", viewModel.state.value.errorCode)
            assertEquals(0, repository.registerCalls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun entersLedgerEligibleAuthenticatedStateOnlyAfterCreateReturnsWorkspaceSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository()
            val viewModel = AccessViewModel(repository)

            viewModel.showWorkspaceSelection(Session(user = User("user@example.com")))
            viewModel.createWorkspace("Family")
            advanceUntilIdle()

            assertEquals(AccessStatus.AUTHENTICATED, viewModel.state.value.status)
            assertEquals("workspace-1", viewModel.state.value.session?.activeWorkspaceId)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun doesNotSurfaceNonRecoverableDomainCodesAsUserErrors() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSessionRepository().apply {
                loginFailure = DomainFailure("backend_trace_123", 503, FailureCategory.UNKNOWN)
            }
            val viewModel = AccessViewModel(repository)

            viewModel.initialize()
            advanceUntilIdle()
            viewModel.authenticate("user@example.com", "a-valid-password", registering = false)
            advanceUntilIdle()

            assertEquals("unknown_error", viewModel.state.value.errorCode)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun recordsCredentialAndWorkspaceInputValidationWithoutInputValues() {
        val logger = RecordingDiagnosticLogger()
        val viewModel = AccessViewModel(FakeSessionRepository(), diagnostics = logger)

        viewModel.recordCredentialValidationFailure(CredentialValidation.EmailRequired)
        viewModel.recordWorkspaceNameValidationFailure()
        viewModel.recordCredentialValidationFailure(CredentialValidation.Valid)

        assertEquals(
            listOf(
                RecordedDiagnostic(
                    DiagnosticFeature.AUTHENTICATION,
                    DiagnosticAction.VALIDATE_INPUT,
                    "auth_input_invalid_emailrequired",
                    null,
                    "InputValidationFailure",
                ),
                RecordedDiagnostic(
                    DiagnosticFeature.WORKSPACE,
                    DiagnosticAction.VALIDATE_INPUT,
                    "invalid_workspace_name",
                    null,
                    "InputValidationFailure",
                ),
            ),
            logger.entries,
        )
    }
}

internal class FakeSessionRepository : SessionRepository {
    val selectedWorkspaceIds = mutableListOf<String>()
    var refreshed: Session? = null
    var selectFailure: Throwable? = null
    var loginFailure: Throwable? = null
    var registerCalls = 0
    var sessionCalls = 0
    var beforeSession: (suspend () -> Unit)? = null
    var sessionFailure: Throwable? = null
    var invitationPreviewFailure: Throwable? = null
    var invitationAcceptFailure: Throwable? = null
    private val signedIn = Session(
        user = User("user@example.com"),
        activeWorkspaceId = "workspace-1",
        workspaces = listOf(
            Workspace("workspace-1", "Home", WorkspaceRole.EDITOR),
            Workspace("workspace-2", "Travel", WorkspaceRole.VIEWER),
        ),
    )

    override suspend fun hasStoredSessionToken(): Boolean = true
    override suspend fun restoreSession(): Session = signedIn
    override suspend fun session(): Session {
        sessionCalls++
        beforeSession?.invoke()
        sessionFailure?.let { throw it }
        return refreshed ?: signedIn
    }
    override suspend fun login(email: String, password: String): Session {
        loginFailure?.let { throw it }
        return signedIn
    }
    override suspend fun register(email: String, password: String): Session {
        registerCalls += 1
        return signedIn
    }
    override suspend fun logout() = Unit
    override suspend fun selectWorkspace(id: String): Session {
        selectedWorkspaceIds += id
        selectFailure?.let { throw it }
        return signedIn.copy(activeWorkspaceId = id)
    }
    override suspend fun createWorkspace(name: String): Session = signedIn
    override suspend fun invitationPreview(token: String): InvitationPreview {
        invitationPreviewFailure?.let { throw it }
        return InvitationPreview(
            workspace = InvitationWorkspace("Travel"),
            role = WorkspaceRole.VIEWER,
            valid = true,
        )
    }
    override suspend fun acceptInvitation(token: String): Session {
        invitationAcceptFailure?.let { throw it }
        return signedIn
    }
    private var pairing = ImportPairing(true, 1)
    override suspend fun importPairing() = pairing
    override suspend fun saveImportPairing(value: ImportPairing) = value.copy(revision = value.revision + 1).also { pairing = it }
    override suspend fun workspaceDetails(): WorkspaceMembers = WorkspaceMembers(WorkspaceDetails("workspace-1", "Home"), emptyList())
    override suspend fun updateWorkspace(name: String): Session = signedIn
    override suspend fun deleteWorkspace(name: String): Session = signedIn
    override suspend fun invite(role: WorkspaceRole): String = "invite-token"
    override suspend fun members(): WorkspaceMembers = workspaceDetails()
    override suspend fun updateMember(id: String, role: WorkspaceRole) = Unit
    override suspend fun removeMember(id: String) = Unit
}
