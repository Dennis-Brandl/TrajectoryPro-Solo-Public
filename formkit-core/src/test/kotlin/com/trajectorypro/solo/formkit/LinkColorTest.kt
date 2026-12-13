package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.color.ContrastGuard
import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.LinkColor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The link colour rule (spec T.6), against vectors from the web's `linkColor` (pilot-theme.ts). */
class LinkColorTest {
    private fun p(s: String) = CssColor.parse(s)!!
    private fun link(accent: String, text: String, surface: String) =
        LinkColor.hex(LinkColor.of(p(accent), p(text), p(surface)))

    @Test
    fun `an accent that already reads at 4_5 to 1 is the link colour`() {
        assertEquals("#1d4ed8", link("#1d4ed8", "#0b1220", "#ffffff"))
    }

    @Test
    fun `a light accent on white is mixed toward the text in tenths`() {
        assertEquals("#4474b2", link("#60a5fa", "#0b1220", "#ffffff"))
    }

    @Test
    fun `a dark accent on a dark surface is mixed toward light text`() {
        assertEquals("#7b90bd", link("#1e3a8a", "#e5e7eb", "#0f172a"))
    }

    @Test
    fun `Solo's own light and dark themes give the web's link colours`() {
        // Web: linkColor('#3b82f6', '#0f172a', '#ffffff') and linkColor('#3b82f6', '#f1f5f9', '#0f172a').
        assertEquals("#326bc9", link("#3b82f6", "#0f172a", "#ffffff"))
        assertEquals("#3b82f6", link("#3b82f6", "#f1f5f9", "#0f172a"))
    }

    @Test
    fun `text is the link colour when no mix reaches 4_5 to 1`() {
        // Text itself fails on this surface, so every mix fails too.
        assertEquals("#777777", link("#888888", "#777777", "#ffffff"))
    }

    @Test
    fun `mixOklab rounds to 8-bit sRGB like color-mix in oklab`() {
        // The ends are the colours themselves; the result is a rounded opaque colour.
        assertEquals("#60a5fa", LinkColor.hex(LinkColor.mixOklab(p("#60a5fa"), p("#0b1220"), 1.0)))
        assertEquals("#0b1220", LinkColor.hex(LinkColor.mixOklab(p("#60a5fa"), p("#0b1220"), 0.0)))
    }

    @Test
    fun `the chosen mix is the first that reaches 4_5 to 1`() {
        val accent = p("#60a5fa")
        val text = p("#0b1220")
        val bg = p("#ffffff")
        val chosen = LinkColor.of(accent, text, bg)
        val k = (1..9).first { LinkColor.mixOklab(accent, text, 1 - it / 10.0) == chosen }
        assertTrue(ContrastGuard.contrastRatio(chosen, bg) >= 4.5)
        for (j in 1 until k) {
            assertTrue(ContrastGuard.contrastRatio(LinkColor.mixOklab(accent, text, 1 - j / 10.0), bg) < 4.5)
        }
    }
}
