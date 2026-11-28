@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.presentation

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.js.JsAny

@Composable
internal actual fun Modifier.assistantComposerKeyboardPadding(): Modifier {
    var coveredBottom by remember { mutableDoubleStateOf(0.0) }
    DisposableEffect(Unit) {
        val subscription = observeVisibleBottom { coveredBottom = it }
        onDispose { stopObservingVisibleBottom(subscription) }
    }
    return padding(bottom = coveredBottom.dp)
}

// A mobile browser can shrink only the visual viewport when the keyboard opens.
private fun observeVisibleBottom(onChange: (Double) -> Unit): JsAny = js(
    """(() => {
        const viewport = window.visualViewport;
        if (!viewport) return () => {};
        const update = () => onChange(viewport.scale === 1
            ? Math.max(0, window.innerHeight - viewport.height - viewport.offsetTop)
            : 0);
        viewport.addEventListener('resize', update);
        viewport.addEventListener('scroll', update);
        window.addEventListener('resize', update);
        update();
        return () => {
            viewport.removeEventListener('resize', update);
            viewport.removeEventListener('scroll', update);
            window.removeEventListener('resize', update);
        };
    })()""",
)

private fun stopObservingVisibleBottom(subscription: JsAny): Unit = js("subscription()")
