package com.trajectorypro.solo.library.versions

import java.math.BigInteger

private val DIGITS = Regex("[0-9]+")

/**
 * Dotted-segment version compare; ports `environment-precedence.ts` `compareVersions`.
 * Two all-digit segments compare numerically; otherwise the segments compare as strings
 * (ordinal, where the TS uses locale-aware `localeCompare`). A missing segment is "" and
 * ties with a numeric 0 only, so "1.0" == "1.0.0" and "1.0.1" > "1.0". A missing segment
 * against a non-numeric one (e.g. "1.0" vs "1.0.x") is a plain string compare, "" < "x".
 * Consequently "1.0.0-beta" > "1.0.0" ("0-beta" is not all digits and sorts after "0").
 * Returns -1, 0 or 1.
 */
fun compareVersions(a: String, b: String): Int {
    val aSegs = a.split('.')
    val bSegs = b.split('.')
    for (i in 0 until maxOf(aSegs.size, bSegs.size)) {
        val ax = aSegs.getOrElse(i) { "" }
        val bx = bSegs.getOrElse(i) { "" }
        if (ax == bx) continue
        val an = if (DIGITS.matches(ax)) BigInteger(ax) else null
        val bn = if (DIGITS.matches(bx)) BigInteger(bx) else null
        if (an != null && bn != null) {
            val c = an.compareTo(bn)
            if (c != 0) return c
            continue
        }
        if (ax.isEmpty() && bn == BigInteger.ZERO) continue
        if (bx.isEmpty() && an == BigInteger.ZERO) continue
        val s = ax.compareTo(bx)
        if (s != 0) return if (s < 0) -1 else 1
    }
    return 0
}
