package com.trajectorypro.solo.formkit.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.formkit.ui.blocks.VideoEmbedRefererKey
import com.trajectorypro.solo.formkit.ui.blocks.VideoEmbedUrlKey
import com.trajectorypro.solo.formkit.ui.blocks.VideoPlayWhenReadyKey
import com.trajectorypro.solo.formkit.ui.blocks.videoPlayerTag
import com.trajectorypro.solo.formkit.ui.blocks.videoPosterTag
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoBlockTest {
    @get:Rule
    val rule = createComposeRule()

    private fun video(src: String, extra: String = "") = """{"id":"vid","type":"video","src":"$src"$extra}"""

    private fun show(doc: JsonObject, host: FormHost = FormHost(), width: androidx.compose.ui.unit.Dp = 320.dp) {
        val state = Docs.state(doc)
        rule.setContent { Forced(width) { FormDocumentView(state, host) } }
        rule.waitForIdle()
    }

    @Test
    fun aDirectUrlShowsThePosterAndNoPlayerUntilTheTap() {
        show(Docs.oneRow(video("https://example.invalid/clip.mp4", ""","posterUrl":"https://example.invalid/p.jpg"""")))
        rule.onNodeWithTag(videoPosterTag("vid")).assertExists()
        rule.onNodeWithContentDescription("Play video").assert(hasClickAction())
        rule.onAllNodesWithTag(videoPlayerTag("vid")).assertCountEquals(0)

        rule.onNodeWithTag(videoPosterTag("vid")).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(videoPlayerTag("vid")).assertExists()
        rule.onAllNodesWithTag(videoPosterTag("vid")).assertCountEquals(0)
    }

    private val onePixelPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
        0x89.toByte(), 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01,
        0x00, 0x00, 0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00, 0x00, 0x00, 0x00, 0x49, 0x45,
        0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
    )

    @Test
    fun aPackagePosterIsRequestedFromTheResolverAndTheButtonShows() {
        val calls = mutableListOf<String>()
        val host = FormHost(imageResolver = ImageResolver { src -> calls += src; if (src == "poster.png") onePixelPng else null })
        show(Docs.oneRow(video("https://example.invalid/clip.mp4", ""","posterUrl":"poster.png"""")), host)
        assertTrue(calls.contains("poster.png"))
        rule.onNodeWithTag(videoPosterTag("vid")).assertExists()
        rule.onNodeWithContentDescription("Play video").assert(hasClickAction())
    }

    @Test
    fun anHttpPosterBypassesTheResolver() {
        val calls = mutableListOf<String>()
        val host = FormHost(imageResolver = ImageResolver { src -> calls += src; null })
        show(Docs.oneRow(video("https://example.invalid/clip.mp4", ""","posterUrl":"https://example.invalid/p.jpg"""")), host)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aPosterTheResolverCannotFindStillShowsThePlayButton() {
        val host = FormHost(imageResolver = ImageResolver { null })
        show(Docs.oneRow(video("https://example.invalid/clip.mp4", ""","posterUrl":"missing.png"""")), host)
        rule.onNodeWithTag(videoPosterTag("vid")).assertExists()
        rule.onNodeWithContentDescription("Play video").assert(hasClickAction())
    }

    @Test
    fun theBoxIsSixteenByNineByDefault() {
        show(Docs.oneRow(video("https://example.invalid/clip.mp4")))
        val b = rule.onNodeWithTag("control:vid").layoutBounds()
        assertEquals((b.right - b.left).value * 9 / 16, (b.bottom - b.top).value, 1f)
    }

    @Test
    fun aYouTubeSrcLoadsTheNocookieEmbedInAWebView() {
        show(Docs.oneRow(video("https://www.youtube.com/watch?v=dQw4w9WgXcQ")))
        rule.onAllNodesWithTag(videoPosterTag("vid")).assertCountEquals(0)
        val withUrl = SemanticsMatcher.keyIsDefined(VideoEmbedUrlKey)
        rule.waitUntil(5_000) { rule.onAllNodes(withUrl).fetchSemanticsNodes().isNotEmpty() }
        val url = rule.onNode(withUrl).fetchSemanticsNode().config[VideoEmbedUrlKey]
        assertEquals("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ", url)
        // Error 153 without it: the request the WebView really made carries an app-identifying https Referer.
        val sent = SemanticsMatcher.keyIsDefined(VideoEmbedRefererKey)
        rule.waitUntil(10_000) { rule.onAllNodes(sent).fetchSemanticsNodes().isNotEmpty() }
        val referer = rule.onNode(sent).fetchSemanticsNode().config[VideoEmbedRefererKey]
        // The WebView normalises it to an origin with a trailing slash ("https://{packageName}/").
        val sentUri = android.net.Uri.parse(referer)
        assertEquals("sent Referer was '$referer'", "https", sentUri.scheme)
        assertEquals("sent Referer was '$referer'", InstrumentationRegistry.getInstrumentation().targetContext.packageName, sentUri.host)
    }

    // D12 (phone pass): the test library's half-width YouTube block, at a phone and a tablet width.
    private val halfYouTube = video("https://www.youtube.com/watch?v=dQw4w9WgXcQ", ""","layout":{"span":{"base":6},"aspectRatio":"474/230"}""")
    private val halfText = """{"id":"t","type":"text","content":"Beside","layout":{"span":{"base":6}}}"""
    private fun box(tag: String) = rule.onNodeWithTag(tag).layoutBounds()

    @Test
    fun aYouTubePlayerTooNarrowForYouTubeTakesTheWholeRowAndIsAtLeast200Tall() {
        show(Docs.oneRow(halfYouTube, halfText), width = 400.dp)
        val player = box("control:vid")
        val row = box(com.trajectorypro.solo.formkit.ui.FormTags.block("vid"))
        assertTrue("player ${player.right - player.left} wide", (player.right - player.left).value > 300f)
        assertTrue("player ${player.bottom - player.top} tall", (player.bottom - player.top).value >= 199.5f)
        assertTrue("the text moved under the player", box(com.trajectorypro.solo.formkit.ui.FormTags.block("t")).top >= row.bottom)
    }

    @Test
    fun aYouTubePlayerWideEnoughKeepsItsCell() {
        show(Docs.oneRow(halfYouTube, halfText), width = 900.dp)
        val player = box("control:vid")
        val text = box(com.trajectorypro.solo.formkit.ui.FormTags.block("t"))
        assertTrue("player ${player.right - player.left} wide", (player.right - player.left).value < 460f)
        assertEquals("the text stays beside it", player.top.value, text.top.value, 1f)
        assertTrue("player ${player.bottom - player.top} tall", (player.bottom - player.top).value >= 199.5f)
    }

    @Test
    fun aNarrowDirectVideoKeepsItsCellAndItsRatio() {
        show(Docs.oneRow(video("https://example.invalid/clip.mp4", ""","layout":{"span":{"base":6},"aspectRatio":"474/230"}"""), halfText), width = 400.dp)
        val player = box("control:vid")
        val w = (player.right - player.left).value
        assertTrue("player $w wide", w < 220f)
        assertEquals(w * 230 / 474, (player.bottom - player.top).value, 1f)
    }

    private class FakeOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test
    fun stoppingTheHostPausesThePlayerAndDoesNotResumeIt() {
        val owner = FakeOwner()
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        val state = Docs.state(Docs.oneRow(video("https://example.invalid/clip.mp4")))
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                Forced(320.dp) { FormDocumentView(state, FormHost()) }
            }
        }
        rule.onNodeWithTag(videoPosterTag("vid")).performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(SemanticsMatcher.keyIsDefined(VideoPlayWhenReadyKey)).fetchSemanticsNodes().isNotEmpty() }
        fun playWhenReady(): Boolean {
            val read = rule.onNode(SemanticsMatcher.keyIsDefined(VideoPlayWhenReadyKey)).fetchSemanticsNode().config[VideoPlayWhenReadyKey]
            return rule.runOnUiThread { read() }
        }
        // Control: the tap asked for playback (no network needed for the flag).
        assertTrue(playWhenReady())
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.CREATED } // ON_STOP
        rule.waitForIdle()
        assertFalse(playWhenReady())
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED } // ON_START, ON_RESUME
        rule.waitForIdle()
        assertFalse("never auto-resumed", playWhenReady())
    }
}
