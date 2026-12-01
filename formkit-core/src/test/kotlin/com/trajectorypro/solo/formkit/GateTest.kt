package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.OptionEntry
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.Section
import com.trajectorypro.solo.formkit.model.SectionRole
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextInputMode
import com.trajectorypro.solo.formkit.model.TimerBlock
import com.trajectorypro.solo.formkit.model.TimerDirection
import com.trajectorypro.solo.formkit.state.FieldValue
import com.trajectorypro.solo.formkit.state.Gate
import com.trajectorypro.solo.formkit.state.SignatureDraft
import com.trajectorypro.solo.formkit.state.computeValidation
import com.trajectorypro.solo.formkit.state.isSignatureDraftComplete
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Ports of the reference validation.test.ts and esignature.test.ts (isSignatureDraftComplete). */
class GateTest {
    private fun doc(vararg extra: Block): FormDocument {
        val blocks = listOf<Block>(
            TextInputBlock(id = "b1", fieldName = "serial", required = true),
            TextInputBlock(id = "b2", fieldName = "note"),
            CheckboxBlock(id = "b3", fieldName = "checks", required = true, options = listOf(OptionEntry("A", "a"))),
            TimerBlock(id = "b4", label = "Cure", fieldName = "cure", durationSeconds = 60, direction = TimerDirection.COUNTDOWN, blockDone = true),
        ) + extra
        return FormDocument(listOf(Section("s1", SectionRole.CONTENT, listOf(Row("r1", null, blocks)))))
    }

    private fun t(v: String) = FieldValue.Text(v)
    private val none = emptySet<String>()

    @Test
    fun `lists required fields with absent values and blockDone timers in document order`() {
        val r = computeValidation(doc(), emptyMap(), none, null)
        assertFalse(r.ok)
        assertEquals(listOf("serial", "checks", "cure"), r.missing)
    }

    @Test
    fun `empty string and empty array count as missing`() {
        val r = computeValidation(doc(), mapOf("serial" to t(""), "checks" to FieldValue.Choices(emptyList())), none, null)
        assertEquals(listOf("serial", "checks", "cure"), r.missing)
    }

    @Test
    fun `filled values and settled timers clear their entries`() {
        val values = mapOf("serial" to t("SN-1"), "checks" to FieldValue.Choices(listOf("a")))
        assertEquals(Gate(true, emptyList()), computeValidation(doc(), values, setOf("cure"), null))
    }

    @Test
    fun `a timer without blockDone never gates`() {
        val d = doc()
        val blocks = d.sections[0].rows[0].blocks.map { if (it is TimerBlock) it.copy(blockDone = false) else it }
        val d2 = FormDocument(listOf(d.sections[0].copy(rows = listOf(Row("r1", null, blocks)))))
        val values = mapOf("serial" to t("x"), "checks" to FieldValue.Choices(listOf("a")))
        assertTrue(computeValidation(d2, values, none, null).ok)
    }

    @Test
    fun `an esignature block is missing until the draft has both fields`() {
        val d = doc(ESignatureBlock(id = "b5", fieldName = "approval"))
        val filled = mapOf("serial" to t("SN-1"), "checks" to FieldValue.Choices(listOf("a")))
        val s = setOf("cure")
        assertEquals(listOf("approval"), computeValidation(d, filled, s, null).missing)
        assertEquals(listOf("approval"), computeValidation(d, filled, s, SignatureDraft("jane", " ")).missing)
        assertEquals(Gate(true, emptyList()), computeValidation(d, filled, s, SignatureDraft("jane", "pw")))
    }

    @Test
    fun `a number-mode text input holding text that is not a number is missing required or not`() {
        val d = doc(
            TextInputBlock(id = "b6", fieldName = "qty", inputMode = TextInputMode.NUMBER),
            TextInputBlock(id = "b7", fieldName = "temp", inputMode = TextInputMode.NUMBER, required = true),
        )
        val base = mapOf("serial" to t("SN-1"), "checks" to FieldValue.Choices(listOf("a")))
        val s = setOf("cure")
        assertEquals(Gate(true, emptyList()), computeValidation(d, base + ("temp" to t("12")), s, null))
        assertEquals(listOf("qty", "temp"), computeValidation(d, base + mapOf("qty" to t("abc"), "temp" to t("-")), s, null).missing)
        assertEquals(listOf("temp"), computeValidation(d, base + mapOf("qty" to t(""), "temp" to t("")), s, null).missing)
        assertEquals(Gate(true, emptyList()), computeValidation(d, base + mapOf("qty" to t(" 3.5 "), "temp" to t("-.5")), s, null))
    }

    @Test
    fun `isSignatureDraftComplete requires both fields non-blank after trimming`() {
        assertFalse(isSignatureDraftComplete(null))
        assertFalse(isSignatureDraftComplete(SignatureDraft(" ", "pw")))
        assertFalse(isSignatureDraftComplete(SignatureDraft("jane", "  ")))
        assertTrue(isSignatureDraftComplete(SignatureDraft("jane", "pw")))
    }

    @Test
    fun `the draft never prints its password`() {
        assertFalse(SignatureDraft("jane", "hunter2").toString().contains("hunter2"))
    }
}
