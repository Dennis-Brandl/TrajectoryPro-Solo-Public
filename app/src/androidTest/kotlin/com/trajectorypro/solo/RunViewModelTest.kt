package com.trajectorypro.solo

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.ENGINE_ERROR
import com.trajectorypro.solo.engine.core.INSTANCE_BUSY
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.StepView
import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.ui.DefaultImageResolver
import com.trajectorypro.solo.formkit.ui.FormHost
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.formkit.ui.StepForm
import com.trajectorypro.solo.library.LibraryGateway
import com.trajectorypro.solo.library.LineageView
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.run.Drafts
import com.trajectorypro.solo.run.RunCopy
import com.trajectorypro.solo.run.RunUi
import com.trajectorypro.solo.run.RunViewModel
import com.trajectorypro.solo.run.SignResult
import com.trajectorypro.solo.run.SignatureFlow
import com.trajectorypro.solo.run.SwitchTarget
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

internal class StubLibrary : LibraryGateway {
    override val lineages = MutableStateFlow(emptyList<LineageView>())
    override suspend fun plan(uris: List<Uri>): ImportPlan = TODO()
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = TODO()
    override suspend fun cancel(plan: ImportPlan) = Unit
    override suspend fun versions(oid: String): List<MasterSummary> = emptyList()
    override suspend fun record(id: Long): MasterRecord? = null
    override suspend fun delete(id: Long): DeleteOutcome = TODO()
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = DefaultImageResolver
    override suspend fun categories(): List<Category> = emptyList()
    override suspend fun categoriesOf(oid: String): Set<Long> = emptySet()
    override suspend fun createCategory(name: String): Long = TODO()
    override suspend fun renameCategory(id: Long, name: String) = Unit
    override suspend fun deleteCategory(id: Long) = Unit
    override suspend fun setCategories(oid: String, ids: Set<Long>) = Unit
}

private fun doc(vararg blocks: String): JsonElement =
    Json.parseToJsonElement("""{"version":2,"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[${blocks.joinToString(",")}]}]}]}""")

private const val NAME_INPUT = """{"id":"b1","type":"textInput","fieldName":"name"}"""
private const val TIMER = """{"id":"t1","type":"timer","label":"Cure","fieldName":"cure","durationSeconds":600,"direction":"countdown"}"""
private const val ESIG = """{"id":"e1","type":"esignature","fieldName":"signedBy"}"""
private val FIXED_BAR = buildJsonObject { put("format", "fixed") }

internal fun activeStep(row: String, startedAt: Long = 100L, state: String = StepState.WAITING_USER, type: StepType = StepType.USER_INTERACTION) =
    ActiveStep(row, "oid-$row", "Step $row", type, state, "", startedAt, null)

internal fun liveRun(id: String, status: String = "running", vararg steps: ActiveStep) =
    LiveRun(id, "RW-$id", "m", "Master", "1.0.0", "Effective", status, null, 1L, null, false, false, steps.toList())

internal fun stepView(
    instance: String, row: String, startedAt: Long = 100L, type: StepType = StepType.USER_INTERACTION,
    form: JsonElement? = doc(NAME_INPUT), paused: Boolean = false, prefill: JsonObject? = null,
    backAvailable: Boolean = true, allowStop: Boolean = true,
) = StepView(
    instance, row, "oid-$row", "Step $row", type, startedAt, paused, form, null, null, null, FIXED_BAR,
    allowStop, backAvailable, prefill, emptyList(),
)

private class RecordingSignatures(var result: SignResult = SignResult.Signed(SignatureCheck.Verified("Ann", "biometric"))) : SignatureFlow {
    val asked = CopyOnWriteArrayList<StepView>()
    override suspend fun sign(step: StepView): SignResult { asked += step; return result }
}

