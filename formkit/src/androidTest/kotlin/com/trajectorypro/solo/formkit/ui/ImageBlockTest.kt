package com.trajectorypro.solo.formkit.ui

import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.ui.blocks.ImageStateKey
import com.trajectorypro.solo.formkit.ui.blocks.imagePlaceholderTag
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageBlockTest {
    @get:Rule
    val rule = createComposeRule()

    /** Sections pad 16 dp a side, so this form width leaves a 300 dp cell. */
    private val CELL_300 = 332.dp

    private val onePixelPng =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"

    private fun image(extra: String = "", src: String = "pump.jpg") =
        """{"id":"img","type":"image","src":"$src"$extra}"""

    private fun show(doc: JsonObject, resolver: ImageResolver = DefaultImageResolver, width: Dp = CELL_300) {
        val state = Docs.state(doc)
        rule.setContent { Forced(width) { FormDocumentView(state, FormHost(imageResolver = resolver)) } }
        rule.waitForIdle()
    }

    private fun box() = rule.onNodeWithTag("control:img")
    private fun cell() = rule.onNodeWithTag("block:img")

    private fun state(expected: String) = SemanticsMatcher("image state $expected") { it.config.getOrNull(ImageStateKey) == expected }

    @Test
    fun aDataUriRendersWithNoPlaceholder() {
        show(Docs.oneRow(image(src = onePixelPng)))
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag("control:img").fetchSemanticsNodes().firstOrNull()
                ?.config?.getOrNull(ImageStateKey) == "loaded"
        }
        rule.onAllNodesWithTag(imagePlaceholderTag("img")).assertCountEquals(0)
    }

    @Test
    fun anUnresolvableSrcShowsItsTextInAPlaceholder() {
        show(Docs.oneRow(image()))
        rule.onNodeWithTag(imagePlaceholderTag("img")).assertExists()
        rule.onNodeWithText("pump.jpg").assertExists()
        box().assert(state("placeholder"))
    }

    @Test
    fun aLoadErrorFallsBackToThePlaceholder() {
        show(Docs.oneRow(image(src = "x")), resolver = { "https://example.invalid/pump.jpg" })
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(imagePlaceholderTag("img")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("x").assertExists()
    }

    @Test
    fun aspectRatioSetsTheBoxHeight() {
        show(Docs.oneRow(image(""","layout":{"aspectRatio":"4/3"}""")))
        val cellW = cell().layoutBounds().let { it.right - it.left }
        val b = box().layoutBounds()
        assertEquals(cellW.value, (b.right - b.left).value, 1f)
        assertEquals(cellW.value * 3 / 4, (b.bottom - b.top).value, 1f)
        assertEquals(225f, (b.bottom - b.top).value, 1f)
    }

    @Test
    fun scalePercentTakesThatShareOfTheCellWidth() {
        show(Docs.oneRow(image(""","scalePercent":50,"layout":{"aspectRatio":"1/1"}""")))
        val cellW = cell().layoutBounds().let { it.right - it.left }
        val b = box().layoutBounds()
        assertEquals(cellW.value / 2, (b.right - b.left).value, 1f)
        assertEquals(cell().layoutBounds().left.value, b.left.value, 1f)
    }

    @Test
    fun alignEndMovesTheBoxToTheCellEnd() {
        show(Docs.oneRow(image(""","scalePercent":50,"layout":{"aspectRatio":"1/1","align":"end"}""")))
        val c = cell().layoutBounds()
        val b = box().layoutBounds()
        assertEquals(c.right.value, b.right.value, 1f)
    }

    @Test
    fun noAlignSitsAtTheStart() {
        show(Docs.oneRow(image(""","scalePercent":50,"layout":{"aspectRatio":"1/1"}""")))
        assertEquals(cell().layoutBounds().left.value, box().layoutBounds().left.value, 1f)
    }
}
