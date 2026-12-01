package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.layout.Cell
import com.trajectorypro.solo.formkit.layout.GRID_COLUMNS
import com.trajectorypro.solo.formkit.layout.RowPlan
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.cellWidth
import com.trajectorypro.solo.formkit.layout.widenCells
import com.trajectorypro.solo.formkit.media.youtubeEmbedUrl
import com.trajectorypro.solo.formkit.layout.resolveSize
import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.ButtonBlock
import com.trajectorypro.solo.formkit.model.CellAlign
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.HeaderBlock
import com.trajectorypro.solo.formkit.model.MaxWidth
import com.trajectorypro.solo.formkit.model.MinHeight
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.model.VideoBlock
import com.trajectorypro.solo.formkit.ui.blocks.BlockView
import com.trajectorypro.solo.formkit.ui.blocks.YOUTUBE_MIN_SIZE
import kotlin.math.roundToInt
import com.trajectorypro.solo.formkit.model.FontWeight as AuthoredWeight

/**
 * A block's own size limits (spec L.5a), for the block's content, not its cell. Each block view
 * applies them to its root element; a text area (Task 9) grows to fill [minHeight].
 */
@Immutable
data class BlockSizing(val minHeight: Dp? = null, val maxWidth: Dp? = null) {
    companion object {
        val None = BlockSizing()
    }
}

/** 1 rem as dp for block size limits: 16 dp, like every other length (spec P.2). */
private const val REM_DP = 16f

/**
 * One row of the 12-column grid (spec L.5) as a custom layout. Cells come placed from
 * `planDocument` (line, first column, span); here they get their widths
 * `span x colWidth + (span - 1) x gap`, lines are `gap` apart and as tall as their tallest cell,
 * and `layout.align` places a cell in its line (`start`, `center`, `end`; none = start).
 *
 * Each cell is a `block:<id>` node exactly as wide as its cell; [cellContent] draws the block
 * inside it (default: the block dispatch).
 */
@Composable
fun RowGrid(
    plan: RowPlan,
    modifier: Modifier = Modifier,
    cellContent: @Composable (Cell) -> Unit = { DefaultCell(it) },
) {
    val cells = plan.cells
    val gapDp = plan.gap.dp()
    // D12: which cells hold a YouTube player (widened when their cell is under YouTube's minimum width).
    val youtube = remember(cells) { cells.filter { (it.block as? VideoBlock)?.let { v -> youtubeEmbedUrl(v.src) != null } == true }.map { it.block.id }.toSet() }
    Layout(
        content = {
            for (cell in cells) {
                key(cell.block.id) {
                    Box(Modifier.testTag(FormTags.block(cell.block.id))) { cellContent(cell) }
                }
            }
        },
        modifier = modifier.testTag(FormTags.row(plan.id)),
    ) { measurables, constraints ->
        val rowWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        if (cells.isEmpty()) return@Layout layout(rowWidth, 0) {}
        val gap = gapDp.toPx()
        val colWidth = (rowWidth - (GRID_COLUMNS - 1) * gap) / GRID_COLUMNS
        val minYouTube = YOUTUBE_MIN_SIZE.toPx()
        val placed = widenCells(cells) { c -> c.block.id in youtube && cellWidth(rowWidth.toFloat(), gap, c.span) < minYouTube }
        val xs = IntArray(placed.size)
        val placeables = measurables.mapIndexed { i, m ->
            val c = placed[i]
            // Round both edges, not the width, so rounding never accumulates along a line.
            val left = (c.colStart * (colWidth + gap)).roundToInt()
            val right = (c.colStart * (colWidth + gap) + c.span * colWidth + (c.span - 1) * gap).roundToInt()
            xs[i] = left
            val w = (right - left).coerceAtLeast(0)
            m.measure(Constraints(minWidth = w, maxWidth = w))
        }
        val lines = placed.maxOf { it.line } + 1
        val lineHeights = IntArray(lines)
        placed.forEachIndexed { i, c -> lineHeights[c.line] = maxOf(lineHeights[c.line], placeables[i].height) }
        val gapPx = gap.roundToInt()
        val lineTops = IntArray(lines)
        for (l in 1 until lines) lineTops[l] = lineTops[l - 1] + lineHeights[l - 1] + gapPx
        val height = lineTops[lines - 1] + lineHeights[lines - 1]
        layout(rowWidth, height) {
            placed.forEachIndexed { i, c ->
                val p = placeables[i]
                val free = lineHeights[c.line] - p.height
                val dy = when (c.block.layout?.align) {
                    CellAlign.CENTER -> free / 2
                    CellAlign.END -> free
                    CellAlign.START, null -> 0
                }
                p.place(xs[i], lineTops[c.line] + dy)
            }
        }
    }
}

/** The block dispatch with the block's own size limits applied. */
@Composable
private fun DefaultCell(cell: Cell) {
    val env = LocalFormEnv.current
    val sizing = rememberBlockSizing(cell.block, env)
    BlockView(cell.block, sizing)
}

@Composable
private fun rememberBlockSizing(block: Block, env: FormEnv): BlockSizing {
    val layout = block.layout ?: return BlockSizing.None
    if (layout.minHeight == null && layout.maxWidth == null) return BlockSizing.None
    val minHeight = when (val m = layout.minHeight) {
        is MinHeight.Token -> m.token.dp()
        is MinHeight.Rem -> (m.rem * REM_DP).toFloat().dp
        null -> null
    }
    val maxWidth = when (val m = layout.maxWidth) {
        is MaxWidth.Rem -> (m.rem * REM_DP).toFloat().dp
        is MaxWidth.Ch -> chWidth(blockFontStyle(block, env)) * m.ch.toFloat()
        null -> null
    }
    return remember(minHeight, maxWidth) { BlockSizing(minHeight, maxWidth) }
}

/** The width of `0` in [style]: one CSS `ch`. */
@Composable
internal fun chWidth(style: TextStyle): Dp {
    val measurer = rememberTextMeasurer(cacheSize = 4)
    val density = LocalDensity.current
    return remember(style, density) {
        with(density) { measurer.measure("0", style).size.width.toDp() }
    }
}

/** The font a block's content is drawn in, which is what its `ch` is measured in. */
internal fun blockFontStyle(block: Block, env: FormEnv): TextStyle {
    val tier = env.tier
    fun sized(t: TypeToken) = env.bodyStyle.copy(fontSize = t.sp())
    return when (block) {
        is TextBlock -> textStyleOf(env, block.size, block.sizeAt, tier, TypeToken.MD, block.fontWeight == AuthoredWeight.BOLD)
        is HeaderBlock -> textStyleOf(env, block.size, block.sizeAt, tier, TypeToken.XL, block.fontWeight != AuthoredWeight.NORMAL)
        is TextInputBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        is TextareaBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        is CheckboxBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        is RadioBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        is TimerBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        is ButtonBlock -> sized(resolveSize(block.size, block.sizeAt, tier, TypeToken.MD))
        else -> env.bodyStyle
    }
}

internal fun textStyleOf(
    env: FormEnv,
    size: TypeToken?,
    sizeAt: SizeAt?,
    tier: Tier,
    fallback: TypeToken,
    bold: Boolean,
): TextStyle = env.bodyStyle.copy(
    fontSize = resolveSize(size, sizeAt, tier, fallback).sp(),
    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
)
