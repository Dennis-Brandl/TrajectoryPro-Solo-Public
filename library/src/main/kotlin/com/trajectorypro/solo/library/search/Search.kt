package com.trajectorypro.solo.library.search

import java.text.Normalizer
import java.util.Locale

private val MARKS = Regex("\\p{Mn}")

/**
 * L10 fold: NFD, drop combining marks, lowercase in [Locale.ROOT]. No further expansion:
 * 'ß' stays 'ß' (it does not fold to "ss").
 */
fun fold(s: String): String =
    MARKS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)

/**
 * L10 match: the query is folded and split on whitespace; every term must be a substring of at
 * least one folded haystack string (terms may hit different fields). A blank query matches all.
 */
fun matches(query: String, haystack: List<String>): Boolean {
    val terms = fold(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) return true
    val folded = haystack.map(::fold)
    return terms.all { t -> folded.any { it.contains(t) } }
}
