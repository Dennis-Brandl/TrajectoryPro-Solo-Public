package com.trajectorypro.solo.formkit.richtext

import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.model.TypeToken

/**
 * One run of text with its inline styling. [color] is the raw authored value; the UI guards it.
 * The inline size (spec R.1) is per screen, like a block's `size`/`sizeAt`: [size] is desktop
 * (`data-size`), [sizeTablet] and [sizePhone] the values that differ on a tablet and a phone
 * (`data-size-tablet`, `data-size-phone`); read it with [sizeAt]. Null everywhere: the block's size.
 */
data class Span(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val underline: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
    val color: String? = null,
    val size: TypeToken? = null,
    val note: String? = null,
    val sizeTablet: TypeToken? = null,
    val sizePhone: TypeToken? = null,
) {
    /** The inline size on [tier]: phone ?? tablet ?? desktop, the cascade of `resolveSize`; null is the block's size. */
    fun sizeAt(tier: Tier): TypeToken? = when (tier) {
        Tier.BASE -> size
        Tier.TABLET -> sizeTablet ?: size
        Tier.PHONE -> sizePhone ?: sizeTablet ?: size
    }
}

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
