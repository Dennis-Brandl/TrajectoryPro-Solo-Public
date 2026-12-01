package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.model.OptionEntry
import com.trajectorypro.solo.formkit.state.NumberText
import com.trajectorypro.solo.formkit.state.toggleChoice
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NumberTextTest {
    @Test
    fun `isComplete accepts complete decimals only`() {
        for (ok in listOf("0", "12", "-4", "3.", "3.25", ".5", "-0.5", " 7 ")) assertTrue(NumberText.isComplete(ok), ok)
        for (bad in listOf("", "-", ".", "-.", "1.2.3", "12abc", "abc", "1e5", "1e3", "+1", "1,000")) {
            assertFalse(NumberText.isComplete(bad), bad)
        }
    }

    @Test
    fun `isPartial accepts anything that can still become a number`() {
        for (ok in listOf("", "-", ".", "-.", "1.", "12")) assertTrue(NumberText.isPartial(ok), ok)
        for (bad in listOf("a", "1a", "--1", "1-", "1..", "1.2.3")) assertFalse(NumberText.isPartial(bad), bad)
    }

    @Test
    fun `acceptEdit keeps the previous text unless the proposal is partial`() {
        assertEquals("1", NumberText.acceptEdit("1", "1a"))
        assertEquals("-", NumberText.acceptEdit("", "-"))
        assertEquals("1.5", NumberText.acceptEdit("1", "1,5"))
        assertEquals("1.5", NumberText.acceptEdit("1.5", "1,5,"))
        assertEquals("1.5", NumberText.acceptEdit("1.5", "1.5."))
    }

    @Test
    fun `showsError is for non-blank text that is not a complete number`() {
        assertFalse(NumberText.showsError("  "))
        assertFalse(NumberText.showsError(""))
        assertTrue(NumberText.showsError("-"))
        assertTrue(NumberText.showsError("1e3"))
        assertFalse(NumberText.showsError("5."))
    }

    @Test
    fun `toggleChoice returns the selection in option order`() {
        val opts = listOf(OptionEntry("A", "a"), OptionEntry("B", "b"), OptionEntry("C", "c"))
        assertEquals(listOf("a", "c"), toggleChoice(opts, listOf("c"), "a", true))
        assertEquals(listOf("a", "b", "c"), toggleChoice(opts, listOf("c", "a"), "b", true))
        assertEquals(listOf("c"), toggleChoice(opts, listOf("c", "a"), "a", false))
        assertEquals(listOf("a"), toggleChoice(opts, listOf("a"), "a", true))
    }
}
