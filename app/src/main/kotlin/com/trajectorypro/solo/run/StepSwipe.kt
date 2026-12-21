package com.trajectorypro.solo.run

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** How far a drag must go to open the neighbouring step. */
private val SWIPE_DISTANCE = 96.dp

/**
 * Swipe between waiting steps and running workflows (phone pass): a drag left opens [next], a drag right opens
 * [previous], like the tabs.
 * The content follows the finger (half the distance; a fifth towards a side with no step) and springs back. A drag
 * that is mostly vertical is the form's scroll, never this. Off while [enabled] is false.
 */
internal fun Modifier.stepSwipe(
    previous: SwitchTarget?,
    next: SwitchTarget?,
    enabled: Boolean,
    onOpen: (SwitchTarget) -> Unit,
): Modifier = composed {
    if (!enabled || (previous == null && next == null)) return@composed this
    val threshold = with(LocalDensity.current) { SWIPE_DISTANCE.toPx() }
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val prev by rememberUpdatedState(previous)
    val nxt by rememberUpdatedState(next)
    val open by rememberUpdatedState(onOpen)
    var total = 0f
    this
        .pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragStart = { total = 0f },
                onDragEnd = {
                    val target = when {
                        total <= -threshold -> nxt
                        total >= threshold -> prev
                        else -> null
                    }
                    scope.launch { offset.animateTo(0f) }
                    target?.let(open)
                },
                onDragCancel = { scope.launch { offset.animateTo(0f) } },
            ) { change, dx ->
                change.consume()
                total += dx
                val towards = if (total < 0) nxt else prev
                scope.launch { offset.snapTo(total * if (towards != null) 0.5f else 0.2f) }
            }
        }
        .graphicsLayer { translationX = offset.value }
}
