package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.buttons.JobState
import com.trajectorypro.solo.formkit.buttons.buttonStates
import com.trajectorypro.solo.formkit.buttons.jobButtonLabel
import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.state.Gate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ButtonStatesTest {
    private val ok = Gate(true, emptyList())
    private fun enabled(m: Map<ButtonJob, JobState>) = m.filterValues { it.enabled }.keys

    @Test
    fun `continue step with an ok gate enables only continue`() {
        val s = buttonStates(StepKind.CONTINUE, ok, null, false, null, null, null)
        assertEquals(setOf(ButtonJob.CONTINUE), enabled(s))
    }

    @Test
    fun `locked disables everything`() {
        assertEquals(emptySet<ButtonJob>(), enabled(buttonStates(StepKind.CONTINUE, ok, null, true, null, null, null)))
        assertEquals(emptySet<ButtonJob>(), enabled(buttonStates(StepKind.YESNO, ok, "sig", true, null, null, null)))
    }

    @Test
    fun `yesno with only the signature missing disables yes but not no`() {
        val s = buttonStates(StepKind.YESNO, Gate(false, listOf("sig")), "sig", false, null, null, null)
        assertEquals(setOf(ButtonJob.NO), enabled(s))
    }

    @Test
    fun `yesno with another field missing disables no too`() {
        val s = buttonStates(StepKind.YESNO, Gate(false, listOf("sig", "weight")), "sig", false, null, null, null)
        assertEquals(emptySet<ButtonJob>(), enabled(s))
        val noSig = buttonStates(StepKind.YESNO, Gate(false, listOf("sig")), null, false, null, null, null)
        assertEquals(emptySet<ButtonJob>(), enabled(noSig))
    }

    @Test
    fun `yesno ok gate enables yes and no`() {
        assertEquals(setOf(ButtonJob.YES, ButtonJob.NO), enabled(buttonStates(StepKind.YESNO, ok, null, false, null, null, null)))
    }

    @Test
    fun `null labels give the default words`() {
        val s = buttonStates(StepKind.YESNO, ok, null, false, null, null, null)
        assertEquals("Continue", s.getValue(ButtonJob.CONTINUE).label)
        assertEquals("Yes", s.getValue(ButtonJob.YES).label)
        assertEquals("No", s.getValue(ButtonJob.NO).label)
    }

    @Test
    fun `empty yes label stays empty but empty continue label falls back`() {
        val s = buttonStates(StepKind.YESNO, ok, null, false, "", "", "Nope")
        assertEquals("", s.getValue(ButtonJob.YES).label)
        assertEquals("Nope", s.getValue(ButtonJob.NO).label)
        assertEquals("Continue", s.getValue(ButtonJob.CONTINUE).label)
    }

    @Test
    fun `jobButtonLabel follows K2 rules 1 and 2`() {
        assertEquals("Go", jobButtonLabel("Go", "Host", ButtonJob.CONTINUE, false))
        assertEquals("Host", jobButtonLabel("  ", "Host", ButtonJob.CONTINUE, false))
        assertEquals("Host", jobButtonLabel(null, "Host", ButtonJob.CONTINUE, false))
        assertEquals("Yes", jobButtonLabel("", "", ButtonJob.YES, false))
        assertEquals("Yes", jobButtonLabel(null, null, ButtonJob.YES, false))
        assertEquals("Sign & Continue", jobButtonLabel(null, null, ButtonJob.CONTINUE, true))
        assertEquals("Sign & Yes", jobButtonLabel(null, "Yes", ButtonJob.YES, true))
        assertEquals("No", jobButtonLabel(null, null, ButtonJob.NO, true))
        assertEquals("Sign and Save", jobButtonLabel("Sign and Save", null, ButtonJob.CONTINUE, true))
    }
}
