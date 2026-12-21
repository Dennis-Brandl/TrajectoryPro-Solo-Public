package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.StepType
import com.trajectorypro.solo.run.Activation
import com.trajectorypro.solo.run.SwitchPlaces
import com.trajectorypro.solo.run.SwitchTarget
import com.trajectorypro.solo.run.placesAfterAnswer
import com.trajectorypro.solo.run.swipeNeighbours
import com.trajectorypro.solo.run.waitingInOrder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The switcher's order over every live run: a run with no waiting user step is one entry (its state screen). */
@RunWith(AndroidJUnit4::class)
class RunSwitchOrderTest {
    private val runs = listOf(
        liveRun("i1", "running", activeStep("s1")),
        liveRun("i2", "running", activeStep("g1", state = StepState.WAITING_GATE, type = StepType.GATE)),
        liveRun("i3", "running", activeStep("a1", state = StepState.READY, type = StepType.SCRIPT)),
    )
    private val s1 = SwitchTarget("i1", "s1", "Step s1", "RW-i1")
    private val i2 = SwitchTarget("i2", null, "Waiting", "RW-i2")
    private val i3 = SwitchTarget("i3", null, "Working", "RW-i3")

    @Test
    fun aRunWithNoUserStepIsOneEntryNamedByItsState() {
        assertEquals(listOf(s1, i2, i3), waitingInOrder(runs, Activation("i1", "s1", 100L), "i1", emptySet()))
        assertEquals(listOf(s1, i2, i3), waitingInOrder(runs, null, "i2", emptySet()))
    }

    @Test
    fun fromAStateScreenTheNeighboursWrapRound() {
        val list = waitingInOrder(runs, null, "i2", emptySet())
        assertEquals(s1 to i3, swipeNeighbours(list, "i2", null))
        assertEquals(i2 to s1, swipeNeighbours(list, "i3", null))
    }

    @Test
    fun anotherRunsAnsweredStepMakesThatRunARunEntry() {
        val two = listOf(runs[1], liveRun("i4", "running", activeStep("u1")))
        val list = waitingInOrder(two, null, "i2", setOf(Activation("i4", "u1", 100L)))
        assertEquals(listOf(i2, SwitchTarget("i4", null, "Working", "RW-i4")), list)
    }

    @Test
    fun aShownRunWhoseStepIsStillListedHasNoNeighbours() {
        val list = waitingInOrder(runs, null, "i1", emptySet())
        assertEquals(null to null, swipeNeighbours(list, "i1", null))
    }

    @Test
    fun aPausedRunWithNoUserStepIsNamedPaused() {
        val paused = liveRun("i5", "paused", activeStep("g1", state = StepState.PAUSED, type = StepType.GATE))
        assertEquals(listOf(s1, SwitchTarget("i5", null, "Paused", "RW-i5")), waitingInOrder(listOf(runs[0], paused), null, "i5", emptySet()))
    }

    @Test
    fun afterAnAnswerTheRunsLastStepBecomesItsRunEntryInPlace() {
        val t1 = SwitchTarget("i0", "t1", "Step t1", "RW-i0")
        val after = placesAfterAnswer(listOf(t1, s1, i2), "i1", "s1")
        assertEquals(listOf(t1, SwitchTarget("i1", null, "Working", "RW-i1"), i2), after.waiting)
        assertEquals(t1, after.previous)
        assertEquals(i2, after.next)
    }

    @Test
    fun afterAnAnswerWithAnotherStepOfTheRunWaitingThereAreNoPlaces() {
        val s2 = SwitchTarget("i1", "s2", "Step s2", "RW-i1")
        assertEquals(SwitchPlaces(), placesAfterAnswer(listOf(s1, s2, i2), "i1", "s1"))
        assertEquals(SwitchPlaces(), placesAfterAnswer(listOf(s1), "i1", "s1"))
    }

    @Test
    fun twoPlacesAreNeededForNeighbours() {
        val list = waitingInOrder(runs.drop(1).take(1), null, "i2", emptySet())
        assertEquals(listOf(i2), list)
        assertEquals(null to null, swipeNeighbours(list, "i2", null))
    }
}
