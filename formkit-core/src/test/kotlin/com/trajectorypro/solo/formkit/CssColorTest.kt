package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.Rgba
import com.trajectorypro.solo.formkit.color.drawable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CssColorTest {
    @Test
    fun `the named table holds all 148 CSS colours`() {
        assertEquals(148, CssColor.NAMED.size)
        assertEquals(Rgba(102, 51, 153, 1.0), CssColor.resolveOther("rebeccapurple"))
        assertEquals(CssColor.resolveOther("gray"), CssColor.resolveOther("grey"))
        assertEquals(Rgba(255, 255, 0, 1.0), CssColor.resolveOther("  YELLOW "))
    }

    @Test
    fun `transparent is fully transparent black`() {
        assertEquals(Rgba(0, 0, 0, 0.0), CssColor.resolveOther("transparent"))
    }

    @Test
    fun `hsl in comma and space syntax`() {
        assertEquals(Rgba(255, 255, 255, 1.0), CssColor.resolveOther("hsl(0, 0%, 100%)"))
        assertEquals(Rgba(255, 0, 0, 1.0), CssColor.resolveOther("hsl(0 100% 50%)"))
        assertEquals(Rgba(0, 0, 255, 1.0), CssColor.resolveOther("hsl(240deg, 100%, 50%)"))
        assertEquals(Rgba(0, 255, 0, 0.5), CssColor.resolveOther("hsla(120, 100%, 50%, 0.5)"))
        assertEquals(Rgba(0, 255, 0, 0.25), CssColor.resolveOther("hsl(120 100% 50% / 25%)"))
        assertEquals(Rgba(0, 255, 255, 1.0), CssColor.resolveOther("hsl(0.5turn 100% 50%)"))
        assertEquals(Rgba(255, 0, 0, 1.0), CssColor.resolveOther("hsl(360, 100%, 50%)"))
        assertEquals(Rgba(42, 109, 244, 1.0), CssColor.resolveOther("hsl(220 90% 56%)"))
    }

    @Test
    fun `context-following and unreadable values resolve to null`() {
        for (s in listOf(
            "currentColor", "inherit", "var(--x)", "light-dark(#000, #fff)", "Canvas", "ButtonText",
            "initial", "hsl(1,2,3)", "hsl(0 0% 0% 0.5", "nope", "",
        )) {
            assertNull(CssColor.resolveOther(s), s)
            assertNull(drawable(s), s)
        }
    }

    @Test
    fun `parse reads hex and rgb as the reference does`() {
        assertEquals(Rgba(255, 255, 255, 1.0), CssColor.parse("#fff"))
        assertEquals(Rgba(0, 0, 0, 0x88 / 255.0), CssColor.parse("#0008"))
        assertEquals(Rgba(0, 0, 0, 128 / 255.0), CssColor.parse("#00000080"))
        assertEquals(Rgba(0xaa, 0xbb, 0xcc, 1.0), CssColor.parse("  #ABC  "))
        assertEquals(Rgba(0, 0, 0, 0.5), CssColor.parse("rgba(0, 0, 0, 0.5)"))
        assertEquals(Rgba(0, 0, 0, 0.25), CssColor.parse("rgb(0 0 0 / 25%)"))
        assertEquals(1.0, CssColor.parse("rgb(0,0,0,7)")!!.a)
        for (s in listOf("", "red", "hsl(0 0% 0%)", "#12", "#12345", "rgb(1,2)", "rgb(300, 0, 0)", "var(--x)", "rgb(0,0,0,1.2.3)")) {
            assertNull(CssColor.parse(s), s)
        }
    }

    @Test
    fun `drawable prefers parse then resolveOther`() {
        assertEquals(Rgba(1, 2, 3, 1.0), drawable("rgb(1,2,3)"))
        assertEquals(Rgba(0, 0, 128, 1.0), drawable("navy"))
        assertNull(drawable(null))
        assertNull(drawable("currentColor"))
    }

    @Test
    fun `toArgb packs alpha first`() {
        assertEquals(0xFFFF0000L, CssColor.toArgb(Rgba(255, 0, 0, 1.0)))
        assertEquals(0x80102030L, CssColor.toArgb(Rgba(0x10, 0x20, 0x30, 128 / 255.0)))
        assertEquals(0x00000000L, CssColor.toArgb(Rgba(0, 0, 0, 0.0)))
    }
}
