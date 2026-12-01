package com.trajectorypro.solo.formkit.ui

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Turns an image block's `src` (anything that is not an `http(s)` URL) into a Coil model:
 * a `ByteArray`, `File`, `Uri` or `String`; `null` means "no image" and draws the placeholder.
 */
fun interface ImageResolver {
    fun resolve(src: String): Any?
}

/**
 * `data:` URIs give their decoded bytes (base64 or percent-encoded); everything else, including the
 * literal `No image selected`, gives `null`. Plan 4 supplies a resolver for package images.
 */
object DefaultImageResolver : ImageResolver {
    override fun resolve(src: String): Any? {
        if (!src.startsWith("data:", ignoreCase = true)) return null
        val comma = src.indexOf(',')
        if (comma < 0) return null
        val isBase64 = src.substring(5, comma).split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val payload = src.substring(comma + 1)
        return try {
            if (isBase64) Base64.getDecoder().decode(percentDecode(payload).toString(Charsets.ISO_8859_1).filterNot { it.isWhitespace() })
            else percentDecode(payload)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Percent-decodes to raw bytes (`+` stays `+`, unlike form decoding). A `%` not followed by two
     * hex digits is kept literally; other characters go out as UTF-8, whole code points at a time.
     */
    private fun percentDecode(s: String): ByteArray {
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val hi = if (s[i] == '%' && i + 2 < s.length) hexDigit(s[i + 1]) else -1
            val lo = if (hi >= 0) hexDigit(s[i + 2]) else -1
            if (lo >= 0) {
                out.write(hi * 16 + lo)
                i += 3
            } else {
                val cp = s.codePointAt(i)
                out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
                i += Character.charCount(cp)
            }
        }
        return out.toByteArray()
    }

    /** The value of an ASCII hex digit, or -1 (unlike `toIntOrNull(16)`, which also takes `-` and `+`). */
    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
