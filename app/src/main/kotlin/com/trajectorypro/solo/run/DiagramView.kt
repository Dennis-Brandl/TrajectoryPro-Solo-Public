package com.trajectorypro.solo.run

import androidx.activity.compose.BackHandler
import kotlin.math.max
import com.trajectorypro.solo.engine.core.BPMN
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.trajectorypro.solo.engine.core.DiagramNode
import com.trajectorypro.solo.engine.core.IDLE_STATE
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.WorkflowDiagram
import kotlin.math.abs
import kotlin.math.min

// The diagram's units are Designer canvas pixels, drawn 1:1 as dp before the fit-to-screen scale. Geometry, shapes and
// line routing are Mission Pilot's (MissionPilot/src/screens/workflows/WorkflowGraph.tsx, itself the Runtime's and
// Designer's): every step sits in its editor slot, and lines run vertically and horizontally between the slots'
// connection points (bottom centre to top centre; left to right in BPMN).
private const val RECT_W = 120f
private const val RECT_H = 50f
/** Rect steps are drawn 15 % narrower than their slot so side-by-side steps get a gutter (Pilot). */
private const val RECT_DRAW_W = 102f
private const val GATEWAY = 60f
private const val CIRCLE = 30f
private const val PADDING = 40f
private const val LABEL_ROOM = 18f
private const val MAX_ZOOM = 4f

// Pilot's routing constants.
private const val ROUTE_OFFSET = 5f
private const val ROUTE_TURN = 20f
private const val ROUTE_NODE_CLEARANCE_V = 30f
private const val ROUTE_NODE_CLEARANCE_H = 50f

internal enum class NodeShape { RECT, DIAMOND, GATE, CIRCLE, TRAPEZOID }

internal fun shapeOf(type: String): NodeShape = when (type) {
    "START", "END" -> NodeShape.CIRCLE
    "CATCH", "RETURN" -> NodeShape.TRAPEZOID
    "GATE" -> NodeShape.GATE
    "SELECT 1", "WAIT ANY", "WAIT ALL", "PARALLEL" -> NodeShape.DIAMOND
    else -> NodeShape.RECT
}

/** A node's editor slot in diagram units ([x], [y] its top-left); [drawnW] is the width actually drawn. */
internal data class NodeBox(val node: DiagramNode, val x: Float, val y: Float, val w: Float, val h: Float, val shape: NodeShape) {
    val cx get() = x + w / 2
    val cy get() = y + h / 2
    val drawnW get() = if (shape == NodeShape.RECT) RECT_DRAW_W else w
}

private fun slotOf(shape: NodeShape): Pair<Float, Float> = when (shape) {
    NodeShape.CIRCLE, NodeShape.TRAPEZOID -> CIRCLE to CIRCLE
    NodeShape.DIAMOND, NodeShape.GATE -> GATEWAY to GATEWAY
    NodeShape.RECT -> RECT_W to RECT_H
}

/** Every step in its editor slot; a step without a position takes Pilot's fallback grid place (5 across). */
internal fun layoutDiagram(d: WorkflowDiagram): List<NodeBox> = d.nodes.mapIndexed { i, n ->
    val shape = shapeOf(n.type)
    val (w, h) = slotOf(shape)
    val x = n.x?.toFloat() ?: (100f + (i % 5) * 200f)
    val y = n.y?.toFloat() ?: (100f + (i / 5) * 150f)
    NodeBox(n, x, y, w, h, shape)
}

/** Where a line leaves [b]: bottom centre (YES_NO's `yes` at 40, `no` at 80 across), the right side in BPMN. */
internal fun sourceHandle(b: NodeBox, handle: String?, bpmn: Boolean): Offset = when {
    bpmn -> Offset(b.cx + b.drawnW / 2, b.cy)
    b.node.type == "YES_NO" && handle == "yes" -> Offset(b.x + 40f, b.y + b.h)
    b.node.type == "YES_NO" && handle == "no" -> Offset(b.x + 80f, b.y + b.h)
    else -> Offset(b.cx, b.y + b.h)
}

/** Where a line enters [b]: top centre, the left side in BPMN. */
internal fun targetHandle(b: NodeBox, bpmn: Boolean): Offset =
    if (bpmn) Offset(b.cx - b.drawnW / 2, b.cy) else Offset(b.cx, b.y)

