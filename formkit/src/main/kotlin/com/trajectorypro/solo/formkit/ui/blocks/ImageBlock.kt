package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import com.trajectorypro.solo.formkit.layout.resolveScalePercent
import com.trajectorypro.solo.formkit.model.ImageBlock
import com.trajectorypro.solo.formkit.model.ObjectFit
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv

/** What an image box shows, readable from semantics: `placeholder`, `loading`, `loaded` or `error`. */
internal val ImageStateKey = SemanticsPropertyKey<String>("FormImageState")
internal var SemanticsPropertyReceiver.imageState by ImageStateKey

/** Tag of the dashed placeholder box for a block. */
fun imagePlaceholderTag(blockId: String) = "image-placeholder:$blockId"

@Composable
internal fun ImageBlockView(block: ImageBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val resolver = env.host.imageResolver
    val src = block.src
    val isUrl = src.startsWith("https://") || src.startsWith("http://")
    // An http(s) URL goes to Coil as is; anything else is the host's to resolve (null = none).
    val model = remember(src, resolver) { if (isUrl) src else resolver.resolve(src) }
    var status by remember(model) { mutableStateOf(if (model == null) "placeholder" else "loading") }
    val scale = resolveScalePercent(block.scalePercent, block.scalePercentAt, env.tier)
    MediaBox(
        aspect = parseAspectRatio(block.layout?.aspectRatio),
        scalePercent = scale,
        align = block.layout?.align,
        sizing = sizing,
    ) {
        Box(
            Modifier
                .testTag("control:${block.id}")
                .semantics { imageState = status }
                .clip(RoundedCornerShape(FormMetrics.ControlRadius)),
        ) {
            if (model == null || status == "error") {
                ImagePlaceholder(block.id, src)
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current).data(model).build(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = when (block.objectFit ?: ObjectFit.CONTAIN) {
                        ObjectFit.CONTAIN -> ContentScale.Fit
                        ObjectFit.COVER -> ContentScale.Crop
                        ObjectFit.FILL -> ContentScale.FillBounds
                    },
                    onState = {
                        status = when (it) {
                            is AsyncImagePainter.State.Success -> "loaded"
                            is AsyncImagePainter.State.Error -> "error"
                            else -> "loading"
                        }
                    },
                )
            }
        }
    }
}

/** A dashed `border` box with the authored `src` in `textMuted`. */
@Composable
private fun ImagePlaceholder(blockId: String, src: String) {
    val env = LocalFormEnv.current
    val c = env.colors
    Box(
        Modifier
            .testTag(imagePlaceholderTag(blockId))
            .fillMaxSize()
            .drawBehind {
                drawRoundRect(
                    color = c.border,
                    cornerRadius = CornerRadius(FormMetrics.ControlRadius.toPx()),
                    style = Stroke(
                        width = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                    ),
                )
            }
            .padding(FormMetrics.ControlPaddingY),
        contentAlignment = Alignment.Center,
    ) {
        Text(src, style = env.bodyStyle.copy(color = c.textMuted))
    }
}
