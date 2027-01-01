package com.finance.tracker.presentation

import com.finance.tracker.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.BottomSheet
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.finance.tracker.core.design.GeneratedTokens.Core.Space

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdaptiveTaskDialog(
    compact: Boolean,
    title: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    PlatformModalEscapeHandler(enabled = isWebPlatform, onEscape = onDismiss)
    val sheet = if (compact) rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    ) else null
    val panel: @Composable () -> Unit = {
        Surface(
            modifier = Modifier.widthIn(min = 280.dp, max = 560.dp).fillMaxWidth().semantics { paneTitle = title },
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = AlertDialogDefaults.TonalElevation,
            content = content,
        )
    }
    val dialogInsets = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(Space.Token6)
    if (isWebPlatform) {
        // 独立 Dialog 关闭后 Compose Web 不会恢复主页面的语义树。保留原画布，使用 M3 内嵌底部弹层。
        WebRootOverlay(modal = true) {
            CompositionLocalProvider(LocalWebFormMenus provides true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.matchParentSize().background(BottomSheetDefaults.ScrimColor)
                            .focusProperties { canFocus = false }.clearAndSetSemantics { }
                            .clickable(interactionSource = null, indication = null, onClick = onDismiss),
                    )
                    val focus = remember { FocusRequester() }
                    val modal = Modifier.semantics { dialog() }.focusRequester(focus).focusGroup()
                    LaunchedEffect(sheet) {
                        sheet?.show()
                        focus.requestFocus()
                    }
                    if (sheet != null) {
                        BottomSheet(
                            modifier = Modifier.align(Alignment.TopCenter).then(modal),
                            state = sheet,
                            onDismissRequest = onDismiss,
                            // Web 默认手柄的 Tooltip 会打开独立窗口，拖动关闭后无法恢复页面语义。
                            dragHandle = null,
                            backHandlerEnabled = false,
                            tonalElevation = 0.dp,
                        ) {
                            BottomSheetDefaults.DragHandle(
                                Modifier.align(Alignment.CenterHorizontally)
                                    .size(48.dp)
                                    .clickable(
                                        role = Role.Button,
                                        onClickLabel = localizedText("copy_6c14bd7f6f"),
                                        onClick = onDismiss,
                                    )
                                    .wrapContentSize(),
                            )
                            content()
                        }
                    } else {
                        Box(dialogInsets.then(modal)) { panel() }
                    }
                }
            }
        }
    } else if (sheet != null) {
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) { content() }
    } else {
        BasicAlertDialog(
            onDismissRequest = onDismiss,
            modifier = dialogInsets,
            properties = DialogProperties(usePlatformDefaultWidth = false),
            content = panel,
        )
    }
}
