package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.OptionEntry

/** A value a form field can hold: text, a checkbox selection, or a number. */
sealed interface FieldValue {
    data class Text(val v: String) : FieldValue
    data class Choices(val v: List<String>) : FieldValue
    data class Num(val v: Double) : FieldValue
}

typealias FormValues = Map<String, FieldValue>

private const val JS_WHITESPACE =
    "\t\n\u000B\u000C\r \u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A" +
        "\u2028\u2029\u202F\u205F\u3000\uFEFF"

/** JavaScript `String.prototype.trim` whitespace (differs slightly from Kotlin's `isWhitespace`). */
internal fun String.jsTrim(): String = trim { it in JS_WHITESPACE }

/** Number-mode text rules (spec R.3.1) and the decimal comma of design call D6. */
object NumberText {
    private val complete = Regex("""-?(\d+\.?\d*|\.\d+)""")
    private val partial = Regex("""-?\d*\.?\d*""")

    /** A complete decimal as typed: optional minus, digits, optional point. After trim. */
    fun isComplete(s: String): Boolean = complete.matches(s.jsTrim())

    /** Text that can still become a number ("", "-", "1.", ".5"). After trim. */
    fun isPartial(s: String): Boolean = partial.matches(s.jsTrim())

    /** Every `,` becomes `.` (D6), then the text is kept only if it is still partial. */
    fun acceptEdit(previous: String, proposed: String): String {
        val p = proposed.replace(',', '.')
        return if (isPartial(p)) p else previous
    }

    /** Show the error state: not blank, and not a complete number. */
    fun showsError(s: String): Boolean = s.jsTrim().isNotEmpty() && !isComplete(s)
}

/** Checkbox group edit (spec R.5): the new selection, always in option order. */
fun toggleChoice(options: List<OptionEntry>, current: List<String>, value: String, checked: Boolean): List<String> {
    val selected = current.toMutableSet()
    if (checked) selected.add(value) else selected.remove(value)
    return options.map { it.value }.distinct().filter { it in selected }
}
