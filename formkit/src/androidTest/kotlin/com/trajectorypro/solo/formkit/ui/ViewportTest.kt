package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.formkit.ui.Docs.withTallContent
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ViewportTest {
    @get:Rule
    val rule = createComposeRule()

    private val height = 600f

    private fun show(mode: FooterMode, doc: JsonObject = Docs.kitchenSink().withTallContent()) {
        val state = Docs.state(doc)
        rule.setContent { Forced(380.dp, height.dp) { FormDocumentView(state, FormHost(footerMode = mode)) } }
        rule.waitForIdle()
    }

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).layoutBounds()

    @Test
    fun stickyFooterStaysPutWhileTheContentScrolls() {
        show(FooterMode.STICKY)
        val footer = FormTags.section("ks-footer")
        val before = bounds(footer)
        val headerBefore = bounds(FormTags.block("ks-header"))
        rule.onNodeWithTag(FormTags.SCROLL).performScrollToNode(hasTestTag(FormTags.block("tall-40")))
        rule.waitForIdle()
        assertTrue("content scrolled", bounds(FormTags.block("ks-header")).top < headerBefore.top)
        assertEquals(before, bounds(footer))
        // The footer ends at the bottom of the viewport, behind a 1 dp line right under the scroll region.
        assertEquals(height, before.bottom.value, 0.5f)
        val line = bounds(FormTags.FOOTER_RULE)
        assertEquals(1f, (line.bottom - line.top).value, 0.5f)
        assertEquals(before.top.value, line.bottom.value, 0.5f)
        assertEquals(bounds(FormTags.SCROLL).bottom.value, line.top.value, 0.5f)
    }

    @Test
    fun flowFooterScrollsWithTheContent() {
        show(FooterMode.FLOW)
        val footer = FormTags.section("ks-footer")
        val before = bounds(footer)
        assertTrue("footer starts below the viewport: $before", before.top.value > height)
        rule.onNodeWithTag(FormTags.SCROLL).performScrollToNode(hasTestTag(footer))
        rule.waitForIdle()
        val after = bounds(footer)
        assertTrue("footer moved up: $before -> $after", after.top < before.top)
        assertTrue("footer now on screen: $after", after.bottom.value <= height + 0.5f)
        // Same 1 dp line, after the last content row and its section's md bottom padding.
        val line = bounds(FormTags.FOOTER_RULE)
        assertEquals(1f, (line.bottom - line.top).value, 0.5f)
        assertEquals(after.top.value, line.bottom.value, 0.5f)
        assertEquals(bounds(FormTags.block("tall-40")).bottom.value + 16f, line.top.value, 0.5f)
    }

    @Test
    fun footerListedFirstIsStillDrawnBelowTheContent() {
        val doc = Docs.json(
            """{"version":2,"sections":[
              {"id":"f","role":"footer","rows":[{"id":"fr","blocks":[{"id":"ft","type":"text","content":"Footer"}]}]},
              {"id":"c","role":"content","rows":[{"id":"cr","blocks":[{"id":"ct","type":"text","content":"Content"}]}]}
            ]}""",
        )
        var mode by mutableStateOf(FooterMode.STICKY)
        val state = Docs.state(doc)
        rule.setContent { Forced(380.dp, height.dp) { FormDocumentView(state, FormHost(footerMode = mode)) } }
        for (m in FooterMode.entries) {
            mode = m
            rule.waitForIdle()
            val content = bounds(FormTags.section("c"))
            val footer = bounds(FormTags.section("f"))
            assertTrue("$m: footer ${footer.top} below content ${content.bottom}", footer.top >= content.bottom)
        }
    }
}
