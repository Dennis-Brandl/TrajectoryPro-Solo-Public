package com.trajectorypro.solo.formkit.color

import com.trajectorypro.solo.formkit.state.jsTrim
import kotlin.math.abs
import kotlin.math.roundToInt

/** An sRGB colour: channels 0..255 and alpha 0..1. */
data class Rgba(val r: Int, val g: Int, val b: Int, val a: Double)

/** CSS colour reading for the authored-colour guard (spec T.4). */
object CssColor {
    // JavaScript `\s`, written out because Java's `\s` is ASCII only.
    private const val WS = "\\t\\n\\u000B\\u000C\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"

    // The reference HEX and RGB regexes, verbatim apart from `\s`.
    private val HEX = Regex("^#([0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8})$", RegexOption.IGNORE_CASE)
    private val RGB = Regex(
        "^rgba?\\([$WS]*(\\d{1,3})[$WS]*[,$WS][$WS]*(\\d{1,3})[$WS]*[,$WS][$WS]*(\\d{1,3})[$WS]*" +
            "(?:[,/][$WS]*([\\d.]+)(%?)[$WS]*)?\\)$",
        RegexOption.IGNORE_CASE,
    )
    private val HSL = Regex(
        "^hsla?\\([$WS]*([^,/$WS%]+)[$WS]*[,$WS][$WS]*([\\d.]+)%[$WS]*[,$WS][$WS]*([\\d.]+)%[$WS]*" +
            "(?:[,/][$WS]*([\\d.]+)(%?)[$WS]*)?\\)$",
        RegexOption.IGNORE_CASE,
    )
    private val HUE = Regex("^(-?(?:\\d+\\.?\\d*|\\.\\d+))(deg|grad|rad|turn)?$", RegexOption.IGNORE_CASE)

    /** Hex (3, 4, 6, 8 digits) and `rgb()`/`rgba()` in comma and space syntax, as the reference reads them. */
    fun parse(s: String): Rgba? {
        val t = s.jsTrim()
        HEX.matchEntire(t)?.let { m ->
            var h = m.groupValues[1]
            if (h.length <= 4) h = h.map { "$it$it" }.joinToString("")
            fun n(i: Int) = h.substring(i, i + 2).toInt(16)
            return Rgba(n(0), n(2), n(4), if (h.length == 8) n(6) / 255.0 else 1.0)
        }
        RGB.matchEntire(t)?.let { m ->
            val r = m.groupValues[1].toInt()
            val g = m.groupValues[2].toInt()
            val b = m.groupValues[3].toInt()
            if (r > 255 || g > 255 || b > 255) return null
            return Rgba(r, g, b, alphaOf(m.groupValues[4], m.groupValues[5]) ?: return null)
        }
        return null
    }

    /** Alpha text and its `%` marker as the reference reads them; "" means absent (opaque). */
    private fun alphaOf(num: String, pct: String): Double? {
        if (num.isEmpty()) return 1.0
        val v = num.toDoubleOrNull() ?: return null
        val a = v / (if (pct == "%") 100.0 else 1.0)
        if (!a.isFinite()) return null
        return a.coerceIn(0.0, 1.0)
    }

    /**
     * The other colour syntaxes the browser would resolve: CSS Color 4 named colours, `transparent`,
     * and `hsl()`/`hsla()`. Context-following values (`currentColor`, `inherit`, `var(...)`,
     * `light-dark(...)`, system colours) are not in the table and give `null`.
     */
    fun resolveOther(s: String): Rgba? {
        val t = s.jsTrim()
        NAMED[t.lowercase()]?.let { return it }
        if (t.equals("transparent", ignoreCase = true)) return Rgba(0, 0, 0, 0.0)
        val m = HSL.matchEntire(t) ?: return null
        val hm = HUE.matchEntire(m.groupValues[1]) ?: return null
        val hv = hm.groupValues[1].toDoubleOrNull() ?: return null
        val deg = when (hm.groupValues[2].lowercase()) {
            "grad" -> hv * 0.9
            "rad" -> Math.toDegrees(hv)
            "turn" -> hv * 360.0
            else -> hv
        }
        val sat = (m.groupValues[2].toDoubleOrNull() ?: return null).coerceIn(0.0, 100.0) / 100.0
        val lig = (m.groupValues[3].toDoubleOrNull() ?: return null).coerceIn(0.0, 100.0) / 100.0
        val a = alphaOf(m.groupValues[4], m.groupValues[5]) ?: return null
        val h = ((deg % 360.0) + 360.0) % 360.0
        val c = (1 - abs(2 * lig - 1)) * sat
        val x = c * (1 - abs((h / 60.0) % 2 - 1))
        val mm = lig - c / 2
        val (r1, g1, b1) = when {
            h < 60 -> Triple(c, x, 0.0)
            h < 120 -> Triple(x, c, 0.0)
            h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c)
            h < 300 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        fun ch(v: Double) = ((v + mm) * 255).roundToInt().coerceIn(0, 255)
        return Rgba(ch(r1), ch(g1), ch(b1), a)
    }

