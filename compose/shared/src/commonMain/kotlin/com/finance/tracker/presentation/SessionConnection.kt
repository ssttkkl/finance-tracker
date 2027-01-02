package com.finance.tracker.presentation

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** UI qualification derived from the published session; role permissions remain with each task. */
internal data class SessionConnection(
    val checking: Boolean = false,
    val ready: Boolean = true,
    val error: String? = null,
    val reconnect: () -> Unit = {},
) {
    val canSubmit: Boolean get() = ready && !checking
}

internal val LocalSessionConnection = staticCompositionLocalOf { SessionConnection() }

internal fun sessionConnectionNoticeTone(checking: Boolean): NoticeTone =
    if (checking) NoticeTone.INFO else NoticeTone.WARNING

internal fun sessionConnectionNoticeMessageKey(checking: Boolean): String =
    if (checking) "session_checking" else "session_connection_unavailable"

@Composable
internal fun SessionConnectionNotice(modifier: Modifier = Modifier) {
    val connection = LocalSessionConnection.current
    if (connection.canSubmit) return
    FinanceNoticeBanner(
        message = localizedText(sessionConnectionNoticeMessageKey(connection.checking)),
        tone = sessionConnectionNoticeTone(connection.checking),
        modifier = modifier.testTag("session.connection"),
        secondaryMessage = connection.error,
        compact = true,
        liveRegion = true,
        action = if (connection.error != null) ({
            TextButton(
                onClick = { if (!connection.checking) connection.reconnect() },
                enabled = !connection.checking,
                modifier = Modifier.testTag("session.reconnect"),
            ) { Text(localizedText("session_reconnect")) }
        }) else null,
    )
}
