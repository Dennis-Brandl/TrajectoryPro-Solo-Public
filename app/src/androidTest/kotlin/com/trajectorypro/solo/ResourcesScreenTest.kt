package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.engine.core.RunResource
import com.trajectorypro.solo.engine.core.RunResourceWaiter
import com.trajectorypro.solo.engine.core.RunResources
import com.trajectorypro.solo.engine.store.EnvDefinition
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.engine.store.EnvValueRow
import com.trajectorypro.solo.engine.store.VALUE_BY_DEVICE
import com.trajectorypro.solo.engine.store.VALUE_BY_WORKFLOW
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import com.trajectorypro.solo.engine.store.HistorySummary
import com.trajectorypro.solo.resources.ResourcesScreen
import com.trajectorypro.solo.resources.ResourcesViewModel
import com.trajectorypro.solo.resources.resourceState
import com.trajectorypro.solo.run.RegistryVerb
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val MIXER = "env1:Mixer"
private const val GATE = "env1:Gate"
private const val SLOTS = "env1:Slots"
private const val BAYS = "env1:Bays"
private const val AT = 1_763_380_800_000L // 2025-11-17T12:00:00Z

private fun liveRun(id: String, label: String) =
    LiveRun(id, label, "m", "Master", "1.0.0", "Effective", "running", null, 1L, null, false, false, emptyList())

private val SPEC = Json.parseToJsonElement(
    """{"steps":[{"oid":"s1","local_id":"Mix"}],"children":[{"steps":[{"oid":"s2","local_id":"Wait at gate"}]}]}""",
).jsonObject