    /** Android `Color` ARGB packed in the low 32 bits of a Long (0xAARRGGBB). */
    fun toArgb(c: Rgba): Long {
        val a = (c.a.coerceIn(0.0, 1.0) * 255).roundToInt().toLong()
        return (a shl 24) or (c.r.toLong() shl 16) or (c.g.toLong() shl 8) or c.b.toLong()
    }

    /** The 148 CSS Color 4 named colours (plus `grey` spellings, which are among the 148). */
    internal val NAMED: Map<String, Rgba> = listOf(
        "aliceblue" to 0xF0F8FF,
        "antiquewhite" to 0xFAEBD7,
        "aqua" to 0x00FFFF,
        "aquamarine" to 0x7FFFD4,
        "azure" to 0xF0FFFF,
        "beige" to 0xF5F5DC,
        "bisque" to 0xFFE4C4,
        "black" to 0x000000,
        "blanchedalmond" to 0xFFEBCD,
        "blue" to 0x0000FF,
        "blueviolet" to 0x8A2BE2,
        "brown" to 0xA52A2A,
        "burlywood" to 0xDEB887,
        "cadetblue" to 0x5F9EA0,
        "chartreuse" to 0x7FFF00,
        "chocolate" to 0xD2691E,
        "coral" to 0xFF7F50,
        "cornflowerblue" to 0x6495ED,
        "cornsilk" to 0xFFF8DC,
        "crimson" to 0xDC143C,
        "cyan" to 0x00FFFF,
        "darkblue" to 0x00008B,
        "darkcyan" to 0x008B8B,
        "darkgoldenrod" to 0xB8860B,
        "darkgray" to 0xA9A9A9,
        "darkgreen" to 0x006400,
        "darkgrey" to 0xA9A9A9,
        "darkkhaki" to 0xBDB76B,
        "darkmagenta" to 0x8B008B,
        "darkolivegreen" to 0x556B2F,
        "darkorange" to 0xFF8C00,
        "darkorchid" to 0x9932CC,
        "darkred" to 0x8B0000,
        "darksalmon" to 0xE9967A,
        "darkseagreen" to 0x8FBC8F,
        "darkslateblue" to 0x483D8B,
        "darkslategray" to 0x2F4F4F,
        "darkslategrey" to 0x2F4F4F,
        "darkturquoise" to 0x00CED1,
        "darkviolet" to 0x9400D3,
        "deeppink" to 0xFF1493,
        "deepskyblue" to 0x00BFFF,
        "dimgray" to 0x696969,
        "dimgrey" to 0x696969,
        "dodgerblue" to 0x1E90FF,
        "firebrick" to 0xB22222,
        "floralwhite" to 0xFFFAF0,
        "forestgreen" to 0x228B22,
        "fuchsia" to 0xFF00FF,
        "gainsboro" to 0xDCDCDC,
        "ghostwhite" to 0xF8F8FF,
        "gold" to 0xFFD700,
        "goldenrod" to 0xDAA520,
        "gray" to 0x808080,
        "green" to 0x008000,
        "greenyellow" to 0xADFF2F,
        "grey" to 0x808080,
        "honeydew" to 0xF0FFF0,
        "hotpink" to 0xFF69B4,
        "indianred" to 0xCD5C5C,
        "indigo" to 0x4B0082,
        "ivory" to 0xFFFFF0,
        "khaki" to 0xF0E68C,
        "lavender" to 0xE6E6FA,
        "lavenderblush" to 0xFFF0F5,
        "lawngreen" to 0x7CFC00,
        "lemonchiffon" to 0xFFFACD,
        "lightblue" to 0xADD8E6,
        "lightcoral" to 0xF08080,
        "lightcyan" to 0xE0FFFF,
        "lightgoldenrodyellow" to 0xFAFAD2,
        "lightgray" to 0xD3D3D3,
        "lightgreen" to 0x90EE90,
        "lightgrey" to 0xD3D3D3,
        "lightpink" to 0xFFB6C1,
        "lightsalmon" to 0xFFA07A,
        "lightseagreen" to 0x20B2AA,
        "lightskyblue" to 0x87CEFA,
        "lightslategray" to 0x778899,
        "lightslategrey" to 0x778899,
        "lightsteelblue" to 0xB0C4DE,
        "lightyellow" to 0xFFFFE0,
        "lime" to 0x00FF00,
        "limegreen" to 0x32CD32,
        "linen" to 0xFAF0E6,
        "magenta" to 0xFF00FF,
        "maroon" to 0x800000,
        "mediumaquamarine" to 0x66CDAA,
        "mediumblue" to 0x0000CD,
        "mediumorchid" to 0xBA55D3,
        "mediumpurple" to 0x9370DB,
        "mediumseagreen" to 0x3CB371,
        "mediumslateblue" to 0x7B68EE,
        "mediumspringgreen" to 0x00FA9A,
        "mediumturquoise" to 0x48D1CC,
        "mediumvioletred" to 0xC71585,
        "midnightblue" to 0x191970,
        "mintcream" to 0xF5FFFA,
        "mistyrose" to 0xFFE4E1,
        "moccasin" to 0xFFE4B5,
        "navajowhite" to 0xFFDEAD,
        "navy" to 0x000080,
        "oldlace" to 0xFDF5E6,
        "olive" to 0x808000,
        "olivedrab" to 0x6B8E23,
        "orange" to 0xFFA500,
        "orangered" to 0xFF4500,
        "orchid" to 0xDA70D6,
        "palegoldenrod" to 0xEEE8AA,
        "palegreen" to 0x98FB98,
        "paleturquoise" to 0xAFEEEE,
        "palevioletred" to 0xDB7093,
        "papayawhip" to 0xFFEFD5,
        "peachpuff" to 0xFFDAB9,
        "peru" to 0xCD853F,
        "pink" to 0xFFC0CB,
        "plum" to 0xDDA0DD,
        "powderblue" to 0xB0E0E6,
        "purple" to 0x800080,
        "rebeccapurple" to 0x663399,
        "red" to 0xFF0000,
        "rosybrown" to 0xBC8F8F,
        "royalblue" to 0x4169E1,
        "saddlebrown" to 0x8B4513,
        "salmon" to 0xFA8072,
        "sandybrown" to 0xF4A460,
        "seagreen" to 0x2E8B57,
        "seashell" to 0xFFF5EE,
        "sienna" to 0xA0522D,
        "silver" to 0xC0C0C0,
        "skyblue" to 0x87CEEB,
        "slateblue" to 0x6A5ACD,
        "slategray" to 0x708090,
        "slategrey" to 0x708090,
        "snow" to 0xFFFAFA,
        "springgreen" to 0x00FF7F,
        "steelblue" to 0x4682B4,
        "tan" to 0xD2B48C,
        "teal" to 0x008080,
        "thistle" to 0xD8BFD8,
        "tomato" to 0xFF6347,
        "turquoise" to 0x40E0D0,
        "violet" to 0xEE82EE,
        "wheat" to 0xF5DEB3,
        "white" to 0xFFFFFF,
        "whitesmoke" to 0xF5F5F5,
        "yellow" to 0xFFFF00,
        "yellowgreen" to 0x9ACD32
    ).associate { (name, rgb) ->
        name to Rgba((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF, 1.0)
    }
}
