package com.trajectorypro.solo.engine.js

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** JavaScript value conversions of spec C.11.4-C.11.7 and C.11.9, implemented once. */
object JsValues {
    private val MAX_SAFE: BigInteger = BigInteger.valueOf(9007199254740991L)

    /** ECMAScript Number::toString(10). Does not use Double.toString (not shortest on JDK 17 / ART). */
    fun numberToString(d: Double): String {
        if (d.isNaN()) return "NaN"
        if (d == 0.0) return "0" // also -0
        if (d.isInfinite()) return if (d > 0) "Infinity" else "-Infinity"
        val neg = d < 0
        val a = Math.abs(d)
        val exact = BigDecimal(a)
        var rounded = exact
        for (p in 1..17) {
            val r = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            if (r.toDouble() == a) {
                rounded = r
                break
            }
        }
        val stripped = rounded.stripTrailingZeros()
        val digits = stripped.unscaledValue().toString()
        val k = digits.length
        val n = k - stripped.scale() // value = 0.DIGITS x 10^n
        val body = when {
            n in k..21 -> digits + "0".repeat(n - k)
            n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
            n > -6 && n <= 0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val e = n - 1
                val mant = if (k == 1) digits else digits.substring(0, 1) + "." + digits.substring(1)
                mant + "e" + (if (e < 0) "-" else "+") + Math.abs(e)
            }
        }
        return if (neg) "-$body" else body
    }

    /**
     * C.11.6: `String(x)` of a SUBMITTED FORM VALUE. Arrays are compact `JSON.stringify` (this is not
     * the in-script `String([1,[2,3]]) = "1,2,3"` rule, which happens inside the JS realm).
     * Kotlin null and JsonNull both give "null".
     */
    fun stringOf(v: JsonElement?): String = when (v) {
        null, is JsonNull -> "null"
        is JsonObject -> "[object Object]"
        is JsonArray -> stringify(v, StringBuilder()).toString()
        is JsonPrimitive -> primitive(v)
    }

    private fun primitive(p: JsonPrimitive): String = when {
        p is JsonNull -> "null"
        p.isString -> p.content
        p.content == "true" || p.content == "false" -> p.content
        else -> p.content.toDoubleOrNull()?.let { numberToString(it) } ?: p.content
    }

    private fun stringify(e: JsonElement, sb: StringBuilder): StringBuilder {
        when (e) {
            is JsonNull -> sb.append("null")
            is JsonObject -> {
                sb.append('{')
                var first = true
                for ((k, v) in e) {
                    if (!first) sb.append(',')
                    first = false
                    quote(k, sb)
                    sb.append(':')
                    stringify(v, sb)
                }
                sb.append('}')
            }
            is JsonArray -> {
                sb.append('[')
                e.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    stringify(v, sb)
                }
                sb.append(']')
            }
            is JsonPrimitive -> if (e.isString) quote(e.content, sb) else sb.append(primitive(e))
        }
        return sb
    }

    /** JSON.stringify string quoting (well-formed: lone surrogates become \udXXX). */
    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\u000c' -> sb.append("\\f")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u%04x".format(c.code))
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    sb.append(c).append(s[i + 1])
                    i++
                }
                Character.isSurrogate(c) -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
    }

    private fun isJsWhite(c: Char): Boolean = when (c) {
        '\t', '\n', '\u000b', '\u000c', '\r', ' ', ' ', ' ', ' ', ' ',
        ' ', ' ', '　', '﻿' -> true
        else -> c in ' '..' '
    }

    /** JavaScript String.prototype.trim (Unicode white space and line terminators). */
    fun trim(s: String): String {
        var a = 0
        var b = s.length
        while (a < b && isJsWhite(s[a])) a++
        while (b > a && isJsWhite(s[b - 1])) b--
        return s.substring(a, b)
    }

    /** Locale-independent `toLowerCase()` (C.11.5). */
    fun lowerRoot(s: String): String = s.lowercase(java.util.Locale.ROOT)

    /** UTF-8 byte length (C.11.9). */
    fun utf8Bytes(s: String): Int = s.encodeToByteArray().size

    /** C.11.7 count: trimmed `^[0-9]+$`, 1..2^53-1, else null. */
    fun parseCount(s: String?): Long? {
        if (s == null) return null
        val t = trim(s)
        if (t.isEmpty() || !t.all { it in '0'..'9' }) return null
        val v = BigInteger(t)
        if (v.signum() < 1 || v > MAX_SAFE) return null
        return v.toLong()
    }
}
