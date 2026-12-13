package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.em
import com.trajectorypro.solo.formkit.color.ContrastGuard
import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.drawable
import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.state.StepFormState

/** Where footer sections go (spec L.3). */
enum class FooterMode {
    /** Below the scroll region, never scrolled: a legacy step's footer stays in reach. */
    STICKY,

    /** At the end of the scroll content: a fixed-row step's footer flows above the row (X.13). */
    FLOW,
}

/**
 * What the host gives the renderer besides the step's state. Later tasks add fields here
 * (button jobs, images, signature hint/error); every field has a default so hosts keep compiling.
 */
@Immutable
data class FormHost(
    val footerMode: FooterMode = FooterMode.STICKY,
    /**
     * The surface authored colours are judged against (spec T.4), as hex or `rgb()`. `null` = the
     * current theme's [FormColors.surfaceHex]: Solo always guards.
     */
    val guardSurface: String? = null,
    /**
     * A slot after `textInput` and `textarea` controls (D7, voice input in Plan 5). `insert(text)`
     * appends text through the same edit path as the keyboard, so a number field refuses what the
     * keyboard would refuse (spec R.3.1) and a refused insert emits nothing.
     */
    val fieldTrailing: (@Composable (fieldName: String, insert: (String) -> Unit) -> Unit)? = null,
    /** Per-job state of the step's answer buttons (spec H.5); a job without an entry draws enabled. */
    val jobs: Map<ButtonJob, JobState> = emptyMap(),
    /** The step needs a signature: job buttons other than `no` read `Sign & <label>` (spec K.2). */
    val signed: Boolean = false,
    /** Enables job-less (action) buttons. */
    val actionsEnabled: Boolean = false,
    /** A hint under the e-signature meaning (D4). */
    val signatureHint: String? = null,
    /** An e-signature error, announced as an assertive live region. */
    val signatureError: String? = null,
    /** D4: a tap on the e-signature block signs now (null = the block is not tappable). */
    val onSign: (() -> Unit)? = null,
    /** D4: the signature is collected; the block shows a check before the hint. */
    val signatureDone: Boolean = false,
    /** Called after a job button press (the `Job` event is also reported to the state's listener). */
    val onJob: (ButtonJob) -> Unit = {},
    /** Turns an image block's non-URL `src` into a Coil model (Plan 4 supplies package images). */
    val imageResolver: ImageResolver = DefaultImageResolver,
)

/**
 * Everything a block view needs, provided once per [FormDocumentView] through [LocalFormEnv].
 * Block views read the step state from here (values, timers) and report edits to it.
 */
@Immutable
class FormEnv internal constructor(
    val state: StepFormState,
    val host: FormHost,
    val tier: Tier,
    val colors: FormColors,
    /** Ids of the document's notes (spec R.14): a note link to any other id is plain text. Empty inside a note. */
    val noteIds: Set<String> = emptySet(),
    /** Opens the note with this id (spec R.14). A no-op inside a note. */
    val openNote: (String) -> Unit = {},
) {
    /** The colour of web and note links (spec T.6), from the theme's accent, text and surface. */
    val linkColor: Color = linkColor(colors.accent, colors.text, colors.surface)

    /** The surface the guard judges against. */
    val guardSurface: String get() = host.guardSurface ?: colors.surfaceHex

    /** An authored colour after the contrast guard, or `null` for "use the theme colour". */
    fun authoredColor(color: String?): Color? = guardedColor(color, guardSurface)

    /** The viewport's text style (spec L.3): theme text colour, system sans-serif, `md`, body line height. */
    val bodyStyle: TextStyle = TextStyle(
        color = colors.text,
        fontFamily = FontFamily.SansSerif,
        fontSize = TypeToken.MD.sp(),
        lineHeight = FormMetrics.LINE_HEIGHT_BODY.em,
        // CSS half-leading: the extra line height is split above and below each line.
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
}

/** The current form's [FormEnv]; only valid inside a [FormDocumentView]. */
val LocalFormEnv = staticCompositionLocalOf<FormEnv> { error("LocalFormEnv used outside FormDocumentView") }

/** [color] after the contrast guard against [surface] (hex or `rgb()`), or `null` for "use the theme colour". */
internal fun guardedColor(color: String?, surface: String): Color? =
    drawable(ContrastGuard.guard(color, surface))?.let { Color(CssColor.toArgb(it)) }
