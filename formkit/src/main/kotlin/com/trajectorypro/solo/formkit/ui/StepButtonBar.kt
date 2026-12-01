package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.trajectorypro.solo.formkit.buttons.ButtonBarStyle
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.buttons.jobButtonLabel
import com.trajectorypro.solo.formkit.layout.TABLET_MIN_DP
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.ui.blocks.ButtonLook
import com.trajectorypro.solo.formkit.ui.blocks.buttonLook

/** A host action of the fixed row (Back, Stop). */
data class BarAction(val enabled: Boolean, val onClick: () -> Unit)

/** The colour the fixed row is painted with, readable from semantics (opaque `surface`, spec K.5 / N1). */
internal val StepBarSurfaceKey = SemanticsPropertyKey<Color>("StepBarSurface")
internal var SemanticsPropertyReceiver.stepBarSurface by StepBarSurfaceKey

/** Test tags of the fixed row's parts. */
object StepBarTags {
    const val BAR = "stepbar"
    const val BACK = "stepbar:back"
    const val STOP = "stepbar:stop"
    fun job(job: ButtonJob) = "stepbar:${job.key}"
}

private const val DISABLED_ALPHA = 0.55f

/**
 * The fixed button row (spec K.5), drawn below the form: a 1 dp `border` line, then Back at the
 * left, the job buttons in the centre and Stop at the right, on the opaque `surface` colour.
 *
 * Labels come from the host's job labels (there is no author label in the row) and read `Sign & ...`
 * when [signed]. A press calls [onJob] directly: no `Job` or `Validation` event. [compact] is the
 * host's single decision whether Back and Stop are shown elsewhere; `null` decides from the row's
 * own width (below 600 dp hides them).
 */
@Composable
fun StepButtonBar(
    kind: StepKind,
    jobs: Map<ButtonJob, JobState>,
    style: ButtonBarStyle?,
    signed: Boolean,
    guardSurface: String?,
    onJob: (ButtonJob) -> Unit,
    back: BarAction?,
    stop: BarAction?,
    compact: Boolean?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFormColors.current
    val surfaceHex = guardSurface ?: colors.surfaceHex
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val narrow = compact ?: (maxWidth.value < TABLET_MIN_DP)
        val md = SpaceToken.MD.dp()
        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .semantics { stepBarSurface = colors.surface }
                .testTag(StepBarTags.BAR),
        ) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = SpaceToken.LG.dp(), vertical = md),
                horizontalArrangement = Arrangement.spacedBy(md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (!narrow && back != null) OutlinedBarButton("Back", back, colors.border, StepBarTags.BACK)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(md), verticalAlignment = Alignment.CenterVertically) {
                    val shown = if (kind == StepKind.CONTINUE) {
                        listOf(ButtonJob.CONTINUE)
                    } else {
                        listOf(ButtonJob.YES, ButtonJob.NO)
                    }
                    for (job in shown) {
                        val state = jobs[job]
                        val authored = when (job) {
                            ButtonJob.CONTINUE -> style?.color
                            ButtonJob.YES -> style?.yesColor
                            ButtonJob.NO -> style?.noColor
                        }
                        JobButton(
                            label = jobButtonLabel(null, state?.label, job, signed),
                            enabled = state?.enabled != false,
                            background = guardedColor(authored, surfaceHex),
                            size = style?.size ?: TypeToken.MD,
                            tag = StepBarTags.job(job),
                            onClick = { onJob(job) },
                        )
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    if (!narrow && stop != null) OutlinedBarButton("Stop", stop, colors.textMuted, StepBarTags.STOP)
                }
            }
        }
    }
}

private fun barTextStyle(size: TypeToken, color: Color) = TextStyle(
    color = color,
    fontFamily = FontFamily.SansSerif,
    fontSize = size.sp(),
    fontWeight = FontWeight.Medium,
    lineHeight = FormMetrics.LINE_HEIGHT_BODY.em,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

/** A primary job button: `accent` (or the guarded authored colour) on `accentText`; disabled is the muted look. */
@Composable
private fun JobButton(
    label: String,
    enabled: Boolean,
    background: Color?,
    size: TypeToken,
    tag: String,
    onClick: () -> Unit,
) {
    val c = LocalFormColors.current
    val shape = RoundedCornerShape(FormMetrics.ControlRadius)
    val fill = if (enabled) background ?: c.accent else c.surface
    val outline = if (enabled) Color.Transparent else c.border
    Box(
        Modifier
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .defaultMinSize(FormMetrics.TouchTarget, FormMetrics.TouchTarget)
            .background(fill, shape)
            .border(1.dp, outline, shape)
            .semantics { buttonLook = ButtonLook(fill, outline) }
            .testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = SpaceToken.LG.dp(), vertical = FormMetrics.ControlPaddingY),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = barTextStyle(size, if (enabled) c.accentText else c.textMuted))
    }
}

/** Back and Stop: transparent with an outline, at least 44 dp, `md` padding, size `sm`. */
@Composable
private fun OutlinedBarButton(label: String, action: BarAction, outline: Color, tag: String) {
    val c = LocalFormColors.current
    val shape = RoundedCornerShape(FormMetrics.ControlRadius)
    Box(
        Modifier
            .alpha(if (action.enabled) 1f else DISABLED_ALPHA)
            .defaultMinSize(FormMetrics.TouchTarget, FormMetrics.TouchTarget)
            .border(1.dp, outline, shape)
            .semantics { buttonLook = ButtonLook(Color.Transparent, outline) }
            .testTag(tag)
            .clickable(enabled = action.enabled, role = Role.Button, onClick = action.onClick)
            .padding(horizontal = SpaceToken.MD.dp(), vertical = FormMetrics.ControlPaddingY),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = barTextStyle(TypeToken.SM, c.text))
    }
}
