package com.finance.tracker.presentation

import com.finance.tracker.core.*
import com.finance.tracker.core.design.GeneratedTokens.Core.Space
import com.finance.tracker.domain.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.launch
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField

@Composable
internal fun InvitationScreen(
    repository: SessionRepository,
    token: String,
    session: Session?,
    onRequireSignIn: () -> Unit,
    onAccepted: (Session) -> Unit,
    onCancel: () -> Unit,
    onSwitchAccount: () -> Unit = {},
    diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
) {
    val invitationViewModel: InvitationViewModel = viewModel(
        key = "invitation:$token",
        factory = viewModelFactory { initializer { InvitationViewModel(repository, diagnostics) } },
    )
    val invitationState by invitationViewModel.state.collectAsStateWithLifecycle()
    val error = invitationState.errorCode?.let { localizedText(invitationErrorResourceKey(it)) }
    LaunchedEffect(invitationViewModel, token) { invitationViewModel.load(token) }
    LaunchedEffect(invitationState.acceptedSession) {
        invitationState.acceptedSession?.let { accepted ->
            onAccepted(accepted)
            invitationViewModel.consumeAcceptedSession()
        }
    }

    if (session == null) {
        AuthResponsiveShell { modifier, compact, _, _ ->
            AuthEntryCard(compact = compact, modifier = modifier.widthIn(max = 440.dp)) {
                InvitationContent(
                    state = invitationState,
                    error = error,
                    email = null,
                    onRetry = { invitationViewModel.retry(token) },
                    onRequireSignIn = onRequireSignIn,
                    onAccept = { invitationViewModel.accept(token) },
                    onCancel = onCancel,
                    onSwitchAccount = onSwitchAccount,
                )
            }
        }
    } else {
        FeaturePage(
            localizedText("copy_d7f050d6f3"),
            SemanticIds.invitationScreen,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            showTitle = false,
        ) {
            SectionCard(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxWidth()) {
                InvitationContent(
                    state = invitationState,
                    error = error,
                    email = session.user.email,
                    onRetry = { invitationViewModel.retry(token) },
                    onRequireSignIn = onRequireSignIn,
                    onAccept = { invitationViewModel.accept(token) },
                    onCancel = onCancel,
                    onSwitchAccount = onSwitchAccount,
                )
            }
        }
    }
}

@Composable
private fun InvitationContent(
    state: InvitationUiState,
    error: String?,
    email: String?,
    onRetry: () -> Unit,
    onRequireSignIn: () -> Unit,
    onAccept: () -> Unit,
    onCancel: () -> Unit,
    onSwitchAccount: () -> Unit,
) {
    val connection = LocalSessionConnection.current
    if (email != null) SessionConnectionNotice()
    val preview = state.preview
    when {
        state.loading -> Text(localizedText("copy_d347833ffd"))
        state.terminalPreviewError || preview?.valid == false -> {
            Text(localizedText("copy_ec0fa251c2"), style = MaterialTheme.typography.titleLarge)
            Text(localizedText("invitation_ask_for_new_link"))
            TextButton(onClick = onCancel) { Text(localizedText("copy_11d0241540")) }
        }
        preview == null -> {
            Text(localizedText("copy_73e6ee9610"), style = MaterialTheme.typography.titleLarge)
            InlineError(error)
            TextButton(onClick = onRetry) { Text(localizedText("copy_e2d53a6d3a")) }
            TextButton(onClick = onCancel) { Text(localizedText("copy_11d0241540")) }
        }
        else -> {
            Text(localizedText("copy_4d2ee8a422", preview.workspace.name), style = MaterialTheme.typography.titleLarge)
            Text(if (preview.role == WorkspaceRole.EDITOR) localizedText("copy_e85cf84fa9") else localizedText("copy_19beadefbf"))
            if (email != null) Text(localizedText("invitation_join_as", email), modifier = Modifier.testTag("invitation.current-email"))
            if (email != null) {
                PlatformControlAccessibility(SemanticIds.invitationAccept, ControlAccessibilityState.Button(!state.accepting && connection.canSubmit))
                Button(onClick = { if (!state.accepting && connection.canSubmit) onAccept() },
                    enabled = !state.accepting && connection.canSubmit,
                    modifier = Modifier.testTag(SemanticIds.invitationAccept)) {
                    BusyButtonLabel(state.accepting, localizedText("copy_f3703115d3"))
                }
                TextButton(onClick = onSwitchAccount, enabled = !connection.checking,
                    modifier = Modifier.testTag("invitation.switch-account")) { Text(localizedText("invitation_switch_account")) }
            } else {
                Button(onClick = onRequireSignIn) { Text(localizedText("copy_36e59d0e40")) }
            }
            TextButton(onClick = onCancel, enabled = !state.accepting) { Text(localizedText("copy_3171424931")) }
            InlineError(error)
        }
    }
}

