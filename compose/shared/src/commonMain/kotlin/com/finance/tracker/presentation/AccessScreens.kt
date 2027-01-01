package com.finance.tracker.presentation

import com.finance.tracker.core.*
import com.finance.tracker.domain.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.core.design.FinanceTokens
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_arrow_back
import org.jetbrains.compose.resources.painterResource
import androidx.compose.material3.OutlinedButton

@Composable
internal fun AuthScreen(
    busy: Boolean,
    requestError: String?,
    onAuthenticate: (email: String, password: String, registering: Boolean) -> Unit,
    onCredentialValidationFailure: (CredentialValidation) -> Unit,
) {
    var registering by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var showValidationError by remember { mutableStateOf(false) }
    var confirmPasswordError by remember { mutableStateOf(false) }
    val emailFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val confirmPasswordFocus = remember { FocusRequester() }
    val validation = validateCredentials(email, password, registering)
    val passwordValidation = validatePassword(password, registering)
    val emailStatus = when {
        email.isBlank() -> if (showValidationError) localizedText("copy_a2789a9770") else null
        validation != CredentialValidation.EmailInvalid && validation != CredentialValidation.EmailRequired -> localizedText("auth_email_valid")
        else -> localizedText("auth_email_invalid")
    }
    val passwordStatus = when {
        !registering -> if (showValidationError && password.isEmpty()) localizedText("copy_727bbbf558") else null
        passwordValidation == CredentialValidation.PasswordRequired ->
            localizedText(if (showValidationError) "copy_727bbbf558" else "auth_password_neutral")
        passwordValidation == CredentialValidation.PasswordTooLong -> localizedText("auth_password_too_long")
        passwordValidation == CredentialValidation.PasswordTooShort -> localizedText("auth_password_invalid")
        else -> localizedText("auth_password_valid")
    }
    val confirmPasswordStatus = when {
        confirmPassword.isEmpty() -> null
        confirmPassword == password -> localizedText("auth_confirm_password_valid")
        else -> localizedText("auth_confirm_password_invalid")
    }
    val emailIsError = (registering && email.isNotBlank() && validation == CredentialValidation.EmailInvalid) ||
        (showValidationError && (validation == CredentialValidation.EmailRequired || validation == CredentialValidation.EmailInvalid))
    val passwordIsError = (showValidationError || password.isNotEmpty()) && passwordValidation != CredentialValidation.Valid
    val confirmPasswordIsError = confirmPasswordError || (confirmPassword.isNotEmpty() && confirmPassword != password)
    var requestErrorDismissed by remember(requestError, busy) { mutableStateOf(false) }
    fun clearFeedback() {
        showValidationError = false
        confirmPasswordError = false
        requestErrorDismissed = true
    }
    val visibleError = when {
        showValidationError -> null
        confirmPasswordError -> localizedText("auth_confirm_password_submit_error")
        requestErrorDismissed -> null
        else -> requestError
    }

    MaterialTheme(
        shapes = MaterialTheme.shapes.copy(
            small = RoundedCornerShape(8.dp),
            medium = RoundedCornerShape(12.dp),
        ),
    ) {
        AuthResponsiveShell { modifier, compact, _, _ ->
            val onSubmit: () -> Unit = {
                when {
                    validation != CredentialValidation.Valid -> {
                        showValidationError = true
                        confirmPasswordError = false
                        when (validation) {
                            CredentialValidation.EmailRequired, CredentialValidation.EmailInvalid -> emailFocus.requestFocus()
                            CredentialValidation.PasswordRequired, CredentialValidation.PasswordTooShort,
                            CredentialValidation.PasswordTooLong -> passwordFocus.requestFocus()
                            else -> Unit
                        }
                        onCredentialValidationFailure(validation)
                    }
                    registering && confirmPassword != password -> {
                        showValidationError = false
                        confirmPasswordError = true
                        confirmPasswordFocus.requestFocus()
                    }
                    else -> {
                        showValidationError = false
                        confirmPasswordError = false
                        onAuthenticate(email.trim(), password, registering)
                    }
                }
            }
            AuthEntryCard(
                compact = compact,
                modifier = modifier.widthIn(max = 440.dp),
            ) {
                AuthFormContent(
                    registering = registering,
                    email = email,
                    password = password,
                    confirmPassword = confirmPassword,
                    emailFeedback = if (registering || showValidationError) emailStatus else null,
                    emailIsError = emailIsError,
                    passwordFeedback = if (registering || showValidationError) passwordStatus else null,
                    passwordIsError = passwordIsError,
                    confirmPasswordStatus = confirmPasswordStatus,
                    confirmPasswordIsError = confirmPasswordIsError,
                    valid = validation == CredentialValidation.Valid && (!registering || password == confirmPassword),
                    visibleError = visibleError,
                    busy = busy,
                    compact = compact,
                    modifier = Modifier,
                    emailFocus = emailFocus,
                    passwordFocus = passwordFocus,
                    confirmPasswordFocus = confirmPasswordFocus,
                    onEmailChange = { email = it; clearFeedback() },
                    onPasswordChange = { password = it; clearFeedback() },
                    onConfirmPasswordChange = { confirmPassword = it; clearFeedback() },
                    onBack = { registering = false; clearFeedback() },
                    onToggleMode = { registering = true; clearFeedback() },
                    onSubmit = onSubmit,
                )
            }
        }
    }
}

