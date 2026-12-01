package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.PerTier
import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.BlockLayout
import com.trajectorypro.solo.formkit.model.DefaultSourceMode
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.ParameterDefaultSource
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.Section
import com.trajectorypro.solo.formkit.model.SectionRole
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.TimerDirection
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.FormEvent
import com.trajectorypro.solo.formkit.state.SignatureDraft
import com.trajectorypro.solo.formkit.state.SignatureMode
import com.trajectorypro.solo.formkit.state.StepFormState
import com.trajectorypro.solo.formkit.state.TimerPhase
import com.trajectorypro.solo.formkit.state.TimerRun
import com.trajectorypro.solo.formkit.state.elapsedSeconds
import com.trajectorypro.solo.formkit.state.seedValues
import com.trajectorypro.solo.formkit.state.timerDisplay
import com.trajectorypro.solo.formkit.testkit.FakeFormClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StepFormStateTest {
    private val hiddenEverywhere = BlockLayout(visible = PerTier(base = false, tablet = false, phone = false))

    private val cure = TimerBlock("t-cure", null, "Cure", "cure", 300, TimerDirection.COUNTDOWN, blockDone = true)
    private val up = TimerBlock("t-up", null, "Up", "up", 10, TimerDirection.COUNTUP)
    private val hidden = TimerBlock("t-hid", hiddenEverywhere, "Hidden", "hid", 30, TimerDirection.COUNTDOWN)

    private fun doc(vararg blocks: Block) =
        FormDocument(listOf(Section("s", SectionRole.CONTENT, listOf(Row("r", null, blocks.toList())))))

    private class Harness(
        document: FormDocument,
        initial: Map<String, FieldValue> = emptyMap(),
        mode: SignatureMode = SignatureMode.DeviceLock,
    ) {
        val clock = FakeFormClock()
        val events = mutableListOf<FormEvent>()
        val state = StepFormState("step-1", document, initial, clock, mode) { events += it }
        fun drain(): List<FormEvent> = events.toList().also { events.clear() }
    }

    @Test
    fun `construction emits running for every timer including a hidden one`() {
        val h = Harness(doc(cure, up, hidden))
        assertEquals(
            listOf(
                FormEvent.TimerState("cure", TimerPhase.RUNNING, 0),
                FormEvent.TimerState("up", TimerPhase.RUNNING, 0),
                FormEvent.TimerState("hid", TimerPhase.RUNNING, 0),
            ),
            h.events,
        )
        assertEquals(setOf("t-cure", "t-up", "t-hid"), h.state.timers.value.keys)
        assertTrue(h.state.timers.value.values.all { it.startedAtMs == h.clock.nowMs && it.settledSeconds == null })
    }

    @Test
    fun `a 300 s countdown at plus 299 s shows 00 01 and is unsettled`() {
        val h = Harness(doc(cure))
        h.drain()
        h.clock.advanceSeconds(299)
        h.state.tick()
        assertEquals("00:01", timerDisplay(cure, h.state.timers.value.getValue("t-cure"), h.clock.nowMs))
        assertTrue(h.state.settledTimers.value.isEmpty())
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `a sleep past the end settles once in reference event order`() {
        val h = Harness(doc(cure))
        h.drain()
        h.clock.advanceSeconds(3600)
        h.state.tick()
        assertEquals(
            listOf(
                FormEvent.TimerState("cure", TimerPhase.ELAPSED, 300),
                FormEvent.Validation(true, emptyList()),
                FormEvent.FieldChange("cure", FieldValue.Text("300")),
                FormEvent.Validation(true, emptyList()),
            ),
            h.drain(),
        )
        assertEquals(FieldValue.Text("300"), h.state.values.value["cure"])
        assertEquals("00:00", timerDisplay(cure, h.state.timers.value.getValue("t-cure"), h.clock.nowMs))
        assertEquals(setOf("cure"), h.state.settledTimers.value)
        h.state.tick()
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun `a count-up timer settles at its duration`() {
        val h = Harness(doc(up))
        h.drain()
        h.clock.advanceSeconds(9)
        h.state.tick()
        assertTrue(h.events.isEmpty())
        assertEquals("00:09", timerDisplay(up, h.state.timers.value.getValue("t-up"), h.clock.nowMs))
        h.clock.advanceSeconds(1)
        h.state.tick()
        assertEquals(FormEvent.TimerState("up", TimerPhase.ELAPSED, 10), h.events.first())
        assertEquals("00:10", timerDisplay(up, h.state.timers.value.getValue("t-up"), h.clock.nowMs))
    }

    @Test
    fun `stop at 42 point 9 s gives stopped 42 and the field 42`() {
        val h = Harness(doc(cure))
        h.drain()
        h.clock.advanceMs(42_900)
        h.state.stopTimer("t-cure")
        assertEquals(
            listOf(
                FormEvent.TimerState("cure", TimerPhase.STOPPED, 42),
                FormEvent.Validation(true, emptyList()),
                FormEvent.FieldChange("cure", FieldValue.Text("42")),
                FormEvent.Validation(true, emptyList()),
            ),
            h.drain(),
        )
        assertEquals(FieldValue.Text("42"), h.state.values.value["cure"])
        assertEquals("04:18", timerDisplay(cure, h.state.timers.value.getValue("t-cure"), h.clock.nowMs + 100_000))
    }

    @Test
    fun `stopped is final`() {
        val h = Harness(doc(cure))
        h.clock.advanceSeconds(5)
        h.state.stopTimer("t-cure")
        h.drain()
        h.clock.advanceSeconds(1000)
        h.state.stopTimer("t-cure")
        h.state.stopTimer("no-such-block")
        h.state.tick()
        assertTrue(h.events.isEmpty())
        assertEquals(5, h.state.timers.value.getValue("t-cure").settledSeconds)
        assertEquals(FieldValue.Text("5"), h.state.values.value["cure"])
    }

    @Test
    fun `edit emits FieldChange then Validation and updates values`() {
        val d = doc(TextInputBlock(id = "i", fieldName = "serial", required = true))
        val h = Harness(d)
        assertFalse(h.state.gate.value.ok)
        h.state.edit("serial", FieldValue.Text("SN"))
        assertEquals(
            listOf(FormEvent.FieldChange("serial", FieldValue.Text("SN")), FormEvent.Validation(true, emptyList())),
            h.events,
        )
        assertTrue(h.state.gate.value.ok)
    }

    @Test
    fun `the gate flow follows setValues without any events`() {
        val d = doc(TextInputBlock(id = "i", fieldName = "serial", required = true))
        val h = Harness(d)
        assertEquals(listOf("serial"), h.state.gate.value.missing)
        h.state.setValues(mapOf("serial" to FieldValue.Text("x")))
        assertTrue(h.state.gate.value.ok)
        assertTrue(h.events.isEmpty())
        h.state.setValues(emptyMap())
        assertFalse(h.state.gate.value.ok)
    }

    @Test
    fun `DeviceLock ignores the e-signature field`() {
        val h = Harness(doc(ESignatureBlock(id = "e", fieldName = "sig")))
        assertTrue(h.state.gate.value.ok)
    }

    @Test
    fun `Draft mode with no draft leaves the e-signature field missing`() {
        val h = Harness(doc(ESignatureBlock(id = "e", fieldName = "sig")), mode = SignatureMode.Draft(null))
        assertEquals(listOf("sig"), h.state.gate.value.missing)
        val ok = Harness(doc(ESignatureBlock(id = "e", fieldName = "sig")), mode = SignatureMode.Draft(SignatureDraft("a", "b")))
        assertTrue(ok.state.gate.value.ok)
    }

    @Test
    fun `the signature draft never appears in values`() {
        val h = Harness(
            doc(ESignatureBlock(id = "e", fieldName = "sig"), TextInputBlock(id = "i", fieldName = "x")),
            mode = SignatureMode.Draft(SignatureDraft("jane", "hunter2")),
        )
        h.state.edit("x", FieldValue.Text("1"))
        assertEquals(setOf("x"), h.state.values.value.keys)
        assertFalse(h.state.values.value.toString().contains("hunter2"))
        assertFalse(h.events.toString().contains("hunter2"))
    }

    @Test
    fun `timerDisplay formats minutes without wrapping and never goes negative`() {
        val big = TimerBlock("t", null, "Big", "big", 5400, TimerDirection.COUNTUP)
        val run = TimerRun(0, 5400)
        assertEquals("90:00", timerDisplay(big, run, 0))
        val down = TimerBlock("t", null, "Down", "down", 5400, TimerDirection.COUNTDOWN)
        assertEquals("90:00", timerDisplay(down, null, 0))
        assertEquals("00:00", timerDisplay(down, TimerRun(0, null), 99_999_999))
    }

    @Test
    fun `elapsedSeconds floors and clamps to zero and the duration`() {
        val run = TimerRun(10_000, null)
        assertEquals(0, elapsedSeconds(run, 60, 5_000))
        assertEquals(0, elapsedSeconds(run, 60, 10_999))
        assertEquals(1, elapsedSeconds(run, 60, 11_000))
        assertEquals(60, elapsedSeconds(run, 60, 10_000_000))
    }

    @Test
    fun `seedValues takes static defaults then prefill verbatim`() {
        fun src(mode: DefaultSourceMode, v: String) = ParameterDefaultSource(mode, v)
        val d = doc(
            TextInputBlock(id = "a", fieldName = "a", defaultSource = src(DefaultSourceMode.STATIC, "A0")),
            TextInputBlock(id = "b", fieldName = "b", defaultSource = src(DefaultSourceMode.PROPERTY, "p")),
            TextInputBlock(id = "c", fieldName = "c", defaultSource = src(DefaultSourceMode.STATIC, "C0")),
        )
        val seeded = seedValues(d, mapOf("c" to FieldValue.Text("C1"), "z" to FieldValue.Choices(listOf("q"))))
        assertEquals(
            mapOf("a" to FieldValue.Text("A0"), "c" to FieldValue.Text("C1"), "z" to FieldValue.Choices(listOf("q"))),
            seeded,
        )
        assertEquals(mapOf("a" to FieldValue.Text("A0"), "c" to FieldValue.Text("C0")), seedValues(d, null))
    }
}
