package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.model.DividerBlock
import com.trajectorypro.solo.formkit.model.DividerWeight
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.LocalFormEnv

/** Divider (spec R.9): a 1 dp (`hairline`) or 3 dp (`thick`) line in `border` or the guarded authored colour. */
@Composable
internal fun DividerBlockView(block: DividerBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val color = env.authoredColor(block.color) ?: env.colors.border
    val thickness = if (block.weight == DividerWeight.THICK) 3.dp else 1.dp
    var m: Modifier = Modifier
    if (sizing.maxWidth != null) m = m.widthIn(max = sizing.maxWidth)
    if (sizing.minHeight != null) m = m.heightIn(min = sizing.minHeight)
    // Like the reference <hr>: the line is the box's top edge, so a taller box keeps it on top.
    Box(m.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(thickness).background(color))
    }
}
