package com.finance.tracker.presentation

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

@Composable
@Suppress("DEPRECATION")
internal actual fun Modifier.assistantComposerKeyboardPadding(): Modifier {
    val context = LocalContext.current
    val window = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>().firstOrNull()?.window
    DisposableEffect(window) {
        if (window == null) return@DisposableEffect onDispose { }
        val previous = window.attributes.softInputMode
        window.attributes = window.attributes.apply {
            softInputMode = (previous and LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        onDispose { window.attributes = window.attributes.apply { softInputMode = previous } }
    }
    return imePadding()
}
