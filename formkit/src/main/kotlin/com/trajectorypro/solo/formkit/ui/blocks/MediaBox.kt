package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.trajectorypro.solo.formkit.model.CellAlign
import com.trajectorypro.solo.formkit.ui.BlockSizing
import kotlin.math.roundToInt

/** `a/b` (or a bare number) as width over height; `null` when it is not a positive ratio. */
internal fun parseAspectRatio(text: String?): Float? {
    if (text == null) return null
    val parts = text.split('/').map { it.trim().toFloatOrNull() }
    val ratio = when (parts.size) {
        1 -> parts[0]
        2 -> {
            val (w, h) = parts
            if (w != null && h != null && h > 0f) w / h else null
        }
        else -> null
    }
    return ratio?.takeIf { it > 0f && it.isFinite() }
}

/**
 * The box a picture or video is drawn in: [scalePercent] of the cell's width (capped by the block's
 * own max width first), [aspect] tall (`null` = the content decides), placed in the cell by [align].
 * A scale above 100 overflows the cell to the right of the aligned edge. [minHeight] raises an [aspect] box's height
 * (the content is then letterboxed by itself).
 */
@Composable
internal fun MediaBox(
    aspect: Float?,
    scalePercent: Int,
    align: CellAlign?,
    sizing: BlockSizing,
    modifier: Modifier = Modifier,
    minHeight: Dp? = null,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val cell = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val capped = sizing.maxWidth?.roundToPx()?.let { minOf(cell, it) } ?: cell
        val width = (capped * scalePercent / 100f).roundToInt().coerceAtLeast(0)
        val box = if (aspect != null) {
            Constraints.fixed(width, maxOf((width / aspect).roundToInt(), minHeight?.roundToPx() ?: 0))
        } else {
            Constraints(minWidth = width, maxWidth = width)
        }
        val placeable = measurables.single().measure(box)
        layout(cell, placeable.height) {
            val x = when (align) {
                CellAlign.CENTER -> (cell - width) / 2
                CellAlign.END -> cell - width
                CellAlign.START, null -> 0
            }
            placeable.place(x, 0)
        }
    }
}
