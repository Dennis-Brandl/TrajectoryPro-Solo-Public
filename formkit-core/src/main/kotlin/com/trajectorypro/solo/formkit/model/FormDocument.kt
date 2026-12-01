package com.trajectorypro.solo.formkit.model

import com.trajectorypro.solo.formkit.layout.PerTier

data class FormDocument(val sections: List<Section>)

data class Section(
    val id: String,
    val role: SectionRole,
    val rows: List<Row>,
    val rowsAt: RowsAt? = null,
)

data class Row(val id: String, val gap: SpaceToken? = null, val blocks: List<Block>)

/**
 * One row of a screen type's own arrangement. It holds the ids of blocks that live in the
 * section's rows; the blocks themselves are never copied.
 */
data class LayoutRow(val id: String, val gap: SpaceToken? = null, val blockIds: List<String>)

/** A section's own row arrangement per screen type. Absent = inherit. */
data class RowsAt(val tablet: List<LayoutRow>? = null, val phone: List<LayoutRow>? = null)

data class BlockLayout(
    val span: PerTier<Int>? = null,
    val order: PerTier<Int>? = null,
    val visible: PerTier<Boolean>? = null,
    val align: CellAlign? = null,
    val aspectRatio: String? = null,
    val minHeight: MinHeight? = null,
    val maxWidth: MaxWidth? = null,
)
