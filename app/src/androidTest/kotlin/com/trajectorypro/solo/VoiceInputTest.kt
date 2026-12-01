package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.ui.ImportFlow
import com.trajectorypro.solo.library.ui.LibraryScreen
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import com.trajectorypro.solo.voice.LocalSpeechSource
import com.trajectorypro.solo.voice.SpeechSource
import com.trajectorypro.solo.voice.VOICE_NEEDS_NETWORK
import com.trajectorypro.solo.voice.VOICE_NO_MATCH
import com.trajectorypro.solo.voice.VOICE_UNAVAILABLE
import com.trajectorypro.solo.voice.VoiceAvailability
import com.trajectorypro.solo.voice.VoiceNetworkException
import com.trajectorypro.solo.voice.VoiceNoMatchException
import com.trajectorypro.solo.voice.VoiceUnavailableException
import com.trajectorypro.solo.voice.speechErrorFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private class FakeSpeech(
    val availability: VoiceAvailability = VoiceAvailability.READY,
    val result: String? = null,
    val failure: Exception? = null,
) : SpeechSource {
    @Volatile var listens = 0
    override fun availability() = availability
    override suspend fun listen(): String? { listens++; failure?.let { throw it }; return result }
}

/** Listens until cancelled (the second tap). */
private class EndlessSpeech : SpeechSource {
    @Volatile var listens = 0
    @Volatile var cancelled = false
    override fun availability() = VoiceAvailability.READY
    override suspend fun listen(): String? {
        listens++
        try {
            awaitCancellation()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        }
    }
}

/**
 * Listens until cancelled, then holds its cleanup until [release]: the platform recogniser's cancelled listen also
 * finishes a dispatch later, after a fast second tap may already have started the next one.
 */
private class SlowStopSpeech : SpeechSource {
    @Volatile var listens = 0
    @Volatile var cancels = 0
    private val gate = CompletableDeferred<Unit>()
    fun release() { gate.complete(Unit) }
    override fun availability() = VoiceAvailability.READY
    override suspend fun listen(): String? {
        listens++
        try {
            awaitCancellation()
        } catch (e: CancellationException) {
            cancels++
            withContext(NonCancellable) { gate.await() }
            throw e
        }
    }
}

/**
 * Plan 5 Task 11: the microphone in form fields and in the Library search, over a fake [SpeechSource]. RECORD_AUDIO
 * is granted (uiautomation) for every test; the refused-permission copy is not covered here (the system dialog is not drivable
 * from a compose rule).
 */