/**
 * Pilot's `calculatePathPoints`, verbatim: the corner points of the line from [src] to [tgt], only vertical and
 * horizontal runs. Top-down ([vertical]): a line going up loops round the right; otherwise it turns at the midpoint
 * (moved by Designer's first waypoint [wp]) or, when the ends line up, just below the source. BPMN mirrors it.
 */
internal fun routePoints(src: Offset, tgt: Offset, vertical: Boolean, wp: Offset): List<Offset> {
    val points = mutableListOf(src)
    if (vertical) {
        if (tgt.y < src.y) {
            val routeX = max(src.x, tgt.x) + ROUTE_NODE_CLEARANCE_H + wp.x
            points += Offset(src.x, src.y + ROUTE_TURN)
            points += Offset(routeX, src.y + ROUTE_TURN)
            points += Offset(routeX, tgt.y - ROUTE_TURN)
            points += Offset(tgt.x, tgt.y - ROUTE_TURN)
        } else if (abs(tgt.y - src.y) > 5f && abs(tgt.x - src.x) > 5f) {
            val midY = (src.y + tgt.y) / 2 + wp.y
            points += Offset(src.x, midY)
            points += Offset(tgt.x, midY)
        } else {
            val nearY = src.y + ROUTE_OFFSET
            points += Offset(src.x, nearY)
            points += Offset(tgt.x, nearY)
        }
    } else {
        if (tgt.x < src.x) {
            val routeY = max(src.y, tgt.y) + ROUTE_NODE_CLEARANCE_V + wp.y
            points += Offset(src.x + ROUTE_TURN, src.y)
            points += Offset(src.x + ROUTE_TURN, routeY)
            points += Offset(tgt.x - ROUTE_TURN, routeY)
            points += Offset(tgt.x - ROUTE_TURN, tgt.y)
        } else if (abs(tgt.x - src.x) > 5f && abs(tgt.y - src.y) > 5f) {
            val midX = (src.x + tgt.x) / 2 + wp.x
            points += Offset(midX, src.y)
            points += Offset(midX, tgt.y)
        } else {
            val nearX = src.x + ROUTE_OFFSET
            points += Offset(nearX, src.y)
            points += Offset(nearX, tgt.y)
        }
    }
    points += tgt
    return points
}

/** Every line of [d] as its corner points (diagram units). */
internal fun routeDiagram(d: WorkflowDiagram, boxes: List<NodeBox>): List<List<Offset>> {
    val byOid = boxes.associateBy { it.node.stepOid }
    val bpmn = d.notation == BPMN
    return d.edges.mapNotNull { e ->
        val a = byOid[e.from] ?: return@mapNotNull null
        val b = byOid[e.to] ?: return@mapNotNull null
        val wp = e.waypoints.firstOrNull()?.let { Offset(it.x.toFloat(), it.y.toFloat()) } ?: Offset.Zero
        routePoints(sourceHandle(a, e.sourceHandle, bpmn), targetHandle(b, bpmn), !bpmn, wp)
    }
}

/**
 * The workflow diagram over the step screen (phone pass): Designer's layout, the current step marked. Pinch to zoom;
 * zoomed in, one finger pans. Not zoomed in, a swipe up returns to the step, as do the handle, the close button and Back.
 */
