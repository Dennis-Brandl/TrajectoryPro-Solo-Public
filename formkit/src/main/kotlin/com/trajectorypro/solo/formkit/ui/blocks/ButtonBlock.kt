package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.buttons.jobButtonLabel
import com.trajectorypro.solo.formkit.layout.resolveSize
import com.trajectorypro.solo.formkit.model.ButtonBlock
import com.trajectorypro.solo.formkit.model.CellAlign
import com.trajectorypro.solo.formkit.model.Emphasis
import com.trajectorypro.solo.formkit.model.SizeAt
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.sp

private const val DISABLED_ALPHA = 0.55f

/** The colours a button was drawn with, readable from semantics (tests, accessibility tooling). */
internal data class ButtonLook(val fill: Color, val outline: Color)

internal val ButtonLookKey = SemanticsPropertyKey<ButtonLook>("FormButtonLook")
internal var SemanticsPropertyReceiver.buttonLook by ButtonLookKey

/**
 * The FormKit button look (spec R.11): at least 44 x 44 dp, 8 x 24 dp padding, 6 dp radius, weight 500.
 * Primary is `accent` on `accentText`; secondary is `surface` on `text` with a `border` outline.
 * Disabled is `surface`, `textMuted`, a `border` outline, at 55 % alpha. [background] replaces the
 * emphasis background unless disabled.
 */
@Composable
internal fun FormButton(
    label: String,
    emphasis: Emphasis,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color? = null,
    size: TypeToken? = null,
    sizeAt: SizeAt? = null,
) {
    val env = LocalFormEnv.current
    val c = env.colors
    val shape = RoundedCornerShape(FormMetrics.ControlRadius)
    val fill = when {
        !enabled -> c.surface
        background != null -> background
        emphasis == Emphasis.PRIMARY -> c.accent
        else -> c.surface
    }
    val textColor = when {
        !enabled -> c.textMuted
        emphasis == Emphasis.PRIMARY -> c.accentText
        else -> c.text
    }
    // Secondary and disabled buttons have a visible outline; primary has a transparent one.
    val outline = if (!enabled || emphasis == Emphasis.SECONDARY) c.border else Color.Transparent
    Box(
        modifier
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .defaultMinSize(FormMetrics.TouchTarget, FormMetrics.TouchTarget)
            .background(fill, shape)
            .border(1.dp, outline, shape)
            .semantics { buttonLook = ButtonLook(fill, outline) }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = env.bodyStyle.copy(
                fontSize = resolveSize(size, sizeAt, env.tier, TypeToken.MD).sp(),
                fontWeight = FontWeight.Medium,
                color = textColor,
            ),
        )
    }
}

@Composable
internal fun ButtonBlockView(block: ButtonBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val host = env.host
    val job = block.job
    val jobState = job?.let { host.jobs[it] }
    val label = if (job != null) jobButtonLabel(block.label, jobState?.label, job, host.signed) else block.label
    // Reference: a job button is disabled only when the host says so; a job-less one until actions are enabled.
    val enabled = if (job != null) jobState?.enabled != false else host.actionsEnabled
    val align = when (block.layout?.align) {
        CellAlign.CENTER -> Alignment.Center
        CellAlign.END -> Alignment.CenterEnd
        else -> Alignment.CenterStart
    }
    Box(Modifier.fillMaxWidth().floor(sizing), contentAlignment = align) {
        FormButton(
            label = label,
            emphasis = block.emphasis ?: Emphasis.PRIMARY,
            enabled = enabled,
            onClick = {
                if (job != null) {
                    env.state.reportJob(block.id, job)
                    host.onJob(job)
                } else {
                    env.state.reportAction(block.id, block.outputValue)
                }
            },
            modifier = Modifier.limitWidth(sizing).testTag("button:${block.id}"),
            background = env.authoredColor(block.color),
            size = block.size,
            sizeAt = block.sizeAt,
        )
    }
}
