package com.trajectorypro.solo.background

import com.trajectorypro.solo.engine.core.ActiveStep
import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.StepType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StepNoticesTest {
    private val T0 = 1_760_000_000_000L // a realistic epoch-millis start


    private fun step(
        id: String,
        state: String = StepState.WAITING_USER,
        type: StepType = StepType.USER_INTERACTION,
        startedAt: Long? = T0 + 100,
        name: String = "Preheat oven",
    ) = ActiveStep(id, "oid-$id", name, type, state, "", startedAt, null)

    private fun run(vararg steps: ActiveStep, master: String = "Dinner prep", label: String = "RW-3") = LiveRun(
        "inst-1", label, "m", master, "1", "PUBLISHED", "RUNNING", null, 1L, null,
        hasStopCleanup = false, hasAbortCleanup = false, activeSteps = steps.toList(),
    )

    @Test
    fun aStepThatStartsWaitingInTheBackgroundIsPostedOnce() {
        val n = StepNotices()
        val runs = listOf(run(step("a")))
        assertEquals(listOf("a@${T0 + 100}"), n.next(runs, 0, visible = false).post.map { it.key })
        assertTrue(n.next(runs, 0, visible = false).post.isEmpty())
    }

    @Test
    fun aStepSeenWhileVisibleIsNeverPosted() {
        val n = StepNotices()
        val runs = listOf(run(step("a")))
        n.next(runs, 0, visible = true)
        assertTrue(n.next(runs, 0, visible = false).post.isEmpty())
    }

    @Test
    fun aStepThatStopsWaitingIsCancelled() {
        val n = StepNotices()
        n.next(listOf(run(step("a"))), 0, visible = false)
        assertEquals(setOf("a@${T0 + 100}"), n.next(listOf(run()), 0, visible = false).cancel)
    }

    @Test
    fun aPausedOrNonUserStepIsNotPosted() {
        val n = StepNotices()
        val runs = listOf(run(step("p", state = StepState.PAUSED), step("g", state = StepState.WAITING_GATE, type = StepType.GATE)))
        val d = n.next(runs, 0, visible = false)
        assertTrue(d.post.isEmpty())
        assertEquals(0, d.summaryCount)
    }

    @Test
    fun aReactivatedStepIsANewNotice() {
        val n = StepNotices()
        n.next(listOf(run(step("a", startedAt = T0 + 100))), 0, visible = false)
        val d = n.next(listOf(run(step("a", startedAt = T0 + 200))), 0, visible = false)
        assertEquals(listOf("a@${T0 + 200}"), d.post.map { it.key })
        assertEquals(setOf("a@${T0 + 100}"), d.cancel)
    }

    @Test
    fun thirtyWaitingStepsPostTwentyAndASummaryOfThirty() {
        val n = StepNotices()
        val runs = listOf(run(*(1..30).map { step("s$it", startedAt = T0 + it) }.toTypedArray()))
        val d = n.next(runs, 0, visible = false)
        assertEquals(20, d.post.size)
        assertEquals((11..30).map { "s$it@${T0 + it}" }.toSet(), d.post.map { it.key }.toSet())
        assertEquals(30, d.summaryCount)
    }

    @Test
    fun attentionIsPostedWhenTheCountRisesAndCancelledAtZero() {
        val n = StepNotices()
        assertEquals(1, n.next(emptyList(), 1, visible = false).attention)
        assertNull(n.next(emptyList(), 1, visible = false).attention)
        assertEquals(0, n.next(emptyList(), 0, visible = false).attention)
    }

    @Test
    fun attentionReflectsTheCurrentCount() {
        val n = StepNotices()
        assertEquals(2, n.next(emptyList(), 2, visible = false).attention)
        assertEquals(1, n.next(emptyList(), 1, visible = false).attention)
        assertEquals(2, n.next(emptyList(), 2, visible = false).attention)
        assertEquals(0, n.next(emptyList(), 0, visible = false).attention)
    }

    /** M10: the seen set keeps only keys still waiting; a still-waiting seen key stays seen. */
    @Test
    fun theSeenSetIsPrunedToStepsStillWaiting() {
        val n = StepNotices()
        n.next(listOf(run(step("a"), step("b"))), 0, visible = true)
        assertEquals(2, n.seenCountForTest())
        n.next(listOf(run(step("a"))), 0, visible = false) // b stopped waiting
        assertEquals(1, n.seenCountForTest())
        assertTrue(n.next(listOf(run(step("a"))), 0, visible = false).post.isEmpty(), "a is still seen")
        n.next(emptyList(), 0, visible = true)
        assertEquals(0, n.seenCountForTest())
    }

    @Test
    fun theTextIsWorkflowStepAndRuntime() {
        val note = StepNotices().next(listOf(run(step("a"))), 0, visible = false).post.single()
        assertEquals("Dinner prep", note.title)
        assertEquals("Preheat oven", note.text)
        assertEquals("RW-3", note.subtext)
        assertEquals("inst-1", note.instanceId)
        assertEquals("a", note.stepRowId)
    }
}
