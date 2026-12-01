package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.runtime.Composable
import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.ButtonBlock
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.DividerBlock
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.HeaderBlock
import com.trajectorypro.solo.formkit.model.ImageBlock
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.UnknownBlock
import com.trajectorypro.solo.formkit.model.VideoBlock
import com.trajectorypro.solo.formkit.ui.BlockSizing

/**
 * The block dispatch: exhaustive over the sealed [Block], so a new variant fails compilation here.
 * Each view draws the block's content inside its `block:<id>` cell and applies [sizing] to its root.
 */
@Composable
internal fun BlockView(block: Block, sizing: BlockSizing) {
    when (block) {
        is TextBlock -> TextBlockView(block, sizing)
        is HeaderBlock -> HeaderBlockView(block, sizing)
        is DividerBlock -> DividerBlockView(block, sizing)
        is TextInputBlock -> TextInputBlockView(block, sizing)
        is TextareaBlock -> TextareaBlockView(block, sizing)
        is CheckboxBlock -> CheckboxBlockView(block, sizing)
        is RadioBlock -> RadioBlockView(block, sizing)
        is TimerBlock -> TimerBlockView(block, sizing)
        is ButtonBlock -> ButtonBlockView(block, sizing)
        is ESignatureBlock -> ESignatureBlockView(block, sizing)
        is ImageBlock -> ImageBlockView(block, sizing)
        is VideoBlock -> VideoBlockView(block, sizing)
        // Never reaches a cell: FormDocumentView drops unknown blocks before placement (spec F.5).
        is UnknownBlock -> Unit
    }
}
