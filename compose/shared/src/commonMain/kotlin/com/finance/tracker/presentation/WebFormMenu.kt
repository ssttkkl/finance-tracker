package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

// Web 独立弹窗关闭后不会恢复原表单的语义树。导入和草稿将选项放在同一棵树上。
internal val LocalWebFormMenus = staticCompositionLocalOf { false }

@Composable
internal fun Modifier.webFormLabel(label: String, error: String?): Modifier =
    if (LocalWebFormMenus.current) accessibleTextFieldLabel(listOfNotNull(label, error).joinToString(" ")) else this

internal class WebMenuAnchor {
    val focus = FocusRequester()
    var bounds by mutableStateOf(Rect.Zero)
        private set
    val modifier = Modifier.focusRequester(focus).onGloballyPositioned { bounds = it.boundsInRoot() }
}

@Composable
internal fun WebFormMenu(
    anchor: WebMenuAnchor, count: Int, selected: Int,
    onDismiss: () -> Unit, content: @Composable ((Int) -> Modifier) -> Unit,
) {
    val bounds = anchor.bounds
    if (bounds.isEmpty || count == 0) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    WebRootOverlay {
        val density = LocalDensity.current
        val focus = LocalFocusManager.current
        val items = remember(count) { List(count) { FocusRequester() } }
        LaunchedEffect(items) { items[selected.coerceAtLeast(0)].requestFocus() }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val dismiss by rememberUpdatedState(onDismiss)
            Box(Modifier.matchParentSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type != PointerEventType.Press) continue
                        event.changes.forEach { it.consume() }
                        dismiss()
                        break
                    }
                }
            })
            val above = with(density) { bounds.top.toDp() }
            val below = maxHeight - with(density) { bounds.bottom.toDp() }
            val upwards = above > below
            val available = maxOf(above, below)
            Surface(
                modifier = Modifier.align(if (upwards) Alignment.BottomStart else Alignment.TopStart)
                    .offset(x = with(density) { bounds.left.toDp() }, y = if (upwards) above - maxHeight else maxHeight - below)
                    .width(with(density) { bounds.width.toDp() })
                    .heightIn(max = (available - 8.dp).coerceAtLeast(0.dp))
                    .testTag("choice-overlay-menu"),
                shape = MenuDefaults.shape,
                color = MenuDefaults.containerColor,
                tonalElevation = MenuDefaults.TonalElevation,
                shadowElevation = MenuDefaults.ShadowElevation,
            ) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                    content { index ->
                        Modifier.focusRequester(items[index]).onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionDown -> items[(index + 1) % count].requestFocus()
                                Key.DirectionUp -> items[(index + count - 1) % count].requestFocus()
                                Key.Tab -> {
                                    onDismiss()
                                    focus.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                                }
                                else -> return@onPreviewKeyEvent false
                            }
                            true
                        }
                    }
                }
            }
        }
    }
}