@Composable
private fun AuthFormContent(
    registering: Boolean,
    email: String,
    password: String,
    confirmPassword: String,
    emailFeedback: String?,
    emailIsError: Boolean,
    passwordFeedback: String?,
    passwordIsError: Boolean,
    confirmPasswordStatus: String?,
    confirmPasswordIsError: Boolean,
    valid: Boolean,
    visibleError: String?,
    busy: Boolean,
    compact: Boolean,
    modifier: Modifier,
    emailFocus: FocusRequester,
    passwordFocus: FocusRequester,
    confirmPasswordFocus: FocusRequester,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirmPasswordChange: (String) -> Unit,
    onBack: () -> Unit,
    onToggleMode: () -> Unit,
    onSubmit: () -> Unit,
) {
    val emailView = remember { BringIntoViewRequester() }
    val passwordView = remember { BringIntoViewRequester() }
    val confirmView = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf<BringIntoViewRequester?>(null) }
    LaunchedEffect(focused, emailIsError, passwordIsError, confirmPasswordIsError, visibleError) {
        withFrameNanos { }
        focused?.bringIntoView()
    }
    Column(modifier) {
        AuthHeader(registering = registering, enabled = !busy, onBack = onBack)
        Spacer(Modifier.height(if (compact) 14.dp else 2.dp))
        val emailLabel = localizedText("copy_9ed627bcf6")
        Column(
            Modifier.fillMaxWidth().then(
                emailFeedback?.let { feedback ->
                    Modifier.semantics {
                        contentDescription = feedback
                        liveRegion = LiveRegionMode.Polite
                    }.testTag(validationTagFor(SemanticIds.authEmail))
                } ?: Modifier,
            ),
        ) {
            Box(Modifier.fillMaxWidth().testTag(controlTagFor(SemanticIds.authEmail))) {
                Box(Modifier.fillMaxWidth().testTag(visualTagFor(SemanticIds.authEmail))) {
                    OutlinedTextField(
                        value = email,
                        onValueChange = onEmailChange,
                        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(emailView).focusRequester(emailFocus)
                            .onFocusChanged { if (it.hasFocus) focused = emailView else if (focused == emailView) focused = null }.testTag(SemanticIds.authEmail)
                            .semantics { contentDescription = emailLabel; if (busy) disabled() },
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(emailLabel) },
                        supportingText = emailFeedback?.let { feedback ->
                            { Text(feedback, color = if (emailIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
                        },
                        isError = emailIsError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }, onDone = { passwordFocus.requestFocus() }),
                        shape = MaterialTheme.shapes.small,
                    )
                }
            }
        }
        Spacer(Modifier.height(if (emailFeedback != null) 11.dp else 15.dp))
        val passwordLabel = localizedText("copy_c839a8ff17")
        Column(
            Modifier.fillMaxWidth().then(
                passwordFeedback?.let { feedback ->
                    Modifier.semantics {
                        contentDescription = feedback
                        liveRegion = LiveRegionMode.Polite
                    }.testTag(validationTagFor(SemanticIds.authPassword))
                } ?: Modifier,
            ),
        ) {
            Box(Modifier.fillMaxWidth().testTag(controlTagFor(SemanticIds.authPassword))) {
                Box(Modifier.fillMaxWidth().testTag(visualTagFor(SemanticIds.authPassword))) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = onPasswordChange,
                        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(passwordView).focusRequester(passwordFocus)
                            .onFocusChanged { if (it.hasFocus) focused = passwordView else if (focused == passwordView) focused = null }.testTag(SemanticIds.authPassword)
                            .semantics { contentDescription = passwordLabel; if (busy) disabled() },
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(passwordLabel) },
                        supportingText = passwordFeedback?.let { feedback ->
                            {
                                Text(
                                    feedback,
                                    color = when {
                                        passwordIsError -> MaterialTheme.colorScheme.error
                                        password.isNotEmpty() -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.outline
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        },
                        isError = passwordIsError,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (registering) ImeAction.Next else ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onNext = { if (registering) confirmPasswordFocus.requestFocus() else onSubmit() },
                            onDone = { if (registering) confirmPasswordFocus.requestFocus() else onSubmit() },
                        ),
                        shape = MaterialTheme.shapes.small,
                    )
                }
            }
        }
        if (registering) {
            Spacer(Modifier.height(11.dp))
            val confirmPasswordLabel = localizedText("auth_confirm_password")
            Column(
                Modifier.fillMaxWidth().then(
                    confirmPasswordStatus?.let { feedback ->
                        Modifier.semantics {
                            contentDescription = feedback
                            liveRegion = LiveRegionMode.Polite
                        }.testTag(validationTagFor(SemanticIds.authConfirmPassword))
                    } ?: Modifier,
                ),
            ) {
                Box(Modifier.fillMaxWidth().testTag(controlTagFor(SemanticIds.authConfirmPassword))) {
                    Box(Modifier.fillMaxWidth().testTag(visualTagFor(SemanticIds.authConfirmPassword))) {
                        OutlinedTextField(
                            value = confirmPassword,
                            onValueChange = onConfirmPasswordChange,
                            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(confirmView).focusRequester(confirmPasswordFocus)
                            .onFocusChanged { if (it.hasFocus) focused = confirmView else if (focused == confirmView) focused = null }.testTag(SemanticIds.authConfirmPassword)
                                .semantics { contentDescription = confirmPasswordLabel; if (busy) disabled() },
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(confirmPasswordLabel) },
                            supportingText = confirmPasswordStatus?.let { feedback ->
                                {
                                    Text(
                                        feedback,
                                        color = when {
                                            confirmPasswordIsError -> MaterialTheme.colorScheme.error
                                            confirmPassword == password -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.outline
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            },
                            isError = confirmPasswordIsError,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                            shape = MaterialTheme.shapes.small,
                        )
                    }
                }
            }
        }
        if (visibleError != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                visibleError,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(SemanticIds.authError),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            )
            Spacer(Modifier.height(16.dp))
        } else {
            Spacer(Modifier.height(if (registering && confirmPasswordStatus != null) 11.dp else 23.dp))
        }
        Button(
            onClick = onSubmit,
            enabled = !busy,
            colors = if (valid) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            modifier = Modifier.fillMaxWidth().testTag(SemanticIds.authSubmit)
                .then(if (busy) Modifier.semantics { disabled() } else Modifier),
        ) {
            BusyButtonLabel(busy, if (registering) localizedText("copy_da0e5f8dc9") else localizedText("copy_21f1e88275"))
        }
        if (!registering) {
            Spacer(Modifier.height(16.dp))
            TextButton(
                onClick = onToggleMode,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.authToggleMode)
                    .then(if (busy) Modifier.semantics { disabled() } else Modifier),
            ) {
                Text(localizedText("copy_22a4a2a530"))
            }
        }
    }
}

