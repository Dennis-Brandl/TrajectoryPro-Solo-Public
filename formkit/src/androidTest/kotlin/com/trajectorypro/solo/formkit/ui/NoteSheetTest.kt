package com.trajectorypro.solo.formkit.ui

import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.model.note
import com.trajectorypro.solo.formkit.ui.blocks.ImageStateKey
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteSheetTest {
    @get:Rule
    val rule = createComposeRule()

    private val onePixelPng =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"

    /** A form with one note link and a note `n1` titled `Drive coupling`. */
    private val doc: JsonObject = Docs.json(
        """{"version":2,"sections":[
          {"id":"s","role":"content","rows":[{"id":"r","blocks":[
            {"id":"t1","type":"text","content":"See <a data-note=\"n1\">the coupling note</a> first."}
          ]}]},
          {"id":"n1","role":"note","title":"Drive coupling","rows":[
            {"id":"nr1","blocks":[{"id":"nt","type":"text","content":"Align the coupling halves."}]},
            {"id":"nr2","blocks":[{"id":"nimg","type":"image","src":"$onePixelPng","layout":{"aspectRatio":"4/3"}}]},
            {"id":"nr3","blocks":[{"id":"nself","type":"text","content":"Open <a data-note=\"n1\">again</a> here."}]},
            {"id":"nr4","blocks":[
              {"id":"nin","type":"textInput","fieldName":"Torque","label":"Torque"},
              {"id":"nhide","type":"text","content":"Wide screens only","layout":{"visible":{"base":true,"phone":false}}}
            ]}
          ]}
        ]}""",
    )

    private fun show() {
        val state = Docs.state(doc)
        rule.setContent { Forced(400.dp) { FormDocumentView(state, FormHost()) } }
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

    /** Runs `input keyevent BACK` and waits for it to finish (closing the pipe early can abort it). */
    private fun systemBack() {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("input keyevent ${KeyEvent.KEYCODE_BACK}")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private fun titleCount() = rule.onAllNodes(isHeading() and hasText("Drive coupling")).fetchSemanticsNodes().size

    private fun open() {
        show()
        tapOn("the coupling note")
        assertEquals(1, titleCount())
    }

    @Test
    fun theNoteIsNotOnScreenBeforeTheTap() {
        show()
        rule.onAllNodes(hasText("Drive coupling", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasText("Align the coupling halves.", substring = true)).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("Close note").assertCountEquals(0)
    }

    @Test
    fun tappingTheNoteLinkShowsTheTitleAndBody() {
        open()
        rule.onNode(isHeading() and hasText("Drive coupling")).assertExists()
        rule.onNode(hasText("Align the coupling halves.", substring = true)).assertExists()
    }

    @Test
    fun closeNoteDismissesThePopup() {
        open()
        rule.onNodeWithContentDescription("Close note").performClick()
        rule.waitForIdle()
        assertEquals(0, titleCount())
        rule.onAllNodes(hasText("Align the coupling halves.", substring = true)).assertCountEquals(0)
        // The form behind is untouched.
        rule.onNode(hasText("the coupling note", substring = true)).assertExists()
    }

    @Test
    fun backDismissesThePopup() {
        open()
        // A system Back through the input service, as the device's Back button sends it; the popup's
        // window has focus and takes it.
        systemBack()
        rule.waitUntil(5_000) { titleCount() == 0 }
        rule.onNode(hasText("the coupling note", substring = true)).assertExists()
    }

    @Test
    fun anImageInTheNoteIsDisplayed() {
        open()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag("control:nimg").fetchSemanticsNodes().firstOrNull()
                ?.config?.getOrNull(ImageStateKey) == "loaded"
        }
    }

    @Test
    fun aNoteLinkInsideTheNoteIsNotClickable() {
        open()
        val inner = rule.onNode(hasText("again", substring = true)).annotated()
        assertTrue(inner.getLinkAnnotations(0, inner.length).none { it.item is LinkAnnotation.Clickable })
        tapOn("again")
        assertEquals(1, titleCount())
    }

    @Test
    fun onlyTextHeaderImageAndDividerBlocksAreDrawnAtThePhoneTier() {
        open()
        rule.onAllNodesWithTag(FormTags.block("nin")).assertCountEquals(0)
        rule.onAllNodes(hasText("Torque", substring = true)).assertCountEquals(0)
        // The note body is phone-width here, so a block hidden on phones is not drawn.
        rule.onAllNodesWithTag(FormTags.block("nhide")).assertCountEquals(0)
    }

    @Test
    fun backClosesTheDialogPanel() {
        val state = Docs.state(doc)
        val note = state.document.note("n1")!!
        val env = FormEnv(state, FormHost(), Tier.BASE, FormColors.Light, noteIds = setOf("n1"))
        var closed = 0
        rule.setContent {
            CompositionLocalProvider(LocalFormEnv provides env) { NotePopup(note, sheet = false) { closed++ } }
        }
        rule.waitForIdle()
        systemBack()
        rule.waitUntil(5_000) { closed == 1 }
    }

    @Test
    fun theDialogPanelIsAtMost512dpWideAndCloses() {
        val state = Docs.state(doc)
        val note = state.document.note("n1")!!
        val env = FormEnv(state, FormHost(), Tier.BASE, FormColors.Light, noteIds = setOf("n1"))
        var closed = 0
        rule.setContent {
            CompositionLocalProvider(LocalFormEnv provides env) { NotePopup(note, sheet = false) { closed++ } }
        }
        rule.waitForIdle()
        rule.onNode(isHeading() and hasText("Drive coupling")).assertExists()
        val panel = rule.onNodeWithTag(FormTags.NOTE_POPUP).layoutBounds()
        assertTrue("panel ${panel.right - panel.left} wide", (panel.right - panel.left).value <= 512.5f)
        rule.onNodeWithContentDescription("Close note").performClick()
        rule.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun theBottomSheetHasTheControlRadiusOnItsTopCornersOnly() {
        val density = Density(2f)
        val outline = NoteSheetShape.createOutline(Size(400f, 300f), LayoutDirection.Ltr, density)
        val r = (outline as Outline.Rounded).roundRect
        val radius = with(density) { FormMetrics.ControlRadius.toPx() }
        assertEquals(radius, r.topLeftCornerRadius.x, 0.01f)
        assertEquals(radius, r.topRightCornerRadius.x, 0.01f)
        assertEquals(0f, r.bottomLeftCornerRadius.x, 0.01f)
        assertEquals(0f, r.bottomRightCornerRadius.x, 0.01f)
    }

    @Test
    fun aNoteThatLeavesTheDocumentWhileOpenClosesWithoutACrash() {
        val withNote = Docs.state(doc)
        val withoutNote = Docs.state(
            Docs.json(
                """{"version":2,"sections":[
                  {"id":"s","role":"content","rows":[{"id":"r","blocks":[
                    {"id":"t1","type":"text","content":"See <a data-note=\"n1\">the coupling note</a> first."}
                  ]}]}
                ]}""",
            ),
        )
        var current by mutableStateOf(withNote)
        rule.setContent { Forced(400.dp) { FormDocumentView(current, FormHost()) } }
        rule.waitForIdle()
        tapOn("the coupling note")
        assertEquals(1, titleCount())

        rule.runOnIdle { current = withoutNote }
        rule.waitForIdle()
        assertEquals(0, titleCount())
        rule.onAllNodesWithContentDescription("Close note").assertCountEquals(0)
        // The form is still drawn; the link is plain text now that its note is gone.
        rule.onNode(hasText("the coupling note", substring = true)).assertExists()

        // Putting the note back does not reopen it on its own.
        rule.runOnIdle { current = withNote }
        rule.waitForIdle()
        assertEquals(0, titleCount())
    }
}
