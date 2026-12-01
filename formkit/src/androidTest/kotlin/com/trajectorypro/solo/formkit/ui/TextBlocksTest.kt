package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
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
}
