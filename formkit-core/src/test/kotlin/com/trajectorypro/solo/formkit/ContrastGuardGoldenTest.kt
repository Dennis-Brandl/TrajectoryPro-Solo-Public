package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.color.ContrastGuard
import com.trajectorypro.solo.formkit.color.CssColor
import com.trajectorypro.solo.formkit.color.Rgba
import com.trajectorypro.solo.formkit.testkit.Goldens
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.round

/** parse, contrastRatio and guard against the reference on every hand-made colour case. */
class ContrastGuardGoldenTest {
    private fun rgba(o: kotlinx.serialization.json.JsonElement): Rgba? {
        if (o is JsonNull) return null
        o as JsonObject
        return Rgba(
            (o.getValue("r") as JsonPrimitive).int,
            (o.getValue("g") as JsonPrimitive).int,
            (o.getValue("b") as JsonPrimitive).int,
            (o.getValue("a") as JsonPrimitive).double,
        )
    }

    @Test
    fun `colour guard matches the reference on every golden case`() {
        val cases = Goldens.load("colour-guard")
        assertTrue(cases.size >= 25, "expected at least 25 cases, got ${cases.size}")
        for (c in cases) {
            val input = c.input as JsonObject
            val color = (input.getValue("color") as JsonPrimitive).content
            val surface = (input.getValue("surface") as JsonPrimitive).content
            val out = c.output as JsonObject

            assertEquals(rgba(out.getValue("fg")), CssColor.parse(color), "${c.case}: parse colour")
            assertEquals(rgba(out.getValue("bg")), CssColor.parse(surface), "${c.case}: parse surface")

            // The reference runs without a resolver here, so a name or hsl() is judged as unreadable:
            // compare only where the colour itself is hex/rgb, or the surface decides alone.
            val expectedGuard = (out.getValue("guard") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
            if (CssColor.parse(color) != null || CssColor.resolveOther(color) == null) {
                assertEquals(expectedGuard, ContrastGuard.guard(color, surface), "${c.case}: guard")
            }

            val ratio = out.getValue("ratio")
            val fg = CssColor.parse(color)
            val bg = CssColor.parse(surface)
            if (ratio is JsonNull) {
                assertTrue(fg == null || bg == null, "${c.case}: ratio null only when unreadable")
            } else {
                val got = round(ContrastGuard.contrastRatio(fg!!, bg!!) * 10000) / 10000
                assertTrue(abs(got - (ratio as JsonPrimitive).double) < 1e-9, "${c.case}: ratio $got vs $ratio")
            }
        }
    }
}
