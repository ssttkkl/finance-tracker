package com.finance.tracker.presentation

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.LocalFinanceColorRoles
import com.finance.tracker.core.design.GeneratedTokens.Core.Space
import kotlin.math.roundToInt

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
    onDismiss: () -> Unit, minWidth: Dp = 0.dp, content: @Composable ((Int) -> Modifier) -> Unit,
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
        var focusedIndex by remember(items) { mutableIntStateOf(-1) }
        val focusBorder = Modifier.border(2.dp, LocalFinanceColorRoles.current.focus, MaterialTheme.shapes.extraSmall)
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
            val available = maxOf(above, below)
            val width = maxOf(with(density) { bounds.width.toDp() }, minWidth).coerceAtMost(maxWidth)
            val margin = with(density) { Space.Token2.roundToPx() }
            Surface(
                modifier = Modifier.align(Alignment { size, space, _ ->
                    val left = bounds.left.roundToInt().coerceIn(0, space.width - size.width)
                    val down = bounds.bottom.roundToInt()
                    val fitsBelow = down + size.height + margin <= space.height
                    val top = if (fitsBelow || below >= above) down else bounds.top.roundToInt() - size.height
                    IntOffset(left, top)
                })
                    .width(width)
                    .heightIn(max = (available - Space.Token2).coerceAtLeast(0.dp))
                    .testTag("choice-overlay-menu"),
                shape = MenuDefaults.shape,
                color = MenuDefaults.containerColor,
                tonalElevation = MenuDefaults.TonalElevation,
                shadowElevation = MenuDefaults.ShadowElevation,
            ) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = Space.Token2)) {
                    content { index ->
                        Modifier.focusRequester(items[index])
                            .onFocusChanged { if (it.isFocused) focusedIndex = index }
                            .then(if (focusedIndex == index) focusBorder else Modifier)
                            .onPreviewKeyEvent { event ->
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
