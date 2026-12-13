package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import com.trajectorypro.solo.formkit.model.FontWeight
import com.trajectorypro.solo.formkit.model.HeaderBlock
import com.trajectorypro.solo.formkit.model.TextAlign
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.richtext.RichTextParser
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.RichTextView
import com.trajectorypro.solo.formkit.ui.chWidth
import com.trajectorypro.solo.formkit.ui.textStyleOf
import androidx.compose.ui.text.style.TextAlign as ComposeAlign

private fun TextAlign?.compose(): ComposeAlign = when (this) {
    TextAlign.LEFT -> ComposeAlign.Left
    TextAlign.CENTER -> ComposeAlign.Center
    TextAlign.RIGHT -> ComposeAlign.Right
    null -> ComposeAlign.Start
}

/** Minimum height, if the block sets one. */
private fun Modifier.minHeight(min: Dp?): Modifier = if (min == null) this else heightIn(min = min)

/**
 * Text block (spec R.1): whitespace kept as written, default `md`, bold only when
 * `fontWeight: bold`, body line height. The box is capped at 70 ch of its own font (or the
 * block's `maxWidth`, which replaces the cap) and a centred or right-aligned box moves within its
 * cell, so the alignment is measured from the cell.
 */
@Composable
internal fun TextBlockView(block: TextBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val style = textStyleOf(env, block.size, block.sizeAt, env.tier, TypeToken.MD, block.fontWeight == FontWeight.BOLD)
        .copy(textAlign = block.align.compose())
    val rich = remember(block.content, env.noteIds) {
        RichTextParser.parse(block.content, preserveWhitespace = true, noteIds = env.noteIds)
    }
    val cap = sizing.maxWidth ?: (chWidth(style) * FormMetrics.TEXT_MEASURE_CH)
    val boxAlign = when (block.align) {
        TextAlign.CENTER -> Alignment.TopCenter
        TextAlign.RIGHT -> Alignment.TopEnd
        else -> Alignment.TopStart
    }
    val color = env.authoredColor(block.color) ?: env.colors.text
    Box(Modifier.fillMaxWidth(), contentAlignment = boxAlign) {
        RichTextView(
            rich, style, color,
            Modifier.widthIn(max = cap).fillMaxWidth().minHeight(sizing.minHeight),
        )
    }
}

/**
 * Header block (spec R.1): whitespace collapses as in HTML, default `xl`, bold unless
 * `fontWeight: normal`, heading line height, announced as a heading. No line-length cap; a
 * `maxWidth` keeps the box at the start of its cell.
 */
@Composable
internal fun HeaderBlockView(block: HeaderBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val style = textStyleOf(env, block.size, block.sizeAt, env.tier, TypeToken.XL, block.fontWeight != FontWeight.NORMAL)
        .copy(textAlign = block.align.compose(), lineHeight = FormMetrics.LINE_HEIGHT_HEADING.em)
    val rich = remember(block.content, env.noteIds) {
        RichTextParser.parse(block.content, preserveWhitespace = false, noteIds = env.noteIds)
    }
    val color = env.authoredColor(block.color) ?: env.colors.text
    var m = Modifier.semantics(mergeDescendants = true) { heading() }
    if (sizing.maxWidth != null) m = m.widthIn(max = sizing.maxWidth)
    RichTextView(rich, style, color, m.fillMaxWidth().minHeight(sizing.minHeight))
}
