package com.trajectorypro.solo.formkit.color

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Authored colours below 3:1 against the form surface are dropped (spec T.4, port of color-guard.ts). */
object ContrastGuard {
    const val MIN_CONTRAST = 3.0

    private fun luminance(r: Double, g: Double, b: Double): Double {
        fun ch(v: Double): Double {
            val s = v / 255.0
            return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * ch(r) + 0.7152 * ch(g) + 0.0722 * ch(b)
    }

    /** WCAG 2 contrast ratio. A translucent `fg` is blended onto `bg` (taken as opaque) first. */
    fun contrastRatio(fg: Rgba, bg: Rgba): Double {
        fun mix(f: Int, b: Int) = f * fg.a + b * (1 - fg.a)
        val l1 = luminance(mix(fg.r, bg.r), mix(fg.g, bg.g), mix(fg.b, bg.b))
        val l2 = luminance(bg.r.toDouble(), bg.g.toDouble(), bg.b.toDouble())
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    /**
     * The authored colour to draw, or `null` to fall back to the theme colour. Passes the colour
     * through untouched when there is nothing to judge against or either side cannot be read. The
     * surface is only ever [CssColor.parse]d (spec T.4 step 4).
     */
    fun guard(color: String?, surface: String?): String? {
        if (color.isNullOrEmpty() || surface.isNullOrEmpty()) return color
        val bg = CssColor.parse(surface) ?: return color
        val fg = CssColor.parse(color) ?: CssColor.resolveOther(color) ?: return color
        return if (contrastRatio(fg, bg) < MIN_CONTRAST) null else color
    }
}

/** The colour the UI actually paints, or `null` for "use the theme colour" (an unreadable colour is ignored). */
fun drawable(color: String?): Rgba? {
    if (color == null) return null
    return CssColor.parse(color) ?: CssColor.resolveOther(color)
}