private class MemoryDrafts : Drafts {
    val saved = java.util.concurrent.ConcurrentHashMap<String, Pair<Long?, Map<String, JsonElement>>>()
    val deleted = CopyOnWriteArrayList<String>()
    override suspend fun save(stepRowId: String, startedAt: Long?, typed: Map<String, JsonElement>) { saved[stepRowId] = startedAt to typed }
    override suspend fun load(stepRowId: String, startedAt: Long?): Map<String, JsonElement>? =
        saved[stepRowId]?.takeIf { it.first == startedAt }?.second
    override suspend fun delete(stepRowId: String) { deleted += stepRowId; saved.remove(stepRowId) }
}

private fun <T> onMain(block: () -> T): T {
    var out: Result<T>? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync { out = runCatching(block) }
    return out!!.getOrThrow()
}

private fun waitUntil(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
        Thread.sleep(20)
    }
}

@RunWith(AndroidJUnit4::class)
class RunViewModelTest {
    private val runs = FakeRunGateway()
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notices = CopyOnWriteArrayList<String>()
    private var n = 0

    @After fun tearDown() { onMain { store.clear() }; scope.cancel() }

    private fun vm(
        instance: String = "i1", step: String? = null, drafts: Drafts? = null, signatures: SignatureFlow? = null,
        handle: SavedStateHandle = SavedStateHandle(buildMap { put("instanceId", instance); if (step != null) put("step", step) }),
    ): RunViewModel = onMain {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                RunViewModel(runs, StubLibrary(), drafts, signatures, handle) as T
        }
        ViewModelProvider.create(store, factory)["vm${n++}", RunViewModel::class]
    }.also { v -> scope.launch(start = CoroutineStart.UNDISPATCHED) { v.notices.collect { notices += it } } }

    /** One run `i1` with [views] waiting (in order), each also set as a step view. */
    private fun waiting(vararg views: StepView, status: String = "running") {
        val steps = views.map { activeStep(it.stepRowId, it.startedAt ?: 0, if (it.paused) StepState.PAUSED else StepState.WAITING_USER, it.stepType) }
        runs.liveRuns = listOf(liveRun("i1", status, *steps.toTypedArray()))
        runs.activeSteps.remove("i1")
        runs.stepViews.clear()
        for (v in views) runs.stepViews[v.instanceId to v.stepRowId] = v
        runs.specs["i1"] = JsonObject(emptyMap())
    }

    private fun RunViewModel.step(): RunUi.Step = ui.value as RunUi.Step
    private fun RunViewModel.awaitStep(row: String, startedAt: Long? = null): RunUi.Step {
        waitUntil("step $row") { (ui.value as? RunUi.Step)?.view?.let { it.stepRowId == row && (startedAt == null || it.startedAt == startedAt) } == true }
        return step()
    }
    private fun RunViewModel.awaitUnlocked() = waitUntil("unlocked") { (ui.value as? RunUi.Step)?.locked == false }

    @Test
    fun aWaitingRunPublishesTheOtherRunsStepAsItsNeighbour() {
        runs.liveRuns = listOf(
            liveRun("i1", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)),
            liveRun("i2", "running", activeStep("t1")),
        )
        val vm = vm()
        waitUntil("waiting") { vm.ui.value is RunUi.Waiting && vm.places.value.waiting.size == 2 }
        val t1 = SwitchTarget("i2", "t1", "Step t1", "RW-i2")
        assertEquals(t1, vm.places.value.next)
        assertEquals(t1, vm.places.value.previous)
        assertEquals(SwitchTarget("i1", null, "Waiting", "RW-i1"), vm.places.value.waiting.first())
    }

    @Test
    fun aRunQueuedForAResourceIsNamedWaitingInItsOwnSwitcher() {
        runs.liveRuns = listOf(liveRun("i1", "running"), liveRun("i2", "running", activeStep("t1")))
        runs.resourceWaits["i1"] = listOf("Oven")
        val vm = vm()
        waitUntil("resource wait") { vm.ui.value is RunUi.ResourceWait && vm.places.value.waiting.size == 2 }
        assertEquals(SwitchTarget("i1", null, "Waiting", "RW-i1"), vm.places.value.waiting.first())
    }

    @Test
    fun aDiagramReadThatComesBackEmptyKeepsTheOneShown() {
        runs.liveRuns = listOf(liveRun("i1", "running"))
        val first = com.trajectorypro.solo.engine.core.WorkflowDiagram("Master", emptyList(), emptyList())
        val second = first.copy(name = "Later")
        runs.diagrams["i1" to null] = first
        val vm = vm()
        val seen = CopyOnWriteArrayList<com.trajectorypro.solo.run.DiagramLoad>()
        scope.launch { vm.runDiagram().collect { seen += it } }
        waitUntil("first") { seen.any { it == com.trajectorypro.solo.run.DiagramLoad.Loaded(first) } }
        runs.diagrams.remove("i1" to null)
        runs.emitChange()
        Thread.sleep(500)
        runs.diagrams["i1" to null] = second
        runs.emitChange()
        waitUntil("second") { seen.any { it == com.trajectorypro.solo.run.DiagramLoad.Loaded(second) } }
        org.junit.Assert.assertFalse(seen.toString(), com.trajectorypro.solo.run.DiagramLoad.Unavailable in seen)
    }

    @Test
    fun aStepScreenPublishesNoPlaces() {
        waiting(stepView("i1", "s1"))
        runs.liveRuns = runs.liveRuns + liveRun("i2", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE))
        val vm = vm()
        val step = vm.awaitStep("s1")
        assertEquals(2, step.waiting.size)
        assertEquals(SwitchTarget("i2", null, "Waiting", "RW-i2"), step.next)
        assertTrue(vm.places.value.waiting.isEmpty())
    }

    @Test
    fun aDoublePressSendsOneSubmit() {
        waiting(stepView("i1", "s1"))
        runs.writeDelayMs = 300 // the first answer is still in flight when the second tap lands
        runs.defaultOutcome = SubmitOutcome.Rejected(ENGINE_ERROR, "boom") // then stay, so nothing else hides the step
        val vm = vm()
        vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE); vm.press(ButtonJob.CONTINUE) }
        assertTrue(vm.step().locked)
        Thread.sleep(50)
        onMain { vm.press(ButtonJob.CONTINUE); vm.back(); vm.stopFromStep(null) }
        vm.awaitUnlocked()
        Thread.sleep(100)
        assertEquals(1, runs.submits.size)
        assertTrue(runs.backs.isEmpty() && runs.stopsFromStep.isEmpty())
    }

    @Test
    fun aDoubleTapOnAnAcceptedStepSendsOneSubmit() {
        waiting(stepView("i1", "s1"))
        val vm = vm()
        vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE); vm.press(ButtonJob.CONTINUE) } // the fake answers at once: Accepted hides it
        Thread.sleep(300)
        assertEquals(1, runs.submits.size)
    }

    @Test
    fun aPressAfterAcceptedDoesNotAnswerTheNextPass() {
        waiting(stepView("i1", "s1", startedAt = 100))
        val vm = vm()
        val first = vm.awaitStep("s1")
        runs.onWrite = { waiting(stepView("i1", "s1", startedAt = 200)); runs.emitChange() } // the loop's next pass
        onMain { vm.press(ButtonJob.CONTINUE) }
        val second = vm.awaitStep("s1", startedAt = 200)
        assertNotSame(first.form, second.form)
        assertTrue(second.locked) // the second tap of a double tap lands here: it must not answer the next pass
        onMain { vm.press(ButtonJob.CONTINUE) }
        Thread.sleep(100)
        assertEquals(100L, runs.submits.single().step.startedAt)
        vm.awaitUnlocked() // a moment later the new pass answers normally
        runs.onWrite = null
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("second pass submit") { runs.submits.size == 2 }
        assertEquals(200L, runs.submits[1].step.startedAt)
    }

    @Test
    fun stepNotWaitingShowsTheChangedCopyAndReloads() {
        waiting(stepView("i1", "s1", startedAt = 100))
        val vm = vm()
        val before = vm.awaitStep("s1")
        val reads = runs.stepViewReads.get()
        runs.outcomes += SubmitOutcome.Rejected("STEP_NOT_WAITING", "re-activated")
        runs.onWrite = { waiting(stepView("i1", "s1", startedAt = 300)) } // no change emission: the VM must reload itself
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("changed copy") { RunCopy.STEP_CHANGED in notices }
        val after = vm.awaitStep("s1", startedAt = 300)
        assertTrue(runs.stepViewReads.get() > reads)
        assertNotSame(before.form, after.form)
    }

    @Test
    fun anEngineErrorKeepsTheTypedValueAndShowsTheGenericCopy() {
        waiting(stepView("i1", "s1"))
        runs.outcomes += SubmitOutcome.Rejected(ENGINE_ERROR, "boom")
        val vm = vm()
        val shown = vm.awaitStep("s1")
        onMain { shown.form.edit("name", FieldValue.Text("  Ann ")) }
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("generic copy") { RunCopy.GENERIC in notices }
        vm.awaitUnlocked()
        assertSame(shown.form, vm.step().form)
        assertEquals(FieldValue.Text("  Ann "), vm.step().form.values.value["name"])
        assertEquals(mapOf("name" to JsonPrimitive("  Ann ")), runs.submits.single().action.formValues)
        assertEquals("submit", runs.submits.single().action.action)
        assertNull(runs.submits.single().action.buttonOutput)
    }

    @Test
    fun aThrowingSubmitKeepsTheValuesAndReadsKeepWorking() {
        waiting(stepView("i1", "s1"))
        runs.failNextWrite["submit"] = IllegalStateException("store failure")
        val vm = vm()
        val shown = vm.awaitStep("s1")
        onMain { shown.form.edit("name", FieldValue.Text("Bo")) }
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("generic copy") { RunCopy.GENERIC in notices }
        vm.awaitUnlocked()
        runs.emitChange()
        Thread.sleep(200)
        assertSame(shown.form, vm.step().form)
        assertEquals(FieldValue.Text("Bo"), vm.step().form.values.value["name"])
        onMain { vm.press(ButtonJob.CONTINUE) } // the operator presses again: it goes through
        waitUntil("second submit") { runs.submits.size == 1 }
    }

    @Test
    fun instanceBusyShowsTheBusyCopy() {
        waiting(stepView("i1", "s1"))
        runs.outcomes += SubmitOutcome.Rejected(INSTANCE_BUSY, "busy")
        val vm = vm()
        val shown = vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("busy copy") { RunCopy.BUSY in notices }
        vm.awaitUnlocked()
        assertSame(shown.form, vm.step().form)
    }

    @Test
    fun aContinueWithoutAFormSendsAPlainSubmit() {
        waiting(stepView("i1", "s1", form = null))
        runs.defaultOutcome = SubmitOutcome.Rejected(ENGINE_ERROR, "stay")
        val vm = vm()
        vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("submit") { runs.submits.size == 1 }
        val a = runs.submits.single().action
        assertEquals("submit", a.action)
        assertNull(a.formValues)
        assertNull(a.buttonOutput)
    }

    @Test
    fun yesSendsYesAndNoSendsNoWithoutASignatureRequest() {
        waiting(stepView("i1", "s1", type = StepType.YES_NO, form = doc(NAME_INPUT, ESIG)))
        runs.defaultOutcome = SubmitOutcome.Rejected(ENGINE_ERROR, "stay")
        val sig = RecordingSignatures()
        val vm = vm(signatures = sig)
        assertTrue(vm.awaitStep("s1").signed)
        onMain { vm.press(ButtonJob.CONTINUE) } // not a job of a Yes/No step
        onMain { vm.press(ButtonJob.YES) }
        waitUntil("yes") { runs.submits.size == 1 }
        vm.awaitUnlocked()
        onMain { vm.press(ButtonJob.NO) }
        waitUntil("no") { runs.submits.size == 2 }
        assertEquals(listOf("yes", "no"), runs.submits.map { it.action.buttonOutput })
        assertEquals(listOf("submit", "submit"), runs.submits.map { it.action.action })
        assertEquals(1, sig.asked.size) // only Yes asked for the signature
        assertTrue(runs.submits.none { "signedBy" in it.action.formValues.orEmpty() })
    }

    @Test
    fun aSignedPressWithoutASignatureFlowIsRefusedLocally() {
        waiting(stepView("i1", "s1", form = doc(NAME_INPUT, ESIG)))
        val vm = vm(signatures = null)
        vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("signature error") { (vm.ui.value as? RunUi.Step)?.signatureError == RunCopy.signatureCopy("SIGNATURE_UNAVAILABLE") }
        vm.awaitUnlocked()
        assertTrue(runs.submits.isEmpty())
    }

    @Test
    fun aRefusedSignatureStaysWithItsCopy() {
        waiting(stepView("i1", "s1", form = doc(NAME_INPUT, ESIG)))
        val sig = RecordingSignatures(SignResult.Refused("SIGNATURE_CANCELLED"))
        val vm = vm(signatures = sig)
        vm.awaitStep("s1")
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("signature error") { (vm.ui.value as? RunUi.Step)?.signatureError == RunCopy.signatureCopy("SIGNATURE_CANCELLED") }
        assertTrue(runs.submits.isEmpty())
        // An engine SIGNATURE_* rejection lands in the same place.
        sig.result = SignResult.Signed(SignatureCheck.Verified("Ann", "biometric"))
        runs.outcomes += SubmitOutcome.Rejected("SIGNATURE_LOCKOUT", "locked out")
        vm.awaitUnlocked()
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("submit") { runs.submits.size == 1 }
        waitUntil("engine signature error") { (vm.ui.value as? RunUi.Step)?.let { !it.locked && it.signatureError == RunCopy.signatureCopy("SIGNATURE_LOCKOUT") } == true }
        assertTrue(notices.isEmpty())
    }

    @Test
    fun aPausedStepIsLockedAndAPressSendsNothing() {
        waiting(stepView("i1", "s1", paused = true))
        val vm = vm()
        val shown = vm.awaitStep("s1")
        assertTrue(shown.locked)
        assertTrue(shown.paused)
        onMain { vm.press(ButtonJob.CONTINUE); vm.back(); vm.stopFromStep(null) }
        Thread.sleep(300)
        assertTrue(runs.submits.isEmpty() && runs.backs.isEmpty() && runs.stopsFromStep.isEmpty())
    }

    @Test
    fun aPausedRunIsLocked() {
        waiting(stepView("i1", "s1"), status = "paused")
        val vm = vm()
        assertTrue(vm.awaitStep("s1").locked)
        onMain { vm.press(ButtonJob.CONTINUE) }
        Thread.sleep(300)
        assertTrue(runs.submits.isEmpty())
        waiting(stepView("i1", "s1"), status = "running")
        val shown = vm.step()
        runs.emitChange()
        vm.awaitUnlocked()
        assertSame(shown.form, vm.step().form) // un-pausing re-enables without rebuilding (H.13)
    }

    @Test
    fun aResumeShiftKeepsTheFormAndTheSubmitCarriesTheNewStart() {
        waiting(stepView("i1", "s1", startedAt = 100, paused = true))
        val vm = vm()
        val paused = vm.awaitStep("s1", 100)
        onMain { paused.form.edit("name", FieldValue.Text("kept")) }
        waiting(stepView("i1", "s1", startedAt = 150)) // resumed: started_at shifted by the pause
        runs.emitChange()
        val resumed = vm.awaitStep("s1", 150)
        assertSame(paused.form, resumed.form)
        runs.outcomes += SubmitOutcome.Rejected(ENGINE_ERROR, "stay")
        vm.awaitUnlocked()
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("submit") { runs.submits.size == 1 }
        assertEquals(150L, runs.submits.single().step.startedAt)
        // A new activation of a step that was not paused is a loop pass: a fresh form.
        vm.awaitUnlocked()
        waiting(stepView("i1", "s1", startedAt = 400))
        runs.emitChange()
        val next = vm.awaitStep("s1", 400)
        assertNotSame(resumed.form, next.form)
        assertNull(next.form.values.value["name"])
    }

    @Test
    fun afterAcceptedASecondStepArrivingOneSecondLaterIsShown() {
        waiting(stepView("i1", "s1"))
        val drafts = MemoryDrafts()
        val vm = vm(drafts = drafts)
        vm.awaitStep("s1")
        runs.onWrite = { runs.liveRuns = listOf(liveRun("i1", "running")); runs.stepViews.clear(); runs.emitChange() }
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("working") { vm.ui.value == RunUi.Working }
        assertEquals(listOf("s1"), drafts.deleted)
        Thread.sleep(1_000)
        waiting(stepView("i1", "s2", startedAt = 500))
        runs.emitChange()
        vm.awaitStep("s2")
    }

    @Test
    fun aNextPassReadWhileTheAnswerIsInFlightIsGuarded() {
        waiting(stepView("i1", "s1", startedAt = 100))
        val drafts = MemoryDrafts()
        val vm = vm(drafts = drafts)
        val first = vm.awaitStep("s1", 100)
        runs.writeDelayMs = 400
        onMain { vm.press(ButtonJob.CONTINUE) }
        // The engine committed the next pass and a re-read sees it before the submit call returns.
        Thread.sleep(50)
        waiting(stepView("i1", "s1", startedAt = 200))
        runs.emitChange()
        val next = vm.awaitStep("s1", 200)
        assertNotSame(first.form, next.form)
        waitUntil("answer finished") { "s1" in drafts.deleted } // answered() ran
        onMain { vm.press(ButtonJob.CONTINUE) } // the second tap of the double tap
        Thread.sleep(100)
        assertEquals(1, runs.submits.size)
        assertEquals(100L, runs.submits.single().step.startedAt)
        runs.writeDelayMs = 0
        vm.awaitUnlocked()
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("second pass submit") { runs.submits.size == 2 }
        assertEquals(200L, runs.submits[1].step.startedAt)
    }

    @Test
    fun afterAcceptedWithNothingArrivingWithinThreeSecondsTheRunsStateIsShown() {
        waiting(stepView("i1", "s1"))
        val vm = vm()
        vm.awaitStep("s1")
        runs.onWrite = {
            runs.liveRuns = listOf(liveRun("i1", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)))
            runs.stepViews.clear()
            runs.emitChange()
        }
        onMain { vm.press(ButtonJob.CONTINUE) }
        waitUntil("working") { vm.ui.value == RunUi.Working }
        Thread.sleep(1_500)
        assertEquals(RunUi.Working, vm.ui.value) // still within the follow-on window
        waitUntil("state screen", timeoutMs = 4_000) { vm.ui.value is RunUi.Waiting }
        assertEquals(listOf("g1"), (vm.ui.value as RunUi.Waiting).steps.map { it.stepRowId })
    }

    @Test
    fun withNoUserStepTheRunsStateIsShown() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)))
        val vm = vm()
        waitUntil("waiting") { vm.ui.value is RunUi.Waiting }
        assertEquals(listOf("g1"), (vm.ui.value as RunUi.Waiting).steps.map { it.stepRowId })
        onMain { vm.continueNow("g1", "  late  ") }
        waitUntil("continued") { RunCopy.continued("Step g1") in notices }
        assertEquals(FakeRunGateway.ForceComplete("i1", "g1", "late"), runs.forceCompletes.single())

        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("x1", state = StepState.EXECUTING, type = StepType.SCRIPT)))
        runs.emitChange()
        waitUntil("working") { vm.ui.value == RunUi.Working }

        runs.liveRuns = emptyList()
        runs.statuses["i1"] = "completed"
        runs.history = listOf(com.trajectorypro.solo.engine.store.HistorySummary("h1", "i1", "RW-i1", "m", "Master", "1.0.0", "Effective", "completed", 1L, 2L, null))
        runs.emitChange()
        waitUntil("finished") { vm.ui.value == RunUi.Finished("completed", "h1") }
    }

    @Test
    fun theRoutesStepWinsWhileItWaitsElseTheOldest() {
        waiting(stepView("i1", "s1", startedAt = 100), stepView("i1", "s2", startedAt = 200))
        assertEquals("s2", vm(step = "s2").awaitStep("s2").view.stepRowId)
        assertEquals("s1", vm(step = "gone").awaitStep("s1").view.stepRowId)
    }

    @Test
    fun backShowsTheReactivatedEarlierStepWithItsPrefill() {
        waiting(stepView("i1", "s2", startedAt = 200))
        val drafts = MemoryDrafts()
        val vm = vm(drafts = drafts)
        vm.awaitStep("s2")
        runs.onWrite = {
            waiting(stepView("i1", "s1", startedAt = 300, prefill = buildJsonObject { put("name", "Bob"); put("ghost", 1) }))
            runs.emitChange()
        }
        onMain { vm.back() }
        val earlier = vm.awaitStep("s1", 300)
        assertEquals(mapOf("name" to FieldValue.Text("Bob")), earlier.form.values.value)
        assertEquals(listOf("s2"), drafts.deleted)
    }

    @Test
    fun backAndStopRejectionsShowTheirCopy() {
        waiting(stepView("i1", "s1"))
        val vm = vm()
        vm.awaitStep("s1")
        runs.outcomes += SubmitOutcome.Rejected("BACK_NOT_ALLOWED", "no")
        onMain { vm.back() }
        waitUntil("back gone") { RunCopy.BACK_GONE in notices }
        vm.awaitUnlocked()
        runs.outcomes += SubmitOutcome.Rejected("STOP_NOT_ALLOWED", "no")
        onMain { vm.stopFromStep(null) }
        waitUntil("stop gone") { RunCopy.STOP_GONE in notices }
        vm.awaitUnlocked()
        runs.outcomes += SubmitOutcome.Rejected("RUNTIME_INVALID_STATE", "cannot stop from stopping")
        onMain { vm.stopFromStep("x".repeat(600)) }
        waitUntil("already stopping") { RunCopy.ALREADY_STOPPING in notices }
        assertEquals(500, runs.stopsFromStep.last().reason?.length)
    }

    @Test
    fun typedValuesAreSavedAsADraftAndRestoredForTheSameActivation() {
        waiting(stepView("i1", "s1", startedAt = 100))
        val drafts = MemoryDrafts()
        val vm = vm(drafts = drafts)
        val shown = vm.awaitStep("s1")
        onMain { shown.form.edit("name", FieldValue.Text("draft me")) }
        waitUntil("draft saved") { drafts.saved["s1"] == (100L to mapOf<String, JsonElement>("name" to JsonPrimitive("draft me"))) }
        assertEquals(FieldValue.Text("draft me"), vm(drafts = drafts).awaitStep("s1").form.values.value["name"])
    }

    @Test
    fun twoRunsWaitingGiveTheOtherOneAsTheSwitchTarget() {
        waiting(stepView("i1", "s1"))
        runs.liveRuns = runs.liveRuns + liveRun("i2", "running", activeStep("t1", state = StepState.WAITING_USER, type = StepType.YES_NO))
        runs.stepViews["i2" to "t1"] = stepView("i2", "t1", type = StepType.YES_NO)
        val vm = vm()
        waitUntil("others") { (vm.ui.value as? RunUi.Step)?.others?.isNotEmpty() == true }
        assertEquals(listOf(SwitchTarget("i2", "t1", "Step t1", "RW-i2")), vm.step().others)
        assertEquals("RW-i1", vm.step().runtimeLabel)
        // Another run's entry is the screen's to navigate to (Routes.run); select ignores it.
        onMain { vm.select("t1") }
        Thread.sleep(200)
        assertEquals("i1", vm.step().view.instanceId)
        assertEquals("s1", vm.step().view.stepRowId)
    }

    @Test
    fun selectShowsAnotherStepOfTheSameRun() {
        waiting(stepView("i1", "s1", startedAt = 100), stepView("i1", "s2", startedAt = 200))
        val vm = vm()
        vm.awaitStep("s1")
        assertEquals(listOf(SwitchTarget("i1", "s2", "Step s2", "RW-i1")), vm.step().others)
        onMain { vm.select("s2") }
        assertEquals(listOf(SwitchTarget("i1", "s1", "Step s1", "RW-i1")), vm.awaitStep("s2").others)
    }

    @Test
    fun theFormStateAndItsTimerStartSurviveANewViewModelOverTheSameSavedState() {
        waiting(stepView("i1", "s1", form = doc(TIMER)))
        val handle = SavedStateHandle(mapOf("instanceId" to "i1"))
        val first = vm(handle = handle).awaitStep("s1")
        val start = first.form.timers.value.getValue("t1").startedAtMs
        Thread.sleep(50)
        val again = vm(handle = handle).awaitStep("s1") // process death: a new ViewModel, the same saved state
        assertEquals(start, again.form.timers.value.getValue("t1").startedAtMs)
    }
}

