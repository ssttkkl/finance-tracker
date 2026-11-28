package com.finance.tracker.presentation

import androidx.compose.ui.geometry.Rect

internal sealed interface AssistantHistoryDialog {
    val id: String
    val restoreFocus: (() -> Boolean)?
    data class Rename(override val id: String, override val restoreFocus: (() -> Boolean)?) : AssistantHistoryDialog
    data class Files(override val id: String, override val restoreFocus: (() -> Boolean)?) : AssistantHistoryDialog
    data class Delete(override val id: String, override val restoreFocus: (() -> Boolean)?) : AssistantHistoryDialog
}

internal data class AssistantHistoryMenuTarget(
    val id: String,
    val anchor: Rect,
    val fromSidebar: Boolean,
    val restoreFocus: () -> Boolean,
)