@Composable
internal fun DiagramScreen(vm: RunViewModel, stepRowId: String?, runtimeLabel: String, onClose: () -> Unit) {
    // No step row: the run's diagram, opened from a waiting or working run. No step is "here"; the active ones stand out.
    val ofRun = stepRowId == null
    val closeLabel = if (ofRun) RunCopy.DIAGRAM_CLOSE_RUN else RunCopy.DIAGRAM_CLOSE
    val load by remember(vm, stepRowId) { if (stepRowId == null) vm.runDiagram() else vm.diagram(stepRowId) }
        .collectAsStateWithLifecycle(DiagramLoad.Loading)
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize().testTag("diagram"), color = MaterialTheme.colorScheme.surface) {
        // In the app the shell has already used up the system-bar insets; anywhere else this keeps clear of the bars.
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val name = (load as? DiagramLoad.Loaded)?.diagram?.name
                Text(
                    RunCopy.diagramTitle(runtimeLabel, name),
                    Modifier.weight(1f).testTag("diagram-title"),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = onClose, modifier = Modifier.testTag("diagram-close")) {
                    Icon(Icons.Default.Close, contentDescription = closeLabel)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when (val l = load) {
                    DiagramLoad.Loading -> Text(RunCopy.WHERE_LOADING, Modifier.testTag("diagram-loading"))
                    DiagramLoad.Unavailable -> Text(RunCopy.DIAGRAM_FAILED, Modifier.testTag("diagram-failed"))
                    is DiagramLoad.Loaded -> DiagramCanvas(l.diagram, onClose, Modifier.fillMaxSize(), markActive = ofRun)
                }
            }
            // The handle: a swipe up (or a tap) here always returns, zoomed in or not.
            Box(
                Modifier.fillMaxWidth().height(48.dp).testTag("diagram-handle")
                    .clickable(onClickLabel = closeLabel, onClick = onClose)
                    .pointerInput(Unit) { swipeUpToClose(onClose, threshold = 32.dp.toPx()) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(width = 32.dp, height = 4.dp).background(MaterialTheme.colorScheme.outline, RoundedCornerShape(2.dp)))
                    Text(if (ofRun) RunCopy.DIAGRAM_HINT_RUN else RunCopy.DIAGRAM_HINT, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** A one-finger swipe up of at least [threshold] px calls [onClose]. */
private suspend fun PointerInputScope.swipeUpToClose(onClose: () -> Unit, threshold: Float) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var dy = 0f
        do {
            val event = awaitPointerEvent()
            dy += event.calculatePan().y
        } while (event.changes.any { it.pressed })
        if (dy <= -threshold) onClose()
    }
}

@Composable
private fun DiagramCanvas(d: WorkflowDiagram, onClose: () -> Unit, modifier: Modifier, markActive: Boolean) {
    val boxes = remember(d) { layoutDiagram(d) }
    val routes = remember(d, boxes) { routeDiagram(d, boxes) }
    // Pilot's view box (each slot plus room for a name under it), widened to any line that loops outside it.
    val corners = routes.flatten()
    val left = min(boxes.minOfOrNull { it.x } ?: 0f, corners.minOfOrNull { it.x } ?: Float.MAX_VALUE) - PADDING
    val top = min(boxes.minOfOrNull { it.y } ?: 0f, corners.minOfOrNull { it.y } ?: Float.MAX_VALUE) - PADDING
    val width = max(boxes.maxOfOrNull { it.x + it.w } ?: 0f, corners.maxOfOrNull { it.x } ?: 0f) + PADDING - left
    val height = max(boxes.maxOfOrNull { it.y + it.h + LABEL_ROOM } ?: 0f, corners.maxOfOrNull { it.y } ?: 0f) + PADDING - top
    val density = LocalDensity.current.density
    val closeDiagram by rememberUpdatedState(onClose)
    BoxWithConstraints(modifier.clipToBounds()) {
        val viewW = constraints.maxWidth.toFloat()
        val viewH = constraints.maxHeight.toFloat()
        // Fit the whole diagram (never larger than 1:1); the user's zoom multiplies it.
        val fit = min(min(viewW / (width * density), viewH / (height * density)), 1f).coerceAtLeast(0.05f)
        var zoom by remember(d) { mutableFloatStateOf(1f) }
        var pan by remember(d) { mutableStateOf(Offset.Zero) }
        val centred = Offset((viewW - width * density * fit) / 2, (viewH - height * density * fit) / 2)
        val swipe = with(LocalDensity.current) { 96.dp.toPx() }
        Box(
            Modifier
                .fillMaxSize()
                .testTag("diagram-canvas")
                .pointerInput(d, fit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var multi = false
                        var dy = 0f
                        do {
                            val event = awaitPointerEvent()
                            val fingers = event.changes.count { it.pressed }
                            if (fingers >= 2) {
                                multi = true
                                val c = event.calculateCentroid()
                                val old = zoom
                                zoom = (zoom * event.calculateZoom()).coerceIn(1f, MAX_ZOOM)
                                // Keep the point under the fingers in place while zooming.
                                val origin = centred + pan
                                pan = c - (c - origin) * (zoom / old) - centred + event.calculatePan()
                                event.changes.forEach { it.consume() }
                            } else if (fingers == 1) {
                                val p = event.calculatePan()
                                if (zoom > 1.01f) {
                                    pan += p
                                    event.changes.forEach { it.consume() }
                                } else {
                                    dy += p.y
                                }
                            }
                        } while (event.changes.any { it.pressed })
                        if (zoom <= 1.01f) pan = Offset.Zero
                        if (!multi && zoom <= 1.01f && dy <= -swipe) closeDiagram()
                    }
                },
        ) {
            val outline = MaterialTheme.colorScheme.outline
            Box(
                Modifier
                    .wrapContentSize(Alignment.TopStart, unbounded = true)
                    .size(width.dp, height.dp)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = fit * zoom
                        scaleY = fit * zoom
                        translationX = centred.x + pan.x
                        translationY = centred.y + pan.y
                    },
            ) {
                Canvas(Modifier.size(width.dp, height.dp)) {
                    val px = this.density
                    fun pt(o: Offset) = Offset((o.x - left) * px, (o.y - top) * px)
                    for (points in routes) {
                        val path = Path()
                        points.forEachIndexed { k, o -> val q = pt(o); if (k == 0) path.moveTo(q.x, q.y) else path.lineTo(q.x, q.y) }
                        drawPath(path, outline, style = Stroke(width = 2f * px))
                        // A small arrowhead along the last run, into the target's connection point.
                        val end = pt(points.last())
                        val from = points.dropLast(1).map(::pt).lastOrNull { it != end } ?: continue
                        val v = end - from
                        val dir = v / v.getDistance()
                        val back = end - dir * (7f * px)
                        val side = Offset(-dir.y, dir.x) * (4f * px)
                        // Not `apply { close() }`: inside this lambda a bare close() is the diagram's own close callback.
                        val head = Path()
                        head.moveTo(end.x, end.y)
                        head.lineTo(back.x + side.x, back.y + side.y)
                        head.lineTo(back.x - side.x, back.y - side.y)
                        head.close()
                        drawPath(head, outline)
                    }
                }
                for (b in boxes) DiagramNodeBox(b, b.x - left, b.y - top, markActive)
            }
        }
    }
}

