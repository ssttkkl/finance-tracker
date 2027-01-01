package com.finance.tracker.presentation

import androidx.compose.ui.window.DialogProperties

internal actual fun secondaryPageDialogProperties(
    dismissOnBackPress: Boolean,
    dismissOnClickOutside: Boolean,
): DialogProperties = DialogProperties(
    usePlatformDefaultWidth = false,
    dismissOnBackPress = dismissOnBackPress,
    dismissOnClickOutside = dismissOnClickOutside,
    // 对话框延伸至系统栏背后，避免露出主窗口的导航内容。
    decorFitsSystemWindows = false,
)
