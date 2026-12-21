package com.trajectorypro.solo.run

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp

/** How far the form must be pulled down past its top to open the diagram. */
private val PULL_DISTANCE = 96.dp

/**
 * Pull down to see the diagram (phone pass): a drag down that the form cannot scroll (it is at its top) is counted
 * here instead; let go past [PULL_DISTANCE] and [onOpen] runs. Dragging back up first takes the pull back. A drag
 * that first scrolls the form back to its top stays a scroll: the pull starts with the form already at its top.
 */
internal class PullToDiagram(private val threshold: Float, private val open: () -> Unit) {
    var pulled by mutableFloatStateOf(0f)
        private set
    val armed get() = pulled >= threshold

    /** A drag of [dy] px on a body that does not scroll: down adds to the pull, up takes it back. */
    fun drag(dy: Float) { pulled = (pulled + dy).coerceAtLeast(0f) }

    /** Give the pull up without opening (the screen under the finger changed). */
    fun cancel() { pulled = 0f; scrolledBack = false }

    /** This drag first scrolled the list back to its top: it is a scroll to the end, never a pull. */
    private var scrolledBack = false

    /** The finger left: open when pulled far enough; the pull is over either way. */
    fun release() {
        val go = armed
        pulled = 0f
        if (go) open()
    }

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (pulled > 0f && available.y < 0f) {
                val back = maxOf(available.y, -pulled)
                pulled += back
                return Offset(0f, back)
            }
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && consumed.y > 0f && pulled <= 0f) scrolledBack = true
            if (source == NestedScrollSource.UserInput && available.y > 0f && !scrolledBack) {
                pulled += available.y
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            scrolledBack = false // the drag is over
            if (pulled <= 0f) return Velocity.Zero
            val go = armed
            pulled = 0f
            if (go) open()
            return available // the pull ends here; the form does not fling
        }
    }
}

@Composable
internal fun rememberPullToDiagram(onOpen: () -> Unit): PullToDiagram {
    val threshold = with(LocalDensity.current) { PULL_DISTANCE.toPx() }
    val open by rememberUpdatedState(onOpen)
    return remember(threshold) { PullToDiagram(threshold) { open() } }
}

/** Pull down to see the diagram on a body that does not scroll (`Working…`, `Waiting for …`). */
@Composable
internal fun Modifier.pullToDiagramDrag(pull: PullToDiagram): Modifier = draggable(
    state = rememberDraggableState { pull.drag(it) },
    orientation = Orientation.Vertical,
    onDragStopped = { pull.release() },
)

/** The line at the top of the form while it is pulled. */
@Composable
internal fun PullToDiagramHint(pull: PullToDiagram) {
    if (pull.pulled <= 0f) return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth().testTag("diagram-pull")) {
        Text(
            if (pull.armed) RunCopy.DIAGRAM_RELEASE else RunCopy.DIAGRAM_PULL,
            Modifier.padding(8.dp),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
