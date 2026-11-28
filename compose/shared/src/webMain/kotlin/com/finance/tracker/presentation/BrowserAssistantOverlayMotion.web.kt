@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.finance.tracker.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.js.JsAny

@Composable
internal actual fun rememberAssistantReducedMotion(): Boolean {
    var reduced by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val stop = observeReducedMotion { reduced = it }
        onDispose { stopObservingReducedMotion(stop) }
    }
    return reduced
}

private fun observeReducedMotion(onChange: (Boolean) -> Unit): JsAny = js(
    """(() => {
        const preference = window.matchMedia('(prefers-reduced-motion: reduce)');
        const update = () => onChange(preference.matches);
        preference.addEventListener('change', update);
        update();
        return () => preference.removeEventListener('change', update);
    })()""",
)

private fun stopObservingReducedMotion(subscription: JsAny): Unit = js("subscription()")