/** Rotation: the activity is recreated; the ViewModel, its [StepFormState] instance and the timer start stay. */
@RunWith(AndroidJUnit4::class)
class RunViewModelRotationTest {
    private val runs = FakeRunGateway()

    private fun ComponentActivity.runVm(): RunViewModel {
        val extras = MutableCreationExtras(defaultViewModelCreationExtras).apply { set(DEFAULT_ARGS_KEY, Bundle().apply { putString("instanceId", "i1") }) }
        val factory = RunViewModel.Factory(runs, StubLibrary())
        return ViewModelProvider.create(viewModelStore, factory, extras)[RunViewModel::class]
    }

    @Test
    fun theFormStateAndItsTimerStartSurviveRecreation() {
        runs.liveRuns = listOf(liveRun("i1", "running", activeStep("s1")))
        runs.stepViews["i1" to "s1"] = stepView("i1", "s1", form = doc(TIMER, NAME_INPUT))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            fun host(): RunViewModel {
                var vm: RunViewModel? = null
                scenario.onActivity { a ->
                    val v = a.runVm()
                    vm = v
                    a.setContent {
                        val ui = v.ui.collectAsState().value as? RunUi.Step
                        if (ui != null) {
                            StepForm(ui.form, ui.kind, ui.bar, FormHost(onJob = v::press), null, null, compact = null, locked = ui.locked)
                        }
                    }
                }
                return vm!!
            }
            val vm1 = host()
            waitUntil("step") { vm1.ui.value is RunUi.Step }
            val form = (vm1.ui.value as RunUi.Step).form
            onMain { form.edit("name", FieldValue.Text("typed")) }
            val start = form.timers.value.getValue("t1").startedAtMs
            Thread.sleep(1_100)
            scenario.recreate()
            val vm2 = host()
            assertSame(vm1, vm2)
            val after = (vm2.ui.value as RunUi.Step).form
            assertSame(form, after)
            assertEquals(start, after.timers.value.getValue("t1").startedAtMs)
            assertEquals(FieldValue.Text("typed"), after.values.value["name"])
        }
    }
}