@RunWith(AndroidJUnit4::class)
class ResourcesScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val runs = FakeRunGateway()
    private val toasts = CopyOnWriteArrayList<String>()

    private fun show() {
        compose.setContent {
            val vm: ResourcesViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                factory = ResourcesViewModel.Factory(runs) { ZoneId.of("UTC") },
            )
            ResourcesScreen(vm, onBack = {}, toast = { toasts += it })
        }
    }

    private fun tag(t: String) = compose.onNodeWithTag(t, useUnmergedTree = true)
    private fun exists(t: String) = compose.onAllNodes(hasTestTag(t), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(t: String) = compose.waitUntil(5_000) { exists(t) }

    /** A binary resource held by RW-1's "Mix" step, and a sync one with RW-2's "Wait at gate" queued. */
    private fun twoResources() {
        runs.liveRuns = listOf(liveRun("i1", "RW-1"))
        runs.history = listOf(HistorySummary("h2", "i2", "RW-2", "m", "Master", "1.0.0", "Effective", "completed", 1L, 2L, null))
        runs.specs["i1"] = SPEC
        runs.specs["i2"] = SPEC
        runs.registry = EnvResourceRegistry(
            resources = mapOf(
                MIXER to EnvResourceRow(MIXER, "env1", "Mixer", "binary exclusive use", inUse = 1),
                GATE to EnvResourceRow(GATE, "env1", "Gate", "sync"),
            ),
            holders = listOf(EnvHolderRow(7, MIXER, "i1", "s1")),
            waiters = listOf(EnvWaiterRow(9, GATE, "i2", "s2", "sync")),
            log = listOf(
                EnvRegistryLogEntry(AT, "reset", MIXER, "user", "reset \"env1:Mixer\" (0 holder row(s) dropped)"),
                EnvRegistryLogEntry(AT + 60_000, "clear-sync", GATE, "user", "clear-sync \"env1:Gate\" (1 waiter row(s) dropped)"),
            ),
        )
    }

    @Test fun aBinaryResourceWithOneHolderOffersReleaseAndResetButNotClear() {
        twoResources()
        show()
        waitFor("resource:$MIXER")
        tag("name:$MIXER").assertTextEquals("Mixer")
        tag("type:$MIXER").assertTextEquals("binary exclusive use")
        tag("state:$MIXER").assertTextEquals("In use")
        tag("holder:$MIXER:7").assertTextEquals("RW-1 · Mix")
        assertTrue(exists("release:$MIXER:7"))
        assertTrue(exists("reset:$MIXER"))
        assertTrue(!exists("clear:$MIXER"))
        // The sync one: Clear and Cancel wait, never Reset.
        tag("waiter:$GATE:9").assertTextEquals("RW-2 · Wait at gate")
        tag("state:$GATE").assertTextEquals("send:0 recv:0 sync:1")
        assertTrue(exists("clear:$GATE"))
        assertTrue(exists("cancel-wait:$GATE:9"))
        assertTrue(!exists("reset:$GATE"))
    }

    @Test fun confirmingReleaseCallsReleaseHolderAndRefreshes() {
        twoResources()
        show()
        waitFor("release:$MIXER:7")
        tag("release:$MIXER:7").performClick()
        tag("confirm-text").assertTextEquals("Release the hold of RW-1 on “Mixer”? The next waiter in line is granted at once.")
        runs.registry = runs.registry.copy(holders = emptyList(), resources = runs.registry.resources + (MIXER to EnvResourceRow(MIXER, "env1", "Mixer", "binary exclusive use")))
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.ReleaseHolder(MIXER, 7)), runs.registryVerbs.toList())
        assertEquals("Released a hold on “Mixer”", toasts.single())
        compose.waitUntil(5_000) { !exists("holder:$MIXER:7") }
        tag("state:$MIXER").assertTextEquals("Free")
    }

    @Test fun cancelLeavesTheResourceAlone() {
        twoResources()
        show()
        waitFor("reset:$MIXER")
        tag("reset:$MIXER").performClick()
        tag("confirm-text").assertTextEquals("Reset “Mixer” to its initial state? Every holder is dropped and queued waiters are re-granted.")
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { !exists("confirm-text") }
        assertTrue(runs.registryVerbs.isEmpty())
    }

    @Test fun theOtherVerbsConfirmWithTheirOwnCopy() {
        twoResources()
        show()
        waitFor("clear:$GATE")
        tag("clear:$GATE").performClick()
        tag("confirm-text").assertTextEquals("Clear every pending Send, Receive and Synchronize on “Gate”? Each waiting step fails, catchably.")
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.size == 1 }
        assertEquals("Cleared “Gate”", toasts[0])
        tag("cancel-wait:$GATE:9").performClick()
        tag("confirm-text").assertTextEquals("Cancel the wait of RW-2 on “Gate”? That step fails, catchably.")
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.size == 2 }
        assertEquals("Cancelled a wait on “Gate”", toasts[1])
        tag("reset:$MIXER").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.size == 3 }
        assertEquals("Reset “Mixer”", toasts[2])
        assertEquals(
            listOf(RegistryVerb.ClearSync(GATE), RegistryVerb.CancelWaiter(GATE, 9), RegistryVerb.Reset(MIXER)),
            runs.registryVerbs.toList(),
        )
    }

    @Test fun aGrantedWaitersCancelSaysItsCapacityIsReturned() {
        twoResources()
        runs.registry = runs.registry.copy(
            waiters = runs.registry.waiters + EnvWaiterRow(11, MIXER, "i2", "s2", "acquire", granted = true),
        )
        show()
        waitFor("cancel-wait:$MIXER:11")
        tag("cancel-wait:$MIXER:11").performClick()
        tag("confirm-text").assertTextEquals(
            "Cancel the wait of RW-2 on “Mixer”? That step fails, catchably. Its reserved capacity is returned.",
        )
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) { !exists("confirm-text") }
        // A queued (not granted) waiter: no suffix.
        tag("cancel-wait:$GATE:9").performClick()
        tag("confirm-text").assertTextEquals("Cancel the wait of RW-2 on “Gate”? That step fails, catchably.")
    }

    @Test fun aFailingVerbShowsItsMessage() {
        twoResources()
        runs.registryOutcome = { Result.failure(ResourceVerbException("HOLDER_NOT_FOUND", "no holder 7 on \"env1:Mixer\"")) }
        show()
        waitFor("release:$MIXER:7")
        tag("release:$MIXER:7").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals("no holder 7 on \"env1:Mixer\"", toasts.single())
        // Without a message, the verb's own failure copy; a thrown error too.
        runs.registryOutcome = { Result.failure(RuntimeException()) }
        tag("reset:$MIXER").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.size == 2 }
        assertEquals("Reset failed", toasts[1])
        runs.failNextRegistryVerb = IllegalStateException()
        tag("clear:$GATE").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.size == 3 }
        assertEquals("Clear failed", toasts[2])
    }

    /** Slots: 3 counted, no holder (all untracked). Bays: A and B held, only A by a holder (B untracked). */
    private fun untracked() {
        runs.liveRuns = listOf(liveRun("i1", "RW-1"))
        runs.specs["i1"] = SPEC
        runs.registry = EnvResourceRegistry(
            resources = mapOf(
                SLOTS to EnvResourceRow(SLOTS, "env1", "Slots", "countable use with pool limits", useLimit = 5, inUse = 3),
                BAYS to EnvResourceRow(BAYS, "env1", "Bays", "named pool", poolNames = listOf("A", "B", "C"), availableNames = listOf("C")),
                MIXER to EnvResourceRow(MIXER, "env1", "Mixer", "binary exclusive use", inUse = 1),
            ),
            holders = listOf(EnvHolderRow(7, MIXER, "i1", "s1"), EnvHolderRow(8, BAYS, "i1", "s1", 1, "A")),
        )
    }

    @Test fun untrackedCapacityIsShownOnlyWhereThereIsSome() {
        untracked()
        show()
        waitFor("untracked:$SLOTS")
        tag("untracked:$SLOTS").assertTextEquals("Untracked: 3 unit(s)")
        tag("untracked:$BAYS").assertTextEquals("Untracked: B")
        org.junit.Assert.assertFalse("Mixer's one unit is held by RW-1", exists("untracked:$MIXER")) // assert() is off on Android
    }

    @Test fun releasingUntrackedUnitsSendsTheChosenAmount() {
        untracked()
        show()
        waitFor("release-untracked:$SLOTS")
        compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag("release-untracked:$SLOTS")) // third card
        tag("release-untracked:$SLOTS").performClick()
        tag("confirm-text").assertTextEquals("Release 3 untracked unit(s) on “Slots”? No workflow holds them.")
        tag("untracked-amount").performTextReplacement("2")
        tag("confirm-text").assertTextEquals("Release 2 untracked unit(s) on “Slots”? No workflow holds them.")
        tag("confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.ReleaseUntracked(SLOTS, 2, null)), runs.registryVerbs.toList())
        assertEquals("Released untracked capacity on “Slots”", toasts.single())
    }

    @Test fun anAmountAboveTheUntrackedCountCannotBeConfirmed() {
        untracked()
        show()
        waitFor("release-untracked:$SLOTS")
        compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag("release-untracked:$SLOTS")) // third card
        tag("release-untracked:$SLOTS").performClick()
        tag("untracked-amount").performTextReplacement("4")
        tag("confirm").assertIsNotEnabled()
        tag("untracked-amount").performTextReplacement("0")
        tag("confirm").assertIsNotEnabled()
    }

    @Test fun aNamedPoolReturnsTheUntrackedNameAndAFailureSaysReleaseFailed() {
        untracked()
        runs.registryOutcome = { Result.failure(RuntimeException()) }
        show()
        waitFor("release-untracked:$BAYS")
        tag("release-untracked:$BAYS").performClick()
        tag("confirm-text").assertTextEquals("Return “B” to “Bays”? No workflow holds it.")
        tag("confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.ReleaseUntracked(BAYS, null, "B")), runs.registryVerbs.toList())
        assertEquals("Release failed", toasts.single())
    }

    @Test fun changeCountShowsDesignersValueWarnsBelowWhatIsInUseAndSaves() {
        untracked()
        runs.registry = runs.registry.copy(
            definitions = mapOf("env1" to EnvDefinition("env1", resources = listOf(Json.parseToJsonElement("""{"name":"Slots","use_limit":4}""").jsonObject))),
        )
        show()
        waitFor("change:$SLOTS")
        org.junit.Assert.assertFalse("binary exclusive has no count to change", exists("change:$MIXER"))
        compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag("change:$SLOTS"))
        compose.onNodeWithTag("change:$SLOTS").assertTextEquals("Change count…").performClick() // merged: the label is the button's child
        tag("capacity-title").assertTextEquals("Change count for “Slots”")
        tag("capacity-in-use").assertTextEquals("In use now: 3")
        tag("capacity-designer").assertTextEquals("Designer’s value: 4")
        tag("capacity-input").performTextReplacement("0")
        tag("capacity-save").assertIsNotEnabled()
        tag("capacity-problem").assertTextEquals("Enter a whole number of at least 1.")
        tag("capacity-input").performTextReplacement("2")
        tag("capacity-note").assertTextEquals("3 are in use; they finish, and nothing new starts until there is room.")
        tag("capacity-save").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.SetCapacity(SLOTS, 2, null)), runs.registryVerbs.toList())
        assertEquals("Changed “Slots”", toasts.single())
    }

    @Test fun changeNamesTakesOnePerLineCallsOutARemovedHeldNameAndTheCardSaysItWasChangedHere() {
        untracked()
        runs.registry = runs.registry.copy(resources = runs.registry.resources + (BAYS to runs.registry.resources.getValue(BAYS).copy(capacitySetAt = AT)))
        show()
        waitFor("change:$BAYS")
        tag("capacity-set:$BAYS").assertTextEquals("Changed on this device, 2025-11-17 12:00")
        compose.onNodeWithTag("change:$BAYS").assertTextEquals("Change names…").performClick()
        tag("capacity-input").performTextReplacement(" A \n\nD")
        tag("capacity-note").assertTextEquals("B is in use; it finishes, then is not handed out again.")
        tag("capacity-save").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.SetCapacity(BAYS, null, listOf("A", "D"))), runs.registryVerbs.toList())
    }

    @Test fun theLogIsNewestFirst() {
        twoResources()
        show()
        waitFor("resources-list")
        compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag("log:1"))
        tag("log-title").assertTextEquals("Log")
        tag("log:0").assertTextEquals("2025-11-17 12:01:00 · Clear · clear-sync \"env1:Gate\" (1 waiter row(s) dropped)")
        tag("log:1").assertTextEquals("2025-11-17 12:00:00 · Reset · reset \"env1:Mixer\" (0 holder row(s) dropped)")
    }

    @Test fun noResources() {
        show()
        waitFor("resources-empty")
        tag("resources-empty").assertTextEquals("No environments loaded yet.")
    }

    @Test fun aFailedLoadShowsTheError() {
        runs.failure = IllegalStateException("db")
        show()
        waitFor("resources-error")
        tag("resources-error").assertTextEquals("Could not load this screen.")
    }

    @Test fun states() {
        assertEquals("Free", resourceState(EnvResourceRow("k", "e", "n", "binary exclusive use"), emptyList()))
        assertEquals("1/3 in use", resourceState(EnvResourceRow("k", "e", "n", "countable use with pool limits", useLimit = 3, inUse = 1), emptyList()))
        assertEquals("0/1 in use", resourceState(EnvResourceRow("k", "e", "n", "binary shared use with pool limits"), emptyList()))
        assertEquals(
            "1 available, 2 in use",
            resourceState(EnvResourceRow("k", "e", "n", "named pool", poolNames = listOf("a", "b", "c"), availableNames = listOf("c")), emptyList()),
        )
        val w = listOf(EnvWaiterRow(1, "k", "i", "s", "send"), EnvWaiterRow(2, "k", "i", "s", "receive"), EnvWaiterRow(3, "other", "i", "s", "sync"))
        assertEquals("send:1 recv:1 sync:0", resourceState(EnvResourceRow("k", "e", "n", "sync"), w))
    }

    // ── environments, value properties, action properties (design 2026-12-20) ──

    private fun raw(json: String) = Json.parseToJsonElement(json).jsonObject

    /** "Packaging Line" v1.3 with one resource, value property Speed (Value changed on the device, Units, Description) and action property Oven. */
    private fun lineEnvironment(speed: String = "90", by: String? = VALUE_BY_DEVICE) {
        runs.registry = EnvResourceRegistry(
            definitions = mapOf(
                "env1" to EnvDefinition(
                    "env1", "Packaging Line", "1.3", AT,
                    valueProperties = listOf(raw("""{"name":"Speed","entries":[{"name":"Value","value":"120"},{"name":"Units","value":"bpm"},{"name":"Description","value":"Line speed"}]}""")),
                    actionProperties = listOf(raw("""{"name":"Oven","entries":[{"name":"Temperature","value":"0"}]}""")),
                    propertiesLoaded = true,
                ),
            ),
            resources = mapOf(MIXER to EnvResourceRow(MIXER, "env1", "Mixer", "binary exclusive use")),
            values = listOf(
                EnvValueRow("env1", "Speed", "Value", speed, if (by == null) null else AT, by),
                EnvValueRow("env1", "Speed", "Units", "bpm"),
                EnvValueRow("env1", "Speed", "Description", "Line speed"),
            ),
        )
    }

    private fun scrollTo(t: String) = compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag(t))

    @Test fun theScreenIsTitledEnvironmentsAndGroupsByEnvironment() {
        lineEnvironment()
        runs.registry = runs.registry.copy(
            definitions = runs.registry.definitions + ("env0" to EnvDefinition("env0", "Bakery", "2.0", AT, propertiesLoaded = true)),
        )
        show()
        waitFor("env:env0")
        compose.onNodeWithText("Environments").assertExists()
        tag("env-title:env0").assertTextEquals("Bakery")
        tag("env-version:env0").assertTextEquals("v2.0")
        scrollTo("env-title:env1")
        tag("env-title:env1").assertTextEquals("Packaging Line")
        scrollTo("resource:$MIXER")
        tag("name:$MIXER").assertTextEquals("Mixer")
    }

    @Test fun anEnvironmentShowsItsValueAndActionProperties() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Units")
        tag("property:env1:Speed").assertTextEquals("Speed")
        tag("property-note:env1:Speed").assertTextEquals("Line speed")
        tag("value-text:env1:Speed.Value").assertTextEquals("90")
        tag("value-text:env1:Speed.Units").assertTextEquals("bpm")
        tag("value-changed:env1:Speed").assertTextEquals("Changed on this device, 2025-11-17 12:00")
        scrollTo("action:env1:Oven.Temperature")
        tag("action-text:env1:Oven.Temperature").assertTextEquals("0")
    }

    @Test fun aSectionWithNothingReadsNone() {
        runs.registry = EnvResourceRegistry(definitions = mapOf("env0" to EnvDefinition("env0", "Bakery", "2.0", AT, propertiesLoaded = true)))
        show()
        waitFor("env:env0")
        tag("none:env0:resources").assertTextEquals("None")
        tag("none:env0:values").assertTextEquals("None")
        tag("none:env0:actions").assertTextEquals("None")
        assertTrue(!exists("env-reload:env0"))
    }

    @Test fun anEnvironmentLoadedBeforeTheUpdateAsksForAReload() {
        runs.registry = EnvResourceRegistry(
            definitions = mapOf("env1" to EnvDefinition("env1", "Packaging Line", "1.3", AT)),
            resources = mapOf(MIXER to EnvResourceRow(MIXER, "env1", "Mixer", "binary exclusive use")),
        )
        show()
        waitFor("env:env1")
        scrollTo("env-reload:env1")
        tag("env-reload:env1").assertTextEquals("Load the workflow again to see its properties.")
    }

    @Test fun tappingAValueOpensItsDialogAndSaveRunsTheVerb() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Value")
        tag("value:env1:Speed.Value").assertHasClickAction().performClick()
        waitFor("value-input")
        tag("value-title").assertTextEquals("Speed.Value")
        tag("value-input").performTextReplacement("75")
        tag("value-save").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf<RegistryVerb>(RegistryVerb.SetValue("env1", "Speed", "Value", "75")), runs.registryVerbs.toList())
        assertEquals(listOf("Changed “Speed.Value”"), toasts.toList())
        assertTrue(!exists("value-input"))
    }

    @Test fun aRefusedChangeShowsTheEnginesMessage() {
        lineEnvironment()
        runs.registryOutcome = { Result.failure(ResourceVerbException("VALUE_NOT_FOUND", "no value \"Speed.Value\" to change in this environment")) }
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Value")
        tag("value:env1:Speed.Value").performClick()
        waitFor("value-input")
        tag("value-save").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf("no value \"Speed.Value\" to change in this environment"), toasts.toList())
    }

    @Test fun theDialogShowsTheDesignersValueOnlyWhenItDiffers() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Value")
        tag("value:env1:Speed.Value").performClick()
        waitFor("value-input")
        tag("value-designer").assertTextEquals("Designer’s value: 120")
        tag("dismiss").performClick()
        compose.waitUntil(5_000) { !exists("value-input") }
        tag("value:env1:Speed.Units").performClick()
        waitFor("value-input")
        assertTrue(!exists("value-designer"))
    }

    @Test fun aValueLongerThanTheLimitCannotBeSaved() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Value")
        tag("value:env1:Speed.Value").performClick()
        waitFor("value-input")
        tag("value-input").performTextReplacement("x".repeat(4001))
        tag("value-problem").assertTextEquals("At most 4000 characters")
        tag("value-save").assertIsNotEnabled()
    }

    @Test fun aDescriptionEntryIsANoteAndActionEntriesAreNotTappable() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Units")
        assertTrue(!exists("value:env1:Speed.Description"))
        scrollTo("action:env1:Oven.Temperature")
        tag("action:env1:Oven.Temperature").assertHasNoClickAction()
    }

    @Test fun aValueChangedByAWorkflowSaysSoAndRefreshesInPlace() {
        lineEnvironment(by = null)
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Units")
        assertTrue(!exists("value-changed:env1:Speed"))

        runs.registry = runs.registry.copy(
            values = runs.registry.values.map { if (it.entryName == "Value") it.copy(value = "55", changedAt = AT + 120_000, changedBy = VALUE_BY_WORKFLOW) else it },
        )
        runs.emitChange()

        compose.waitUntil(5_000) { exists("value-changed:env1:Speed") }
        tag("value-text:env1:Speed.Value").assertTextEquals("55")
        tag("value-changed:env1:Speed").assertTextEquals("Changed by a workflow, 2025-11-17 12:02")
    }

    @Test fun anOpenDialogKeepsItsTextThroughARefresh() {
        lineEnvironment()
        show()
        waitFor("env:env1")
        scrollTo("value:env1:Speed.Value")
        tag("value:env1:Speed.Value").performClick()
        waitFor("value-input")
        tag("value-input").performTextReplacement("typed")

        runs.registry = runs.registry.copy(values = runs.registry.values.map { if (it.entryName == "Value") it.copy(value = "55") else it })
        runs.emitChange()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("value-text:env1:Speed.Value"), useUnmergedTree = true).fetchSemanticsNodes()
                .any { n -> n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.any { it.text == "55" } == true }
        }

        tag("value-input").assertTextEquals("typed", includeEditableText = true)
        tag("value-save").performClick()
        compose.waitUntil(5_000) { runs.registryVerbs.isNotEmpty() }
        assertEquals(RegistryVerb.SetValue("env1", "Speed", "Value", "typed"), runs.registryVerbs.single())
    }

    @Test fun aValueChangeIsLoggedAsChange() {
        lineEnvironment()
        runs.registry = runs.registry.copy(log = listOf(EnvRegistryLogEntry(AT, "set-value", "env1:Speed.Value", "user", "Packaging Line Speed.Value")))
        show()
        waitFor("env:env1")
        scrollTo("log:0")
        tag("log:0").assertTextEquals("2025-11-17 12:00:00 · Change · Packaging Line Speed.Value")
    }

    // ── Running workflows: each run's own (workflow-level) resources ──

    private fun res(
        name: String, type: String, inUse: Int = 0, limit: Int? = null, names: List<String> = emptyList(), free: List<String> = emptyList(),
        waiters: List<RunResourceWaiter> = emptyList(), owner: String? = null,
    ) = RunResource("wf:$name", name, owner, type, inUse, limit, names, free, waiters)

    private fun oneRun() {
        runs.runResources = listOf(
            RunResources(
                "i1", "RW-1",
                listOf(
                    res("Press", "binary exclusive use", inUse = 1, limit = 1, waiters = listOf(RunResourceWaiter("s2", "Wait at gate", "acquire", null))),
                    res("Seats", "countable use with pool limits", inUse = 3, limit = 5, waiters = listOf(RunResourceWaiter("s1", "Mix", "acquire", 4))),
                    res("Bays", "named pool", inUse = 2, names = listOf("RED", "GREEN", "BLUE"), free = listOf("GREEN"), owner = "Sub"),
                    res("Chan", "sync", waiters = listOf(RunResourceWaiter("s1", "Mix", "receive", null))),
                ),
            ),
        )
    }

    private fun verbAfterConfirm(): RegistryVerb {
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        return runs.registryVerbs.single()
    }

    @Test fun aRunsOwnResourcesAreListedUnderRunningWorkflows() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("runs-title")
        tag("runs-title").assertTextEquals("Running workflows")
        scrollTo("run:i1")
        tag("run:i1").assertTextEquals("RW-1")
        scrollTo("run-resource:i1:wf:Press")
        tag("run-name:i1:wf:Press").assertTextEquals("Press")
        tag("run-state:i1:wf:Press").assertTextEquals("In use")
        tag("run-waiter:i1:wf:Press:s2").assertTextEquals("Wait at gate")
        scrollTo("run-resource:i1:wf:Seats")
        tag("run-state:i1:wf:Seats").assertTextEquals("3/5 in use")
        tag("run-waiter:i1:wf:Seats:s1").assertTextEquals("Mix · 4")
        scrollTo("run-resource:i1:wf:Bays")
        tag("run-name:i1:wf:Bays").assertTextEquals("Sub · Bays")
        tag("run-state:i1:wf:Bays").assertTextEquals("1 available, 2 in use")
        tag("run-held:i1:wf:Bays").assertTextEquals("In use: RED, BLUE")
        scrollTo("run-resource:i1:wf:Chan")
        tag("run-state:i1:wf:Chan").assertTextEquals("send:0 recv:1 sync:0")
        tag("run-waiter:i1:wf:Chan:s1").assertTextEquals("Mix · Receive")
        assertTrue(exists("run-clear:i1:wf:Chan"))
        assertTrue(!exists("run-reset:i1:wf:Chan"))
        assertTrue(!exists("run-release:i1:wf:Chan"))
    }

    @Test fun withoutSuchRunsThereIsNoRunningWorkflowsGroup() {
        twoResources()
        show()
        waitFor("resource:$MIXER")
        compose.onNodeWithTag("resources-list").performScrollToNode(hasTestTag("log:0"))
        assertTrue(!exists("runs-title"))
    }

    @Test fun aFinishedRunsCardGoesAway() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("run:i1")
        runs.runResources = emptyList()
        runs.emitChange()
        compose.waitUntil(5_000) { !exists("run:i1") && !exists("runs-title") }
    }

    @Test fun releaseOfABinaryRunResourceAsksThenReleasesOneUnit() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("run-release:i1:wf:Press")
        tag("run-release:i1:wf:Press").performClick()
        tag("confirm-text").assertTextEquals("Release one unit of “Press” in RW-1? A waiting step is granted at once.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Press", "release"), verbAfterConfirm())
        assertEquals(listOf("Released “Press”"), toasts.toList())
    }

    @Test fun releaseOfACountableRunResourceAsksHowManyUpToWhatIsInUse() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("run-release:i1:wf:Seats")
        tag("run-release:i1:wf:Seats").performClick()
        tag("run-release-title").assertTextEquals("Release “Seats”")
        tag("run-release-amount").performTextReplacement("4")
        tag("confirm").assertIsNotEnabled()
        tag("run-release-amount").performTextReplacement("2")
        tag("confirm-text").assertTextEquals("Release 2 unit(s) of “Seats” in RW-1? A waiting step is granted at once.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Seats", "release", amount = 2), verbAfterConfirm())
    }

    @Test fun releaseOfANamedPoolRunResourceAsksWhichNameInUse() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("run-release:i1:wf:Bays")
        tag("run-release:i1:wf:Bays").performClick()
        assertTrue(!exists("run-release-name:GREEN"))
        tag("run-release-name:BLUE").performClick()
        tag("confirm-text").assertTextEquals("Return “BLUE” to “Sub · Bays” in RW-1? A waiting step is granted at once.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Bays", "release", poolName = "BLUE"), verbAfterConfirm())
    }

    @Test fun releaseIsOffWhileNothingIsInUse() {
        runs.runResources = listOf(RunResources("i1", "RW-1", listOf(res("Press", "binary exclusive use", limit = 1))))
        show()
        waitFor("resources-list")
        scrollTo("run-release:i1:wf:Press")
        tag("run-state:i1:wf:Press").assertTextEquals("Free")
        tag("run-release:i1:wf:Press").assertIsNotEnabled()
    }

    @Test fun resetClearAndCancelWaitOfARunResourceAskFirst() {
        oneRun()
        show()
        waitFor("resources-list")
        scrollTo("run-reset:i1:wf:Press")
        tag("run-reset:i1:wf:Press").performClick()
        tag("confirm-text").assertTextEquals("Reset “Press” in RW-1 to its initial state? Nothing stays in use, and waiting steps are granted in order.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Press", "reset"), verbAfterConfirm())
        runs.registryVerbs.clear(); toasts.clear()

        tag("run-cancel-wait:i1:wf:Press:s2").performClick()
        tag("confirm-text").assertTextEquals("Cancel the wait of Wait at gate on “Press” in RW-1? That step fails, catchably.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Press", "cancel-waiter", waiterStepOid = "s2", stepName = "Wait at gate"), verbAfterConfirm())
        assertEquals(listOf("Cancelled a wait on “Press”"), toasts.toList())
        runs.registryVerbs.clear(); toasts.clear()

        scrollTo("run-clear:i1:wf:Chan")
        tag("run-clear:i1:wf:Chan").performClick()
        tag("confirm-text").assertTextEquals("Clear every pending Send, Receive and Synchronize on “Chan” in RW-1? Each waiting step fails, catchably.")
        assertEquals(RegistryVerb.OfRun("i1", "wf:Chan", "clear-sync"), verbAfterConfirm())
    }

    @Test fun aRefusedRunVerbShowsTheEnginesReason() {
        oneRun()
        runs.registryOutcome = { Result.failure(ResourceVerbException("RUNTIME_INVALID_STATE", "runtime workflow is completed")) }
        show()
        waitFor("resources-list")
        scrollTo("run-reset:i1:wf:Press")
        tag("run-reset:i1:wf:Press").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitUntil(5_000) { toasts.isNotEmpty() }
        assertEquals(listOf("runtime workflow is completed"), toasts.toList())
    }
}
