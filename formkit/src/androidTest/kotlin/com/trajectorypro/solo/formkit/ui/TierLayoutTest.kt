package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.ui.Docs.editBlock
import com.trajectorypro.solo.formkit.ui.Docs.with
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class TierLayoutTest {
    @get:Rule
    val rule = createComposeRule()

    private var width by mutableStateOf(380.dp)

    private fun show(state: StepFormState) {
        rule.setContent { Forced(width) { FormDocumentView(state, FormHost()) } }
        rule.waitForIdle()
    }

    private fun tier(): String =
        rule.onNodeWithTag(FormTags.VIEWPORT).fetchSemanticsNode().config[FormTierKey]

    private fun at(w: Dp) {
        width = w
        rule.waitForIdle()
    }

    @Test
    fun tierFollowsTheViewportWidth() {
        show(Docs.state(Docs.kitchenSink()))
        val expected = listOf(
            380 to "phone", 768 to "tablet", 1440 to "base",
            599 to "phone", 600 to "tablet", 1023 to "tablet", 1024 to "base",
        )
        for ((w, t) in expected) {
            at(w.dp)
            assertEquals("tier at $w dp", t, tier())
        }
        rule.onNode(SemanticsMatcher.expectValue(FormTierKey, "base")).assertExists()
    }

    @Test
    fun desktopPutsInputAndTextareaSideBySideAtTheGridWidth() {
        width = 1440.dp
        show(Docs.state(Docs.kitchenSink()))
        val input = rule.onNodeWithTag(FormTags.block("ks-input")).layoutBounds()
        val area = rule.onNodeWithTag(FormTags.block("ks-textarea")).layoutBounds()
        assertEquals(input.top.value, area.top.value, 0.5f)
        // Row ks-r2 has gap lg (24 dp); the row is the viewport minus the section's md padding.
        val rowWidth = 1440f - 2 * 16f
        val expected = (rowWidth - 11 * 24f) / 12 * 6 + 5 * 24f
        for (b in listOf(input, area)) {
            val w = (b.right - b.left).value
            assertTrue("width $w, expected $expected", abs(w - expected) <= 1f)
        }
        // Side by side: the textarea starts one gap after the input.
        assertEquals(input.right.value + 24f, area.left.value, 1f)
    }

    @Test
    fun phoneStacksInputAndTextarea() {
        width = 380.dp
        show(Docs.state(Docs.kitchenSink()))
        val input = rule.onNodeWithTag(FormTags.block("ks-input")).layoutBounds()
        val area = rule.onNodeWithTag(FormTags.block("ks-textarea")).layoutBounds()
        assertTrue("textarea top ${area.top} below input bottom ${input.bottom}", area.top > input.bottom)
        assertEquals(input.left.value, area.left.value, 0.5f)
    }

    @Test
    fun blockHiddenOnPhoneHasNoNodeOnPhoneOnly() {
        val doc = Docs.kitchenSink().editBlock("ks-text") {
            it.with("layout", Docs.json("""{"visible":{"base":true,"phone":false}}"""))
        }
        width = 380.dp
        show(Docs.state(doc))
        rule.onAllNodesWithTag(FormTags.block("ks-text")).assertCountEquals(0)
        rule.onNodeWithTag(FormTags.block("ks-header")).assertExists()
        at(768.dp)
        rule.onNodeWithTag(FormTags.block("ks-text")).assertExists()
    }

    @Test
    fun widthChangeReTiersWithoutRecreatingTheState() {
        val created = mutableListOf<StepFormState>()
        width = 380.dp
        rule.setContent {
            val state = remember { Docs.state(Docs.kitchenSink()).also { created += it } }
            Forced(width) { FormDocumentView(state, FormHost()) }
        }
        rule.waitForIdle()
        assertEquals("phone", tier())
        val timersBefore = created.single().timers.value
        at(1440.dp)
        assertEquals("base", tier())
        assertEquals(1, created.size)
        assertSame(timersBefore, created.single().timers.value)
        val input = rule.onNodeWithTag(FormTags.block("ks-input")).layoutBounds()
        val area = rule.onNodeWithTag(FormTags.block("ks-textarea")).layoutBounds()
        assertEquals(input.top.value, area.top.value, 0.5f)
    }
}