/** A step still in play: it has a row that has not ended (not idle, completed, cancelled, errored or aborted). */
internal fun isActiveState(state: String): Boolean =
    state != IDLE_STATE && state != StepState.COMPLETED && state != StepState.CANCELLED &&
        state != StepState.ERRORED && state != StepState.ABORTED

/**
 * One step. [markActive] (the run's diagram, no step on screen): every active step is drawn as the current step is
 * on a form's diagram, with its state word where `You are here` goes.
 */
@Composable
private fun DiagramNodeBox(b: NodeBox, x: Float, y: Float, markActive: Boolean) {
    val n = b.node
    val c = MaterialTheme.colorScheme
    val marked = n.current || (markActive && isActiveState(n.state))
    val (fill, text, border) = when {
        marked -> Triple(c.primaryContainer, c.onPrimaryContainer, c.primary)
        n.state == StepState.COMPLETED -> Triple(c.secondaryContainer, c.onSecondaryContainer, c.outline)
        n.state == StepState.ERRORED || n.state == StepState.ABORTED -> Triple(c.errorContainer, c.onErrorContainer, c.error)
        n.state == IDLE_STATE || n.state == StepState.CANCELLED -> Triple(c.surface, c.onSurface, c.outline)
        else -> Triple(c.tertiaryContainer, c.onTertiaryContainer, c.tertiary)
    }
    val rect = b.shape == NodeShape.RECT
    val shape: Shape = when (b.shape) {
        NodeShape.RECT -> RoundedCornerShape(4.dp)
        NodeShape.CIRCLE -> CircleShape
        NodeShape.DIAMOND, NodeShape.GATE -> DiamondShape
        NodeShape.TRAPEZOID -> if (n.type == "CATCH") CatchShape else ReturnShape
    }
    // Every state is spoken; on screen the colour carries it, with a check on done steps and words on the current one.
    val word = if (n.current) RunCopy.YOU_ARE_HERE else stepStateWord(n.state)
    val name = if (n.state == StepState.COMPLETED) "✓ ${n.name}" else n.name
    // The drawn shape, centred in its slot (a rect is narrower than its slot).
    Box(
        Modifier
            .offset((x + (b.w - b.drawnW) / 2).dp, y.dp)
            .size(b.drawnW.dp, b.h.dp)
            .background(fill, shape)
            .border(if (marked) 3.dp else 1.dp, border, shape)
            .padding(horizontal = if (rect) 4.dp else 0.dp, vertical = 2.dp)
            .testTag("diagram-node:${n.stepOid}")
            .semantics(mergeDescendants = true) {
                contentDescription = n.name
                stateDescription = word
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            rect -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    name, color = text, fontSize = 10.sp, lineHeight = 12.sp,
                    maxLines = if (marked) 1 else 3, overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center, fontWeight = if (marked) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.width((b.drawnW - 8).dp),
                )
                if (marked) {
                    // The box is narrow: the longest state word has a short form here (the full one is still spoken).
                    val shown = if (n.state == StepState.WAITING_PROPERTIES && !n.current) RunCopy.DIAGRAM_READING else word
                    Text(shown, color = text, fontSize = 8.sp, lineHeight = 10.sp, maxLines = 1, softWrap = false)
                }
            }
            b.shape == NodeShape.GATE -> Text("GATE", color = text, fontSize = 8.sp, lineHeight = 10.sp, maxLines = 1)
        }
    }
    // Shapes too small for a name carry it underneath (Pilot); a GATE has none. An active step of the run's diagram
    // carries its state word there too (a GATE: only the word); the node itself already speaks it.
    val named = b.shape != NodeShape.GATE
    val worded = marked && !n.current
    if (!rect && (named || worded)) {
        // On a plate of the page colour, so the line leaving the shape's bottom does not run through the words.
        Column(
            Modifier.offset((x + b.w / 2 - LABEL_W / 2).dp, (y + b.h + 2f).dp).width(LABEL_W.dp).clearAndSetSemantics { },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val plate = Modifier.background(c.surface, RoundedCornerShape(2.dp)).padding(horizontal = 2.dp)
            if (named) {
                Text(
                    name, color = c.onSurfaceVariant, fontSize = 10.sp, lineHeight = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    fontWeight = if (marked) FontWeight.Bold else FontWeight.Normal,
                    modifier = plate,
                )
            }
        }
        if (worded) {
            // Its own tagged box (the plate above hides its words from the screen reader, tags included).
            Box(
                Modifier.offset((x + b.w / 2 - LABEL_W / 2).dp, (y + b.h + (if (named) 15f else 2f)).dp).width(LABEL_W.dp)
                    .clearAndSetSemantics { testTag = "diagram-state:${n.stepOid}" },
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    word, color = c.primary, fontSize = 8.sp, lineHeight = 10.sp, maxLines = 1,
                    textAlign = TextAlign.Center, fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(c.surface, RoundedCornerShape(2.dp)).padding(horizontal = 2.dp),
                )
            }
        }
    }
}

private const val LABEL_W = 120f

/** A diamond filling its box (SELECT 1, WAIT ANY, WAIT ALL, PARALLEL, GATE). */
private val DiamondShape = GenericShape { size, _ ->
    moveTo(size.width / 2, 0f); lineTo(size.width, size.height / 2); lineTo(size.width / 2, size.height); lineTo(0f, size.height / 2); close()
}

/** Pilot's CATCH trapezoid (wide at the top) and RETURN (wide at the bottom), in a 30 x 30 slot. */
private val CatchShape = GenericShape { size, _ ->
    val u = size.width / 30f
    moveTo(0f, 0f); lineTo(30 * u, 0f); lineTo(23 * u, size.height); lineTo(7 * u, size.height); close()
}
private val ReturnShape = GenericShape { size, _ ->
    val u = size.width / 30f
    moveTo(7 * u, 0f); lineTo(23 * u, 0f); lineTo(30 * u, size.height); lineTo(0f, size.height); close()
}