@RunWith(AndroidJUnit4::class)
class VoiceInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun grantMicrophone() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.grantRuntimePermission(inst.targetContext.packageName, android.Manifest.permission.RECORD_AUDIO)
    }

    private val runs = FakeRunGateway()
    private lateinit var nav: NavHostController

    private fun doc(vararg blocks: String): JsonElement =
        Json.parseToJsonElement("""{"version":2,"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[${blocks.joinToString(",")}]}]}]}""")

    private fun input(mode: String?): String {
        val m = if (mode != null) ",\"inputMode\":\"$mode\"" else ""
        return "{\"id\":\"b1\",\"type\":\"textInput\",\"fieldName\":\"f\"$m}"
    }

    private fun showRun(speech: SpeechSource, vararg blocks: String) {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1", form = doc(*blocks))
        runs.specs["i1"] = JsonObject(emptyMap())
        compose.setContent {
            CompositionLocalProvider(LocalSpeechSource provides speech) {
                val n = rememberNavController().also { nav = it }
                NavHost(n, startDestination = Routes.RUNNING) {
                    composable(Routes.RUNNING) { Text("Running") }
                    composable(Routes.HISTORY_DETAIL) { Text("History") }
                    runRoute(n, runs, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) })
                }
            }
        }
        compose.runOnIdle { nav.navigate(Routes.run("i1")) }
        compose.waitUntil(10_000) { has("control:b1") }
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun copy(s: String) = compose.onAllNodes(hasText(s), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun desc(d: String) = compose.onAllNodes(hasContentDescription(d), useUnmergedTree = true)
    private fun fieldText() = tag("control:b1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun dictate() = compose.onAllNodes(hasContentDescription("Dictate"))[0].performSemanticsAction(SemanticsActions.OnClick)
    private fun idle() = desc("Listening").fetchSemanticsNodes().isEmpty() && desc("Dictate").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun readyAppendsTheDictatedTextToATextField() {
        val speech = FakeSpeech(result = "two eggs")
        showRun(speech, input(null))
        tag("control:b1").performTextInput("buy ")
        dictate()
        compose.waitUntil(5_000) { fieldText() == "buy two eggs" }
        assertEquals(1, speech.listens)
    }

    @Test
    fun aNumberFieldRefusesDictationWithLetters() {
        val speech = FakeSpeech(result = "12 apples")
        showRun(speech, input("number"))
        dictate()
        compose.waitUntil(5_000) { speech.listens == 1 && idle() }
        compose.waitForIdle()
        // FormKit's number filter refuses a whole edit that carries letters, so the field stays as it was.
        assertEquals("", fieldText())
    }

    @Test
    fun aNumberFieldTakesDigitsFromDictation() {
        showRun(FakeSpeech(result = "12"), input("number"))
        dictate()
        compose.waitUntil(5_000) { fieldText() == "12" }
    }

    @Test
    fun needsNetworkShowsTheCopyAndInsertsNothing() {
        val speech = FakeSpeech(VoiceAvailability.NEEDS_NETWORK, "two eggs")
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_NEEDS_NETWORK) }
        assertEquals("Voice input needs a network connection on this device.", VOICE_NEEDS_NETWORK)
        assertEquals(0, speech.listens)
        assertEquals("", fieldText())
    }

    @Test
    fun aNetworkFailureWhileListeningShowsTheNeedsNetworkCopyAndInsertsNothing() {
        val speech = FakeSpeech(failure = VoiceNetworkException("recognition error 2"))
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_NEEDS_NETWORK) }
        assertEquals(1, speech.listens)
        assertEquals("", fieldText())
        assertTrue(idle())
    }

    @Test
    fun anotherListenFailureInsertsNothingAndShowsNoCopy() {
        val speech = FakeSpeech(failure = IllegalStateException("boom"))
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { speech.listens == 1 && idle() }
        assertEquals("", fieldText())
        assertTrue(!has("voice-message"))
    }

    @Test
    fun theMessageIsOutsideTheFieldSoTheFieldKeepsItsWidth() {
        showRun(FakeSpeech(VoiceAvailability.NEEDS_NETWORK), input(null))
        val before = tag("control:b1").fetchSemanticsNode().size.width
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_NEEDS_NETWORK) }
        compose.waitForIdle()
        assertEquals(before, tag("control:b1").fetchSemanticsNode().size.width)
    }

    @Test
    fun unavailableShowsItsCopy() {
        showRun(FakeSpeech(VoiceAvailability.UNAVAILABLE), input(null))
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_UNAVAILABLE) }
        assertEquals("Voice input isn't available on this device.", VOICE_UNAVAILABLE)
    }

    @Test
    fun noMatchInsertsNothingAndReturnsToIdle() {
        val speech = FakeSpeech(result = null)
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { speech.listens == 1 && idle() }
        assertTrue(idle())
        assertEquals("", fieldText())
    }

    @Test
    fun aSecondTapWhileListeningStopsAndReturnsToIdle() {
        val speech = EndlessSpeech()
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { desc("Listening").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, speech.listens)
        compose.onAllNodes(hasContentDescription("Listening"))[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { idle() }
        assertTrue(speech.cancelled)
        assertEquals(1, speech.listens) // the stop tap did not start another listen
        assertEquals("", fieldText())
        assertTrue(!has("voice-message"))
    }

    @Test
    fun aTapBeforeTheStoppedListenCleansUpKeepsTheNewListenStoppable() {
        val speech = SlowStopSpeech()
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { desc("Listening").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasContentDescription("Listening"))[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { idle() }
        dictate() // the first listen is cancelled but has not finished cleaning up
        compose.waitUntil(5_000) { speech.listens == 2 }
        compose.runOnIdle { speech.release() } // now the first listen's cleanup runs
        compose.waitForIdle()
        assertTrue("the second listen still shows as listening", desc("Listening").fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodes(hasContentDescription("Listening"))[0].performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { idle() }
        assertEquals("both listens were stopped", 2, speech.cancels)
    }

    @Test
    fun aMissingLanguageShowsTheUnavailableCopy() {
        val speech = FakeSpeech(failure = VoiceUnavailableException("recognition error 13"))
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_UNAVAILABLE) }
        assertEquals("", fieldText())
        assertTrue(idle())
    }

    @Test
    fun nothingHeardAsksToTryAgain() {
        val speech = FakeSpeech(failure = VoiceNoMatchException("recognition error 7"))
        showRun(speech, input(null))
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_NO_MATCH) }
        assertEquals("Didn't catch that — try again.", VOICE_NO_MATCH)
        assertEquals("", fieldText())
        assertTrue(idle())
    }

    @Test
    fun recognizerErrorsMapToTheirCopy() {
        assertTrue(speechErrorFailure(12) is VoiceUnavailableException) // ERROR_LANGUAGE_NOT_SUPPORTED
        assertTrue(speechErrorFailure(13) is VoiceUnavailableException) // ERROR_LANGUAGE_UNAVAILABLE
        assertTrue(speechErrorFailure(7) is VoiceNoMatchException) // ERROR_NO_MATCH
        assertTrue(speechErrorFailure(6) is VoiceNoMatchException) // ERROR_SPEECH_TIMEOUT
        assertTrue(speechErrorFailure(2) is VoiceNetworkException) // ERROR_NETWORK
        assertTrue(speechErrorFailure(1) is VoiceNetworkException) // ERROR_NETWORK_TIMEOUT
        assertTrue(speechErrorFailure(4) is VoiceNetworkException) // ERROR_SERVER
        assertNull(speechErrorFailure(8)) // ERROR_RECOGNIZER_BUSY
        assertNull(speechErrorFailure(5)) // ERROR_CLIENT
    }

    // ── Library search ──

    private fun lineage(id: Long, oid: String, name: String) = LineageView(
        oid,
        MasterSummary(
            id = id, key = EntryKey(oid, "1.0.0", "Effective"), name = name, libraryName = null, description = null,
            needsV2Reasons = emptyList(), warnings = emptyList(), importedAt = 1_700_000_000_000L + id, sourceName = null,
        ),
        0, emptyList(),
    )

    @Test
    fun theLibrarySearchShowsAMessageBelowTheFieldAndKeepsItsWidth() {
        val gw = FakeLibrary(listOf(lineage(1, "cb", "Brulee")))
        compose.setContent {
            CompositionLocalProvider(LocalSpeechSource provides FakeSpeech(VoiceAvailability.NEEDS_NETWORK)) {
                LibraryScreen(gw, ImportFlow(gw))
            }
        }
        compose.waitUntil(5_000) { has("row:cb") }
        val before = tag("search").fetchSemanticsNode().size.width
        dictate()
        compose.waitUntil(5_000) { copy(VOICE_NEEDS_NETWORK) }
        compose.waitForIdle()
        assertEquals(before, tag("search").fetchSemanticsNode().size.width)
    }

    @Test
    fun theLibrarySearchMicFillsTheQueryAndFiltersTheList() {
        val gw = FakeLibrary(listOf(lineage(1, "cb", "Brulee"), lineage(2, "so", "Soup")))
        compose.setContent {
            CompositionLocalProvider(LocalSpeechSource provides FakeSpeech(result = "soup")) {
                LibraryScreen(gw, ImportFlow(gw))
            }
        }
        compose.waitUntil(5_000) { has("row:cb") && has("row:so") }
        dictate()
        compose.waitUntil(5_000) { has("row:so") && !has("row:cb") }
    }
}
