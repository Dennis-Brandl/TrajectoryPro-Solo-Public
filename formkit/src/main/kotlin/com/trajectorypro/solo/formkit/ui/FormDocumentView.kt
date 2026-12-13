package com.trajectorypro.solo.formkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.layout.SectionPlan
import com.trajectorypro.solo.formkit.layout.planDocument
import com.trajectorypro.solo.formkit.layout.tierFor
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.UnknownBlock
import com.trajectorypro.solo.formkit.model.note
import com.trajectorypro.solo.formkit.model.notes
import com.trajectorypro.solo.formkit.state.StepFormState

/** The tier the viewport draws at (`base`, `tablet`, `phone`), for tests and hosts. */
val FormTierKey = SemanticsPropertyKey<String>("FormTier")
var SemanticsPropertyReceiver.formTier by FormTierKey

/** Test tags of the viewport's own parts (blocks, rows and sections are `block:<id>` etc.). */
object FormTags {
    const val VIEWPORT = "form:viewport"
    const val SCROLL = "form:scroll"
    const val FOOTER_RULE = "form:footer-rule"
    /** The note popup's panel (spec R.14). */
    const val NOTE_POPUP = "note:popup"
    fun section(id: String) = "section:$id"
    fun row(id: String) = "row:$id"
    fun block(id: String) = "block:$id"
}

/**
 * The form viewport (spec L.3). It measures its own width and draws at `tierFor(width)` from the
 * first frame, so a phone never shows the desktop arrangement; a width change re-tiers without
 * touching [state]. It fills its parent's height, so give it bounded height constraints: content
 * sections scroll inside it, and [FooterMode.STICKY] footers sit below the scroll region.
 *
 * Key the composable per step instance: the scroll position belongs to the screen.
 */
@Composable
fun FormDocumentView(state: StepFormState, host: FormHost, modifier: Modifier = Modifier) {
    val colors = LocalFormColors.current
    FormTicker(state)
    val doc = remember(state.document) { state.document.withoutUnknownBlocks() }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val tier = tierFor(maxWidth.value)
        val plan = remember(doc, tier) { planDocument(doc, tier) }
        // Note links resolve against the document's notes and open the note popup (spec R.14).
        var openNoteId by rememberSaveable { mutableStateOf<String?>(null) }
        val noteIds = remember(doc) { doc.notes().mapTo(HashSet()) { it.id } }
        val openNote = remember { { id: String -> openNoteId = id } }
        val env = remember(state, host, tier, colors, noteIds) { FormEnv(state, host, tier, colors, noteIds, openNote) }
        val openedNote = openNoteId?.let { doc.note(it) }
        // A note that goes away while open closes (spec R.14); it does not come back on its own.
        LaunchedEffect(openNoteId, openedNote) { if (openNoteId != null && openedNote == null) openNoteId = null }
        val scroll = rememberScrollState()
        CompositionLocalProvider(LocalFormEnv provides env) {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(colors.surface)
                    .semantics { formTier = tier.key }
                    .testTag(FormTags.VIEWPORT),
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .testTag(FormTags.SCROLL),
                ) {
                    Sections(plan.content)
                    if (host.footerMode == FooterMode.FLOW) Footer(plan.footer)
                }
                if (host.footerMode == FooterMode.STICKY) Footer(plan.footer)
            }
            if (openedNote != null) NoteSheet(openedNote) { openNoteId = null }
        }
    }
}

/** Footer sections behind a 1 dp `border` line; nothing at all when there are none (spec L.3). */
@Composable
private fun Footer(sections: List<SectionPlan>) {
    if (sections.isEmpty()) return
    Spacer(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(LocalFormColors.current.border)
            .testTag(FormTags.FOOTER_RULE),
    )
    Sections(sections)
}

/** Sections of one region: `md` padding, top 0 after another section of the same region. */
@Composable
private fun Sections(sections: List<SectionPlan>) {
    val md = SpaceToken.MD.dp()
    sections.forEachIndexed { i, section ->
        key(section.id) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag(FormTags.section(section.id)) // the section's bounds include its padding
                    .padding(start = md, end = md, bottom = md, top = if (i == 0) md else 0.dp),
            ) {
                section.rows.forEachIndexed { j, row ->
                    key(row.id) {
                        // Rows are `md` apart; a row whose blocks are all hidden still has its place
                        // (an empty grid element keeps its margin in the reference), but no height.
                        if (j > 0) Spacer(Modifier.height(md))
                        RowGrid(row)
                    }
                }
            }
        }
    }
}

/** Unknown blocks draw nothing and take no cell (spec F.5): they are dropped before placement. */
internal fun FormDocument.withoutUnknownBlocks(): FormDocument {
    if (sections.none { s -> s.rows.any { r -> r.blocks.any { it is UnknownBlock } } }) return this
    return copy(
        sections = sections.map { s ->
            s.copy(rows = s.rows.map { r -> r.copy(blocks = r.blocks.filter { it !is UnknownBlock }) })
        },
    )
}
