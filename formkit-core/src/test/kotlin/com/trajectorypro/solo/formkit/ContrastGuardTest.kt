package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.color.ContrastGuard
import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.drawable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/** Port of color-guard.test.ts plus the resolution cases (the reference resolves those in the browser). */
class ContrastGuardTest {
    private val white = "rgb(255, 255, 255)"
    private val dark = "rgb(19, 28, 46)"

    private fun p(s: String) = CssColor.parse(s)!!
    private fun near(expected: Double, actual: Double, eps: Double) =
        assertTrue(abs(expected - actual) < eps, "expected $expected, got $actual")

    @Test
    fun `contrastRatio hits the WCAG reference points`() {
        near(21.0, ContrastGuard.contrastRatio(p("#000"), p("#fff")), 1e-5)
        near(1.0, ContrastGuard.contrastRatio(p("#fff"), p("#fff")), 1e-5)
        near(3.998, ContrastGuard.contrastRatio(p("#ff0000"), p("#fff")), 0.005)
    }

    @Test
    fun `contrastRatio is symmetric for opaque colours`() {
        val a = p("#1e293b")
        val b = p(dark)
        near(ContrastGuard.contrastRatio(a, b), ContrastGuard.contrastRatio(b, a), 1e-10)
    }

    @Test
    fun `a translucent foreground is blended onto the background first`() {
        assertTrue(ContrastGuard.contrastRatio(p("rgba(0, 0, 0, 0.1)"), p("#fff")) < 1.3)
    }

    @Test
    fun `the threshold is exactly 3 to 1`() {
        assertEquals(3.0, ContrastGuard.MIN_CONTRAST)
        assertEquals("#949494", ContrastGuard.guard("#949494", white))
        assertNull(ContrastGuard.guard("#959595", white))
    }

    @Test
    fun `default dark text survives light mode and is dropped in dark mode`() {
        assertEquals("#1e293b", ContrastGuard.guard("#1e293b", white))
        assertNull(ContrastGuard.guard("#1e293b", dark))
    }

    @Test
    fun `yellow is dropped on white and kept on dark`() {
        assertNull(ContrastGuard.guard("#ffff00", white))
        assertEquals("#ffff00", ContrastGuard.guard("#ffff00", dark))
    }

    @Test
    fun `no colour, no surface or an unreadable value passes the authored value through`() {
        assertNull(ContrastGuard.guard(null, white))
        assertEquals("#959595", ContrastGuard.guard("#959595", null))
        assertEquals("#959595", ContrastGuard.guard("#959595", "var(--form-color-surface)"))
        assertEquals("not-a-colour", ContrastGuard.guard("not-a-colour", white))
        assertEquals("rgb(300,0,0)", ContrastGuard.guard("rgb(300,0,0)", white))
    }

    @Test
    fun `a surface given as a name is never resolved, so every colour is kept`() {
        assertEquals("#ffff00", ContrastGuard.guard("#ffff00", "white"))
    }

    @Test
    fun `App C item 12 trio`() {
        assertNull(ContrastGuard.guard("#ffff00", "#ffffff"))
        near(1.07, ContrastGuard.contrastRatio(p("#ffff00"), p("#ffffff")), 0.005)
        assertNull(ContrastGuard.guard("#1e293b", "#0f172a"))
        assertEquals("#3b82f6", ContrastGuard.guard("#3b82f6", "#0f172a"))
    }

    @Test
    fun `named and hsl colours are judged through the resolver`() {
        assertNull(ContrastGuard.guard("yellow", "#ffffff"))
        assertEquals("navy", ContrastGuard.guard("navy", "#ffffff"))
        assertNull(ContrastGuard.guard("hsl(0, 0%, 100%)", "#ffffff"))
        assertEquals("hsl(220 90% 56%)", ContrastGuard.guard("hsl(220 90% 56%)", "#0f172a"))
        assertNull(ContrastGuard.guard("black", dark))
        assertEquals("black", ContrastGuard.guard("black", white))
    }

    @Test
    fun `currentColor is kept and has no drawable colour`() {
        for (surface in listOf("#ffffff", "#0f172a", white, null)) {
            assertEquals("currentColor", ContrastGuard.guard("currentColor", surface))
        }
        assertNull(drawable("currentColor"))
    }
}
