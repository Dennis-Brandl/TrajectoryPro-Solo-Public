package com.trajectorypro.solo

import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasClickAction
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
import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.SignatureCodes
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.ui.StepBarTags
import com.trajectorypro.solo.run.RunCopy
import com.trajectorypro.solo.run.RunGateway
import com.trajectorypro.solo.run.RuntimeRunGateway
import com.trajectorypro.solo.run.SIGNATURE_NO_NAME
import com.trajectorypro.solo.run.SignReadiness
import com.trajectorypro.solo.run.SignResult
import com.trajectorypro.solo.run.SignatureFlow
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.settings.SettingsStore
import com.trajectorypro.solo.shell.Routes
import com.trajectorypro.solo.shell.runRoute
import com.trajectorypro.solo.signature.DeviceSignatures
import com.trajectorypro.solo.signature.SignaturePrompt
import androidx.lifecycle.Lifecycle
import com.trajectorypro.solo.signature.availabilityCode
import com.trajectorypro.solo.signature.methodOf
import com.trajectorypro.solo.signature.promptErrorCode
import com.trajectorypro.solo.signature.promptHostCode
import com.trajectorypro.solo.signature.promptSubtitle
import com.trajectorypro.solo.signature.promptTitle
import com.trajectorypro.solo.signature.signatureAuthenticators
import com.trajectorypro.solo.signature.signatureMeaning
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Plan 5 Task 10: e-signatures through the device screen lock. The real BiometricPrompt cannot be driven in
 * instrumentation, so the run screen gets a fake [SignatureFlow] that does what `SignaturePrompt` does on success
 * (put a `Verified` into the [DeviceSignatures] holder the engine reads); the prompt's own mapping is tested as pure
 * functions, and its pre-prompt checks (name, device lock) on the real class.
 */
