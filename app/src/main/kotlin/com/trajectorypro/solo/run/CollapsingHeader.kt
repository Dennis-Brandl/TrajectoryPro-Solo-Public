package com.trajectorypro.solo.run

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

/**
 * A [header] over [content] that fills the rest of the height (I1: the run screen in a short window).
 *
 * - [collapsible] false: a plain column; the header always shows.
 * - [collapsible] true: the header scrolls away with the content (`enterAlways`): a drag up inside [content] first
 *   slides the header out, a drag down first brings it back, so in landscape the form gets nearly the whole height.
 * - [hidden] (only while [collapsible]): the header is fully out, e.g. while the keyboard is up in a short window.
 *
 * [resetKey] shows the header again (a new step shows its name).
 */
@Composable
internal fun CollapsingHeader(
    collapsible: Boolean,
    hidden: Boolean,
    resetKey: Any?,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    var collapsed by remember { mutableFloatStateOf(0f) }
    val headerPx = remember { FloatArray(1) }
    val enabled by rememberUpdatedState(collapsible && !hidden)
    LaunchedEffect(collapsible, resetKey) { collapsed = 0f }
    val connection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!enabled || available.y == 0f) return Offset.Zero
                val old = collapsed
                collapsed = (old - available.y).coerceIn(0f, headerPx[0])
                return Offset(0f, old - collapsed)
            }
        }
    }
    Layout(
        content = {
            Box { header() }
            Box { content() }
        },
        modifier = modifier.clipToBounds().nestedScroll(connection),
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val h = measurables[0].measure(if (constraints.hasBoundedHeight) loose.copy(maxHeight = constraints.maxHeight) else loose)
        headerPx[0] = h.height.toFloat()
        val out = when {
            !collapsible -> 0
            hidden -> h.height
            else -> collapsed.roundToInt().coerceIn(0, h.height)
        }
        val shown = h.height - out
        val total = if (constraints.hasBoundedHeight) constraints.maxHeight else shown + h.height
        val bodyHeight = (total - shown).coerceAtLeast(0)
        val c = measurables[1].measure(constraints.copy(minHeight = bodyHeight, maxHeight = bodyHeight))
        layout(constraints.maxWidth, total) {
            c.place(0, shown)
            h.place(0, -out)
        }
    }
}
