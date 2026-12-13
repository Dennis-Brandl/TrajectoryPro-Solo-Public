package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.trajectorypro.solo.formkit.layout.RowPlan
import com.trajectorypro.solo.formkit.layout.TABLET_MIN_DP
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.placeRow
import com.trajectorypro.solo.formkit.layout.resolveSectionRows
import com.trajectorypro.solo.formkit.model.DividerBlock
import com.trajectorypro.solo.formkit.model.HeaderBlock
import com.trajectorypro.solo.formkit.model.ImageBlock
import com.trajectorypro.solo.formkit.model.Section
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.model.TypeToken

/** The close button's label (spec R.14). */
internal const val CLOSE_NOTE = "Close note"

/** The centred panel's widest (spec R.14: 32 rem). */
private val PANEL_MAX_WIDTH = 512.dp

/** The bottom sheet's shape: the control radius on its top corners, square at the bottom (spec R.14). */
internal val NoteSheetShape = RoundedCornerShape(topStart = FormMetrics.ControlRadius, topEnd = FormMetrics.ControlRadius)

/** Both shapes stop at 85 % of the window height (spec R.14). */
private const val MAX_HEIGHT_FRACTION = 0.85f

/**
 * The popup of one note (spec R.14), opened from a note link. On a window narrower than 600 dp it
 * is a modal bottom sheet; otherwise a centred dialog panel at most 512 dp wide. Both have a fixed
 * title bar (the note's title as a heading and a `Close note` button) over a scrolling body of the
 * note's rows. System Back and a tap outside close it through [onClose]. Nothing is reported to the
 * host and no state of the form is touched.
 */
@Composable
internal fun NoteSheet(note: Section, onClose: () -> Unit) {
    // The shape follows the window, not the form's container: the popup is drawn outside the form.
    val window = LocalWindowInfo.current.containerSize
    val widthDp = with(LocalDensity.current) { window.width.toDp() }
    NotePopup(note, sheet = widthDp < TABLET_MIN_DP.dp, onClose = onClose)
}

/** [NoteSheet] with the shape chosen by the caller: a bottom sheet when [sheet], else a dialog panel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotePopup(note: Section, sheet: Boolean, onClose: () -> Unit) {
    val colors = LocalFormEnv.current.colors
    val window = LocalWindowInfo.current.containerSize
    val maxHeight = with(LocalDensity.current) { (window.height * MAX_HEIGHT_FRACTION).toDp() }
    if (sheet) {
        ModalBottomSheet(
            onDismissRequest = onClose,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = NoteSheetShape,
            containerColor = colors.surface,
            contentColor = colors.text,
            scrimColor = Color.Black.copy(alpha = 0.5f),
            dragHandle = null,
        ) {
            NoteContent(note, onClose, Modifier.fillMaxWidth().heightIn(max = maxHeight))
        }
    } else {
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val shape = RoundedCornerShape(FormMetrics.ControlRadius)
            NoteContent(
                note,
                onClose,
                Modifier
                    .padding(horizontal = 16.dp) // never wider than the window minus 2 rem
                    .widthIn(max = PANEL_MAX_WIDTH)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .clip(shape)
                    .border(1.dp, colors.border, shape),
            )
        }
    }
}

/** Title bar over the scrolling body, on `surface`. */
@Composable
private fun NoteContent(note: Section, onClose: () -> Unit, modifier: Modifier) {
    val outer = LocalFormEnv.current
    val colors = outer.colors
    val title = note.title.orEmpty()
    Column(
        modifier
            .background(colors.surface)
            .semantics { paneTitle = title }
            .testTag(FormTags.NOTE_POPUP),
    ) {
        TitleBar(title, onClose)
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
        NoteBody(note, outer)
    }
}

@Composable
private fun TitleBar(title: String, onClose: () -> Unit) {
    val env = LocalFormEnv.current
    val md = SpaceToken.MD.dp()
    Row(
        Modifier.fillMaxWidth().padding(start = md, end = SpaceToken.XS.dp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            title,
            Modifier.weight(1f).padding(vertical = SpaceToken.SM.dp()).semantics { heading() },
            env.bodyStyle.copy(fontSize = TypeToken.LG.sp(), fontWeight = FontWeight.Bold, color = env.colors.text),
        )
        // IconButton is 48 dp square (spec: at least 44).
        IconButton(onClick = onClose, modifier = Modifier.semantics { contentDescription = CLOSE_NOTE }) {
            BasicText("✕", Modifier.clearAndSetSemantics {}, env.bodyStyle.copy(fontSize = TypeToken.LG.sp(), color = env.colors.text))
        }
    }
}

/**
 * The note's rows in a scrolling column. The body is its own container: under 600 dp wide it is a
 * phone, otherwise a tablet, never the desktop arrangement (spec R.14). Inside, the env has no notes
 * and a no-op opener, so a note link in a note is plain text.
 */
@Composable
private fun ColumnScope.NoteBody(note: Section, outer: FormEnv) {
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
        val tier = noteTier(maxWidth)
        val env = remember(outer, tier) { FormEnv(outer.state, outer.host, tier, outer.colors, emptySet(), {}) }
        val rows = remember(note, tier) { planNoteRows(note, tier) }
        val md = SpaceToken.MD.dp()
        CompositionLocalProvider(LocalFormEnv provides env) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(md)) {
                rows.forEachIndexed { j, row ->
                    key(row.id) {
                        if (j > 0) Spacer(Modifier.height(md))
                        RowGrid(row)
                    }
                }
            }
        }
    }
}

/** Phone under 600 dp of body, else tablet: a note never uses the desktop arrangement. */
internal fun noteTier(bodyWidth: Dp): Tier = if (bodyWidth < TABLET_MIN_DP.dp) Tier.PHONE else Tier.TABLET

/** The note's rows at [tier], holding only text, header, image and divider blocks (spec R.14). */
internal fun planNoteRows(note: Section, tier: Tier): List<RowPlan> {
    val allowed = note.copy(
        rows = note.rows.map { r ->
            r.copy(blocks = r.blocks.filter { it is TextBlock || it is HeaderBlock || it is ImageBlock || it is DividerBlock })
        },
    )
    return resolveSectionRows(allowed, tier).map { RowPlan(it.id, it.gap ?: SpaceToken.MD, placeRow(it, tier)) }
}
