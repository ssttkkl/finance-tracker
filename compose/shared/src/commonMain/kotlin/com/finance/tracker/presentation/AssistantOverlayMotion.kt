package com.finance.tracker.presentation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.TransformOrigin

@Composable
internal fun rememberAssistantOverlayTransition(
    open: Boolean,
    onClosed: () -> Unit,
): MutableTransitionState<Boolean> {
    val state = remember { MutableTransitionState(false) }
    val closed = rememberUpdatedState(onClosed)
    SideEffect { state.targetState = open }
    LaunchedEffect(open, state.isIdle, state.currentState) {
        if (!open && state.isIdle && !state.currentState) closed.value()
    }
    return state
}

@Composable
internal fun assistantOverlayEnter(origin: TransformOrigin, reducedMotion: Boolean): EnterTransition {
    if (reducedMotion) return EnterTransition.None
    val motion = MaterialTheme.motionScheme
    return fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.94f, transformOrigin = origin)
}

@Composable
internal fun assistantOverlayExit(origin: TransformOrigin, reducedMotion: Boolean): ExitTransition {
    if (reducedMotion) return ExitTransition.None
    val motion = MaterialTheme.motionScheme
    return fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.94f, transformOrigin = origin)
}

@Composable
internal expect fun rememberAssistantReducedMotion(): Boolean
