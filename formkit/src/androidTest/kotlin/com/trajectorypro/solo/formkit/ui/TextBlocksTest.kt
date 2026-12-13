package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.ui.blocks.TextBlockView
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextBlocksTest {
    @get:Rule
    val rule = createComposeRule()

    private fun show(doc: JsonObject) {
        val state = Docs.state(doc)
        rule.setContent { Forced(1440.dp) { FormDocumentView(state, FormHost()) } }
        rule.waitForIdle()
    }

    private fun text(content: String, id: String = "t1") =
        """{"id":"$id","type":"text","content":${JsonPrimitive(content)}}"""

    @Test
    fun boldAndItalicSpansRender() {
        show(Docs.oneRow(text("<strong>Heavy</strong> and <em>slanted</em> words")))
        val s = rule.onNode(hasText("Heavy", substring = true)).annotated()
        assertEquals("Heavy and slanted words", s.text)
        assertTrue(s.stylesOver("Heavy").any { it.fontWeight == FontWeight.Bold })
        assertTrue(s.stylesOver("slanted").any { it.fontStyle == FontStyle.Italic })
        assertTrue(s.stylesOver("words").none { it.fontWeight == FontWeight.Bold || it.fontStyle == FontStyle.Italic })
    }

    @Test
    fun headerHasHeadingSemantics() {
        show(Docs.oneRow("""{"id":"h1","type":"header","content":"Inspection"}""", text("Body")))
        rule.onNode(isHeading() and hasText("Inspection")).assertExists()
        rule.onAllNodes(isHeading() and hasText("Body")).assertCountEquals(0)
    }

    @Test
    fun darkSlateSpanFallsBackToThemeTextInDarkModeOnly() {
        val state = Docs.state(Docs.oneRow(text("""<span style="color: #1e293b">Slate</span> text""")))
        var dark by mutableStateOf(true)
        rule.setContent { FormTheme(dark = dark) { Forced(1440.dp) { FormDocumentView(state, FormHost()) } } }
        fun slateColors() = rule.onNode(hasText("Slate", substring = true)).annotated()
            .stylesOver("Slate").map { it.color }.filter { it != Color.Unspecified }

        rule.waitForIdle()
        assertEquals(listOf(FormColors.Dark.text), slateColors())
        dark = false
        rule.waitForIdle()
        assertEquals(listOf(Color(0xFF1E293B)), slateColors())
    }

    @Test
    fun newlineInTextRendersTwoLines() {
        show(Docs.oneRow(text("Line one\nLine two")))
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNode(hasText("Line one", substring = true))
            .fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        assertEquals(2, layouts.single().lineCount)
    }

    @Test
    fun unknownBlockProducesNoNodeAndNoCell() {
        val doc = Docs.oneRow(
            """{"id":"u1","type":"chart","layout":{"span":{"base":6}}}""",
            """{"id":"t2","type":"text","content":"Beside","layout":{"span":{"base":6}}}""",
        )
        show(doc)
        rule.onAllNodesWithTag(FormTags.block("u1")).assertCountEquals(0)
        // The unknown block took no cell, so the text starts at the row's first column.
        val row = rule.onNodeWithTag(FormTags.row("r")).layoutBounds()
        val t2 = rule.onNodeWithTag(FormTags.block("t2")).layoutBounds()
        assertEquals(row.left.value, t2.left.value, 0.5f)
    }

    // ── Inline size, links and note links (spec R.1, T.6) ──

    private val noteSection =
        """{"id":"n1","role":"note","title":"More detail","rows":[{"id":"nr","blocks":[{"id":"nt","type":"text","content":"Detail"}]}]}"""

    /** A one-row document plus a note section `n1`. */
    private fun withNote(vararg blocks: String): JsonObject = Docs.json(
        """{"version":2,"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[""" +
            blocks.joinToString(",") + "]}]}," + noteSection + "]}",
    )

    /** Draws the first block of [doc] alone, in an env whose notes are [noteIds] and whose note opener is [openNote]. */
    private fun showBlock(doc: JsonObject, noteIds: Set<String>, openNote: (String) -> Unit) {
        val state = Docs.state(doc)
        val block = state.document.sections.first().rows.first().blocks.first() as TextBlock
        val env = FormEnv(state, FormHost(), Tier.BASE, FormColors.Light, noteIds = noteIds, openNote = openNote)
        rule.setContent {
            Forced(1440.dp) { CompositionLocalProvider(LocalFormEnv provides env) { TextBlockView(block, BlockSizing.None) } }
        }
        rule.waitForIdle()
    }

    /** Taps the middle of the first character of [word] in the text node holding it. */
    private fun tapOn(word: String) {
        val node = rule.onNode(hasText(word, substring = true))
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val i = node.annotated().text.indexOf(word)
        val box = layouts.single().getBoundingBox(i)
        node.performTouchInput { click(box.center) }
        rule.waitForIdle()
    }

    private fun AnnotatedString.noteTags(): List<String> =
        getLinkAnnotations(0, length).map { (it.item as LinkAnnotation.Clickable).tag }

    @Test
    fun sizedSpanIsLaidOutTallerThanTheTextAroundIt() {
        // Two paragraphs: Compose sets line height per paragraph, so a sized span grows its own paragraph's lines.
        show(Docs.oneRow(text("<p><span data-size=\"xl\">Big</span></p><p>small</p>")))
        val node = rule.onNode(hasText("Big", substring = true))
        assertTrue(node.annotated().stylesOver("Big").any { it.fontSize == TypeToken.XL.sp() })
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val l = layouts.single()
        assertEquals(2, l.lineCount)
        val big = l.getLineBottom(0) - l.getLineTop(0)
        val small = l.getLineBottom(1) - l.getLineTop(1)
        assertTrue("Big line $big should be taller than small line $small", big > small)
    }

    @Test
    fun selectedTextSizeFollowsTheScreen() {
        // data-size is desktop, data-size-phone the phone (spec R.1); a tablet with no override shows desktop.
        val doc = Docs.oneRow(text("""<span data-size="xl" data-size-phone="sm">Sized</span> rest"""))
        var width by mutableStateOf(1440.dp)
        val state = Docs.state(doc)
        rule.setContent { Forced(width) { FormDocumentView(state, FormHost()) } }
        fun sizes() = rule.onNode(hasText("Sized", substring = true)).annotated().stylesOver("Sized").map { it.fontSize }
        rule.waitForIdle()
        assertTrue(sizes().contains(TypeToken.XL.sp()))
        width = 800.dp
        rule.waitForIdle()
        assertTrue(sizes().contains(TypeToken.XL.sp()))
        width = 400.dp
        rule.waitForIdle()
        assertTrue(sizes().contains(TypeToken.SM.sp()))
        assertTrue(sizes().none { it == TypeToken.XL.sp() })
    }

    @Test
    fun noteLinkWithAKnownIdCallsOpenNote() {
        val opened = mutableListOf<String>()
        showBlock(withNote(text("""See <a data-note="n1">the note</a> now""")), setOf("n1")) { opened.add(it) }
        assertEquals(listOf("note:n1"), rule.onNode(hasText("the note", substring = true)).annotated().noteTags())
        tapOn("the note")
        assertEquals(listOf("n1"), opened)
    }

    @Test
    fun noteLinkWithAnUnknownIdHasNoClickAction() {
        val opened = mutableListOf<String>()
        showBlock(Docs.oneRow(text("""See <a data-note="n9">the note</a> now""")), emptySet()) { opened.add(it) }
        assertTrue(rule.onNode(hasText("the note", substring = true)).annotated().noteTags().isEmpty())
        tapOn("the note")
        assertTrue(opened.isEmpty())
    }

    @Test
    fun formDocumentViewKnowsTheDocumentsNotes() {
        show(withNote(text("""See <a data-note="n1">the note</a> or <a data-note="n9">another</a>""")))
        assertEquals(listOf("note:n1"), rule.onNode(hasText("the note", substring = true)).annotated().noteTags())
        // The note itself is never drawn with the form.
        rule.onAllNodes(hasText("Detail")).assertCountEquals(0)
    }

    @Test
    fun linksAreDrawnInTheLinkColourNotTheRawAccent() {
        show(Docs.oneRow(text("""<a href="https://example.com">site</a> and more""")))
        val expected = Color(0xFF326BC9) // the web's linkColor('#3b82f6', '#0f172a', '#ffffff')
        assertEquals(expected, linkColor(FormColors.Light.accent, FormColors.Light.text, FormColors.Light.surface))
        val s = rule.onNode(hasText("site", substring = true)).annotated()
        assertEquals(listOf(expected), s.stylesOver("site").map { it.color }.filter { it != Color.Unspecified }.distinct())
    }

    private val passingRed = Color(0xFFB91C1C) // about 6.5:1 on white: passes the guard
    private val lightLink = Color(0xFF326BC9) // linkColor of the light theme

    private fun colorsOver(word: String) = rule.onNode(hasText(word, substring = true)).annotated()
        .stylesOver(word).map { it.color }.filter { it != Color.Unspecified }.distinct()

    @Test
    fun anAuthoredColourThatPassesTheGuardWinsOnAWebLink() {
        show(Docs.oneRow(text("""<a href="https://example.com"><span style="color: #b91c1c">site</span></a> and more""")))
        assertEquals(listOf(passingRed), colorsOver("site"))
    }

    @Test
    fun anAuthoredColourThatPassesTheGuardWinsOnANoteLink() {
        showBlock(withNote(text("""See <span style="color: #b91c1c"><a data-note="n1">the note</a></span> now""")), setOf("n1")) {}
        val s = rule.onNode(hasText("the note", substring = true)).annotated()
        assertEquals(listOf("note:n1"), s.noteTags())
        assertEquals(listOf(passingRed), colorsOver("the note"))
    }

    @Test
    fun anAuthoredColourThatFailsTheGuardFallsBackToTheLinkColour() {
        // #fef08a is pale yellow, about 1.1:1 on white: the guard drops it.
        showBlock(
            withNote(
                text(
                    """<a href="https://example.com"><span style="color: #fef08a">site</span></a> and """ +
                        """<span style="color: #fef08a"><a data-note="n1">the note</a></span>""",
                ),
            ),
            setOf("n1"),
        ) {}
        assertEquals(listOf(lightLink), colorsOver("site"))
        assertEquals(listOf(lightLink), colorsOver("the note"))
    }

    @Test
    fun linkColorMatchesTheWebVectors() {
        assertEquals(Color(0xFF1D4ED8), linkColor(Color(0xFF1D4ED8), Color(0xFF0B1220), Color(0xFFFFFFFF)))
        assertEquals(Color(0xFF4474B2), linkColor(Color(0xFF60A5FA), Color(0xFF0B1220), Color(0xFFFFFFFF)))
        assertEquals(Color(0xFF7B90BD), linkColor(Color(0xFF1E3A8A), Color(0xFFE5E7EB), Color(0xFF0F172A)))
    }
}
