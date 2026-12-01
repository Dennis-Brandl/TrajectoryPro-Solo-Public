package com.trajectorypro.solo.formkit.richtext

/** One run of text with its inline styling. [color] is the raw authored value; the UI guards it. */
data class Span(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val underline: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
    val color: String? = null,
)

sealed interface ParaKind {
    data object P : ParaKind
    data class H(val level: Int) : ParaKind
    data object QUOTE : ParaKind
    data object PRE : ParaKind

    /** [depth] is 0 for a top-level list and grows by one per enclosing list. [number] is 1-based within its own list. */
    data class LI(val ordered: Boolean, val number: Int, val depth: Int) : ParaKind
}

sealed interface RichBlock {
    data class Para(val kind: ParaKind, val spans: List<Span>) : RichBlock
    data object Rule : RichBlock
}

data class RichText(val blocks: List<RichBlock>)