@Composable
private fun AuthHeader(registering: Boolean, enabled: Boolean, onBack: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        if (registering) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(
                    onClick = onBack,
                    enabled = enabled,
                    modifier = Modifier
                        .testTag(SemanticIds.authBack)
                        .then(if (enabled) Modifier else Modifier.semantics { disabled() }),
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_arrow_back),
                        contentDescription = localizedText("auth_back_to_login"),
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    localizedText("auth_create_title"),
                    modifier = Modifier.testTag(SemanticIds.authTitle),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, lineHeight = 29.sp),
                )
            }
        } else {
            Text(
                localizedText("auth_login_title"),
                modifier = Modifier.align(Alignment.CenterStart).testTag(SemanticIds.authTitle),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, lineHeight = 29.sp),
            )
        }
    }
}

private fun controlTagFor(semanticId: String): String = when (semanticId) {
    SemanticIds.authEmail -> SemanticIds.authEmailControl
    SemanticIds.authPassword -> SemanticIds.authPasswordControl
    else -> SemanticIds.authConfirmPasswordControl
}

private fun visualTagFor(semanticId: String): String = when (semanticId) {
    SemanticIds.authEmail -> SemanticIds.authEmailVisual
    SemanticIds.authPassword -> SemanticIds.authPasswordVisual
    else -> SemanticIds.authConfirmPasswordVisual
}