@RunWith(AndroidJUnit4::class)
class SignatureFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "signature-${UUID.randomUUID()}.db"
    private val settingsFile = "settings-sig-${UUID.randomUUID()}"
    private var runtime: EngineRuntime? = null
    private lateinit var nav: NavHostController

    @After fun tearDown() {
        runtime?.let { runCatching { it.close() } }
        ctx.deleteDatabase(dbName)
        File(ctx.filesDir, "datastore/$settingsFile.preferences_pb").delete()
    }

    /**
     * Signs like `SignaturePrompt` after a satisfied prompt: the name from [name], method `biometric`, the result
     * put into [holder]. [refuse] set: refuses with it instead. Records every [sign] and [release].
     */
    private class FakeSignatures(
        private val holder: DeviceSignatures,
        private val name: Flow<String>,
        var refuse: String? = null,
    ) : SignatureFlow {
        val asked = CopyOnWriteArrayList<StepView>()
        val released = CopyOnWriteArrayList<StepView>()
        override val readiness: Flow<SignReadiness> =
            name.map { SignReadiness(it, if (it.isBlank()) SIGNATURE_NO_NAME else null) }

        override suspend fun sign(step: StepView): SignResult {
            asked += step
            refuse?.let { return SignResult.Refused(it) }
            val n = name.first()
            if (n.isBlank()) return SignResult.Refused(SIGNATURE_NO_NAME)
            val v = SignatureCheck.Verified(n, "biometric")
            holder.put(step.instanceId, step.stepRowId, v)
            return SignResult.Signed(v)
        }

        override fun release(step: StepView) {
            released += step
            holder.clear(step.instanceId, step.stepRowId)
        }
    }

    private fun show(gw: RunGateway, signatures: SignatureFlow, instanceId: String) {
        compose.setContent {
            val n = rememberNavController().also { nav = it }
            NavHost(n, startDestination = Routes.RUNNING) {
                composable(Routes.RUNNING) { Text("Running") }
                composable(Routes.HISTORY_DETAIL) { Text("History") }
                runRoute(n, gw, StubLibrary(), onLeave = { n.popBackStack(Routes.RUNNING, inclusive = false) }, signatures = signatures)
            }
        }
        compose.runOnIdle { nav.navigate(Routes.run(instanceId)) }
    }

    private fun tag(t: String): SemanticsNodeInteraction = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun has(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun hasCopy(s: String) = compose.onAllNodes(hasText(s), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun text(t: String): String? = runCatching {
        tag(t).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    }.getOrNull()
    private fun enabled(t: String) = has(t) && runCatching { tag(t).assertIsEnabled(); true }.getOrDefault(false)
    private fun click(t: String) = tag(t).performSemanticsAction(SemanticsActions.OnClick)
    private fun awaitTitle(name: String) = compose.waitUntil(10_000) { text("run-title") == name }
    private fun press(t: String) {
        compose.waitUntil(10_000) { enabled(t) }
        click(t)
    }

    private fun sample(): JsonObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("samples/Test_of_E-Signatures(1.0.0).WFmaster")
            ?: error("missing the e-signature sample")
        return Json.parseToJsonElement(stream.use { it.readBytes().toString(Charsets.UTF_8) }).jsonObject
    }

    /**
     * The vendored `Test_of_E-Signatures(1.0.0)` (engine testFixtures `samples/`, the plain-spec twin of the
     * library's `.WFmasterX`): three signed Continue steps, then Yes/No answered No (no prompt) and Retry Signing No.
     */
    @Test
    fun continueSignsWithTheSettingsNameAndTheHistoryKeepsTheAuthoredRole() {
        val holder = DeviceSignatures()
        val rt = EngineRuntime(ctx, dbName = dbName, signatures = holder).also { runtime = it }
        val gw = RuntimeRunGateway(rt)
        val settings = SettingsStore(ctx, settingsFile)
        runBlocking { settings.setSignerName("  Ada Lovelace ") }
        val sig = FakeSignatures(holder, settings.settings.map { it.signerName })
        val run = runBlocking { gw.start(sample(), emptyMap()) }
        show(gw, sig, run.instanceId)

        awaitTitle("Anyone Can Sign")
        compose.waitUntil(5_000) { hasCopy(RunCopy.signatureHint("Ada Lovelace")) }
        press("button:375723199641419776")
        awaitTitle("Requires a Second Signature")
        press("button:375723370290872320")
        awaitTitle("Requires Any Time Sheet Approver")
        press("button:375723449894567936")
        awaitTitle("Yes/No")
        assertEquals(3, sig.asked.size)
        press("button:375723548129361920") // No: answered without a prompt
        awaitTitle("Retry Signing")
        press("button:375723761099341824") // No - Exit
        compose.waitUntil(15_000) { text("run-finished") == RunCopy.finished("Completed") }
        assertEquals("No never asks for a signature", 3, sig.asked.size)
        // Accepted cleared each holder entry.
        assertEquals(3, sig.released.size)
        for (v in sig.asked) assertEquals(SignatureCheck.Refused(SignatureCodes.REQUIRED), holder.verify(v.instanceId, v.stepRowId))

        val record = runBlocking {
            withTimeout(5_000) {
                var h = gw.historyOfInstance(run.instanceId)
                while (h == null) { kotlinx.coroutines.delay(50); h = gw.historyOfInstance(run.instanceId) }
                gw.historyRecord(h.id)!!
            }
        }
        val signed = record.signatures.filter { it.outcome == "signed" }
        assertEquals(listOf("Anyone Can Sign", "Requires a Second Signature", "Requires Any Time Sheet Approver"), signed.map { it.stepName })
        assertTrue("no failed rows: ${record.signatures}", record.signatures.all { it.outcome == "signed" })
        for (row in signed) {
            assertEquals("Ada Lovelace", row.signerLoginName)
            assertEquals("biometric", row.method)
            assertEquals(false, row.differentUserEnforced)
            assertEquals(false, row.roleEnforced)
        }
        assertEquals(listOf(null, null, "Time Sheet Approver"), signed.map { it.roleName })
    }

    // ── over a FakeRunGateway ──

    private val runs = FakeRunGateway()

    private fun doc(vararg blocks: String): JsonElement =
        Json.parseToJsonElement("""{"version":2,"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[${blocks.joinToString(",")}]}]}]}""")

    private val nameInput = """{"id":"b1","type":"textInput","fieldName":"name"}"""
    private val esig = """{"id":"e1","type":"esignature","fieldName":"signedBy","meaning":"I approve"}"""

    private fun oneStep(view: StepView) {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep(view.stepRowId, type = view.stepType)))
        runs.stepViews["i1" to view.stepRowId] = view
        runs.specs["i1"] = JsonObject(emptyMap())
    }

    @Test
    fun aCancelledPromptShowsItsCopyKeepsTheTypedValuesAndSendsNothing() {
        oneStep(stepView("i1", "s1", form = doc(nameInput, esig)))
        val holder = DeviceSignatures()
        val sig = FakeSignatures(holder, MutableStateFlow("Ada"), refuse = SignatureCodes.CANCELLED)
        show(runs, sig, "i1")
        compose.waitUntil(10_000) { has("control:b1") }
        compose.waitUntil(5_000) { hasCopy(RunCopy.signatureHint("Ada")) }
        tag("control:b1").performTextInput("typed")
        press(StepBarTags.job(ButtonJob.CONTINUE))
        compose.waitUntil(5_000) { hasCopy("The signature was cancelled.") }
        compose.waitUntil(5_000) { enabled(StepBarTags.job(ButtonJob.CONTINUE)) }
        assertEquals(1, sig.asked.size)
        assertTrue(runs.submits.isEmpty())
        assertEquals("typed value kept", "typed", tag("control:b1").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertNull(holder.peek("i1", "s1"))
    }

    // ── tap to sign (phone pass) ──

    private fun buttonText(t: String) = runCatching {
        compose.onNodeWithTag(t).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    }.getOrNull()

    @Test
    fun aTapOnTheBlockSignsAndContinueThenSubmitsWithoutAskingAgain() {
        oneStep(stepView("i1", "s1", form = doc(nameInput, esig)))
        val holder = DeviceSignatures()
        val sig = FakeSignatures(holder, MutableStateFlow("Ada"))
        show(runs, sig, "i1")
        compose.waitUntil(10_000) { hasCopy(RunCopy.signatureHint("Ada")) }
        val cont = StepBarTags.job(ButtonJob.CONTINUE)
        compose.waitUntil(5_000) { enabled(cont) }
        assertEquals("Sign & Continue", buttonText(cont))
        click("content:e1")
        compose.waitUntil(5_000) { hasCopy("✓ " + RunCopy.signedHint("Ada")) }
        assertEquals(1, sig.asked.size)
        assertTrue("nothing submitted by signing", runs.submits.isEmpty())
        assertTrue("signed in the holder", holder.peek("i1", "s1") != null)
        compose.waitUntil(5_000) { buttonText(cont) == "Continue" }
        // A second tap on the signed block asks nothing.
        assertTrue(compose.onAllNodes(hasTestTag("content:e1").and(hasClickAction()), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        press(cont)
        compose.waitUntil(5_000) { runs.submits.size == 1 }
        assertEquals("Continue reused the tap's signature", 1, sig.asked.size)
    }

    @Test
    fun aRefusedTapShowsItsCopyAndTheBlockCanBeTappedAgain() {
        oneStep(stepView("i1", "s1", form = doc(esig)))
        val sig = FakeSignatures(DeviceSignatures(), MutableStateFlow("Ada"), refuse = SignatureCodes.CANCELLED)
        show(runs, sig, "i1")
        compose.waitUntil(10_000) { hasCopy(RunCopy.signatureHint("Ada")) }
        compose.waitUntil(5_000) { enabled(StepBarTags.job(ButtonJob.CONTINUE)) }
        click("content:e1")
        compose.waitUntil(5_000) { hasCopy("The signature was cancelled.") }
        assertEquals(1, sig.asked.size)
        assertTrue(runs.submits.isEmpty())
        sig.refuse = null
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("content:e1").and(hasClickAction()), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        click("content:e1")
        compose.waitUntil(5_000) { hasCopy("✓ " + RunCopy.signedHint("Ada")) }
        assertEquals(2, sig.asked.size)
    }

    @Test
    fun withNoNameTheBlockIsNotTappable() {
        oneStep(stepView("i1", "s1", form = doc(esig)))
        val sig = FakeSignatures(DeviceSignatures(), MutableStateFlow(""))
        show(runs, sig, "i1")
        compose.waitUntil(10_000) { hasCopy("Add your name in Settings before signing.") }
        assertTrue(compose.onAllNodes(hasTestTag("content:e1").and(hasClickAction()), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertEquals(0, sig.asked.size)
    }

    @Test
    fun withNoNameYesIsDisabledAndNoAnswersWithoutAPrompt() {
        oneStep(stepView("i1", "s1", type = StepType.YES_NO, form = doc(esig)))
        val sig = FakeSignatures(DeviceSignatures(), MutableStateFlow(""))
        show(runs, sig, "i1")
        compose.waitUntil(10_000) { hasCopy("Add your name in Settings before signing.") }
        val yes = StepBarTags.job(ButtonJob.YES)
        val no = StepBarTags.job(ButtonJob.NO)
        compose.waitUntil(5_000) { enabled(no) }
        tag(yes).assertIsNotEnabled()
        assertTrue("no hint without a name", !hasCopy(RunCopy.signatureHint("")))
        click(yes) // disabled: nothing happens
        click(no)
        compose.waitUntil(5_000) { runs.submits.size == 1 }
        assertEquals("no", runs.submits.single().action.buttonOutput)
        assertTrue(sig.asked.isEmpty())
    }

    @Test
    fun aBusySubmitKeepsTheSignatureSoThePressAfterItIsNotAskedAgain() {
        oneStep(stepView("i1", "s1", form = doc(nameInput, esig)))
        runs.outcomes += SubmitOutcome.Rejected(INSTANCE_BUSY, "busy") // after the gateway's own retries
        val holder = DeviceSignatures()
        val sig = FakeSignatures(holder, MutableStateFlow("Ada"))
        show(runs, sig, "i1")
        val cont = StepBarTags.job(ButtonJob.CONTINUE)
        press(cont)
        compose.waitUntil(5_000) { runs.submits.size == 1 && enabled(cont) }
        assertEquals("busy keeps the held signature", SignatureCheck.Verified("Ada", "biometric"), holder.peek("i1", "s1"))
        assertTrue(sig.released.isEmpty())
        click(cont)
        compose.waitUntil(5_000) { runs.submits.size == 2 }
        compose.waitUntil(5_000) { sig.released.size == 1 }
        assertEquals("sign ran once", 1, sig.asked.size)
        assertNull("Accepted cleared it", holder.peek("i1", "s1"))
    }

    @Test
    fun aNonBusyRejectionClearsTheSignatureAndTheNextPressSignsAgain() {
        oneStep(stepView("i1", "s1", form = doc(nameInput, esig)))
        runs.outcomes += SubmitOutcome.Rejected("ENGINE_ERROR", "boom")
        val holder = DeviceSignatures()
        val sig = FakeSignatures(holder, MutableStateFlow("Ada"))
        show(runs, sig, "i1")
        val cont = StepBarTags.job(ButtonJob.CONTINUE)
        press(cont)
        compose.waitUntil(5_000) { runs.submits.size == 1 && sig.released.size == 1 && enabled(cont) }
        assertNull(holder.peek("i1", "s1"))
        click(cont)
        compose.waitUntil(5_000) { runs.submits.size == 2 }
        assertEquals(2, sig.asked.size)
    }

    // ── the holder ──

    private class FakeClock(var now: Long = 1_000L) : EngineClock { override fun nowMs() = now }

    @Test
    fun theHolderPeeksAndExpiresAfterTwoMinutes() {
        val clock = FakeClock()
        val holder = DeviceSignatures(clock)
        val v = SignatureCheck.Verified("Ada", "device_credential")
        assertEquals(SignatureCheck.Refused(SignatureCodes.REQUIRED), holder.verify("i", "r"))
        holder.put("i", "r", v)
        assertEquals(v, holder.verify("i", "r"))
        assertEquals("peek, not consume (busy retries)", v, holder.verify("i", "r"))
        assertEquals(SignatureCheck.Refused(SignatureCodes.REQUIRED), holder.verify("i", "other"))
        clock.now += DeviceSignatures.TTL_MS - 1
        assertEquals(v, holder.verify("i", "r"))
        clock.now += 1
        assertEquals(SignatureCheck.Refused(SignatureCodes.REQUIRED), holder.verify("i", "r"))
        holder.put("i", "r", v)
        holder.clear("i", "r")
        assertEquals(SignatureCheck.Refused(SignatureCodes.REQUIRED), holder.verify("i", "r"))
    }

    // ── SignaturePrompt ──

    @Test
    fun promptErrorsMapToTheFixedCodes() {
        assertEquals(SignatureCodes.CANCELLED, promptErrorCode(BiometricPrompt.ERROR_USER_CANCELED))
        assertEquals(SignatureCodes.CANCELLED, promptErrorCode(BiometricPrompt.ERROR_NEGATIVE_BUTTON))
        assertEquals(SignatureCodes.CANCELLED, promptErrorCode(BiometricPrompt.ERROR_CANCELED))
        assertEquals(SignatureCodes.CANCELLED, promptErrorCode(BiometricPrompt.ERROR_TIMEOUT))
        assertEquals(SignatureCodes.CANCELLED, promptErrorCode(BiometricPrompt.ERROR_UNABLE_TO_PROCESS))
        assertEquals(SignatureCodes.LOCKOUT, promptErrorCode(BiometricPrompt.ERROR_LOCKOUT))
        assertEquals(SignatureCodes.LOCKOUT, promptErrorCode(BiometricPrompt.ERROR_LOCKOUT_PERMANENT))
        assertEquals(SignatureCodes.NO_DEVICE_LOCK, promptErrorCode(BiometricPrompt.ERROR_NO_BIOMETRICS))
        assertEquals(SignatureCodes.NO_DEVICE_LOCK, promptErrorCode(BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL))
        assertEquals(SignatureCodes.UNAVAILABLE, promptErrorCode(BiometricPrompt.ERROR_HW_UNAVAILABLE))
        assertEquals(SignatureCodes.UNAVAILABLE, promptErrorCode(BiometricPrompt.ERROR_HW_NOT_PRESENT))

        assertEquals(SignatureCodes.NO_DEVICE_LOCK, availabilityCode(BiometricManager.BIOMETRIC_SUCCESS, deviceSecure = false))
        assertNull(availabilityCode(BiometricManager.BIOMETRIC_SUCCESS, deviceSecure = true))
        assertEquals(SignatureCodes.NO_DEVICE_LOCK, availabilityCode(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED, deviceSecure = true))
        assertEquals(SignatureCodes.UNAVAILABLE, availabilityCode(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE, deviceSecure = true))
        assertEquals(SignatureCodes.UNAVAILABLE, availabilityCode(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, deviceSecure = true))

        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, signatureAuthenticators(30))
        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, signatureAuthenticators(36))
        assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, signatureAuthenticators(29))
        assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, signatureAuthenticators(26))

        assertEquals("device_credential", methodOf(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL))
        assertEquals("biometric", methodOf(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC))
        // Android 10 reports UNKNOWN: the row says `device_lock`, never a method it cannot know.
        assertEquals("device_lock", methodOf(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_UNKNOWN))

        assertEquals("Sign “Approve batch”", promptTitle("Approve batch"))
        assertEquals("I approve", promptSubtitle(signatureMeaning(stepView("i", "r", form = doc(esig)))))
        assertEquals("Confirm it's you", promptSubtitle(signatureMeaning(stepView("i", "r", form = doc("""{"id":"e","type":"esignature","fieldName":"f","meaning":""}""")))))
        assertEquals("Confirm it's you", promptSubtitle(signatureMeaning(stepView("i", "r", form = null))))
    }

    @Test
    fun aPromptIsRefusedNotDroppedWhenTheActivityCannotHostIt() {
        // M1: androidx.biometric ignores authenticate() after onSaveInstanceState with no callback, which would hang
        // the press. Every such host answers a refusal instead, so the step's buttons come back.
        assertNull(promptHostCode(present = true, Lifecycle.State.RESUMED, finishing = false, stateSaved = false))
        assertNull(promptHostCode(present = true, Lifecycle.State.STARTED, finishing = false, stateSaved = false))
        assertEquals(SignatureCodes.CANCELLED, promptHostCode(present = true, Lifecycle.State.STARTED, finishing = false, stateSaved = true))
        assertEquals(SignatureCodes.CANCELLED, promptHostCode(present = true, Lifecycle.State.CREATED, finishing = false, stateSaved = false))
        assertEquals(SignatureCodes.CANCELLED, promptHostCode(present = true, Lifecycle.State.RESUMED, finishing = true, stateSaved = false))
        assertEquals(SignatureCodes.CANCELLED, promptHostCode(present = true, Lifecycle.State.DESTROYED, finishing = false, stateSaved = false))
        assertEquals(SignatureCodes.UNAVAILABLE, promptHostCode(present = false, Lifecycle.State.DESTROYED, finishing = true, stateSaved = true))
    }

    @Test
    fun theRealPromptChecksTheNameFirstThenTheDeviceLockWithoutShowingAnything() = runBlocking {
        val settings = SettingsStore(ctx, settingsFile)
        val holder = DeviceSignatures()
        var activityAsked = 0
        val prompt = SignaturePrompt({ activityAsked++; null }, settings, holder, ctx)
        val view = stepView("i", "r", form = doc(esig))
        assertEquals(SignReadiness("", SIGNATURE_NO_NAME), prompt.readiness.first())
        assertEquals(SignResult.Refused(SIGNATURE_NO_NAME), prompt.sign(view))

        settings.setSignerName("Ada")
        val secure = ctx.getSystemService(KeyguardManager::class.java).isDeviceSecure
        if (!secure) { // the emulator normally has no screen lock
            assertEquals(SignReadiness("Ada", SignatureCodes.NO_DEVICE_LOCK), withTimeout(5_000) { prompt.readiness.first { it.signerName == "Ada" } })
            assertEquals(SignResult.Refused(SignatureCodes.NO_DEVICE_LOCK), prompt.sign(view))
        }
        assertEquals("no prompt was shown", 0, activityAsked)
        assertNull(holder.peek("i", "r"))
        assertEquals("Tap here to sign as Ada with this device's screen lock.", RunCopy.signatureHint("Ada"))
        assertEquals("Signed as Ada.", RunCopy.signedHint("Ada"))
    }
}
