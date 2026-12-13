package com.trajectorypro.solo.formkit.color

import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The link colour of web and note links (spec T.6), a port of `linkColor` and `mixOklab` in
 * mission-control-db (`dao/pilot-theme.ts`, `lib/color.ts`) so a link has the same colour on every
 * platform. Contrast is [ContrastGuard.contrastRatio], the same WCAG 2 formula as the web's
 * `contrast` for opaque colours. Alpha is ignored: theme colours are opaque.
 */
object LinkColor {
    const val MIN_CONTRAST = 4.5

    /** Accent if it reads at 4.5:1 on [surface]; else accent mixed toward [text] in tenths; else [text]. */
    fun of(accent: Rgba, text: Rgba, surface: Rgba): Rgba {
        if (ContrastGuard.contrastRatio(opaque(accent), opaque(surface)) >= MIN_CONTRAST) return opaque(accent)
        for (i in 1..9) {
            val c = mixOklab(accent, text, 1 - i / 10.0) // the third argument is accent's share
            if (ContrastGuard.contrastRatio(c, opaque(surface)) >= MIN_CONTRAST) return c
        }
        return opaque(text)
    }

    /** CSS `color-mix(in oklab, a <p*100>%, b)`, rounded to an 8-bit sRGB colour. */
    fun mixOklab(a: Rgba, b: Rgba, p: Double): Rgba {
        val (aL, aA, aB) = toOklab(a)
        val (bL, bA, bB) = toOklab(b)
        return fromOklab(aL * p + bL * (1 - p), aA * p + bA * (1 - p), aB * p + bB * (1 - p))
    }

    /** `#rrggbb`, lower case. */
    fun hex(c: Rgba): String = "#%02x%02x%02x".format(c.r, c.g, c.b)

    private fun opaque(c: Rgba) = if (c.a == 1.0) c else c.copy(a = 1.0)

    private fun toLinear(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun fromLinear(c: Double) = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055

    private fun toOklab(c: Rgba): Triple<Double, Double, Double> {
        val r = toLinear(c.r / 255.0)
        val g = toLinear(c.g / 255.0)
        val b = toLinear(c.b / 255.0)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return Triple(
            0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
        )
    }

    // JavaScript Math.round rounds halves up, as Kotlin's roundToInt does for these non-negative values.
    private fun channel(c: Double): Int = (fromLinear(c).coerceIn(0.0, 1.0) * 255).roundToInt()

    private fun fromOklab(L: Double, a: Double, b: Double): Rgba {
        val l = (L + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m = (L - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s = (L - 0.0894841775 * a - 1.291485548 * b).pow(3)
        return Rgba(
            channel(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s),
            channel(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s),
            channel(-0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s),
            1.0,
        )
    }
}