private fun validationTagFor(semanticId: String): String = when (semanticId) {
    SemanticIds.authEmail -> SemanticIds.authEmailValidation
    SemanticIds.authPassword -> SemanticIds.authPasswordValidation
    else -> SemanticIds.authConfirmPasswordValidation
}

@Composable
internal fun WorkspaceAccessScreen(
    session: Session,
    busy: Boolean,
    requestError: String?,
    onSelect: (String) -> Unit,
    onCreate: (String) -> Unit,
    onLogout: () -> Unit,
    onRetry: () -> Unit,
    onInvalidWorkspaceName: () -> Unit,
) {
    val connection = LocalSessionConnection.current
    val workspaceNameLabel = localizedText("copy_3a0522a8a9")
    val workspacesExist = session.workspaces.isNotEmpty()
    val suggestedName = if (workspacesExist) "" else {
        val loginName = session.user.email.substringBefore('@')
        normalizeWorkspaceName(localizedText("workspace_first_name", loginName)) ?: localizedText("workspace_first_name_fallback")
    }
    var editedName by rememberSaveable(session.user.email, workspacesExist) { mutableStateOf<String?>(null) }
    var nameError by remember(session.user.email, workspacesExist) { mutableStateOf(false) }
    var pendingSameName by rememberSaveable(session.user.email, workspacesExist) { mutableStateOf<String?>(null) }
    val workspaceName = editedName ?: suggestedName
    val editWorkspaceName: (String) -> Unit = { editedName = it; nameError = false }
    val normalizedName = normalizeWorkspaceName(workspaceName)
    val submitCreate = {
        if (normalizedName == null) {
            nameError = true
            onInvalidWorkspaceName()
        } else if (connection.canSubmit) {
            if (hasSameWorkspaceName(normalizedName, session.workspaces.map { it.name })) {
                pendingSameName = normalizedName
            } else {
                onCreate(normalizedName)
            }
        }
    }
    pendingSameName?.let { name ->
        FinanceAlertDialog(
            onDismissRequest = { pendingSameName = null },
            title = { Text(localizedText("workspace_create_same_name_title")) },
            text = { Text(localizedText("workspace_create_same_name_message", name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingSameName = null
                        onCreate(name)
                    },
                    enabled = connection.canSubmit,
                    modifier = Modifier.testTag("workspace.create.same-name.confirm"),
                ) { Text(localizedText("workspace_create_anyway")) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingSameName = null },
                    modifier = Modifier.testTag("workspace.create.same-name.cancel"),
                ) { Text(localizedText("copy_4d0b4688c7")) }
            },
            modifier = Modifier.testTag("workspace.create.same-name"),
        )
    }

    AuthResponsiveShell { modifier, compact, wide, viewportHeight ->
        if (compact) {
            Column(
                modifier = modifier.testTag(SemanticIds.workspaceScreen),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                WorkspaceAccountHeader(
                    session = session,
                    busy = busy,
                    modifier = Modifier.fillMaxWidth(),
                    onLogout = onLogout,
                )
                Spacer(Modifier.height(48.dp))
                if (workspacesExist) {
                    WorkspaceMembershipCard(
                        session = session,
                        busy = busy,
                        requestError = requestError,
                        workspaceName = workspaceName,
                        workspaceNameLabel = workspaceNameLabel,
                        nameError = nameError,
                        onSelect = onSelect,
                        onWorkspaceNameChange = editWorkspaceName,
                        onCreate = submitCreate,
                        onRetry = onRetry,
                        compact = true,
                        modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
                    )
                } else {
                    FirstUseWorkspaceCard(
                        workspaceName = workspaceName,
                        workspaceNameLabel = workspaceNameLabel,
                        busy = busy,
                        requestError = requestError,
                        nameError = nameError,
                        onWorkspaceNameChange = editWorkspaceName,
                        onCreate = submitCreate,
                        onRetry = onRetry,
                        compact = true,
                        modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth(),
                    )
                }
            }
        } else {
            Box(
                modifier = modifier
                    .heightIn(min = (viewportHeight - 32.dp).coerceAtLeast(0.dp))
                    .testTag(SemanticIds.workspaceScreen),
            ) {
                WorkspaceAccountHeader(
                    session = session,
                    busy = busy,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                        .widthIn(max = if (wide) 1120.dp else 720.dp)
                        .fillMaxWidth(),
                    onLogout = onLogout,
                )
                if (workspacesExist) {
                    WorkspaceMembershipCard(
                        session = session,
                        busy = busy,
                        requestError = requestError,
                        workspaceName = workspaceName,
                        workspaceNameLabel = workspaceNameLabel,
                        nameError = nameError,
                        onSelect = onSelect,
                        onWorkspaceNameChange = editWorkspaceName,
                        onCreate = submitCreate,
                        onRetry = onRetry,
                        compact = false,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = 440.dp)
                            .fillMaxWidth(),
                    )
                } else {
                    FirstUseWorkspaceCard(
                        workspaceName = workspaceName,
                        workspaceNameLabel = workspaceNameLabel,
                        busy = busy,
                        requestError = requestError,
                        nameError = nameError,
                        onWorkspaceNameChange = editWorkspaceName,
                        onCreate = submitCreate,
                        onRetry = onRetry,
                        compact = false,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = 440.dp)
                            .fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceMembershipCard(
    session: Session,
    busy: Boolean,
    requestError: String?,
    workspaceName: String,
    workspaceNameLabel: String,
    nameError: Boolean,
    onSelect: (String) -> Unit,
    onWorkspaceNameChange: (String) -> Unit,
    onCreate: () -> Unit,
    onRetry: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val connection = LocalSessionConnection.current
    AuthEntryCard(compact = compact, modifier = modifier) {
        SessionConnectionNotice()
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(localizedText("copy_b6eef2b9e2"), style = MaterialTheme.typography.headlineSmall)
            if (requestError != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        requestError,
                        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = onRetry, enabled = !busy, modifier = Modifier.testTag(SemanticIds.workspaceRetry)) {
                        Text(localizedText("copy_e2d53a6d3a"))
                    }
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.workspaceList),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                session.workspaces.forEach { workspace ->
                    OutlinedButton(
                        onClick = { onSelect(workspace.id) },
                        enabled = !busy,
                        border = financeInteractiveBorder(!busy),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(workspace.name, style = MaterialTheme.typography.titleSmall)
                            Text(workspaceRoleLabel(workspace.role), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Text(localizedText("copy_55e800686b"), style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = workspaceName,
                onValueChange = onWorkspaceNameChange,
                modifier = Modifier.testTag(SemanticIds.workspaceCreateName)
                    .accessibleTextFieldLabel(workspaceNameLabel),
                label = { Text(workspaceNameLabel) },
                enabled = !busy,
                isError = nameError,
                singleLine = true,
            )
            if (nameError) Text(localizedText("copy_b0b3a62d15"), color = MaterialTheme.colorScheme.error)
            PlatformControlAccessibility(SemanticIds.workspaceCreate, ControlAccessibilityState.Button(connection.canSubmit && !busy))
            Button(
                onClick = { if (connection.canSubmit) onCreate() },
                enabled = connection.canSubmit && !busy,
                modifier = Modifier.fillMaxWidth().testTag(SemanticIds.workspaceCreate),
            ) {
                Text(if (busy) localizedText("copy_f5fd2680d8") else localizedText("copy_d92d1b8da8"))
            }
        }
    }
}

@Composable
private fun WorkspaceAccountHeader(
    session: Session,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onLogout: () -> Unit,
) {
    val colors = FinanceTokens.forTheme(androidx.compose.foundation.isSystemInDarkTheme())
    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    localizedText("app_name"),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 18.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                Text(
                    session.user.email,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = onLogout,
                enabled = !busy,
                modifier = Modifier.testTag(SemanticIds.workspaceLogout),
            ) {
                Text(
                    localizedText("copy_094774b4a7"),
                    color = colors.foreground,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.fieldBorder.copy(alpha = 0.55f)),
        )
    }
}

@Composable
private fun FirstUseWorkspaceCard(
    workspaceName: String,
    workspaceNameLabel: String,
    busy: Boolean,
    requestError: String?,
    nameError: Boolean,
    onWorkspaceNameChange: (String) -> Unit,
    onCreate: () -> Unit,
    onRetry: () -> Unit,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val connection = LocalSessionConnection.current
    Box(modifier.testTag(SemanticIds.workspaceCreateCard)) {
        AuthEntryCard(compact = compact, modifier = Modifier.fillMaxWidth()) {
            SessionConnectionNotice()
            Text(
                localizedText("copy_55e800686b"),
                modifier = Modifier.testTag(SemanticIds.workspaceCreateTitle),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 24.sp,
                    lineHeight = 29.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = workspaceName,
                onValueChange = onWorkspaceNameChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SemanticIds.workspaceCreateName)
                    .semantics { contentDescription = workspaceNameLabel },
                enabled = !busy,
                singleLine = true,
                placeholder = { Text(workspaceNameLabel) },
                isError = nameError,
                shape = RoundedCornerShape(8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    cursorColor = MaterialTheme.colorScheme.primary,
                    errorBorderColor = MaterialTheme.colorScheme.error,
                    errorCursorColor = MaterialTheme.colorScheme.error,
                ),
            )
            if (nameError) {
                Text(
                    localizedText("copy_b0b3a62d15"),
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (requestError != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        requestError,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(
                        onClick = onRetry,
                        enabled = !busy,
                        modifier = Modifier.testTag(SemanticIds.workspaceRetry),
                    ) {
                        Text(localizedText("copy_e2d53a6d3a"))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            PlatformControlAccessibility(SemanticIds.workspaceCreate, ControlAccessibilityState.Button(connection.canSubmit && !busy))
            Button(
                onClick = { if (connection.canSubmit) onCreate() },
                enabled = connection.canSubmit && !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(SemanticIds.workspaceCreate),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(
                    if (busy) localizedText("copy_f5fd2680d8") else localizedText("copy_d92d1b8da8"),
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun SessionLoadingScreen() {
    val label = localizedText("session_loading")
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.semantics { contentDescription = label })
    }
}
