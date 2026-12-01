package com.trajectorypro.solo

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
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
import com.trajectorypro.solo.engine.store.EnvDefinition
import com.trajectorypro.solo.engine.store.EnvHolderRow
import com.trajectorypro.solo.engine.store.EnvRegistryLogEntry
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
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
        tag("resources-empty").assertTextEquals("No shared resources yet.")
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
}