@Composable
internal fun WorkspaceManagementScreen(
    repository: SessionRepository,
    categoryRepository: FinanceRepository,
    initialSection: ManagementSection,
    directoryOpen: Boolean,
    onCloseDirectory: (Boolean) -> Unit,
    workspaceId: String,
    pendingNameNotice: MutableState<Boolean>,
    session: Session,
    sizeClass: WindowSizeClass,
    onSessionUpdated: (Session) -> Unit,
    onWorkspaceDeleted: (Session) -> Unit,
    diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
) {
    val scope = rememberCoroutineScope()
    val viewModel: WorkspaceManagementViewModel = viewModel(
        key = "workspace-management:$workspaceId:${session.user.email}",
        factory = viewModelFactory { initializer { WorkspaceManagementViewModel(repository.forWorkspace(workspaceId, session.user.email), diagnostics) } },
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember(workspaceId) { SnackbarHostState() }
    var notice by remember(workspaceId) { mutableStateOf<String?>(null) }
    val copiedMessage = localizedText("copy_da8ca6bca3")
    val copyFailureMessage = localizedText("workspace_copy_failed")
    val savedMessage = localizedText("copy_1522ab043b")
    var categoryModalOpen by remember(workspaceId) { mutableStateOf(false) }
    val copyRequest = remember(workspaceId) { mutableStateOf(0) }
    fun copy(value: String) {
        val request = ++copyRequest.value
        scope.launch {
            val copied = copyTextToClipboard(value)
            if (!copied) viewModel.recordClipboardFailure()
            if (request == copyRequest.value) notice = if (copied) copiedMessage else copyFailureMessage
        }
    }
    val activeWorkspace = session.workspaces.firstOrNull { it.id == session.activeWorkspaceId }
    val connection = LocalSessionConnection.current
    val isAdmin = activeWorkspace?.role == WorkspaceRole.ADMIN
    val canSubmit = isAdmin && connection.canSubmit
    LaunchedEffect(viewModel) {
        if (pendingNameNotice.value) {
            pendingNameNotice.value = false
            notice = savedMessage
        }
        viewModel.load()
        viewModel.loadPairing()
    }
    LaunchedEffect(viewModel, state.pairingError, connection.canSubmit) {
        if (connection.canSubmit && state.pairingError == "pairing_unconfirmed") viewModel.reconcilePairing()
    }
    LaunchedEffect(state.updatedSession) {
        state.updatedSession?.let {
            if (state.nameSaved) pendingNameNotice.value = true
            onSessionUpdated(it)
            viewModel.consumeUpdatedSession()
        }
    }
    LaunchedEffect(state.deletedSession) {
        state.deletedSession?.let { onWorkspaceDeleted(it); viewModel.consumeDeletedSession() }
    }

    val details = state.details
    val loading = state.loading
    val error = state.errorCode?.let { workspaceErrorText(it) }
    val name = state.nameDraft
    val invitationRole = state.invitationRole
    val invitation = state.generatedInvitation
    val nameError = state.nameErrorCode?.let { workspaceErrorText(it) }
    val busyMember = state.busyMemberId
    var memberDecision by remember(workspaceId) { mutableStateOf<Pair<WorkspaceMember, WorkspaceRole?>?>(null) }
    val deleteDialog = state.deleteDialogOpen
    val deleteFailure = state.deleteFailure
    val deleteError = deleteFailure?.let { workspaceErrorText(it.code) }
    val deleting = state.deleting
    val pageNoticeVisible = !deleteDialog && memberDecision == null && !directoryOpen && !categoryModalOpen
    val visibleNotice = notice?.takeIf { pageNoticeVisible }
    LaunchedEffect(visibleNotice) {
        val message = visibleNotice ?: return@LaunchedEffect
        try {
            snackbar.showSnackbar(message)
        } finally {
            if (notice == message) notice = null
        }
    }
    LaunchedEffect(deleteDialog, deleteFailure, deleteError, connection.ready) {
        if (!deleteDialog && connection.ready && deleteFailure?.short == true && !deleteError.isNullOrBlank()) {
            notice = deleteError
            viewModel.consumeDeleteNotice(deleteFailure)
        }
    }
    val memberError = state.memberErrorCode?.let { workspaceErrorText(it) }
    LaunchedEffect(memberError) {
        if (memberError != null) {
            notice = memberError
            viewModel.consumeMemberError()
        }
    }
    val verifyDeletion = { viewModel.verifyDeletion(workspaceId) }
    ManagementLayout(
        sizeClass, isAdmin, initialSection, !loading, directoryOpen, onCloseDirectory,
        snackbar = snackbar,
        status = {
            if (details == null) {
                if (loading) StateMessage(localizedText("copy_bac3e13248"), kind = StateMessageKind.LOADING)
                else StateMessage(error.orEmpty(), isError = true) {
                    TextButton(onClick = viewModel::load) { Text(localizedText("copy_e2d53a6d3a")) }
                }
            } else if (error != null) {
                InlineError(error)
            }
        },
    ) { section ->
        if (section == ManagementSection.CATEGORIES) {
            CashCategoryScreen(
                categoryRepository, workspaceId, sizeClass, activeWorkspace?.role?.canWrite == true,
                showNotice = { notice = it }, onModalVisibilityChanged = { categoryModalOpen = it },
                diagnostics = diagnostics,
            )
        } else {
            val current = details ?: return@ManagementLayout
            when (section) {
                ManagementSection.PERSONAL -> ManagementSectionContent {
                    Text(localizedText("management_personal"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    ImportPairingSetting(state, sizeClass, connection.canSubmit, viewModel::savePairing, viewModel::loadPairing)
                }
                ManagementSection.WORKSPACE -> ManagementSectionContent {
                    Text(localizedText("management_basic_info"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    val saveWorkspaceName: () -> Unit = { viewModel.saveName(canSubmit) }
                    ManagementSettingRow(localizedText("copy_3a0522a8a9"), sizeClass) {
                        if (!isAdmin) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SelectionContainer { Text(current.workspace.name, Modifier.testTag(SemanticIds.workspaceManagementName)) }
                                activeWorkspace?.role?.let { role ->
                                    Text(
                                        localizedText(if (role.canWrite) "workspace_editor_scope" else "workspace_viewer_scope",
                                            workspaceRoleLabel(role)),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            return@ManagementSettingRow
                        }
                        val nameField: @Composable (Modifier) -> Unit = { fieldModifier ->
                            OutlinedTextField(
                                value = name, onValueChange = viewModel::updateName,
                                modifier = fieldModifier.testTag(SemanticIds.workspaceManagementName)
                                    .accessibleTextFieldLabel(localizedText("copy_3a0522a8a9")),
                                singleLine = true,
                                isError = nameError != null,
                                supportingText = nameError?.let { { Text(it) } },
                            )
                        }
                        val saveName: @Composable (Modifier) -> Unit = { buttonModifier ->
                            PlatformControlAccessibility("management.save-name", ControlAccessibilityState.Button(canSubmit && !state.savingName && name.trim().isNotEmpty() && name.trim() != current.workspace.name))
                            Button(
                                onClick = saveWorkspaceName,
                                enabled = canSubmit && !state.savingName && name.trim().isNotEmpty() && name.trim() != current.workspace.name,
                                modifier = buttonModifier.testTag("management.save-name"),
                            ) { BusyButtonLabel(state.savingName, localizedText("copy_fadf24dbc5")) }
                        }
                        if (sizeClass == WindowSizeClass.COMPACT) {
                            nameField(Modifier.fillMaxWidth())
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { saveName(Modifier) }
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                nameField(Modifier.weight(1f).alignByBaseline())
                                saveName(Modifier.alignByBaseline())
                            }
                        }
                    }

                    ManagementSettingRow(localizedText("copy_b387059362"), sizeClass) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            SelectionContainer(Modifier.weight(1f)) {
                                Text(current.workspace.id, style = MaterialTheme.typography.bodyLarge)
                            }
                            TextButton(onClick = { copy(current.workspace.id) }, modifier = Modifier.testTag("workspace-management.copy-id")) {
                                Text(localizedText("copy_ba4ba33f86"))
                            }
                        }
                    }
                }

                ManagementSection.MEMBERS -> ManagementSectionContent {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(localizedText("management_members"), Modifier.weight(1f).alignByBaseline().semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                        Text(localizedText("copy_e3fcffbd56", current.members.size), Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (current.members.none { !it.isSelf }) Text(localizedText("copy_a72c953809"))
                    current.members.forEachIndexed { memberIndex, member ->
                        WorkspaceMemberRow(
                            member = member,
                            canManage = isAdmin && !member.isSelf,
                            enabled = canSubmit && busyMember == null,
                            onChangeRole = { role ->
                                if (role != member.role) {
                                    if (role == WorkspaceRole.ADMIN) memberDecision = member to role
                                    else viewModel.updateMember(member.userId, role, canSubmit)
                                }
                            },
                            onRemove = { memberDecision = member to null },
                        )
                        if (busyMember == member.userId) TaskProgressIndicator()
                        if (memberIndex < current.members.lastIndex) HorizontalDivider()
                    }
                }
                ManagementSection.INVITATIONS -> ManagementSectionContent {
                    Column(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(localizedText("copy_37f99c470a"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                        val createInvite: () -> Unit = {
                            viewModel.createInvitation(canSubmit, getConfiguredWebOrigin(), getBrowserLocation()?.pathname)
                        }
                        ChoicePicker(
                            label = localizedText("copy_560165a6d7"),
                            value = invitationRole.name.lowercase(),
                            options = listOf("editor" to localizedText("copy_bff55f2cd9"), "viewer" to localizedText("copy_16df9ebf26")),
                            onSelected = { viewModel.setInvitationRole(WorkspaceRole.valueOf(it.uppercase())) },
                            enabled = isAdmin,
                            semanticId = SemanticIds.workspaceManagementInvitationRole,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            val canCreate = canSubmit && !loading && !state.creatingInvitation
                            PlatformControlAccessibility(SemanticIds.workspaceManagementInvite, ControlAccessibilityState.Button(canCreate))
                            Button(onClick = createInvite, enabled = canCreate, modifier = Modifier.testTag(SemanticIds.workspaceManagementInvite)) { Text(localizedText("copy_286539ed41")) }
                        }
                        if (state.creatingInvitation) TaskProgressIndicator()
                        if (invitation != null) {
                            Text(localizedText("workspace_invite_link_role", workspaceRoleLabel(invitation.role)),
                                modifier = Modifier.testTag("workspace-management.generated-invitation-role"))
                            OutlinedTextField(
                                value = invitation.link,
                                onValueChange = {},
                                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.workspaceManagementInviteLink)
                                    .accessibleTextFieldLabel(localizedText("copy_8a8f47d4d5")),
                                label = { Text(localizedText("copy_8a8f47d4d5")) },
                                trailingIcon = {
                                    TextButton(onClick = { copy(invitation.link) }, modifier = Modifier.testTag("workspace-management.copy-link")) {
                                        Text(localizedText("copy_abb22bd95c"))
                                    }
                                },
                                readOnly = true,
                                singleLine = true,
                            )

                        }
                    }
                }
                ManagementSection.DANGER -> ManagementSectionContent {
                    HorizontalDivider(Modifier.padding(bottom = 8.dp))
                    Text(localizedText("management_danger"), Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleMedium)
                    if (deleting && !deleteDialog) TaskProgressIndicator()
                    if (!deleteDialog && !deleting && deleteFailure != null && (!deleteFailure.short || !connection.ready)) {
                        ActionFailureStatus(
                            deleteFailure, deleteError.orEmpty(),
                            canRefresh = !connection.checking && !deleting, onRefresh = verifyDeletion,
                        )
                    }
                    androidx.compose.material3.OutlinedButton(
                        onClick = viewModel::openDeleteDialog,
                        enabled = canSubmit && !loading && !deleting && deleteFailure?.short != false,
                        border = financeInteractiveBorder(enabled = canSubmit && !loading && !deleting && deleteFailure?.short != false),
                        modifier = Modifier.testTag("workspace.management.delete"),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(localizedText("copy_91b31b846d")) }
                }
                ManagementSection.CATEGORIES -> Unit
            }
        }
    }

    memberDecision?.let { (member, role) ->
        val removing = role == null
        val title = localizedText(if (removing) "workspace_remove_member_title" else "workspace_grant_admin_title")
        ConfirmationDialog(
            title = title,
            message = localizedText(if (removing) "workspace_remove_member_impact" else "workspace_grant_admin_impact", member.email),
            confirmLabel = if (removing) localizedText("copy_2f752c005e") else title,
            onConfirm = {
                if (removing) viewModel.removeMember(member.userId, canSubmit)
                else viewModel.updateMember(member.userId, requireNotNull(role), canSubmit)
                memberDecision = null
            },
            onDismiss = { memberDecision = null },
            confirmEnabled = canSubmit && busyMember == null && details?.members?.any { it == member } == true,
            destructive = removing,
            semanticId = "workspace-management.member-confirmation",
        )
    }

    PlatformModalEscapeHandler(
        enabled = isWebPlatform && deleteDialog,
        onEscape = viewModel::dismissDeleteDialog,
    )
    if (deleteDialog && details != null) {
        val workspaceName = details.workspace.name
        val confirmationLabel = localizedText("workspace_delete_confirmation_label", workspaceName)
        FinanceAlertDialog(
            onDismissRequest = viewModel::dismissDeleteDialog,
            text = {
                // 全名可能很长。标题随内容滚动，底部始终保留确认和取消操作。
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.Token2)) {
                    Text(
                        localizedText("copy_5656d6acd8", workspaceName),
                        Modifier.padding(bottom = Space.Token2).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    SessionConnectionNotice()
                    if (deleting) TaskProgressIndicator()
                    Text(localizedText("copy_021b37112e"), style = MaterialTheme.typography.bodyMedium)
                    WorkspaceDeleteNameField(
                        value = state.deleteName,
                        onValueChange = viewModel::updateDeleteName,
                        label = confirmationLabel,
                        enabled = canSubmit && !deleting && deleteFailure?.short != false,
                    )
                    if (!deleting && deleteFailure != null && (!deleteFailure.short || !connection.ready)) {
                        ActionFailureStatus(deleteFailure, deleteError.orEmpty(),
                            canRefresh = !connection.checking && !deleting, onRefresh = verifyDeletion, refreshError = error)
                    } else if (!deleting) InlineError(deleteError)
                }
            },
            confirmButton = {
                val canDelete = canSubmit && !deleting && deleteFailure?.short != false &&
                    workspaceName.isNotBlank() && state.deleteName == workspaceName
                PlatformControlAccessibility("workspace.management.delete-confirm", ControlAccessibilityState.Button(canDelete))
                TextButton(
                    onClick = { viewModel.deleteWorkspace(canSubmit) },
                    enabled = canDelete,
                    modifier = Modifier.testTag("workspace.management.delete-confirm"),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(localizedText("copy_91b31b846d")) }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissDeleteDialog, modifier = Modifier.testTag("workspace.management.delete-cancel")) { Text(localizedText("copy_4d0b4688c7")) } },
        )
    }
}

@Composable
private fun WorkspaceDeleteNameField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val floating = focused || value.isNotEmpty()
    val density = LocalDensity.current
    var extraSpace by remember(label, density) { mutableStateOf(0.dp) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        interactionSource = interaction,
        label = {
            Text(label, onTextLayout = { layout ->
                // 描边穿过浮动标签的中线，Material 已经预留了首行上半部分。
                extraSpace = with(density) { ((layout.size.height - layout.getLineBottom(0)) / 2).toDp() }
            })
        },
        modifier = Modifier.fillMaxWidth().padding(top = if (floating) extraSpace.coerceAtLeast(0.dp) else 0.dp)
            .testTag("workspace.management.delete-name").accessibleTextFieldLabel(label),
        enabled = enabled,
        singleLine = true,
    )
}

@Composable
private fun WorkspaceMemberRow(
    member: WorkspaceMember,
    canManage: Boolean,
    enabled: Boolean,
    onChangeRole: (WorkspaceRole) -> Unit,
    onRemove: () -> Unit,
) {
    val identity: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.Token3)) {
            MemberAvatar(member.email, Modifier.size(36.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(member.email, style = MaterialTheme.typography.bodyLarge)
                if (!canManage) {
                    val role = workspaceRoleLabel(member.role)
                    Text(
                        if (member.isSelf) "$role · " + localizedText("copy_5630b886f9") else role,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        val permissionLabel = localizedText("copy_560165a6d7")
        val removeLabel = localizedText("copy_2f752c005e")
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.Token2)) {
            CompositionLocalProvider(LocalWebFormMenus provides isWebPlatform) {
                ChoicePicker(
                    label = permissionLabel,
                    accessibleLabel = "$permissionLabel · ${member.email}",
                    value = member.role.name.lowercase(),
                    options = listOf(WorkspaceRole.ADMIN, WorkspaceRole.EDITOR, WorkspaceRole.VIEWER).map {
                        it.name.lowercase() to workspaceRoleLabel(it)
                    },
                    sectionOf = { ChoiceSection(member.userId, member.email) },
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    semanticId = SemanticIds.workspaceManagementMemberRole,
                    onSelected = { onChangeRole(WorkspaceRole.valueOf(it.uppercase())) },
                )
            }
            TextButton(
                onClick = onRemove,
                enabled = enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("workspace-management.remove-member.${member.userId}")
                    .semantics { contentDescription = "$removeLabel · ${member.email}" },
            ) { Text(removeLabel) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = Space.Token3)) {
        val available = maxWidth / LocalDensity.current.fontScale
        if (!canManage) {
            identity(Modifier.fillMaxWidth())
        } else if (available >= 560.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.Token3)) {
                identity(Modifier.weight(1f))
                actions(Modifier.width(280.dp))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Space.Token2)) {
                identity(Modifier.fillMaxWidth())
                actions(Modifier.fillMaxWidth().padding(start = if (available >= 300.dp) 48.dp else 0.dp))
            }
        }
    }
}

@Composable
internal fun workspaceRoleLabel(role: WorkspaceRole): String = when (role) {
    WorkspaceRole.ADMIN -> localizedText("copy_ef84e765e0")
    WorkspaceRole.EDITOR -> localizedText("copy_bff55f2cd9")
    WorkspaceRole.VIEWER -> localizedText("copy_16df9ebf26")
}

@Composable
private fun workspaceErrorText(code: String): String = when (code) {
    "action_current_state" -> localizedText("workspace_still_available")
    "authentication_required" -> localizedText("copy_8e38717a57")
    "workspace_forbidden" -> localizedText("copy_dd9a4bdee0")
    "invalid_workspace_name" -> localizedText("copy_01c5cd44b0")
    "workspace_name_mismatch" -> localizedText("workspace_delete_name_changed")
    "network_unavailable" -> localizedText("copy_e0a1c9fd69")
    "unknown_error" -> localizedText("copy_382ef5a830")
    else -> localizedText("copy_e6a62f3e45")
}


@Composable
private fun ImportPairingSetting(
    state: WorkspaceManagementUiState,
    sizeClass: WindowSizeClass,
    canSubmit: Boolean,
    onChange: (Boolean) -> Unit,
    onRetry: () -> Unit,
) {
    val wide = sizeClass == WindowSizeClass.WIDE
    val label = localizedText("management_import_pairing")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (wide) managementColumnGap else 12.dp),
        ) {
            Text(
                label,
                modifier = if (wide) Modifier.width(managementLabelWidth) else Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.pairing?.let { preference ->
                Switch(
                    checked = preference.enabled,
                    onCheckedChange = onChange,
                    enabled = canSubmit && !state.pairingLocked,
                    modifier = Modifier.testTag("workspace.importPairing").semantics { contentDescription = label },
                )
            }
            val status = when {
                state.pairingBusy && state.pairingAttempt != null -> localizedText("copy_6644f06197")
                state.pairingBusy -> localizedText("management_pairing_loading")
                state.pairingError == "pairing_not_saved" -> localizedText("management_pairing_failed")
                state.pairingError == "pairing_unconfirmed" -> localizedText("management_pairing_unknown")
                state.pairingSaved -> localizedText("management_pairing_saved")
                else -> ""
            }
            Text(
                status,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(
            modifier = Modifier.padding(start = if (wide) managementLabelWidth + managementColumnGap else 0.dp)
                .widthIn(max = 720.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.pairingError?.let { code ->
                val message = when (code) {
                    "pairing_not_saved" -> if (state.pairingAttempt == true) localizedText("management_pairing_off")
                        else localizedText("management_pairing_on")
                    "pairing_unconfirmed" -> if (state.pairingAttempt == true) localizedText("management_pairing_check_on")
                        else localizedText("management_pairing_check_off")
                    "unknown_error" -> localizedText("cash_import_system_error")
                    else -> workspaceErrorText(code)
                }
                Text(message, color = MaterialTheme.colorScheme.error)
                if (state.pairing == null && code == "network_unavailable") {
                    TextButton(onClick = onRetry) { Text(localizedText("copy_e2d53a6d3a")) }
                }
            }
            Text(
                localizedText("management_pairing_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
